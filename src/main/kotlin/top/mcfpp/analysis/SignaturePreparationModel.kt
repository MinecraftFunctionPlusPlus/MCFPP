package top.mcfpp.analysis

import top.mcfpp.mni.api.SourceSpan
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.FunctionParam
import top.mcfpp.model.function.ParameterMatcher
import top.mcfpp.type.*
import java.util.Collections
import top.mcfpp.antlr.mcfppParser as P

internal fun <T> signatureList(values: Collection<T>): List<T> = Collections.unmodifiableList(ArrayList(values))
internal fun <K, V> signatureMap(values: Map<K, V>): Map<K, V> = Collections.unmodifiableMap(LinkedHashMap(values))

internal data class CallableDeclarationId(val symbol: SymbolId)
internal data class PreparationDiagnostic(
    val code: PreparationFactCode,
    val source: SourceSpan,
    val message: String,
    val cause: Throwable? = null
)
internal data class PreparationLimits(
    val maxCandidates: Int = 4096,
    val maxFormals: Int = 1024,
    val maxTypeDepth: Int = 128,
    val maxTemplateHeaders: Int = 1024
) {
    init {
        require(maxCandidates > 0 && maxFormals > 0 && maxTypeDepth > 0 && maxTemplateHeaders > 0)
    }
}

/** Internal compiler fact; its immutable payload does not require a restored Var adapter. */
internal class PreparedExpressionFact private constructor(val bound: DeclarationBinding.Bound, val source: SourceSpan) {
    val type: MCFPPType get() = bound.type
    val value: CompilerValue get() = checkNotNull(bound.constant)

    companion object {
        fun readonly(lexical: DeclarationLexicalSnapshot, expression: P.ExpressionContext): PreparedExpressionFact = fromBound(
            DeclarationBinding(DeclarationPreparationContext(lexical)).readonly(expression),
            preparationSpan(expression),
            DeclarationBinding(DeclarationPreparationContext(lexical))
        )

        internal fun fromBound(
            value: DeclarationBinding.Bound,
            source: SourceSpan,
            binder: DeclarationBinding,
            maxDepth: Int = 128
        ): PreparedExpressionFact {
            fun invalid(message: String): Nothing = throw PreparationFactFailure(PreparationFactCode.NON_CLOSED_VALUE, source, message)
            val type = binder.preparedDeclaredType(value.type, source, maxDepth)
            val proof = value.constant ?: invalid("Readonly argument has no closed compiler proof")
            if (proof is CompilerValue.Typed && proof.type != type.typeId) invalid("Readonly proof has a different declared type")
            val descriptors = linkedMapOf(type.typeId to type)
            fun descriptor(id: TypeId): MCFPPType = descriptors[id] ?: value.descriptors[id]?.let {
                binder.preparedDeclaredType(it, source, maxDepth).also { frozen ->
                    if (frozen.typeId != id) invalid("Readonly descriptor identity does not match its key")
                    descriptors[id] = frozen
                }
            } ?: throw PreparationFactFailure(
                PreparationFactCode.UNPREPARED_TYPE,
                source,
                "Readonly type value requires a prepared descriptor for $id"
            )
            fun collectType(current: MCFPPType) {
                descriptors.putIfAbsent(current.typeId, current)
                when (current) {
                    is MCFPPTypeWithGeneric -> current.generic.forEach(::collectType)
                    is MCFPPUnionType -> current.types.forEach(::collectType)
                }
            }
            collectType(type)
            fun inspect(current: CompilerValue, depth: Int) {
                if (depth > maxDepth) invalid("Readonly payload exceeds the preparation depth")
                when (current) {
                    is CompilerValue.Typed -> {
                        collectType(descriptor(current.type))
                        inspect(current.payload, depth + 1)
                    }
                    is CompilerValue.TypeValue -> collectType(descriptor(current.id))
                    is CompilerValue.Sequence -> current.elements.forEach { inspect(it, depth + 1) }
                    is CompilerValue.Record -> current.fields.values.forEach { inspect(it, depth + 1) }
                    is CompilerValue.FloatBits -> if (!Float.fromBits(current.bits).isFinite()) invalid("Readonly float must be finite")
                    is CompilerValue.DoubleBits -> if (!Double.fromBits(current.bits).isFinite()) invalid("Readonly double must be finite")
                    is CompilerValue.Integral -> if (type == MCFPPBaseType.Int && current.value !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
                        invalid("Readonly int must fit int32")
                    else -> Unit
                }
            }
            inspect(proof, 0)
            fun checkPayload(expected: MCFPPType, current: CompilerValue, depth: Int) {
                if (depth > maxDepth) invalid("Readonly payload exceeds the preparation depth")
                if (expected is MCFPPUnionType) {
                    val tagged = current as? CompilerValue.Typed
                    val branch = tagged?.let { value -> expected.types.firstOrNull { it.typeId == value.type } }
                    if (branch != null) {
                        checkPayload(branch, current, depth + 1)
                        return
                    }
                }
                val payload = if (current is CompilerValue.Typed) {
                    if (current.type != expected.typeId) invalid("Readonly member proof has a different type")
                    current.payload
                } else current
                val valid = when (expected) {
                    MCFPPBaseType.Int -> payload is CompilerValue.Integral && payload.value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
                    MCFPPBaseType.Float -> payload is CompilerValue.FloatBits
                    MCFPPBaseType.Bool -> payload is CompilerValue.Bool
                    MCFPPBaseType.String -> payload is CompilerValue.Text
                    MCFPPConcreteType.Type -> payload is CompilerValue.TypeValue
                    MCFPPBaseType.Any, MCFPPBaseType.Object -> payload is CompilerValue.Typed
                    is MCFPPListType, is MCFPPImmutableListType -> {
                        val sequence = payload as? CompilerValue.Sequence ?: invalid("Readonly list proof has no sequence payload")
                        sequence.elements.forEach { checkPayload((expected as MCFPPTypeWithGeneric).generic.single(), it, depth + 1) }
                        true
                    }
                    is MCFPPCompoundType -> {
                        val record = payload as? CompilerValue.Record ?: invalid("Readonly dictionary proof has no record payload")
                        record.fields.values.forEach { checkPayload(expected.generic.single(), it, depth + 1) }
                        true
                    }
                    else -> true // Other H02 literal shapes retain their already-bound compiler proof.
                }
                if (!valid) invalid("Readonly payload does not match its declared type")
            }
            checkPayload(type, proof, 0)
            return PreparedExpressionFact(
                DeclarationBinding.Bound(
                    type,
                    if (proof is CompilerValue.Typed) proof else CompilerValue.Typed(type.typeId, proof),
                    Collections.unmodifiableSet(LinkedHashSet(value.dependencies)),
                    value.declaredTypeText,
                    signatureMap(descriptors)
                ),
                source
            )
        }
    }
}

/** Exact author-closure authority, obtained only from an open projection of the caller's own body. */
internal class StructuredAuthorAccess private constructor(
    private val body: top.mcfpp.model.function.BodyHandle,
    candidates: List<Function>
) {
    private val candidates = signatureList(candidates)

    fun permits(function: Function, caller: Function?): Boolean {
        if (caller == null || StructuredBindings.frame(caller).bodyHandle != body) return false
        body.requireOpen()
        return candidates.any { it === function }
    }

    companion object {
        fun capture(site: org.antlr.v4.runtime.ParserRuleContext, caller: Function): StructuredAuthorAccess? {
            val author = StructuredBindings.frame(caller)
            val body = author.bodyHandle ?: return null
            val projected = top.mcfpp.model.function.StructuredBodyContexts.projected(site) ?: return null
            if (projected.handle != body || projected.origin(site)?.node !is top.mcfpp.library.syntax.Expression.Name) return null
            val candidates = StructuredBindings.functions(site, author).orEmpty()
            return if (candidates.isEmpty()) null else StructuredAuthorAccess(body, candidates)
        }
    }
}

/** A missing caller grants public access only; candidates themselves are never an access capability. */
internal class SignaturePreparationRequest(
    candidates: List<Function>,
    explicitReadonly: List<PreparedExpressionFact>,
    val source: SourceSpan,
    receiverTypes: Map<String, MCFPPType> = emptyMap(),
    val caller: Function? = null,
    val authorAccess: StructuredAuthorAccess? = null
) {
    val candidates = signatureList(candidates)
    val explicitReadonly = signatureList(explicitReadonly)
    val receiverTypes = signatureMap(receiverTypes)
}

/** Formal identities remain those of the declaration, including defaults not evaluated here. */
internal class PreparedCompilerFormal(
    val identity: FunctionParam,
    val name: String,
    val type: MCFPPType,
    val readonly: Boolean,
    val hasDefault: Boolean,
    val defaultSyntax: org.antlr.v4.runtime.ParserRuleContext?,
    val defaultValue: CompilerValue?,
    defaultTypes: Map<TypeId, MCFPPType>
) {
    val typeIdentity: TypeId = type.typeId
    val defaultTypes = signatureMap(defaultTypes)
}

internal class PreparedSignatureIdentity(
    val declaration: CallableDeclarationId,
    val owner: TypeId?,
    readonly: List<CompilerValue>,
    normalTypes: List<TypeId>,
    val returnType: TypeId
) {
    val readonly = signatureList(readonly)
    val normalTypes = signatureList(normalTypes)
    override fun equals(other: Any?) = other is PreparedSignatureIdentity &&
        declaration == other.declaration &&
        owner == other.owner &&
        readonly == other.readonly &&
        normalTypes == other.normalTypes &&
        returnType == other.returnType
    override fun hashCode() = listOf(declaration, owner, readonly, normalTypes, returnType).hashCode()
}

/** Captured declaration facts are a version, not a guess at a global compiler revision. */
internal class SignatureDeclarationStamp(
    val namespace: String,
    val name: String,
    imports: Map<String, String>,
    defaults: List<String?>,
    val domain: DeclarationDomainStamp? = null
) {
    val imports = signatureMap(imports)
    val defaults = signatureList(defaults)
}

internal class PreparedCompilerSignature internal constructor(
    val declaration: CallableDeclarationId,
    internal val function: Function,
    val owner: TypeId?,
    val lexical: DeclarationLexicalSnapshot,
    readonly: List<PreparedCompilerFormal>,
    readonlyArguments: List<PreparedExpressionFact>,
    normal: List<PreparedCompilerFormal>,
    val returnType: MCFPPType,
    val source: SourceSpan,
    val stamp: SignatureDeclarationStamp,
    internal val headerReader: HeaderDeclarationRead? = null
) {
    val readonly = signatureList(readonly)
    val readonlyArguments = signatureList(readonlyArguments)
    val normal = signatureList(normal)
    val returnIdentity = returnType.typeId
    val identity = PreparedSignatureIdentity(
        declaration,
        owner,
        this.readonlyArguments.map { it.value },
        this.normal.map { it.typeIdentity },
        returnIdentity
    )
}

internal sealed interface PreparedCandidate {
    val declaration: CallableDeclarationId
    class Applicable(val signature: PreparedCompilerSignature) : PreparedCandidate {
        override val declaration = signature.declaration
    }
    class Inapplicable(override val declaration: CallableDeclarationId, val reason: String, val source: SourceSpan) : PreparedCandidate
}

internal class PreparedDeclarations(candidates: List<PreparedCandidate>) {
    val candidates = signatureList(candidates)
    val signatures = signatureList(candidates.filterIsInstance<PreparedCandidate.Applicable>().map { it.signature })
    val types: Map<TypeId, MCFPPType>
    init {
        val domain = linkedMapOf<TypeId, MCFPPType>()
        fun collect(type: MCFPPType) {
            if (domain.putIfAbsent(type.typeId, type) != null) return
            when (type) {
                is MCFPPTypeWithGeneric -> type.generic.forEach(::collect)
                is MCFPPUnionType -> type.types.forEach(::collect)
            }
        }
        signatures.forEach { signature ->
            (signature.readonly + signature.normal).forEach { formal ->
                collect(formal.type)
                formal.defaultTypes.values.forEach(::collect)
            }
            collect(signature.returnType)
            signature.readonlyArguments.forEach { it.bound.descriptors.values.forEach(::collect) }
        }
        types = signatureMap(domain)
    }
}

internal enum class DeclarationCompletionKind { MATERIALIZE_HEADER, PENDING_DECLARATION_EFFECTS, UNRESOLVED_ALIAS, REQUIRES_DECLARATION_LAYOUT }

/** Only real, shape-checked declaration failures can carry a completion capability. */
internal sealed class CompletionTarget(val kind: DeclarationCompletionKind, val identity: Any) {
    class Header(val reservation: PreparedTemplateReservation) : CompletionTarget(DeclarationCompletionKind.MATERIALIZE_HEADER, reservation.model)
    class Alias(val alias: MCFPPTypeAliasType) : CompletionTarget(DeclarationCompletionKind.UNRESOLVED_ALIAS, alias)
    class Declaration private constructor(val template: top.mcfpp.model.compound.DataTemplate, kind: DeclarationCompletionKind) : CompletionTarget(kind, template) {
        companion object {
            fun of(template: top.mcfpp.model.compound.DataTemplate): Declaration {
                template.preparationFacts() // exact compiler receiver and erased private-role validation
                return Declaration(
                    template,
                    if (template.pendingDeclarationAnnotations.isNotEmpty() || template.pendingFieldAnnotations.isNotEmpty())
                        DeclarationCompletionKind.PENDING_DECLARATION_EFFECTS else DeclarationCompletionKind.REQUIRES_DECLARATION_LAYOUT
                )
            }
        }
    }
}

internal class DeclarationCompletionRequest(
    val declaration: CallableDeclarationId,
    internal val function: Function,
    val lexical: DeclarationLexicalSnapshot,
    val source: SourceSpan,
    val reason: String,
    explicitReadonly: List<PreparedExpressionFact>,
    completedReadonly: List<PreparedExpressionFact>,
    val readonlyComplete: Boolean,
    val stamp: SignatureDeclarationStamp,
    val target: CompletionTarget
) {
    val kind: DeclarationCompletionKind get() = target.kind
    /** The target's actual converted readonly values, distinct from the calling function's formals. */
    val targetReadonly: List<PreparedExpressionFact> = signatureList((target as? CompletionTarget.Header)?.reservation?.readonlyFacts.orEmpty())
    val explicitReadonly = signatureList(explicitReadonly)
    val completedReadonly = signatureList(completedReadonly)
}

internal class SignatureCompletion(val request: DeclarationCompletionRequest) : RuntimeException(request.reason)

/** A batch owns its real staged shells; publishing is an explicit declaration-phase operation. */
internal sealed interface SignaturePreparationResult {
    class Ready(val declarations: PreparedDeclarations) : SignaturePreparationResult
    class NeedsCompletion(requests: List<DeclarationCompletionRequest>, val staged: PreparedHeaderBatch) : SignaturePreparationResult {
        val requests = signatureList(requests)
    }
    class Rejected(diagnostics: List<PreparationDiagnostic>) : SignaturePreparationResult {
        val diagnostics = signatureList(diagnostics)
    }
}

/** Local reader facts admit RESERVED shells; they are never a production Ready declaration batch. */
internal sealed interface HeaderCallPreparationResult {
    class Prepared(val facts: ParameterMatcher.PreparedCallFacts) : HeaderCallPreparationResult
    class NeedsCompletion(requests: List<DeclarationCompletionRequest>) : HeaderCallPreparationResult {
        val requests = signatureList(requests)
    }
    class Rejected(diagnostics: List<PreparationDiagnostic>) : HeaderCallPreparationResult {
        val diagnostics = signatureList(diagnostics)
    }
}

internal class HeaderDeclarationRead(val owner: PreparedTemplateReservation, val lexical: DeclarationLexicalSnapshot)

