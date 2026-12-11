package top.mcfpp.library.api

import top.mcfpp.analysis.StructuredNameBinding
import top.mcfpp.mni.expand.PreparedNativeDirectory
import top.mcfpp.mni.expand.NativeLibraryUnit
import top.mcfpp.mni.expand.FrozenMacroCandidates
import top.mcfpp.mni.expand.SourceTypeCatalog
import top.mcfpp.mni.expand.MacroFunction
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.io.MCFPPFile
import top.mcfpp.library.compiler.*
import top.mcfpp.library.format.*
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import top.mcfpp.model.compound.*
import top.mcfpp.model.compound.Enum as CompilerEnum
import top.mcfpp.model.Member
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.NamespaceScope
import top.mcfpp.type.*
import java.lang.reflect.Method

internal fun ImportedUnit.retainsBody(reference: DeclarationReference): Boolean {
    val (unit, id) = session.resolve(this, reference)
    val declaration = unit.model.declarations.declaration(id)
    return declaration is FunctionDeclaration && declaration.body != null
}

internal fun ImportedUnit.constantFunctions(): List<Function> = constantFunctions.toList()

internal fun ImportedUnit.ownedTemplates(): List<DataTemplate> = compounds.boundValues().values.filterIsInstance<DataTemplate>() + materialized.keys + structuralIntersections.values

internal fun ImportedUnit.anonymousParents(): List<DataTemplate> {
    val values = compounds.boundValues()
    return model.declarations.declarations.mapIndexedNotNull { index, record ->
        if (record is CompoundDeclaration && (record.category == CompoundCategory.INTERSECTION || record.common.key == null))
            values[DeclarationId(index + 1L)] as? DataTemplate else null
    } + structuralIntersections.values
}

internal fun ImportedUnit.restoreDocument(shell: CompoundShell) {
    (shell.value as? top.mcfpp.model.WithDocument)?.let { value ->
        value.document = top.mcfpp.doc.Document.parseText(model.debug?.documents?.firstOrNull { it.declaration == shell.id }?.text.orEmpty())
    }
}

internal fun ImportedUnit.boundValue(id: DeclarationId): Any {
    val record = model.declarations.declaration(id)
    if (record !is CompoundDeclaration && record !is EnumDeclaration && record !is NamespaceDeclaration)
        compounds.owner(id)?.scope?.ensureMembers()
    return compounds.value(id)
}

internal fun ImportedUnit.callable(id: DeclarationId): Function = heads[id]?.function ?: boundValue(id) as Function

internal fun ImportedUnit.extensions(): List<Function> = heads.values.map { it.function }.filterIsInstance<ExtensionFunction>()

internal fun ImportedUnit.ownsFile(file: MCFPPFile) = files.values.any { it === file }

internal fun ImportedUnit.macroDeclarations(): List<Pair<DeclarationId, MacroDeclaration>> = model.declarations.declarations.mapIndexedNotNull { index, record ->
    if (record is MacroDeclaration && record.common.access == DeclarationAccess.PUBLIC && record.common.key != null) DeclarationId(index + 1L) to record else null
}

internal fun ImportedUnit.macroReferences(namespace: String?, name: String, file: MCFPPFile): List<Pair<ImportedUnit, DeclarationId>> {
    val environment = model.declarations.environment(files.entries.single { it.value === file }.key)
    val allowed = (model.manifest.dependencies.map { LibraryIdentity(it.library, it.classifier) } + identity).toSet()
    return session.units.values.filter { it.identity in allowed }.flatMap { unit -> unit.macroDeclarations().filter { (_, record) ->
        val ownerNamespace = unit.model.declarations.environment(record.common.environment).namespace
        val own = unit === this && ownerNamespace == environment.namespace && record.binding.sourceName == name && (namespace == null || namespace == ownerNamespace)
        val imported = environment.imports.any { item -> item.targetNamespace == ownerNamespace &&
            (item.resolvedPackages.isEmpty() || unit.identity.library in item.resolvedPackages) &&
            (if (item.member != null) record.binding.sourceName == item.member && name == (item.alias ?: item.member) && (namespace == null || namespace == item.targetNamespace)
             else record.binding.sourceName == name && (namespace == null || namespace == (item.alias ?: item.targetNamespace))) }
        own || imported
    }.map { (id, _) -> unit to id } }
}

internal fun ImportedUnit.sameDeclarationValue(actual: Any, value: Any): Boolean = actual === value ||
    value is top.mcfpp.io.info.MacroFunctionInfo && actual is top.mcfpp.io.info.MacroFunctionInfo && actual == value ||
    value is top.mcfpp.backend.ReferenceHelperRecipe && actual is top.mcfpp.backend.ReferenceHelperRecipe && actual == value

internal fun ImportedUnit.ownsDeclaration(value: Any): Boolean = compounds.boundValues().values.any { sameDeclarationValue(it, value) } ||
    materialized.values.any { context -> context.members.values.any { it === value } } ||
    heads.values.any { head -> head.function.compiledFunctions.values.any { it === value } }

internal fun ImportedUnit.ownedReference(value: Any): DeclarationKey? {
    fun key(id: DeclarationId) = model.declarations.declaration(id).common.let { if (it.access == DeclarationAccess.PRIVATE) null else it.key }
    compounds.boundValues().forEach { (id, actual) ->
        if (sameDeclarationValue(actual, value)) return key(id)
    }
    materialized.values.forEach { context -> context.members.forEach { (id, actual) -> if (actual === value) return key(id) } }
    heads.forEach { (id, head) -> if (head.function.compiledFunctions.values.any { it === value }) return key(id) }
    return null
}

internal fun ImportedUnit.registerIdentities() {
    val children = model.declarations.declarations.withIndex().groupBy { it.value.common.owner }
    val positions = children.values.flatMap { siblings -> siblings.mapIndexed { index, record ->
        DeclarationId(record.index + 1L) to index
    } }.toMap()
    val paths = hashMapOf<DeclarationId, List<String>>()
    fun path(id: DeclarationId): List<String> {
        paths[id]?.let { return it }
        val record = model.declarations.declaration(id)
        val position = positions.getValue(id)
        return (record.common.owner?.let(::path).orEmpty() + "${record.tag}:${record.common.name}:$position").also { paths[id] = it }
    }
    session.identities.register(identity, model.manifest.dependencies.map { LibraryIdentity(it.library, it.classifier) },
        model.declarations.declarations.mapIndexed { index, declaration ->
            val id = DeclarationId(index + 1L)
            LibraryDeclarationIdentity(id, declaration.common.key, declaration.common.origin,
                if (declaration.common.key == null && declaration.common.origin == null) path(id) else null)
        })
}

internal fun ImportedUnit.bindIdentity(id: DeclarationId, value: Any) {
    session.identities.resolve(identity, DeclarationReference.Local(id)).bind(value)
    when (value) {
        is CompoundData -> session.rememberType(value.getType())
        is MCFPPType -> session.rememberType(value)
    }
}

internal fun ImportedUnit.prepareBindings() {
    library = session.repository.register(this, this)
    model.declarations.declarations.forEachIndexed { index, record -> if (record is ValueDeclaration && record.role in setOf(ValueRole.READONLY_PARAMETER, ValueRole.LAMBDA_PARAMETER)) {
        val id = DeclarationId(index + 1L)
        parameterViews[id] = MCFPPGenericParamType(record.common.name, arrayListOf(),
            session.identities.parameter(identity, DeclarationReference.Local(requireNotNull(record.common.owner)),
                if (record.role == ValueRole.LAMBDA_PARAMETER) ParameterRole.LAMBDA_TYPE else ParameterRole.READONLY, requireNotNull(record.parameterIndex)))
    } }
    nativeUnit = NativeLibraryUnit(model.declarations, types, session.managed).also { it.importPlan = importPlan }
}

internal fun ImportedUnit.allocateCompounds() {
    model.declarations.declarations.forEachIndexed { index, record -> if (record is NamespaceDeclaration)
        compounds.install(DeclarationId(index + 1L), session.namespaces.getValue(record.common.name)) }
    compounds.allocate()
    deferredCompounds.forEach { number ->
        val id = DeclarationId(number.toLong())
        val template = compounds.shell(id).value as DataTemplate
        val record = model.declarations.declaration(id) as CompoundDeclaration
        template.declarationFile = files.getValue(record.common.environment)
        template.declarationEnvironment = null
        template.isAbstract = record.common.flags and DeclarationFlags.ABSTRACT != 0L
        template.isEntityTemplate = record.common.flags and DeclarationFlags.ENTITY != 0L
        template.isFinal = record.common.flags and DeclarationFlags.FINAL != 0L
        val layout = requireNotNull(lazyPlan).compounds.getValue(number)
        template.deferLibraryMembers(DeferredLibraryMembers(session.repository::requireOpen, load = {
            layout.functions.forEach { allocateHead(DeclarationId(it.toLong())) }
            layout.functions.forEach { function ->
                val functionId = DeclarationId(function.toLong())
                finishBody(functionId, heads.getValue(functionId))
            }
            compounds.bind(id)
            // Compiler-owned entity summon members are intentionally omitted from the
            // portable declaration body; recreate the covariant default after the
            // imported source members have been materialized so `super.summon(...)`
            // remains a valid parent call in imported overrides.
            if (template.isEntityTemplate)
                top.mcfpp.core.lang.entity.EntityTemplates.installDefaultSummon(template)
        }, onLoaded = {
            if (annotationsReady) attachAnnotations(id, template)
            if (session.state == LibraryImportState.COMMITTED) top.mcfpp.Project.registerTemplateContract(template)
        }))
        compounds.prepareHeaders(id)
    }
    deferredCompounds.forEach { session.refreshNominalViews(compounds.shell(DeclarationId(it.toLong())).value as DataTemplate) }
}

internal fun ImportedUnit.defaultHandle(id: DeclarationId): BodyHandle? {
    val record = model.declarations.declaration(id) as ValueDeclaration
    return (record.defaultBody ?: frozenBodies[id])?.let { session.repository.handle(library, it) }
}

internal fun ImportedUnit.restoredConstant(reference: ConstantRef): RestoredDefault {
    val value = types.constant(reference)
    val retained = linkedMapOf<TypeId, MCFPPType>()
    val visitedTypes = hashSetOf<TypeRef>()
    val visitedConstants = hashSetOf<ConstantRef>()
    lateinit var constant: (ConstantRef) -> Unit
    fun type(reference: TypeRef) {
        if (!visitedTypes.add(reference)) return
        val descriptor = types.type(reference)
        retained[descriptor.typeId] = descriptor
        when (val record = model.tables.type(reference)) {
            is LibraryType.Applied -> record.arguments.forEach(::type)
            is LibraryType.Specialized -> record.arguments.forEach(constant)
            is LibraryType.Union -> record.alternatives.forEach(::type)
            is LibraryType.Intersection -> record.components.forEach(::type)
            is LibraryType.Object -> record.fields.forEach { type(it.type) }
            is LibraryType.Literal -> { type(record.primitive); constant(record.value) }
            is LibraryType.Function -> {
                record.contexts.forEach(::type)
                record.parameters.forEach(::type)
                type(record.result)
            }
            is LibraryType.NbtRef -> type(record.value)
            else -> Unit
        }
    }
    constant = { reference ->
        if (visitedConstants.add(reference)) when (val record = model.tables.constant(reference)) {
            is ConstantValue.TypeValue -> type(record.value)
            is ConstantValue.Typed -> { type(record.type); constant(record.value) }
            is ConstantValue.Sequence -> record.elements.forEach(constant)
            is ConstantValue.Record -> record.fields.forEach { constant(it.value) }
            is ConstantValue.FunctionValue -> { type(record.type); record.captures.forEach { constant(it.value) } }
            else -> Unit
        }
    }
    constant(reference)
    return RestoredDefault(value, retained)
}

internal fun ImportedUnit.projectDefault(body: BodyId): top.mcfpp.antlr.mcfppParser.ExpressionContext {
    val projection = CurrentSyntaxProjection(this, this)
    val context = projection.defaultValue(body)
    session.repository.registerProjection(session.repository.handle(library, body), projection, context)
    return context
}

internal fun ImportedUnit.allocateEnvironments() {
    model.declarations.environments.forEachIndexed { index, environment ->
        val namespace = session.namespaces[environment.namespace] ?: problem("LIB_SYMBOL_UNRESOLVED", "Declaration namespace is not staged: ${environment.namespace}")
        val id = EnvironmentId(index + 1L)
        val scope = NamespaceScope("@library/$privatePrefix/environment/${id.value}")
        environmentScopes[id] = scope
        files[id] = MCFPPFile(namespace).also { it.field.namespaceField = scope }
    }
}

internal fun ImportedUnit.fillScope(scope: NamespaceScope, namespace: String, only: String? = null, alias: String? = null, includePrivate: Boolean = false) {
    declarationsByNamespace[namespace].orEmpty().forEach { (index, record) ->
        if (!includePrivate && (record.common.key == null || record.common.access != DeclarationAccess.PUBLIC)) return@forEach
        if (only != null && record.common.name != only) return@forEach
        val id = DeclarationId(index + 1L)
        val name = alias ?: record.common.name
        when (record) {
            is FunctionDeclaration -> if ((record.receiver == null || record.execution == FunctionExecutionKind.NATIVE) && record.common.owner?.let { model.declarations.declaration(it) is NamespaceDeclaration } != false && id in heads) {
                val function = heads.getValue(id).function
                scope.functions.getOrPut(if (record.common.access == DeclarationAccess.PRIVATE) function.identifier else name) { arrayListOf() }.add(function)
            }
            is CompoundDeclaration -> {
                val value = compounds.value(id) as DataTemplate
                if (value is ObjectCompoundData) scope.objects.add(value) else scope.template[name] = value
            }
            is EnumDeclaration -> scope.enums.add(compounds.value(id) as CompilerEnum)
            is TypeAliasDeclaration -> scope.putResolvedAlias(name, compounds.value(id) as MCFPPType, true)
            is ValueDeclaration -> if (record.role == ValueRole.GLOBAL) scope.vars[name] = globals.getValue(id)
            is AnnotationProviderDeclaration -> scope.annotations[name] = NativeDeclarations.restoreAnnotationProvider(record.binding, session.managed)
            else -> Unit
        }
    }
}

internal fun ImportedUnit.bindEnvironments() {
    model.declarations.environments.forEachIndexed { index, environment ->
        val id = EnvironmentId(index + 1L)
        val file = files.getValue(id)
        val own = environmentScopes.getValue(id)
        fillScope(own, environment.namespace, includePrivate = true)
        file.field.importedNamespaceField[environment.namespace] = own
        val allowed = (model.manifest.dependencies.map { LibraryIdentity(it.library, it.classifier) } + identity).toSet()
        environment.imports.forEachIndexed { ordinal, item ->
            val sources = session.units.values.filter { unit -> unit.identity in allowed &&
                (item.resolvedPackages.isEmpty() || unit.identity.library in item.resolvedPackages) &&
                item.targetNamespace in unit.namespaceNames }
            if (sources.isEmpty()) problem("LIB_DEPENDENCY", "Author import has no staged package namespace: ${item.targetNamespace}")
            val scope = if (item.member == null) NamespaceScope("@library/$privatePrefix/environment/${id.value}/import/$ordinal")
            else file.field.importField.getOrPut(item.targetNamespace) {
                NamespaceScope("@library/$privatePrefix/environment/${id.value}/import/$ordinal")
            }
            sources.forEach { it.fillScope(scope, item.targetNamespace, item.member, if (item.member != null) item.alias else null) }
            if (item.member == null) file.field.importedNamespaceField[item.alias ?: item.targetNamespace] = scope
            file.unsolvedImports[item.targetNamespace] = item.member ?: "*"
        }
    }
}

internal fun ImportedUnit.allocateHeads() {
    val ids = importPlan?.signatures?.keys ?: model.declarations.declarations.indices
        .filter { model.declarations.declarations[it] is FunctionDeclaration }.map { it + 1 }
    ids.filter { lazyPlan?.signatures?.get(it)?.owner !in deferredCompounds }
        .forEach { allocateHead(DeclarationId(it.toLong())) }
}

internal fun ImportedUnit.allocateHead(id: DeclarationId) {
        if (id in heads || id in lambdaNodes) return
        val record = model.declarations.declaration(id) as FunctionDeclaration
        val directOwner = record.common.owner?.let { model.declarations.declaration(it) }
        val hidden = record.common.access != DeclarationAccess.PUBLIC && directOwner !is CompoundDeclaration
        val allocation = record.copy(common = record.common.copy(annotations = emptyList(),
            name = if (hidden) "__library_${privatePrefix}_${id.value}_${record.common.name}" else record.common.name), tags = emptyList())
        var head = FunctionDeclarations.restoreHead(id, allocation, { (model.declarations.declaration(it) as ValueDeclaration).copy(frozen = null) },
            object : FunctionRestoreBindings {
                override fun type(reference: TypeRef) = types.type(reference)
                override fun constant(reference: ConstantRef) = restoredConstant(reference)
                override fun environment(reference: EnvironmentId) = files.getValue(reference)
                override fun owner(reference: DeclarationId): CompoundData? {
                    return compounds.owner(reference)
                }
                override fun nativeMethod(binding: NativeBinding): Method = this@allocateHead.nativeMethod(binding)
                override fun readonlyType(owner: DeclarationId, index: Int, parameter: FunctionParam, type: MCFPPGenericParamType) {
                    val value = parameterViews.getValue(record.readonly[index])
                    parameter.function.scope.putType(parameter.identifier, value, true)
                }
            })
        val linked = runtimeByDeclaration[DeclarationReference.Local(id)]?.singleOrNull()
        val result = record.result
        if (linked?.policy == RuntimePolicy.LINK_ONLY && record.body == null && record.execution == FunctionExecutionKind.ORDINARY &&
            record.normal.isEmpty() && record.readonly.isEmpty() && (result == null || types.type(result) == MCFPPPrivateType.Void)) {
            val path = linked.resourcePath.substringAfter("/data/")
            val namespace = path.substringBefore('/')
            val identifier = path.substringAfter("/function/").removeSuffix(".mcfunction")
            val parent = identifier.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }
            val raw = MCFunction(namespace, parent, identifier.substringAfterLast('/')).apply { declarationFile = files.getValue(record.common.environment) }
            applyMetadata(record, raw)
            head = RestoredFunctionHead(raw, null, emptyMap())
        }
        heads[id] = head
        nativeParameterViews.filterKeys { it.first == id }.values.forEach { view -> head.function.scope.putType(view.identifier, view, true) }
        compounds.install(id, head.function)
        parameters.putAll(head.parameters)
        head.parameters.forEach { (parameterId, parameter) -> compounds.install(parameterId, parameter) }
        if ((record.receiver == null || record.execution == FunctionExecutionKind.NATIVE) && record.common.access == DeclarationAccess.PUBLIC && record.common.key != null && (directOwner == null || directOwner is NamespaceDeclaration)) {
            val namespace = session.namespaces.getValue(files.getValue(record.common.environment).namespace.identifier)
            val candidates = namespace.scope.functions.getOrPut(record.common.name) { arrayListOf() }
            if (candidates.any { ParameterMatcher.sameSignature(it, head.function) }) problem("LIB_DECL_CONFLICT", "Duplicate staged function ${record.common.name}")
            candidates.add(head.function)
        }
}

internal fun ImportedUnit.finishBodies() {
    heads.forEach { (id, head) -> finishBody(id, head) }
    model.declarations.declarations.forEachIndexed { index, record ->
        val value: Any? = when (record) {
            is AnnotationProviderDeclaration -> NativeDeclarations.restoreAnnotationProvider(record.binding, session.managed)
            is MacroDeclaration -> {
                val method = requireNotNull(session.nativeDirectory).nativeMethod(nativeUnit, record.binding.native)
                val receiver = record.binding.receiverType?.let { top.mcfpp.mni.expand.macroReceiverSpelling(types.type(it)) }
                val descriptor = if (receiver == null) top.mcfpp.io.info.MacroFunctionInfo.from(method)
                    else top.mcfpp.io.info.MacroFunctionInfo.fromMember(method, receiver,
                        record.binding.genericParameters.map { it.name })
                requireNotNull(descriptor).declaredAs(record.binding.sourceName, record.binding.parameters.map { it.name },
                    model.debug?.documents?.firstOrNull { it.declaration.value == index + 1L }?.text.orEmpty(),
                    receiverType = receiver, genericParameters = record.binding.genericParameters.map { it.name },
                    resourceKinds = record.binding.parameters.map { it.resourceKind })
            }
            is ReferenceHelperDeclaration -> NativeDeclarations.restoreReference(record, types)
            else -> null
        }
        if (value != null) compounds.install(DeclarationId(index + 1L), value)
    }
}


internal fun ImportedUnit.finishBody(id: DeclarationId, head: RestoredFunctionHead) {
        val runtime = runtimeByDeclaration[DeclarationReference.Local(id)]?.singleOrNull()
        if (runtime?.policy == RuntimePolicy.LINK_ONLY) {
            val content = resourceBytes.getValue(runtime.resourcePath)
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(content)).toString()
            text.lineSequence().filter { it.isNotBlank() }.forEach { head.function.commands.add(top.mcfpp.command.Command(it)) }
            head.function.bodyCompiled = true
        } else head.body?.let { head.function.bodyHandle = session.repository.handle(library, it) }
        val record = model.declarations.declaration(id) as FunctionDeclaration
        if (head.body == null && runtime == null && record.execution != FunctionExecutionKind.NATIVE && !head.function.isAbstract)
            problem("LIB_BODY_UNSUPPORTED", "Function D$id has neither a retained body nor a linked runtime resource")
        if (record.tags.isNotEmpty()) pendingAnnotations += { record.tags.forEach { head.function.addTag(it.namespace, it.name) } }
        head.parameters.forEach { (parameterId, parameter) ->
            val value = model.declarations.declaration(parameterId) as ValueDeclaration
            parameter.hasDefault = value.defaultBody != null || value.frozen != null
            value.frozen?.let { constant -> restoredConstant(constant).let { restored -> parameter.defaultValue = restored.value; parameter.defaultTypes = restored.types } }
            parameter.defaultBodyHandle = defaultHandle(parameterId)
        }
}

internal fun ImportedUnit.validateReferences() {
    // The bundled plan is generated from an already validated, closed protocol model
    // and checked against its exact digest. Resolving every syntax reference here
    // would construct the very members and annotation arenas it defers. External
    // libraries retain the full semantic validation below.
    if (lazyPlan != null) return
    SyntaxCodec.validateAll(model.syntax, object : SyntaxReferenceValidator {
        override fun declaration(reference: DeclarationReference) {
            val (unit, id) = session.resolve(this@validateReferences, reference)
            val record = unit.model.declarations.declaration(id)
            if (id in unit.lambdaNodes || unit.compounds.genericOwner(id) != null) unit.model.declarations.declaration(id)
            else if (record !is ValueDeclaration || record.role == ValueRole.MEMBER) unit.compounds.value(id)
            else require(unit === this@validateReferences) { "Frame declarations cannot cross library boundaries" }
        }
        override fun environment(reference: EnvironmentId) { files.getValue(reference) }
        override fun type(reference: TypeRef) { types.type(reference) }
        override fun constant(reference: ConstantRef) { types.constant(reference) }
        override fun annotation(reference: AnnotationId) { restoredAnnotations.annotation(reference) }
    })
    model.tables.types.indices.map { TypeRef(it + 1L) }.filterNot(::unresolved).forEach { session.rememberType(types.type(it)) }
    model.tables.constants.indices.map { ConstantRef(it + 1L) }.filterNot(::unresolved).forEach(types::constant)
}

internal fun ImportedUnit.restoreDeclaration(reference: DeclarationReference): StructuredNameBinding {
    val (unit, id) = session.resolve(this, reference)
    val record = unit.model.declarations.declaration(id)
    return when (record) {
        is MacroDeclaration -> macroBinding(listOf(unit to id))
        is FunctionDeclaration -> StructuredNameBinding.Functions(listOf(unit.callable(id)))
        is ValueDeclaration -> {
            if (record.role == ValueRole.GLOBAL) StructuredNameBinding.Value { unit.globals.getValue(id) }
            else if (record.role == ValueRole.MEMBER) StructuredNameBinding.Value { frame ->
                val template = unit.compounds.owner(requireNotNull(record.common.owner))
                val receiver = frame.scope.getVar("this") as? DataTemplateObject
                if (frame.accessorField == record.common.name) frame.scope.getVar("field")
                else if (receiver != null) receiver.getMemberVar(record.common.name, Member.AccessModifier.PRIVATE).candidate
                else template?.scope?.getVar(record.common.name)
            } else {
                require(unit === this) { "Private/value declarations cannot be captured across packages" }
                StructuredNameBinding.Frame(id, record.common.name)
            }
        }
        is CompoundDeclaration, is EnumDeclaration, is TypeAliasDeclaration -> StructuredNameBinding.Type(unit.compounds.type(id))
        is ConstructorDeclaration, is OperatorDeclaration -> StructuredNameBinding.Functions(listOf(unit.boundValue(id) as Function))
        is PropertyDeclaration -> record.backing?.let { unit.declaration(it) }
            ?: problem("LIB_SYMBOL_UNRESOLVED", "Property has no bound value backing: $reference")
        is EnumMemberDeclaration -> {
            val owner = unit.compounds.value(requireNotNull(record.common.owner)) as CompilerEnum
            val member = unit.compounds.value(id) as EnumMember
            StructuredNameBinding.Value { top.mcfpp.core.lang.obj.EnumVar(owner, member) }
        }
        is NamespaceDeclaration -> problem("LIB_SYMBOL_UNRESOLVED", "A namespace is not an expression value: $reference")
        else -> problem("LIB_SYMBOL_UNRESOLVED", "Declaration is not bound: $reference")
    }
}

internal fun ImportedUnit.macroBinding(candidates: List<Pair<ImportedUnit, DeclarationId>>): StructuredNameBinding.Macros =
    StructuredNameBinding.Macros(object : FrozenMacroCandidates {
        override val directory: PreparedNativeDirectory get() = requireNotNull(session.nativeDirectory).also { session.repository.requireOpen() }
        override fun bind(catalog: SourceTypeCatalog): List<MacroFunction> = candidates.flatMap { (unit, id) ->
            directory.bindMacros(unit.nativeUnit, listOf(id), catalog)
        }
    })

internal fun ImportedUnit.restoreName(use: NameUse, role: NameRole): ProjectedName = when (use) {
    is NameUse.Local -> ProjectedName(name(use.target), binding = declaration(DeclarationReference.Local(use.target)))
    is NameUse.Declaration -> {
        val (unit, id) = session.resolve(this, use.target)
        ProjectedName(unit.heads[id]?.function?.identifier ?: unit.name(id), binding = declaration(use.target))
    }
    is NameUse.Lookup -> if (role == NameRole.VALUE && use.namespace == null && use.candidates.isEmpty() &&
        (top.mcfpp.core.lang.context.ContextCallbacks.recognizesGlobal(use.name) ||
            MCFPPVectorType.fromSpelling(use.name) != null)) {
        ProjectedName(use.name)
    } else if (role == NameRole.TYPE && use.candidates.isEmpty()) {
        val type = LibraryBuiltinTypes.restore(if (use.name == "type") "Type" else use.name)
        ProjectedName(use.name, use.namespace, StructuredNameBinding.Type(type))
    } else run {
        val references = use.candidates.map { session.resolve(this, it) }
        if (references.isNotEmpty() && references.all { (unit, id) -> unit.model.declarations.declaration(id) is MacroDeclaration })
            return@run ProjectedName(use.name, use.namespace, macroBinding(references))
        val bindings = use.candidates.map(::declaration)
        if (bindings.size == 1 && bindings.single() !is StructuredNameBinding.Functions)
            ProjectedName(use.name, use.namespace, bindings.single())
        else {
            val candidates = bindings.flatMap { (it as? StructuredNameBinding.Functions)?.candidates
                ?: problem("LIB_SYMBOL_UNRESOLVED", "Frozen lookup candidate is not a function") }
            if (candidates.isEmpty()) problem("LIB_SYMBOL_UNRESOLVED", "Frozen lookup has no candidates: ${use.name}")
            val name = candidates.map { it.identifier }.distinct().singleOrNull() ?: use.name
            ProjectedName(name, use.namespace, StructuredNameBinding.Functions(candidates))
        }
    }
}

internal fun ImportedUnit.guardedSignatures(provider: StructuredFunctionSignatures): StructuredFunctionSignatures = object : StructuredFunctionSignatures {
    override fun declaredType(type: MCFPPType, function: Function, readonly: Map<String, ClosedReadonlyBinding>): MCFPPType? {
        session.repository.requireOpen()
        return provider.declaredType(type, function, readonly)
    }
}

internal fun ImportedUnit.applyMetadata(record: LibraryDeclaration, value: Any) {
    val common = record.common
    val access = when (common.access) { DeclarationAccess.PUBLIC -> Member.AccessModifier.PUBLIC; DeclarationAccess.PROTECTED -> Member.AccessModifier.PROTECTED; DeclarationAccess.PRIVATE -> Member.AccessModifier.PRIVATE }
    when (value) {
        is Function -> { value.accessModifier = access; value.isFinal = common.flags and DeclarationFlags.FINAL != 0L
            value.structuredSignatureBindings = guardedSignatures(this@applyMetadata)
            value.isAbstract = common.flags and DeclarationFlags.ABSTRACT != 0L; value.isOverride = common.flags and DeclarationFlags.OVERRIDE != 0L
            value.isEntityMember = common.flags and DeclarationFlags.ENTITY != 0L
            if (value is NativeFunction && record is FunctionDeclaration && record.execution == FunctionExecutionKind.NATIVE) {
                value.librarySessionGuard = session.repository::requireOpen
                value.returnsConstWhenArgsConst = common.flags and DeclarationFlags.CONST != 0L
            } }
        is Var<*> -> { value.accessModifier = access; value.isFinal = common.flags and DeclarationFlags.FINAL != 0L
            value.isStatic = common.flags and DeclarationFlags.STATIC != 0L; value.isConst = common.flags and DeclarationFlags.CONST != 0L
            value.isEntityMember = common.flags and DeclarationFlags.ENTITY != 0L
            value.nullable = common.flags and DeclarationFlags.NULLABLE != 0L
            if (common.flags and DeclarationFlags.FORCE_RUNTIME != 0L) value.bindDeclaration(forceRuntime = true)
            if (value is top.mcfpp.core.lang.MCNumber<*>) value.isDataOnly = common.flags and DeclarationFlags.DATA_ONLY != 0L
            if (value is top.mcfpp.core.lang.OnScoreboard) value.isDataOnly = common.flags and DeclarationFlags.DATA_ONLY != 0L }
    }
}
