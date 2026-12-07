package top.mcfpp.mni.expand

import java.util.IdentityHashMap
import top.mcfpp.Project
import top.mcfpp.core.lang.Var
import top.mcfpp.mni.api.*
import top.mcfpp.model.Member.AccessModifier
import top.mcfpp.model.Namespace
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.*
import top.mcfpp.type.*
import java.util.Collections

/** All visible member declarations, including inherited slots, in stable declaration order. */
internal fun CompilerSourceRound.declarationMethodCandidates(target: DataTemplate): List<Function> {
    val names = linkedSetOf<String>()
    val seen = Collections.newSetFromMap(IdentityHashMap<DataTemplate, Boolean>())
    fun visit(template: DataTemplate) {
        if (!seen.add(template)) return
        names.addAll(template.scope.functions.keys)
        template.parent.filterIsInstance<DataTemplate>().forEach(::visit)
    }
    visit(target)
    val candidates = Collections.newSetFromMap(IdentityHashMap<Function, Boolean>())
    names.forEach { name ->
        target.scope.getFunctionCandidates(name, caller).forEach { function ->
            if (!function.actualCallBody) candidates.add(function)
        }
    }
    return candidates.toList()
}

/**
 * Project the completed canonical member facts into the processor-facing view. The view
 * contains no Var, Function, ANTLR node or mutable compiler collection.
 */
internal fun CompilerSourceRound.declarationView(
    target: DataTemplate,
    catalog: SourceTypeCatalog,
    accessible: List<SourceField>
): TemplateView {
    val owner = catalog.ref(target.getType())
    val accessibleByKey = accessible.associateBy { (requireNotNull(it.canonical) as ImmutableFieldRef<*>).key }
    val fields = owner.fields().map { field ->
        val canonical = field as ImmutableFieldRef<*>
        val fact = accessibleByKey[canonical.key]
            ?: catalog.sourceField(owner, field.name())
            ?: throw SourceBindingFailure(
                this.source,
                "Completed field '${field.name()}' has no canonical declaration view"
            )
        val declaration = fact.declaration
            ?: throw SourceBindingFailure(
                this.source,
                "Completed field '${field.name()}' lost its declaration identity"
            )
        val (_, access) = fieldAccess[declaration]
            ?: throw SourceBindingFailure(
                this.source,
                "Completed field '${field.name()}' lost its declared owner"
            )
        val variable = target.scope.getVar(field.name())
        ImmutableFieldDeclarationView(
            canonical,
            catalog.graph.type(canonical.key.owner),
            declarationAccess(access),
            variable?.nullable ?: false,
            variable?.annotations?.map { annotationView(it, fact.source, catalog) }.orEmpty()
        )
    }
    val methods = declarationMethods.mapNotNull { function ->
        val functionOwner = function.owner as? DataTemplate ?: return@mapNotNull null
        val ownerRef = catalog.ref(functionOwner.getType())
        val readonly = (function as? top.mcfpp.model.Generic<*>)?.readOnlyParams.orEmpty().map {
            ParameterView.of(it.identifier, catalog.ref(it.type), ParamMode.CONST)
        }
        @Suppress("UNCHECKED_CAST")
        val signature: FunctionSignature<*> = FunctionSignature.of(
            function.normalParams.map {
                ParameterView.of(it.identifier, catalog.ref(it.type), ParamMode.VALUE)
            },
            catalog.ref(function.returnType) as TypeRef<Any?>
        )
        ImmutableMethodView(
            FunctionKey(
                (ownerRef as ImmutableTypeRef<*>).key.universe,
                "declaration-view:${function.declarationId.value}"
            ),
            function.identifier, ownerRef, signature, readonly,
            declarationAccess(function.accessModifier), function.isStatic, function.isAbstract, function.isFinal,
            function.annotations.map {
                annotationView(it, function.ast?.let(::preparationSpan) ?: source, catalog)
            },
            function.ast?.let(::preparationSpan) ?: source
        )
    }
    val annotations = arrayListOf<AnnotationView>()
    annotations.addAll(target.annotations.map { annotationView(it, source, catalog) })
    annotations.addAll(target.declarationMetadata().map { projectMetadata(it, catalog) })
    processorRequest?.let { request ->
        annotations.add(
            ImmutableAnnotationView(
                request.registration.annotationName,
                CompilerAnnotationFacts.constants(request.arguments, catalog),
                request.source
            )
        )
    }
    return ImmutableTemplateView(owner, fields, methods, annotations, source)
}

internal fun CompilerSourceRound.collectMetadataType(value: ConstantValue) {
    when (value) {
        is ConstantValue.TypeValue -> {
            val reference = value.type
            val stable = (reference as? ImmutableTypeRef<*>)?.stableSourceId
            val id = stable?.let(::stableTypeId)
                ?: stable?.let { sourceId -> types.keys.firstOrNull { it.toString() == sourceId } }
                ?: throw SourceBindingFailure(
                    source,
                    "Generated metadata type '${reference.name()}' is outside the completed declaration domain"
                )
            metadataTypeIds[reference] = id
            collect(
                MCFPPType.resolveTypeId(id)
                    ?: throw SourceBindingFailure(
                        source,
                        "Generated metadata type '$id' is outside the completed declaration domain"
                    )
            )
        }
        is ConstantValue.Sequence -> value.elements.forEach(::collectMetadataType)
        is ConstantValue.Record -> value.fields.values.forEach(::collectMetadataType)
        else -> Unit
    }
}

/** Re-anchor generated type values in this preparation's canonical catalog. */
internal fun CompilerSourceRound.projectMetadata(view: AnnotationView, catalog: SourceTypeCatalog): AnnotationView = ImmutableAnnotationView(
    view.name(),
    view.arguments().mapValues { (_, value) ->
        projectConstant(value, catalog)
    },
    view.source()
)

internal fun CompilerSourceRound.projectConstant(value: ConstantValue, catalog: SourceTypeCatalog): ConstantValue = when (value) {
    is ConstantValue.TypeValue -> ConstantValue.TypeValue(
        catalog.ref(
            metadataTypeIds[value.type]
                ?: throw SourceBindingFailure(
                    source,
                    "Generated metadata type '${value.type.name()}' is outside the completed declaration domain"
                )
        )
    )
    is ConstantValue.Sequence -> ConstantValue.Sequence(value.elements.map { projectConstant(it, catalog) })
    is ConstantValue.Record -> ConstantValue.Record(
        value.fields.mapValues { (_, child) ->
            projectConstant(child, catalog)
        }
    )
    else -> value
}

internal fun CompilerSourceRound.stableTypeId(stable: String): TypeId? {
    fun body(prefix: String): String? = if (stable.startsWith(prefix) && stable.endsWith(")")) stable.substring(prefix.length, stable.length - 1)
    else null
    body("Builtin(key=")?.let { return TypeId.Builtin(it) }
    body("Opaque(declaration=")?.let { value -> value.toLongOrNull()?.let { return TypeId.Opaque(it) } }
    val declaration = body("Declaration(kind=") ?: return null
    val fields = declaration.split(", ")
    if (fields.size != 3) return null
    val kind = fields[0].removePrefix("kind=")
    val namespace = fields[1].removePrefix("namespace=")
    val name = fields[2].removePrefix("name=")
    return TypeId.Declaration(kind, namespace, name)
}

internal fun CompilerSourceRound.declarationAccess(access: AccessModifier): DeclarationAccess = when (access) {
    AccessModifier.PUBLIC -> DeclarationAccess.PUBLIC
    AccessModifier.PROTECTED -> DeclarationAccess.PROTECTED
    AccessModifier.PRIVATE -> DeclarationAccess.PRIVATE
    AccessModifier.COMPILE_PRIVATE -> DeclarationAccess.COMPILE_PRIVATE
}

internal fun CompilerSourceRound.annotationView(
    annotation: top.mcfpp.model.annotation.Annotation,
    source: SourceSpan,
    catalog: SourceTypeCatalog
): AnnotationView {
    val name = if (annotation.identifier.contains(':')) annotation.identifier
    else "${annotation.namespace}:${annotation.identifier}"
    // Positional keys preserve the source grammar: it has no named annotation arguments.
    return ImmutableAnnotationView(
        name,
        CompilerAnnotationFacts.constants(annotation.compilerArguments(), catalog),
        source
    )
}
