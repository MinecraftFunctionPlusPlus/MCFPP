package top.mcfpp.library.compiler

import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.io.MCFPPFile
import top.mcfpp.io.info.MacroFunctionInfo
import top.mcfpp.library.format.*
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import top.mcfpp.model.Generic
import top.mcfpp.mni.annotation.Load
import top.mcfpp.mni.annotation.Tick
import top.mcfpp.model.Member
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.model.compound.*
import top.mcfpp.model.compound.Enum as CompilerEnum
import top.mcfpp.core.lang.Var
import top.mcfpp.model.property.Property
import top.mcfpp.type.*
import java.util.IdentityHashMap
import top.mcfpp.model.annotation.Annotation
import java.security.MessageDigest
import top.mcfpp.library.compiler.LibraryCaptureState.ReadonlySlot
import top.mcfpp.library.compiler.LibraryCaptureState.NativeSlot

internal fun LibraryCaptureState.captureLibrary(): LibraryModel {
    compounds.collect()
    require(selection.functions.isNotEmpty() || compounds.entries.isNotEmpty() || selection.macros.isNotEmpty() || selection.helpers.isNotEmpty() ||
        selection.providers.isNotEmpty() || selection.resources.isNotEmpty() || selection.ownedSources.isNotEmpty()) { "Select source declarations or owned resources" }
    var owned = discover()
    allFunctions = owned
    require(selection.helpers.none { selection.ownership.isDependencyDeclaration(it.recipe) }) { "A dependency helper must remain owned by its original library" }
    referenceProjection = ReferenceConstantProjection(selection.helpers.map { it.recipe }, ::keyType) { id ->
        (compounds.types[id] as? UnionDataTemplate)?.parent?.filterIsInstance<DataTemplate>()?.map { it.inheritanceIdentity }
    }
    discoverNativeTypes()
    do {
        val declarationsBefore = compounds.entries.size
        val rootsBefore = annotationDeclarationRoots.size
        val functionsBefore = owned
        discoverAnnotationReferences(owned)
        owned = discover()
        val changed = declarationsBefore != compounds.entries.size || rootsBefore != annotationDeclarationRoots.size ||
            functionsBefore.size != owned.size || owned.any { function -> functionsBefore.none { it === function } }
    } while (changed)
    allFunctions = owned
    val files = identityDistinct(owned.mapNotNull(::sourceFile) + compounds.entries.mapNotNull { it.source } + selection.macros.mapNotNull { it.source } + selection.helpers.mapNotNull { it.source } +
        selection.providers.mapNotNull { it.source }).ifEmpty { selection.ownedSources }
    val records = files.map { it to environmentRecord(it, compounds.unit(it)) }
    val metadataNamespaces = (owned.filter { sourceFile(it) == null }.map(::functionNamespace) +
        compounds.entries.filter { it.source == null || it.value is UnionDataTemplate }.map { it.namespace } + selection.macros.filter { it.source == null }.map { it.namespace } +
        selection.helpers.filter { it.source == null }.map { it.recipe.namespace } + selection.providers.filter { it.source == null }.map { it.namespace }).distinct()
    val metadataRecords = metadataNamespaces.associateWith { EnvironmentRecord(it, emptyList()) }
    val orderedEnvironments = (records.map { it.second } + metadataRecords.values).distinct().sortedWith { a, b -> compareBytes(environmentKey(a), environmentKey(b)) }
    environments.addAll(orderedEnvironments)
    records.forEach { (file, record) -> environmentIds[file] = EnvironmentId(orderedEnvironments.indexOf(record) + 1L) }
    metadataRecords.forEach { (namespace, record) -> metadataEnvironmentIds[namespace] = EnvironmentId(orderedEnvironments.indexOf(record) + 1L) }
    data class PublicHead(val key: DeclarationKey, val value: Any? = null)
    val names = (owned.map { functionNamespace(it) } + compounds.entries.map { it.namespace } + selection.macros.map { it.namespace } + selection.helpers.map { it.recipe.namespace } +
        selection.providers.map { it.namespace }).distinct().ifEmpty { files.map { it.namespace.identifier }.distinct() }
    val publicHeads = names.map {
        PublicHead(DeclarationKey(it, emptyList(), 1, it))
    } + owned.filter { compounds.entry(it) == null && it.accessModifier != Member.AccessModifier.PRIVATE }.map { PublicHead(functionKey(it), it) } +
        compounds.entries.filter { it.public }.map { PublicHead(entryKey(it), it.value) }
    require(publicHeads.map { TypeTableCodec.declarationKeyBytes(it.key).toList() }.distinct().size == publicHeads.size) { "Conflicting public declaration keys" }
    publicHeads.sortedWith { a, b -> compareBytes(TypeTableCodec.declarationKeyBytes(a.key), TypeTableCodec.declarationKeyBytes(b.key)) }
        .forEach { head ->
            val id = reserve()
            if (head.value == null) namespaces[head.key.namespace] = id else register(head.value, id)
        }
    owned.filter { compounds.entry(it) == null && it.accessModifier == Member.AccessModifier.PRIVATE }.sortedWith { a, b ->
        val owner = namespaces.getValue(a.namespace).value.compareTo(namespaces.getValue(b.namespace).value)
        if (owner != 0) owner else compareBytes(TypeTableCodec.declarationKeyBytes(functionKey(a)), TypeTableCodec.declarationKeyBytes(functionKey(b)))
    }.forEach { register(it, reserve()) }
    val pending = compounds.entries.filter { !it.public }.toMutableList()
    while (pending.isNotEmpty()) {
        val eligible = pending.filter { it.owner == null || objects.containsKey(it.owner) }.sortedWith { a, b -> compareBytes(
            TypeTableCodec.declarationKeyBytes(entryKey(a)), TypeTableCodec.declarationKeyBytes(entryKey(b))) }
        require(eligible.isNotEmpty()) { "Private declaration owner cycle" }
        eligible.forEach { register(it.value, reserve()); pending.remove(it) }
    }
    selection.initializers.forEach { function ->
        val source = file(function)
        compounds.unit(source).topStatement()?.statement().orEmpty().mapNotNull { it.fieldDeclaration() }.forEach { declaration ->
            val value = source.field.vars[declaration.Identifier().canonicalName] ?: function.scope.vars[declaration.Identifier().canonicalName]
                ?: unsupported("A top-level source variable has no prepared author model")
            val id = reserve(); register(value, id); globalSites[declaration] = id; globalVariables[value] = id
            valueTypes[id] = value.type
        }
    }
    owned.forEach { function ->
        val owner = functions.getValue(function)
        readonly(function).forEachIndexed { index, parameter -> reserveParameter(owner, parameter, true, index) }
        function.normalParams.forEachIndexed { index, parameter -> reserveParameter(owner, parameter, false, index) }
        function.contextParams.forEachIndexed { index, parameter -> reserveParameter(owner, parameter, false, function.normalParams.size + index) }
    }
    compounds.templates.filterIsInstance<GenericDataTemplate>().forEach { template ->
        val owner = objects.getValue(template)
        template.readOnlyParams.forEachIndexed { index, parameter ->
            val id = id(parameter, owner); val slot = ReadonlySlot(owner, index); readonlySlots[id] = slot
            template.scope.getType(parameter.identifier)?.let { parameterTypes[it.typeId] = slot }
            valueTypes[id] = parameter.type ?: MCFPPConcreteType.Type
        }
    }
    owned.filterIsInstance<NativeFunction>().forEach { registerNativeTypes(it, functions.getValue(it)) }
    captureProviders()
    captureMacros()
    val sourceAnnotations = compounds.annotations() // Also marks source-deferred roots before the A phase callback runs.
    metadata.captureAnnotations(identityDistinct(objects.entries.sortedBy { it.value.value }.flatMap { entry -> when (val value = entry.key) {
        is DataTemplate -> value.annotations + value.pendingDeclarationAnnotations + value.pendingFieldAnnotations.entries
            .sortedWith { left, right -> compareUtf8(left.key, right.key) }.flatMap { it.value }
        is Function -> portableFunctionAnnotations(value)
        is Var<*> -> value.annotations
        is CompilerEnum -> value.annotations
        else -> emptyList()
    } } + sourceAnnotations))
    val orderedFunctions = owned.sortedBy { functions.getValue(it).value }
    orderedFunctions.filter { compounds.entry(it) == null }.forEach { function ->
        val result = FunctionDeclarations.capture(function, functions.getValue(function), bindings)
        put(result.id, result.declaration)
        result.parameters.forEach { (id, value) -> put(id, value) }
    }
    compounds.templates.sortedBy { objects.getValue(it).value }.forEach { template ->
        val captured = CompoundDeclarations.capture(template, objects.getValue(template), bindings)
        captured.declarations.forEach { (id, record) -> put(id, record) }
    }
    compounds.enumerations.sortedBy { objects.getValue(it).value }.forEach { value -> CompoundDeclarations.captureEnum(value, objects.getValue(value), bindings).forEach { (id, record) -> put(id, record) } }
    compounds.aliases.sortedBy { objects.getValue(it.second).value }.forEach { (alias, value) ->
        inAlias(value) { put(objects.getValue(value), CompoundDeclarations.captureAlias(value, alias.name, objects.getValue(value), environmentIds.getValue(alias.source), bindings)) }
    }
    captureMetadata()
    captureRuntime()
    namespaces.forEach { (namespace, id) ->
        val source = files.firstOrNull { it.namespace.identifier == namespace }
            ?: selection.macros.firstOrNull { it.namespace == namespace }?.source
            ?: selection.providers.firstOrNull { it.namespace == namespace }?.source
            ?: selection.helpers.firstOrNull { it.recipe.namespace == namespace }?.source
        val environment = environment(source, namespace)
        val members = orderedFunctions.filter { compounds.entry(it) == null && functionNamespace(it) == namespace }.map { functions.getValue(it) } +
            compounds.entries.filter { it.owner == null && it.namespace == namespace && it.kind in setOf(3, 8, 10) }.map { objects.getValue(it.value) }
        put(id, NamespaceDeclaration(DeclCommon(DeclarationKey(namespace, emptyList(), 1, namespace), null,
            namespace, null, environment, DeclarationAccess.PUBLIC, 0),
            (members + declarations.mapIndexedNotNull { index, record -> DeclarationId(index + 1L).takeIf { record?.common?.owner == id } }).distinct()))
    }
    val tableSnapshot = LibraryTables(types, constants)
    val canonical = TypeTableCodec.canonicalize(tableSnapshot, canonicalIdentities())
    val d = declarationOrder()
    val qOrder = scopes.indices.sortedWith(compareBy<Int> { d.getValue(scopes[it].owner).value }.thenBy { it })
    val q = qOrder.mapIndexed { index, old -> ScopeId(old + 1L) to ScopeId(index + 1L) }.toMap()
    val bOrder = bodySources.indices.sortedWith(compareBy<Int> { d.getValue(requireNotNull(bodySources[it]).owner).value }.thenBy { requireNotNull(bodySources[it]).role.wireValue })
    val b = bOrder.mapIndexed { index, old -> BodyId(old + 1L) to BodyId(index + 1L) }.toMap()
    val remap = ExportNodeRemapper(canonical, d, q, b, typeValues = builtinValueUses)
    val syntax = SyntaxCodec.flatten(qOrder.map { index -> scopes[index].let {
        it.copy(owner = remap.declaration(it.owner), parent = it.parent?.let(remap::scope), bindings = it.bindings.map(remap::declaration))
    } }, bOrder.map { index -> requireNotNull(bodySources[index]) { "Incomplete lambda B shell" }.let {
        it.copy(owner = remap.declaration(it.owner), captures = it.captures.map(remap::reference), root = remap.node(it.root))
    } }, roots.map { it.copy(owner = remap.declaration(it.owner), node = remap.node(it.node)) })
    val nodeRefs = storedNodes.mapValues { syntax.reference(remap.node(it.value)) } +
        storedExpressions.mapValues { syntax.reference(remap.node(it.value)) }
    val finalDeclarations = declarations.indices.sortedBy { d.getValue(DeclarationId(it + 1L)).value }
        .map { rewriteDeclaration(requireNotNull(declarations[it]) { "Incomplete D shell" }, remap, nodeRefs) }
    val finalTables = remap.tables(canonical.tables, nodeRefs)
    val captured = metadata.capturedAnnotations
    val model = LibraryModel(LibraryManifest(selection.identity.library, selection.identity.classifier, selection.target,
        selection.dependencies, environments.indices.map { EnvironmentId(it + 1L) }, namespaces.values.map(remap::declaration).sortedBy { it.value }),
        LibraryDeclarations(finalDeclarations, environments), finalTables, syntax,
        captured.annotations.map(remap::annotation), captured.stateCells.map(remap::stateCell), runtimeRecords.map(remap::runtime),
        selection.resources.map { resource -> LibraryResource(resource.path, resource.bytes.size.toULong(),
            MessageDigest.getInstance("SHA-256").digest(resource.bytes).toList(), resource.owner?.let { remap.reference(reference(it)) }, resource.module,
            resource.activation, resource.origin) },
        debug = LibraryDebug(emptyList(), emptyList(), captureDocuments(files, remap)))
    val result = ExportDependencyClosure.trim(model)
    LibraryModelCodec(listOf(CompoundCodec, NativeCodec)).validate(result)
    return result
}

internal fun LibraryCaptureState.captureDocuments(files: List<MCFPPFile>, remap: ExportNodeRemapper): List<DeclarationDocument> {
    val documents = linkedMapOf<DeclarationId, String>()
    objects.forEach { (value, id) ->
        val entry = compounds.entry(value)
        val file = entry?.source ?: (value as? Function)?.let(::sourceFile)
        val context = entry?.context ?: (value as? Function)?.let { it.sourceDeclarationContext ?: it.ast }
            ?: entry?.takeIf { it.kind in setOf(5, 6, 9) && (value is Var<*> || value is Property || value is EnumMember) }?.let { sourceEntry ->
                val owner = (sourceEntry.owner as? CompoundData)?.identifier
                file?.documentation?.declarations?.singleOrNull { item -> item.name == sourceEntry.name && item.owner == owner &&
                    item.kind == (if (sourceEntry.kind == 9) "enum-member" else "field") }?.syntax
            }
        val text = when {
            value is MacroFunctionInfo -> value.documentation
            value is top.mcfpp.model.WithDocument && !value.document.isEmpty -> value.document.toSource()
            file != null && context != null -> file.documentation.declaration(context)?.document?.toSource().orEmpty()
            else -> ""
        }
        if (text.isNotBlank()) documents[remap.declaration(id)] = text
    }
    globalSites.forEach { (site, id) ->
        val document = files.firstNotNullOfOrNull { file -> file.documentation.declarations.firstOrNull { it.syntax === site }?.document }
        if (document != null && !document.isEmpty) documents[remap.declaration(id)] = document.toSource()
    }
    namespaces.forEach { (namespace, id) ->
        val text = files.filter { it.namespace.identifier == namespace }.flatMap { it.documentation.declarations }
            .filter { it.kind == "namespace" }.map { it.document.toSource() }.filter { it.isNotBlank() }.distinct().joinToString("\n\n")
        if (text.isNotBlank()) documents[remap.declaration(id)] = text
    }
    return documents.entries.sortedBy { it.key.value }.map { DeclarationDocument(it.key, it.value) }
}

internal fun LibraryCaptureState.canonicalIdentities(): CanonicalIdentityBindings = object : CanonicalIdentityBindings {
        override fun localDeclaration(reference: DeclarationId): ByteArray = stableDeclaration(reference)
        override fun node(reference: NodeRef): ByteArray {
            val root = roots.single { it.node === storedNodes.getValue(reference) }
            return LibraryBinaryWriter().apply { bytes(stableDeclaration(root.owner)); list(root.path) { u32(it) } }.toByteArray()
        }
        override fun environment(reference: EnvironmentId): ByteArray = environmentKey(environments[(reference.value - 1).toInt()])
        override fun dependency(index: Long): ByteArray {
            require(index in 1..selection.dependencies.size.toLong())
            val dependency = selection.dependencies[(index - 1).toInt()]
            return LibraryBinaryWriter().apply {
                TypeTableCodec.writePackage(this, dependency.library); string(dependency.classifier)
            }.toByteArray()
        }
}

internal fun LibraryCaptureState.reserve(): DeclarationId = DeclarationId(declarations.size + 1L).also { declarations.add(null) }

internal fun LibraryCaptureState.register(value: Any, id: DeclarationId) {
    objects[value] = id; objectById[id] = value
    if (value is Function) functions[value] = id
}

internal fun LibraryCaptureState.put(id: DeclarationId, value: LibraryDeclaration) { declarations[(id.value - 1).toInt()] = value }

internal fun LibraryCaptureState.unsupported(message: String): Nothing = throw SyntaxCaptureException("LIB_BODY_UNSUPPORTED", message)

internal fun LibraryCaptureState.sourceFile(function: Function): MCFPPFile? {
    compounds.entry(function)?.let { return it.source }
    return function.declarationFile ?: selection.ownedSources.firstOrNull { it.topFunction === function }
}

internal fun LibraryCaptureState.file(function: Function): MCFPPFile = sourceFile(function)
    ?: unsupported("An executable source operation requires the actual declaration file for ${function.identifier}")

internal fun LibraryCaptureState.environment(source: MCFPPFile?, namespace: String): EnvironmentId = source?.let(environmentIds::getValue)
    ?: metadataEnvironmentIds.getValue(namespace)

internal fun LibraryCaptureState.functionNamespace(function: Function): String = if (selection.initializers.any { it === function }) file(function).namespace.identifier else function.namespace

internal fun LibraryCaptureState.owned(function: Function): Boolean = sourceFile(function)?.let { source -> selection.ownedSources.any { it === source } }
    ?: (!selection.ownership.isDependencyDeclaration(function) && (compounds.entry(function) != null || selection.functions.any { it === function }))

internal fun LibraryCaptureState.ordinary(function: Function) {
    val entry = compounds.entry(function)
    if (!owned(function) || (function.ast == null && function !is NativeFunction && compounds.accessorExpression(function) == null && entry?.kind != 4 && !function.isAbstract && selection.initializers.none { it === function }) || function.actualCallBody || (function.owner != null && entry == null && function !is ExtensionFunction))
        unsupported("${function.namespace}:${function.identifier} requires composite/native/annotation/runtime export support or is not an owned source body")
    require(source(function) != null || entry != null || function is NativeFunction || function.isAbstract || selection.initializers.any { it === function }) { "Source signature is missing for ${function.identifier}" }
    functionKey(function)
}

internal fun LibraryCaptureState.discover(): List<Function> {
    val seen = IdentityHashMap<Function, Boolean>()
    val initialized = IdentityHashMap<DataTemplate, Boolean>()
    val scheduled = IdentityHashMap<Function, Boolean>()
    val pending = ArrayDeque<Function>()
    fun enqueue(input: Function) { val function = compounds.entry(input)?.value as? Function ?: input; if (function is top.mcfpp.core.lang.entity.EntityTemplates.SummonFunction) return; if (scheduled.put(function, true) == null) {
        val signature = source(function)
        readonly(function).forEachIndexed { index, parameter -> compounds.include(parameter.type, signature?.parameters?.readOnlyParams()?.readOnlyParameterList()?.readOnlyParameter()?.getOrNull(index)?.type()) }
        function.normalParams.forEachIndexed { index, parameter -> compounds.include(parameter.type, signature?.parameters?.normalParams()?.parameterList()?.parameter()?.getOrNull(index)?.type()) }
        compounds.include(function.returnType, signature?.result?.type())
        receiver(function)?.let(compounds::include)
        ordinary(function); pending.add(function)
    } }
    (selection.functions + annotationDeclarationRoots.filterIsInstance<Function>() + compounds.entries.mapNotNull { it.value as? Function }).forEach(::enqueue)
    fun walk(tree: ParseTree, function: Function) {
            if (tree is Parser.FieldDeclarationContext && selection.initializers.any { it === function }) {
                val value = file(function).field.vars[tree.Identifier().canonicalName] ?: function.scope.vars[tree.Identifier().canonicalName]
                if (value != null) compounds.include(value.type, tree.type())
            }
            if (tree is Parser.AnonymousTemplateTypeContext) compounds.anonymous(tree, file(function),
                if (function.identifier == "__initializer_capture__") function.owner else function)
            if (tree is Parser.TypeContext) {
                val type = compounds.sourceType(tree) ?: if (dependsOnReadonly(tree, function) || tree.typeBody().anonymousTemplateType() != null) null else file(function).withDeclarationContext {
                    MCFPPType.parseFromContext(tree, function.scope, function)
                }
                type?.let(compounds::include)
            }
            // Member candidates are resolved from their receiver during expression capture.
            // Unqualified lookup here can mistake a method such as pool.init for the pack hook.
            if (tree is Parser.FunctionCallContext && tree.namespaceID().VecType() == null &&
                tree.parent.parent !is Parser.SelectorContext) {
                val id = tree.namespaceID()
                val available = candidates(function, id.Identifier().canonicalName, id.namespacePath()?.text)
                if (available.isEmpty()) declaredType(function, id.Identifier().canonicalName, id.namespacePath()?.text)?.let(compounds::include)
                available.filterNot { it is top.mcfpp.core.lang.entity.EntityTemplates.SummonFunction }.forEach { candidate ->
                    if (owned(candidate)) enqueue(candidate)
                    else if (candidate !is NativeFunction || !coreNative(candidate)) foreign(candidate)
                }
            }
            for (index in 0 until tree.childCount) walk(tree.getChild(index), function)
    }
    while (pending.isNotEmpty() || compounds.templates.any { !initialized.containsKey(it) }) {
        compounds.templates.filter { initialized.put(it, true) == null }.toList().forEach { template ->
            val context = Function("__initializer_capture__", template, null).apply { declarationFile = template.declarationFile }
            template.preInit.values.forEach { walk(it, context) }
            val body = when (val source = declarationContext(template)) {
                is Parser.TemplateDeclarationContext -> source.templateBody()
                is Parser.ObjectTemplateDeclarationContext -> source.templateBody()
                is Parser.AnonymousTemplateTypeContext -> source.templateBody()
                else -> null
            }
            body?.templateMemberDeclaration()?.mapNotNull { it.templateMember().templateFieldDeclaration()?.templateType() }?.forEach { walk(it, context) }
        }
        compounds.entries.mapNotNull { it.value as? Function }.forEach(::enqueue)
        if (pending.isEmpty()) continue
        val function = pending.removeFirst()
        if (seen.put(function, true) != null) continue
        ordinary(function)
        function.ast?.let { walk(it, function) }
        if (selection.initializers.any { it === function }) compounds.unit(file(function)).topStatement()?.let { walk(it, function) }
        compounds.accessorExpression(function)?.let { walk(it.expression, function) }
        (readonly(function) + function.normalParams).mapNotNull { it.defaultContext }.forEach { walk(it, function) }
        source(function)?.let { walk(it.parameters, function); it.result?.let { result -> walk(result, function) } }
    }
    return seen.keys.toList().sortedWith { a, b -> compareBytes(TypeTableCodec.declarationKeyBytes(functionKey(a)), TypeTableCodec.declarationKeyBytes(functionKey(b))) }
}

internal fun portableFunctionAnnotations(function: Function): List<Annotation> {
    if (function.owner != null || function is Generic<*>) return function.annotations
    // An applied lifecycle annotation is fully represented by the portable function tag.
    return function.annotations.filterNot { annotation ->
        val tag = when (annotation.javaClass) {
            Load::class.java -> FunctionTag.LOAD
            Tick::class.java -> FunctionTag.TICK
            else -> return@filterNot false
        }
        tag in function.tags && annotation.params.isEmpty() && annotation.parents.isEmpty()
    }
}

internal fun LibraryCaptureState.discoverAnnotationReferences(functions: List<Function>) {
    val roots = identityDistinct(functions.flatMap(::portableFunctionAnnotations) + compounds.annotations())
    annotationCodecs.capture(roots, object : AnnotationCaptureBindings {
        override fun provider(binding: AnnotationProviderBinding) = DeclarationReference.Local(DeclarationId(1))
        override fun constant(value: CompilerValue): ConstantRef {
            fun scan(value: CompilerValue) { when (value) {
                is CompilerValue.TypeValue -> MCFPPType.resolveTypeId(value.id)?.let(compounds::include)
                is CompilerValue.Typed -> { MCFPPType.resolveTypeId(value.type)?.let(compounds::include); scan(value.payload) }
                is CompilerValue.Sequence -> value.elements.forEach(::scan)
                is CompilerValue.Record -> value.fields.values.forEach(::scan)
                else -> Unit
            } }
            scan(value); return ConstantRef(1)
        }
        override fun type(value: MCFPPType): TypeRef { compounds.include(value); return TypeRef(1) }
        override fun declaration(value: Any): DeclarationReference {
            when (value) {
                is Function -> if (owned(value) && annotationDeclarationRoots.none { it === value }) annotationDeclarationRoots.add(value)
                is FunctionParam -> if (owned(value.function) && annotationDeclarationRoots.none { it === value.function }) annotationDeclarationRoots.add(value.function)
                is DataTemplate -> if (!selection.ownership.isDependencyDeclaration(value) &&
                    (value.declarationFile == null || value.declarationFile?.let { source -> selection.ownedSources.any { it === source } } == true)) compounds.include(value.getType())
                is Var<*> -> value.declaredParentTemplate?.let { if (!selection.ownership.isDependencyDeclaration(it) &&
                    (it.declarationFile == null || it.declarationFile?.let { source -> selection.ownedSources.any { it === source } } == true)) compounds.include(it.getType()) }
            }
            return DeclarationReference.Local(DeclarationId(1))
        }
        override fun phase(value: Annotation) = compounds.phase(value)
    })
}

internal fun LibraryCaptureState.discoverNativeTypes() {
    selection.macros.forEach { macro ->
        val descriptor = macro.descriptor
        descriptor.receiverType?.let { compounds.include(services.sourceType(macro.namespace, it)) }
        descriptor.genericParameters.forEach { compounds.include(services.sourceType(macro.namespace, it)) }
        val receiver = descriptor.receiverType?.let { services.sourceType(macro.namespace, it) }
        val binding = NativeBinding(services.sourceProvider(descriptor.providerClass), descriptor.providerClass, descriptor.methodName,
            descriptor.parameterClasses, descriptor.returnClass)
        val method = NativeDeclarations.resolveMethod(binding, services.native)
        val prepared = descriptor.prepare(method)
        fun type(value: top.mcfpp.mni.expand.PreparedMacroType) { when (value) {
            is top.mcfpp.mni.expand.PreparedMacroType.Source -> compounds.include(services.sourceType(macro.namespace, value.expression))
            is top.mcfpp.mni.expand.PreparedMacroType.Callback -> { value.signature.parameters.forEach { type(it.type) }; type(value.signature.returnType) }
        } }
        prepared.receiverType?.let(::type)
        prepared.parameters.forEach { type(it.type) }; type(prepared.returnType)
    }
    selection.helpers.forEach { helper -> helper.recipe.operandTypes.values.forEach(compounds::include) }
}

internal fun LibraryCaptureState.providerReference(binding: AnnotationProviderBinding): DeclarationReference {
    val type = NativeDeclarations.restoreAnnotationProvider(binding, services.native)
    objects[type]?.let { return DeclarationReference.Local(it) }
    selection.ownership.declarationReference(type)?.let { return it }
    val id = providerIds.getOrPut(binding) {
        reserve().also { id ->
            val environment = EnvironmentId(1)
            val namespace = environments[(environment.value - 1).toInt()].namespace
            put(id, metadata.captureProvider(DeclCommon(null, null, binding.ownerClass, namespaces.getValue(namespace), environment,
                DeclarationAccess.PRIVATE, 0), binding))
        }
    }
    return DeclarationReference.Local(id)
}

internal fun LibraryCaptureState.captureProviders() {
    selection.providers.sortedWith { a, b -> compareUtf8(a.namespace + ":" + a.name, b.namespace + ":" + b.name) }.forEach { provider ->
        val binding = annotationCodecs.captureBinding(provider.provider)
        val id = reserve()
        val common = DeclCommon(DeclarationKey(provider.namespace, emptyList(), 13, provider.name), null, provider.name,
            namespaces.getValue(provider.namespace), environment(provider.source, provider.namespace), DeclarationAccess.PUBLIC, 0)
        put(id, metadata.captureProvider(common, binding))
        register(provider, id)
        if (!objects.containsKey(provider.provider)) register(provider.provider, id)
    }
}

internal fun LibraryCaptureState.captureMacros() {
    selection.macros.sortedWith { a, b -> compareUtf8(a.namespace + ":" + a.descriptor.identifier + ":" + a.descriptor.methodDescriptor,
        b.namespace + ":" + b.descriptor.identifier + ":" + b.descriptor.methodDescriptor) }.forEach { macro ->
        val id = reserve()
        val genericTypes = macro.descriptor.genericParameters.mapIndexed { index, name ->
            val parameter = services.sourceType(macro.namespace, name) as? MCFPPGenericParamType
                ?: unsupported("Macro generic '$name' has no prepared type parameter")
            parameterTypes[parameter.typeId] = ReadonlySlot(id, index)
            parameter.typeId to KeyType.Parameter(0, ParameterRole.READONLY, index.toLong())
        }
        val previous = signatureParameters
        signatureParameters = previous + genericTypes
        try {
            val name = macro.descriptor.identifier.ifEmpty { macro.descriptor.methodName }
            val common = DeclCommon(null, null, name, namespaces.getValue(macro.namespace), environment(macro.source, macro.namespace), DeclarationAccess.PUBLIC, 0)
            val record = metadata.captureMacro(macro.namespace, common, macro.descriptor)
            fun key(value: MacroType): KeyType = when (value) {
                is MacroType.Source -> keyType(actualTypes.getValue(value.type).typeId)
                is MacroType.Callback -> KeyType.Function(FunctionExecution.NORMAL, value.parameters.map { key(it.type) }, key(value.result))
            }
            val receiver = record.binding.receiverType?.let { keyType(actualTypes.getValue(it).typeId) }
            put(id, record.copy(common = common.copy(key = DeclarationKey(macro.namespace, emptyList(), 11, name,
                DeclarationSignature(emptyList(), record.binding.parameters.map { key(it.type) }, receiver)))))
            register(macro.descriptor, id)
        } finally {
            signatureParameters = previous
        }
    }
}

internal fun LibraryCaptureState.captureMetadata() {
    selection.helpers.sortedWith { left, right -> compareUtf8(left.recipe.namespace + ":" + left.recipe.identifier,
        right.recipe.namespace + ":" + right.recipe.identifier) }.forEach { helper ->
        val id = reserve()
        val common = DeclCommon(null, null, "reference", namespaces.getValue(helper.recipe.namespace), environment(helper.source, helper.recipe.namespace), DeclarationAccess.PRIVATE, 0)
        val record = metadata.captureReference(common, helper.recipe)
        val name = referenceProjection.publishedName(helper.recipe)
        put(id, record.copy(common = common.copy(name = name), recipe = record.recipe.copy(name = name)))
        register(helper.recipe, id)
    }
}

internal fun LibraryCaptureState.captureRuntime() {
    val byTag = linkedMapOf<TagKey, MutableList<DeclarationReference>>()
    identityDistinct(allFunctions.flatMap { it.tags } + GlobalScope.functionTags.values.filter { tag -> tag.functions.any { member -> allFunctions.any { it === member } } }).forEach { tag ->
        val members = identityDistinct(tag.functions.filter { member -> allFunctions.any { it === member } } + allFunctions.filter { function -> function.tags.any { it === tag } })
        byTag.getOrPut(TagKey(tag.namespace, tag.identifier)) { arrayListOf() }.addAll(members.map(::reference))
    }
    byTag.entries.sortedWith { a, b -> compareUtf8(a.key.namespace + ":" + a.key.name, b.key.namespace + ":" + b.key.name) }.forEach {
        runtimeRecords.add(RuntimeRecord.TagContribution(it.key, it.value.distinct(), false))
    }
    selection.scoreboards.sortedWith { a, b -> compareUtf8(a.name, b.name) }.forEach { scoreboard ->
        runtimeRecords.add(RuntimeRecord.Scoreboard(scoreboard.name, scoreboard.criterion, scoreboard.display?.let { intern(ConstantValue.Text(it.toCommandPart().toString())) }))
    }
    selection.initializers.forEachIndexed { index, function -> runtimeRecords.add(RuntimeRecord.Initialization(reference(function), index.toLong())) }
}

internal fun LibraryCaptureState.candidates(function: Function, name: String, namespace: String?): List<Function> =
    identityDistinct(((if (namespace == null) function.owner?.scope?.getFunctionCandidates(name).orEmpty() else emptyList()) +
        GlobalScope.getFunctionCandidates(namespace, name, file(function).field)).filter {
        !it.actualCallBody
    }).sortedWith { a, b -> compareBytes(TypeTableCodec.declarationKeyBytes(functionKey(a)), TypeTableCodec.declarationKeyBytes(functionKey(b))) }

internal fun LibraryCaptureState.foreign(function: Function): DeclarationReference.Dependency {
    val reference = selection.ownership.functionReference(function) ?: selection.ownership.declarationReference(function)
        ?: unsupported("External function ${function.namespace}:${function.identifier} needs an explicit package ownership binding")
    require(reference.dependencyIndex <= selection.dependencies.size.toLong()) { "External function dependency is absent from selection" }
    foreignFunctions[reference] = function
    return reference
}

internal fun LibraryCaptureState.functionReference(function: Function): DeclarationReference {
    functions[function]?.let { return DeclarationReference.Local(it) }
    functions[compounds.sourceFunction(function)]?.let { return DeclarationReference.Local(it) }
    if (function.ast != null) functions.keys.filter { it.ast === function.ast && it.identifier == function.identifier }.singleOrNull()?.let {
        return DeclarationReference.Local(functions.getValue(it))
    }
    selection.ownership.functionReference(function)?.let { foreignFunctions[it] = function; return it }
    if (function is NativeFunction && coreNative(function)) return builtinTarget(function, function.caller)
    return if (!owned(function)) foreign(function) else unsupported("Owned function was not included in the source closure: ${function.identifier}")
}

internal fun LibraryCaptureState.readonly(function: Function): List<FunctionParam> = when (function) {
    is NativeFunction -> function.readOnlyParams
    is Generic<*> -> function.readOnlyParams
    else -> emptyList()
}

internal fun LibraryCaptureState.nativeTypeNames(function: NativeFunction): List<String> =
    function.javaMethod.getAnnotation(top.mcfpp.annotations.MNIFunction::class.java)?.genericType?.toList().orEmpty()

internal fun LibraryCaptureState.registerNativeTypes(function: NativeFunction, owner: DeclarationId) {
    val names = nativeTypeNames(function)
    fun visit(type: MCFPPType) {
        if (type is MCFPPGenericParamType && type.typeId !in parameterTypes) {
            val index = names.indexOf(type.identifier)
            require(index >= 0) { "Native generic ${type.identifier} is absent from its exact method declaration" }
            val slot = NativeSlot(owner, index)
            require(nativeTypes.putIfAbsent(type.typeId, slot)?.let { it == slot } != false) { "Native type identity is shared between callable owners" }
        }
        (type as? MCFPPTypeWithGeneric)?.generic?.forEach(::visit)
    }
    (readonly(function).map { it.type } + function.normalParams.map { it.type } + function.returnType + function.caller).forEach(::visit)
}

internal fun LibraryCaptureState.functionKey(function: Function): DeclarationKey {
    if (!owned(function)) selection.ownership.functionReference(function)?.let { return it.key }
    if (function.accessorField != null && function.accessModifier == Member.AccessModifier.PRIVATE) return DeclarationKey(functionNamespace(function),
        compounds.entry(function)?.let { compounds.path(it).map { owner -> DeclarationPathPart(owner.kind, owner.name) } }.orEmpty(),
        2, declarationName(function))
    val source = source(function)
    val readonlySyntax = source?.parameters?.readOnlyParams()?.readOnlyParameterList()?.readOnlyParameter().orEmpty()
    val normalSyntax = source?.parameters?.normalParams()?.parameterList()?.parameter().orEmpty()
    return DeclarationKey(functionNamespace(function),
    compounds.entry(function)?.let { compounds.path(it).map { owner -> DeclarationPathPart(owner.kind, owner.name) } }.orEmpty(),
    compounds.entry(function)?.kind ?: 2, declarationName(function),
    DeclarationSignature(readonly(function).mapIndexed { index, parameter -> signatureType(readonlySyntax.getOrNull(index)?.type(), parameter.type, function) },
        function.normalParams.mapIndexed { index, parameter -> signatureType(normalSyntax.getOrNull(index)?.type(), parameter.type, function) },
        receiver(function)?.let { value -> signatureType(source?.receiver, value, function) }))
}

internal fun LibraryCaptureState.unit(function: Function): Parser.CompilationUnitContext = generateSequence(function.ast as ParserRuleContext?) {
    it.parent as? ParserRuleContext
}.filterIsInstance<Parser.CompilationUnitContext>().firstOrNull() ?: unsupported("Already-parsed compilation unit is missing")

internal fun LibraryCaptureState.environmentRecord(file: MCFPPFile, unit: Parser.CompilationUnitContext): EnvironmentRecord {
    fun packages(namespace: String): List<PackageKey> = if (selection.ownedSources.any { it.namespace.identifier == namespace })
        listOf(selection.identity.library) else selection.ownership.namespacePackages(namespace).also {
            if (it.isEmpty() && namespace !in GlobalScope.stdNamespaces) unsupported("Import namespace $namespace needs explicit package ownership")
        }
    val explicit = FunctionDeclarations.environment(file.namespace.identifier, unit.importDeclaration()) {
        packages(it.importType().namespacePath().text)
    }
    val implicit = file.field.importedNamespaceField.keys.sorted().filter { namespace -> explicit.imports.none { it.targetNamespace == namespace } }
        .map { ImportRecord(it, null, null, null, packages(it)) }
    return explicit.copy(imports = explicit.imports + implicit)
}

internal fun LibraryCaptureState.environmentKey(record: EnvironmentRecord) = LibraryBinaryWriter().apply {
    string(record.namespace); list(record.imports) {
        string(it.targetNamespace); optional(it.member) { string(it) }; optional(it.alias) { string(it) }; optional(it.from) { string(it) }
        list(it.resolvedPackages) { TypeTableCodec.writePackage(this, it) }
    }
}.toByteArray()

internal fun LibraryCaptureState.stableDeclaration(id: DeclarationId): ByteArray {
    namespaces.entries.firstOrNull { it.value == id }?.let { return TypeTableCodec.declarationKeyBytes(DeclarationKey(it.key, emptyList(), 1, it.key)) }
    val record = requireNotNull(declarations[(id.value - 1).toInt()])
    record.common.key?.let { return TypeTableCodec.declarationKeyBytes(it) }
    record.common.origin?.let { return LibraryBinaryWriter().apply { TypeTableCodec.writeAnonymousOrigin(this, it) }.toByteArray() }
    return LibraryBinaryWriter().apply {
        optional(record.common.owner) { bytes(stableDeclaration(it)) }
        u16(record.tag)
        (record as? ValueDeclaration)?.let { u8(when (it.role) {
            ValueRole.READONLY_PARAMETER, ValueRole.NORMAL_PARAMETER, ValueRole.LAMBDA_PARAMETER, ValueRole.CONTEXT_PARAMETER -> 0
            ValueRole.LOCAL -> 1
            else -> 2
        }); u8(it.role.wireValue) }
        optional((record as? ValueDeclaration)?.parameterIndex) { u32(it) }
        privateOrdinals[id]?.let { u32(it) }
        string(record.common.name)
        (objectById[id] as? Function)?.let(builtinIdentityKeys::get)?.let { string(it) }
        objectById[id]?.let(compounds::entry)?.let { bytes(TypeTableCodec.declarationKeyBytes(entryKey(it))) }
    }.toByteArray()
}

internal fun LibraryCaptureState.declarationOrder(): Map<DeclarationId, DeclarationId> {
    val all = declarations.indices.map { DeclarationId(it + 1L) }
    val order = all.filter { requireNotNull(declarations[(it.value - 1).toInt()]).common.key != null }
        .sortedWith { a, b -> compareBytes(stableDeclaration(a), stableDeclaration(b)) }.toMutableList()
    val unkeyed = all.filter { it !in order }.toMutableSet()
    var cursor = 0
    while (cursor < order.size) {
        val owner = order[cursor++]
        val children = unkeyed.filter { requireNotNull(declarations[(it.value - 1).toInt()]).common.owner == owner }
            .sortedWith { a, b -> compareBytes(stableDeclaration(a), stableDeclaration(b)) }
        order.addAll(children); unkeyed.removeAll(children.toSet())
    }
    require(unkeyed.isEmpty()) { "Private declaration has no stable reachable owner" }
    return order.mapIndexed { index, old -> old to DeclarationId(index + 1L) }.toMap()
}

internal fun LibraryCaptureState.rewriteDeclaration(value: LibraryDeclaration, remap: ExportNodeRemapper, nodes: Map<NodeRef, NodeRef>): LibraryDeclaration =
    remap.declarationRecord(value, nodes)

internal fun <T : Any> LibraryCaptureState.identityDistinct(values: List<T>): List<T> {
    val seen = IdentityHashMap<T, Boolean>()
    return values.filter { seen.put(it, true) == null }
}
