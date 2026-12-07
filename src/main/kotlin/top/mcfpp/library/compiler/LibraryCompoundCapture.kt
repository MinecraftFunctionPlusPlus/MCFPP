package top.mcfpp.library.compiler

import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.library.format.*
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import top.mcfpp.model.Member
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.compound.*
import top.mcfpp.model.compound.Enum as CompilerEnum
import top.mcfpp.core.lang.Var
import top.mcfpp.type.*
import top.mcfpp.model.annotation.Annotation
import java.lang.reflect.Method
import java.security.MessageDigest

internal fun LibraryCaptureState.captureEnvironment(function: Function): EnvironmentId = environment(sourceFile(function), functionNamespace(function))

internal fun LibraryCaptureState.captureReceiver(function: Function): MCFPPType? = when (function) {
    is NativeFunction -> function.caller.takeUnless { it == MCFPPPrivateType.Void }
    is ExtensionFunction -> receivers.getOrPut(function) {
        val context = source(function)?.receiver ?: unsupported("Extension receiver requires its structured source type")
        top.mcfpp.analysis.StructuredBindings.type(context, function) ?: file(function).withDeclarationContext {
            MCFPPType.parseFromContext(context, function.scope, function) ?: unsupported("Extension receiver has no author binding")
        }
    }
    else -> null
}

internal fun LibraryCaptureState.captureKey(function: Function): DeclarationKey? = if (function.accessModifier == Member.AccessModifier.PRIVATE || compounds.entry(function)?.public == false) null else functionKey(function)

internal fun LibraryCaptureState.captureDeclarationName(function: Function): String = builtinNames[function] ?: if (selection.initializers.any { it === function })
    "top_" + MessageDigest.getInstance("SHA-256").digest(compounds.logicalUnit(file(function)).toByteArray(Charsets.UTF_8))
        .take(12).joinToString("") { "%02x".format(it.toInt() and 255) }
    else compounds.entry(function)?.name ?: function.identifier

internal fun LibraryCaptureState.captureOrigin(function: Function): AnonymousOrigin? = if (function.accessModifier == Member.AccessModifier.PRIVATE)
    if (function in builtinTargetFunctions) null else AnonymousOrigin("namespace/${function.namespace}", functions.getValue(function).value - 1, emptyList()) else null

internal fun LibraryCaptureState.captureDeclarationOwner(function: Function): DeclarationId = compounds.entry(function)?.owner?.let { objects.getValue(it) }
    ?: namespaces.getValue(functionNamespace(function))

internal fun LibraryCaptureState.captureSource(function: Function): FunctionSourceSignature? = compounds.signature(function) ?: FunctionDeclarations.sourceSignature(function)
    ?: selection.ownership.sourceSignature(function)
    ?: (function as? NativeFunction)?.let(compounds::nativeSignature)
    ?: (function.ast?.parent as? Parser.OperationOverrideDeclarationContext)?.let { FunctionSourceSignature(it.functionParams(), it.functionReturnType()) }
    ?: (function.ast?.parent as? Parser.TemplateConstructorDeclarationContext)?.let { constructor ->
        constructor.normalParams()?.let { normal -> FunctionSourceSignature(object : Parser.FunctionParamsContext(null, -1) {
            override fun normalParams() = normal
        }, null) }
    }

internal fun LibraryCaptureState.captureAnnotation(owner: DeclarationId, annotation: Annotation): AnnotationId = metadata.annotation(annotation)

internal fun LibraryCaptureState.captureNativeProvider(method: Method): PackageKey? = services.native.provider(method.declaringClass).also { metadata.nativeBinding(method) }

internal fun LibraryCaptureState.declaredType(function: Function, name: String, namespace: String?): MCFPPType? {
    val author = file(function)
    val field = author.field
    val template = (if (namespace == null) field.getAccessibleTemplate(name) else field.getAccessibleTemplate(namespace, name))
        ?: author.withDeclarationContext { GlobalScope.getTemplate(namespace, name) }
    if (template != null) return template.getType()
    val obj = if (namespace == null) field.getAccessibleObject(name) else field.getAccessibleObject(namespace, name)
    if (obj != null) return obj.getType()
    val enumeration = if (namespace == null) field.getAccessibleEnum(name) else field.getAccessibleEnum(namespace, name)
    return enumeration?.getType() ?: (if (namespace == null) field.getType(name) else null)
}

internal fun LibraryCaptureState.captureId(value: Any, owner: DeclarationId?): DeclarationId {
    val canonical = compounds.entry(value)?.value ?: value
    return objects[canonical] ?: reserve().also { register(canonical, it) }
}

internal fun LibraryCaptureState.captureReference(value: Any): DeclarationReference {
    if (value is Function) return reference(value)
    val canonical = compounds.entry(value)?.value ?: value
    return objects[canonical]?.let { DeclarationReference.Local(it) }
        ?: selection.ownership.declarationReference(value) ?: when (value) {
            is CompoundData -> selection.ownership.typeReference(value.getType().typeId)
            else -> null
        } ?: unsupported("Declaration has no owned/dependency identity: ${value.javaClass.simpleName}")
}

internal fun LibraryCaptureState.captureCompoundKey(value: Any): DeclarationKey? = compounds.entry(value)?.takeIf { it.public }?.let(::entryKey)

internal fun LibraryCaptureState.captureCompoundOrigin(value: Any): AnonymousOrigin? = compounds.entry(value)?.origin

internal fun LibraryCaptureState.captureCompoundOwner(value: Any): DeclarationId? = compounds.entry(value)?.let { entry ->
    entry.owner?.let { objects.getValue(it) } ?: if (entry.source == null || value is UnionDataTemplate) namespaces.getValue(entry.namespace) else null
}

internal fun LibraryCaptureState.captureCompoundName(value: Any, name: String): String = if (value is UnionDataTemplate)
    "intersection_" + MessageDigest.getInstance("SHA-256").digest(TypeTableCodec.keyBytes(intersectionKey(value)))
        .take(12).joinToString("") { "%02x".format(it.toInt() and 255) }
    else compounds.entry(value)?.name ?: name

internal fun LibraryCaptureState.captureCompoundEnvironment(value: Any): EnvironmentId = requireNotNull(compounds.entry(value)).let {
    environment(if (value is UnionDataTemplate) null else it.source, it.namespace)
}

internal fun LibraryCaptureState.captureCompoundAnnotations(value: Any): List<Annotation> {
    val direct = when (value) {
        is DataTemplate -> value.annotations
        is Var<*> -> value.annotations
        is CompilerEnum -> value.annotations
        else -> emptyList()
    }
    val entry = compounds.entry(value) ?: return direct
    if (entry.source != null) return direct
    val pending = when (value) {
        is DataTemplate -> value.pendingDeclarationAnnotations
        is Var<*> -> (entry.owner as? DataTemplate)?.pendingFieldAnnotations?.get(value.identifier).orEmpty()
        else -> emptyList()
    }
    return identityDistinct(direct + pending)
}

internal fun LibraryCaptureState.captureIdentity(value: TypeId): TypeRef = typeIdentity(value)

internal fun LibraryCaptureState.captureDependentType(owner: DeclarationId, syntax: NodeRef): TypeRef {
    val node = storedNodes.getValue(syntax)
    if (!syntaxDependsOnReadonly(node)) return type(actualType(node), owner, null)
    return internType(LibraryType.Dependent(syntax, currentEnvironment, owner))
}

internal fun LibraryCaptureState.captureDeclarationContext(value: DataTemplate): ParserRuleContext? = compounds.entry(value)?.context

internal fun LibraryCaptureState.captureInheritedFields(value: DataTemplate): List<SourceInheritedField> = compounds.inheritedFields(value)

internal fun LibraryCaptureState.captureSourceFunction(value: Function): Function = compounds.sourceFunction(value)

internal fun LibraryCaptureState.captureInheritedSlot(owner: CompoundData, field: Var<*>): DeclarationReference {
    val declaration = compounds.inheritedSlot(owner, field)
    val canonical = compounds.entry(declaration)?.value ?: declaration
    return objects[canonical]?.let { DeclarationReference.Local(it) }
        ?: selection.ownership.declarationReference(declaration)
        ?: unsupported("Inherited origin slot ${owner.namespaceID}.${field.identifier} has no owned/dependency declaration identity (${declaration.javaClass.simpleName})")
}

internal fun LibraryCaptureState.capturePreparedParents(value: DataTemplate): List<ParentRecord>? {
    val parents = value.parent.filterIsInstance<DataTemplate>().filter { it !== DataTemplate.baseDataTemplate }
    val context = declarationContext(value)
    if (context == null) {
        if (value.pendingParentTypeIds.isNotEmpty()) return value.pendingParentTypeIds.map { ParentRecord(pendingParentIdentity(it), null) }
        if (value.parentID.isNotEmpty()) unsupported("Metadata parent expressions require structured type identities or an actual author syntax tree")
    }
    val sourceParents = when (context) {
        is Parser.TemplateDeclarationContext -> context.compoundDeclaration()?.extendName().orEmpty()
        is Parser.ObjectTemplateDeclarationContext -> context.compoundDeclaration().extendName()
        is Parser.AnonymousTemplateTypeContext -> context.extendName()
        else -> emptyList()
    }
    if (sourceParents.isNotEmpty() && (value is GenericDataTemplate || sourceParents.any { it.readOnlyArgs() != null })) {
        val capture = StatementBridge(bindings)
        return sourceParents.map { parent ->
            val name = parent.className()
            val base = TypeSyntax.Name(scope(parent), this.name(name.canonicalLocalName,
                name.namespacePath()?.text, NameRole.TYPE, name))
            val tree = parent.readOnlyArgs()?.let { TypeSyntax.Apply(scope(parent), base,
                it.expressionList()?.expression().orEmpty().map(capture::expression)) } ?: base
            ParentRecord(null, storeNode(objects.getValue(value), tree))
        }
    }
    if (sourceParents.isNotEmpty()) return sourceParents.map { parent ->
        val name = parent.className()
        val actual = declaredType(current, name.canonicalLocalName, name.namespacePath()?.text)
            ?: unsupported("A parent has no author declaration binding")
        ParentRecord(type(actual, objects.getValue(value), null), null)
    }
    return parents.map { ParentRecord(type(it.getType(), objects.getValue(value), null), null) }
}
