package top.mcfpp.analysis

import top.mcfpp.model.scope.FieldContract
import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.antlr.fieldName
import top.mcfpp.mni.api.SourceSpan
import top.mcfpp.model.Member.AccessModifier
import top.mcfpp.model.compound.CompiledGenericDataTemplate
import top.mcfpp.model.compound.CompiledGenericObjectDataTemplate
import top.mcfpp.model.compound.GenericDataTemplate
import top.mcfpp.model.compound.GenericObjectDataTemplate
import top.mcfpp.model.compound.RawPreparationFact
import top.mcfpp.model.scope.CompoundDataScope
import top.mcfpp.type.*
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.MCFPPGenericDataTemplateType
import top.mcfpp.type.MCFPPGenericObjectDataTemplateType
import top.mcfpp.type.TypeId
import java.util.Collections
import top.mcfpp.antlr.mcfppParser as P

internal enum class HeaderPhase { RESERVED, HEADER_READY, COMPLETING, COMPLETE }

/**
 * A reservation is a typed canonical shell, never a claim that its empty scope is a field view.
 * The reader/queue adds completed header facts in a subsequent stage. Until then a new reservation
 * can only require completion. No host callback or runtime adapter is retained here.
 */
internal class PreparedTemplateReservation private constructor(
    val prototype: GenericDataTemplate,
    val key: SpecializationKey,
    val identity: TypeId.Specialized,
    val model: CompiledGenericDataTemplate,
    readonlyFacts: List<PreparedExpressionFact>,
    val source: SourceSpan,
    val type: MCFPPDataTemplateType,
    private var currentPhase: HeaderPhase,
    private var published: Boolean
) {
    val readonlyFacts: List<PreparedExpressionFact> = Collections.unmodifiableList(ArrayList(readonlyFacts))
    // A legacy specialization is installed before its outer declaration barrier runs.
    // Observe the actual model's revocable proof without mutating compiler state during staging.
    // RESERVED shells still need a reader/materialization owner even if their empty scope was
    // accidentally submitted to a declaration barrier.
    val phase: HeaderPhase get() = if (currentPhase == HeaderPhase.COMPLETING && model.hasCompletedDeclaration)
        HeaderPhase.COMPLETE else currentPhase
    val isPublished: Boolean get() = published
    private var header: PreparedTemplateHeader? = null
    internal val localHeader: PreparedTemplateHeader? get() = header
    private val originalNamespace = prototype.namespace
    private val originalName = prototype.identifier
    private val parameterNames = prototype.readOnlyParams.map { it.identifier to it.typeIdentifier }
    private val flags = prototype.isAbstract to prototype.isFinal
    private val bodyText = prototype.ctx.text
    private val parentSpellings = prototype.parentID.toList()

    internal fun requireCurrentDeclaration() {
        if (prototype.namespace != originalNamespace ||
            prototype.identifier != originalName ||
            prototype.readOnlyParams.map { it.identifier to it.typeIdentifier } != parameterNames ||
            (prototype.isAbstract to prototype.isFinal) != flags ||
            prototype.ctx.text != bodyText ||
            prototype.parentID.toList() != parentSpellings
        )
            throw PreparationFactFailure(
                PreparationFactCode.UNPREPARED_TYPE,
                source,
                "Template declaration changed; discard the batch and prepare a fresh domain"
            )
    }

    internal fun publishName(index: Int): Boolean {
        if (published) return false
        model.identifier = "${originalName}_${parameterNames.joinToString("_") { it.second }}-$index"
        published = true
        return true
    }

    /** Only the explicit declaration materialization owner may enter this state. */
    internal fun beginMaterialization() {
        check(published) { "An unpublished template shell cannot materialize" }
        check(currentPhase == HeaderPhase.RESERVED || currentPhase == HeaderPhase.HEADER_READY) {
            "Template shell is already completing or complete"
        }
        currentPhase = HeaderPhase.COMPLETING
    }

    internal fun recordLocalHeader(value: PreparedTemplateHeader) {
        requireCurrentDeclaration()
        check(value.owner === this)
        header = value
        if (currentPhase == HeaderPhase.RESERVED) currentPhase = HeaderPhase.HEADER_READY
    }

    // COMPLETE is derived from the materialization state and the real declaration barrier proof.
    // Checkpoints retain the local state; the deep declaration journal retains the model's proof.
    private class RawHeaderState(val phase: HeaderPhase, val published: Boolean, val header: PreparedTemplateHeader?)
    private fun rawHeaderState() = RawHeaderState(currentPhase, published, header)

    /** Raw slots only: observing these facts must never consult the model's completion proof. */
    internal fun rawPreparationFacts(): RawPreparationFact {
        val state = rawHeaderState()
        return RawPreparationFact.row(
            RawPreparationFact.scalar(state.phase.name),
            RawPreparationFact.scalar(state.published),
            RawPreparationFact.identity(state.header)
        )
    }

    internal fun checkpoint(): () -> Unit {
        val state = rawHeaderState()
        val name = model.identifier
        return {
            currentPhase = state.phase
            published = state.published
            model.identifier = name
            header = state.header
        }
    }

    /** Private checkpoint publishes actual deep roots, rather than this record's implementation. */
    internal fun checkpointElements(): List<Any> = buildList {
        add(prototype)
        add(model)
        add(type)
        add(identity)
        readonlyFacts.forEach { fact ->
            add(fact.type)
            add(fact.value)
            addAll(fact.bound.descriptors.values)
        }
        header?.let { record ->
            record.parents.forEach {
                add(it.type)
                add(it.syntax)
            }
            record.fields.forEach { field ->
                add(field.declaration)
                add(field.bound.type)
                field.bound.constant?.let(::add)
                addAll(field.bound.descriptors.values)
                addAll(field.annotations)
            }
            record.visibleFields.forEach { field ->
                add(field.origin)
                add(field.bound.type)
                field.bound.constant?.let(::add)
                addAll(field.bound.descriptors.values)
            }
            record.members.forEach { member ->
                add(member.declaration)
                addAll(member.annotations)
                (member.readonly + member.normal).forEach { formal ->
                    add(formal.declaration)
                    formal.type.type?.let(::add)
                    formal.defaultValue?.let(::add)
                    addAll(formal.defaultTypes.values)
                }
                member.result.type?.let(::add)
            }
        }
    }

    companion object {
        internal fun requireSupported(prototype: GenericDataTemplate, source: SourceSpan) {
            if (prototype.javaClass != GenericDataTemplate::class.java && prototype.javaClass != GenericObjectDataTemplate::class.java)
                throw PreparationFactFailure(
                    PreparationFactCode.UNPREPARED_TYPE,
                    source,
                    "Pure header reservation does not support template shape ${prototype.javaClass.name}"
                )
        }

        internal fun create(
            prototype: GenericDataTemplate,
            key: SpecializationKey,
            facts: List<PreparedExpressionFact>,
            source: SourceSpan,
            existing: CompiledGenericDataTemplate? = null
        ): PreparedTemplateReservation {
            requireSupported(prototype, source)
            val values = (key.arguments as List<*>).map {
                (it as? SpecializationArgument.Constant)?.value
                    ?: throw PreparationFactFailure(
                        PreparationFactCode.NON_CLOSED_VALUE,
                        source,
                        "Template header keys require complete readonly values"
                    )
            }
            check(key.declaration == prototype.declarationId && values == facts.map { it.value }) {
                "Template header key does not match its declaration and readonly facts"
            }
            val identity = TypeId.Specialized(
                TypeId.Declaration(
                    when {
                        prototype is GenericObjectDataTemplate -> "object"
                        else -> "template"
                    },
                    prototype.namespace,
                    prototype.identifier
                ),
                values
            )
            // Exact compiler constructors only; no virtual createCompiledTemplate/initialize/getType.
            val shell = existing ?: if (prototype is GenericObjectDataTemplate)
                CompiledGenericObjectDataTemplate("<prepared>", prototype.namespace, prototype, emptyList(), values)
            else CompiledGenericDataTemplate("<prepared>", prototype.namespace, prototype, emptyList(), values)
            if (existing != null) {
                check(
                    existing.javaClass == CompiledGenericDataTemplate::class.java ||
                        existing.javaClass == CompiledGenericObjectDataTemplate::class.java
                ) { "Unknown cached template shape" }
                check(existing.originTemplate === prototype && existing.inheritanceIdentity == identity) { "Cached template identity does not match the typed header key" }
            } else {
                shell.declarationFile = prototype.declarationFile
                shell.declarationEnvironment = prototype.declarationEnvironment
                shell.isAbstract = prototype.isAbstract
                shell.isFinal = prototype.isFinal
            }
            val type = if (prototype is GenericObjectDataTemplate)
                MCFPPGenericObjectDataTemplateType(shell, arrayListOf(), identity)
            else MCFPPGenericDataTemplateType(shell, arrayListOf(), identity)
            return PreparedTemplateReservation(
                prototype, key, identity, shell, facts, source, type,
                if (existing == null) HeaderPhase.RESERVED else HeaderPhase.COMPLETING, existing != null
            )
        }
    }
}

internal fun <T> headerList(values: Collection<T>): List<T> = Collections.unmodifiableList(ArrayList(values))

/** Own method formals stay templates until that method receives its own readonly arguments. */
internal class PreparedHeaderType(
    val syntax: P.TypeContext?,
    val type: MCFPPType?,
    dependencies: Set<String> = emptySet()
) {
    val dependencies: Set<String> = Collections.unmodifiableSet(LinkedHashSet(dependencies))
    init {
        require(type != null || dependencies.isNotEmpty())
    }
}

internal class PreparedHeaderParameter(
    val declaration: ParserRuleContext,
    val name: String,
    val readonly: Boolean,
    val type: PreparedHeaderType,
    val defaultSyntax: org.antlr.v4.runtime.ParserRuleContext?,
    val defaultValue: CompilerValue?,
    defaultTypes: Map<TypeId, MCFPPType>,
    defaultDependencies: Set<String>,
    val source: SourceSpan
) {
    val defaultTypes: Map<TypeId, MCFPPType> = Collections.unmodifiableMap(LinkedHashMap(defaultTypes))
    val defaultDependencies: Set<String> = Collections.unmodifiableSet(LinkedHashSet(defaultDependencies))
    val defaultNeedsBinding: Boolean get() = defaultSyntax != null && (type.type == null || defaultDependencies.isNotEmpty())
}

internal enum class PreparedHeaderProperty { DEFAULT, GET, SET, GET_SET }
internal enum class PreparedHeaderMemberKind { FUNCTION, FACTORY, CONSTRUCTOR, OPERATOR, NATIVE_OPERATOR }

internal class PreparedFieldHeader(
    val declaration: P.TemplateFieldDeclarationContext,
    val bound: DeclarationBinding.Bound,
    val nullable: Boolean,
    val isConst: Boolean,
    val isStatic: Boolean,
    val access: AccessModifier,
    val property: PreparedHeaderProperty,
    annotations: List<P.AnnotationContext>,
    val source: SourceSpan
) {
    val name: String = declaration.fieldName
    val initializer: P.ExpressionContext? = declaration.expression()
    val annotations = headerList(annotations)
    val type: MCFPPType get() = bound.type
}

internal class PreparedParentHeader(val syntax: ParserRuleContext, val type: MCFPPType, val source: SourceSpan)

internal class PreparedCallableHeader(
    val declaration: ParserRuleContext,
    val name: String,
    val kind: PreparedHeaderMemberKind,
    val access: AccessModifier,
    val isAbstract: Boolean,
    val isOverride: Boolean,
    val isStatic: Boolean,
    readonly: List<PreparedHeaderParameter>,
    normal: List<PreparedHeaderParameter>,
    val result: PreparedHeaderType,
    annotations: List<P.AnnotationContext>,
    val source: SourceSpan
) {
    val readonly = headerList(readonly)
    val normal = headerList(normal)
    val annotations = headerList(annotations)
}

/** A canonical slot fact; local syntax is retained without constructing a Var or Property. */
internal class PreparedVisibleField(
    val name: String,
    val origin: TypeId,
    val bound: DeclarationBinding.Bound,
    val contract: FieldContract,
    val property: PreparedHeaderProperty?,
    val declaration: P.TemplateFieldDeclarationContext?,
    val source: SourceSpan,
    val origins: List<Pair<TypeId, FieldContract>> = listOf(origin to contract)
)

/** Complete field facts remain preparation records, never a production Ready or layout proof. */
internal class PreparedTemplateHeader(
    val owner: PreparedTemplateReservation,
    parents: List<PreparedParentHeader>,
    fields: List<PreparedFieldHeader>,
    members: List<PreparedCallableHeader>,
    val implicitBaseParent: Boolean,
    visibleFields: List<PreparedVisibleField>? = null
) {
    val parents = headerList(parents)
    val fields = headerList(fields)
    val members = headerList(members)
    val visibleFields = headerList(visibleFields.orEmpty())
    val hasCompleteInheritedView = visibleFields != null

    // Store immutable identities now, rather than comparing mutable compiler descriptors later.
    // This also verifies the facts actually consumed from the original lexical domain on reuse.
    private val facts: List<Any?> = buildList {
        fun descriptors(values: Map<TypeId, MCFPPType>) = values.mapValues { it.value.typeId }
        fun type(value: PreparedHeaderType) = listOf(value.syntax, value.type?.typeId, value.dependencies)
        fun formal(value: PreparedHeaderParameter) = listOf(
            value.declaration, value.name, value.readonly,
            type(value.type), value.defaultSyntax, value.defaultValue,
            descriptors(value.defaultTypes), value.defaultDependencies, value.source
        )
        add(implicitBaseParent)
        add(parents.map { listOf(it.syntax, it.type.typeId, it.source) })
        add(
            fields.map {
                listOf(
                    it.declaration, it.bound.type.typeId, it.bound.constant,
                    it.bound.dependencies, it.bound.declaredTypeText, descriptors(it.bound.descriptors),
                    it.nullable, it.isConst, it.isStatic, it.access, it.property, it.annotations, it.source
                )
            }
        )
        add(
            members.map {
                listOf(
                    it.declaration, it.name, it.kind, it.access, it.isAbstract,
                    it.isOverride, it.isStatic, it.readonly.map(::formal), it.normal.map(::formal),
                    type(it.result), it.annotations, it.source
                )
            }
        )
        add(hasCompleteInheritedView)
        add(
            this@PreparedTemplateHeader.visibleFields.map {
                listOf(
                    it.name, it.origin, it.bound.type.typeId,
                    it.bound.constant, descriptors(it.bound.descriptors), it.contract, it.property, it.declaration, it.source, it.origins
                )
            }
        )
    }

    internal fun hasSameFacts(other: PreparedTemplateHeader): Boolean = owner === other.owner && facts == other.facts
}

internal data class HeaderReadLimits(
    val maxNodes: Int = 32768,
    val maxSpecializations: Int = 1024,
    val maxDepth: Int = 128,
    val maxRounds: Int = 128
) {
    init {
        require(maxNodes > 0 && maxSpecializations > 0 && maxDepth > 0 && maxRounds > 0)
    }
}

internal sealed interface HeaderReadResult {
    class LocalHeaders(headers: List<PreparedTemplateHeader>, val staged: PreparedHeaderBatch) : HeaderReadResult {
        val headers = headerList(headers)
    }
    class NeedsCompletion(requests: List<DeclarationCompletionRequest>, val staged: PreparedHeaderBatch) : HeaderReadResult {
        val requests = headerList(requests)
    }
    class Rejected(diagnostics: List<PreparationDiagnostic>) : HeaderReadResult {
        val diagnostics = headerList(diagnostics)
    }
}

