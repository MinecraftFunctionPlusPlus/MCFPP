package top.mcfpp.analysis

import top.mcfpp.mni.api.SourceSpan
import top.mcfpp.model.Generic
import top.mcfpp.model.compound.GenericDataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.FunctionParam
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.function.ParameterMatcher
import top.mcfpp.model.function.SpecializationPolicy
import top.mcfpp.type.*
import java.util.Collections
import java.util.IdentityHashMap

/** All candidates are prepared independently. This class has no normal-argument input or ranking. */
internal class SignaturePreparationSession(private val limits: PreparationLimits = PreparationLimits()) {
    internal val generationOptions = GenerationOptions(
        top.mcfpp.Project.config.version,
        top.mcfpp.CompileSettings.maxWhileInline,
        top.mcfpp.CompileSettings.foldIRConstants
    )
    private var discarded = false
    private var pending: PreparedHeaderBatch? = null
    private val templateHeaders = linkedMapOf<SpecializationKey, PreparedTemplateReservation>()
    private val stagedLocalHeaders = linkedMapOf<PreparedTemplateReservation, PreparedTemplateHeader>()

    internal fun ownsHeaderType(type: MCFPPType): Boolean = templateHeaders.values.any { it.type === type }

    internal fun requireHeaderReader(owner: PreparedTemplateReservation, source: SourceSpan) {
        if (discarded ||
            pending?.discarded == true ||
            pending?.consumed == true ||
            templateHeaders[owner.key] !== owner ||
            owner.key.options != generationOptions ||
            owner.type.checkpointPrivateState().elements.single() !== owner.model
        )
            throw PreparationFactFailure(
                PreparationFactCode.UNPREPARED_TYPE,
                source,
                "Header reader belongs to a foreign or expired preparation batch"
            )
        owner.requireCurrentDeclaration()
    }

    internal fun ownsReaderHeaderType(owner: PreparedTemplateReservation, type: MCFPPType, source: SourceSpan): Boolean {
        requireHeaderReader(owner, source)
        val target = templateHeaders.values.firstOrNull { it.type === type } ?: return false
        requireHeaderReader(target, source)
        return true
    }

    /** Reader work extends this batch's canonical table without invalidating its current snapshot. */
    internal fun stageReaderHeader(
        owner: PreparedTemplateReservation,
        prototype: GenericDataTemplate,
        readonly: List<PreparedExpressionFact>,
        source: SourceSpan
    ): PreparedTemplateReservation {
        requireHeaderReader(owner, source)
        return reserveHeader(prototype, readonly, source, generationOptions)
    }

    /** Publish a new immutable snapshot explicitly, after the reader has collected more headers. */
    internal fun refreshHeaderReaderBatch(
        owner: PreparedTemplateReservation,
        source: SourceSpan = owner.source,
        additionalRequests: List<DeclarationCompletionRequest> = emptyList()
    ): PreparedHeaderBatch {
        requireHeaderReader(owner, source)
        val previous = pending
        val refreshed = PreparedHeaderBatch(
            previous?.declarations.orEmpty(),
            previous?.requests.orEmpty() + additionalRequests,
            templateHeaders.values.toList(),
            stagedLocalHeaders,
            previous?.domainStamps().orEmpty() +
                templateHeaders.values.map { DeclarationDomainStamp.captureRoots(listOf(it.prototype) + it.readonlyFacts.flatMap { fact -> fact.bound.descriptors.values }, it.source) },
            previous?.productionOptions
        )
        previous?.discard()
        pending = refreshed
        return refreshed
    }

    /** The caller explicitly transfers this immutable snapshot to the local AST preparation queue. */
    internal fun readHeaders(
        batch: PreparedHeaderBatch,
        lexical: DeclarationLexicalSnapshot,
        limits: HeaderReadLimits = HeaderReadLimits()
    ): HeaderReadResult = PreparedTemplateHeaderReader(this, lexical, limits).read(batch)

    internal fun readerReservations(owner: PreparedTemplateReservation): List<PreparedTemplateReservation> {
        requireHeaderReader(owner, owner.source)
        return signatureList(templateHeaders.values)
    }

    internal fun recordReaderHeader(owner: PreparedTemplateReservation, record: PreparedTemplateHeader): PreparedTemplateHeader {
        requireHeaderReader(owner, owner.source)
        val shared = owner.prototype.preparedHeader(owner.key) === owner
        if (!shared) {
            owner.recordLocalHeader(record)
            return record
        }
        val previous = owner.localHeader
        if (previous != null) {
            if (!previous.hasSameFacts(record)) throw PreparationFactFailure(
                PreparationFactCode.UNPREPARED_TYPE,
                owner.source,
                "Published header facts changed; declaration completion requires a fresh domain"
            )
            return previous
        }
        // A shell published before reading has no record to verify. Keep its new local facts in
        // this session until the caller explicitly publishes the refreshed batch.
        stagedLocalHeaders[owner] = record
        return record
    }

    internal fun checkpointHeaderReader(batch: PreparedHeaderBatch, source: SourceSpan): () -> Unit {
        if (discarded || batch.discarded || pending !== batch || batch.headers.any { templateHeaders[it.key] !== it })
            throw PreparationFactFailure(PreparationFactCode.UNPREPARED_TYPE, source, "Header queue requires the current owned batch")
        val entries = LinkedHashMap(templateHeaders)
        val local = LinkedHashMap(stagedLocalHeaders)
        val states = entries.values.map { it.checkpoint() }
        return {
            states.forEach { it() }
            templateHeaders.clear()
            templateHeaders.putAll(entries)
            stagedLocalHeaders.clear()
            stagedLocalHeaders.putAll(local)
        }
    }

    private fun reserveHeader(
        prototype: GenericDataTemplate,
        readonly: List<PreparedExpressionFact>,
        source: SourceSpan,
        options: GenerationOptions
    ): PreparedTemplateReservation {
        PreparedTemplateReservation.requireSupported(prototype, source)
        if (readonly.size != prototype.readOnlyParams.size)
            throw PreparationFactFailure(
                PreparationFactCode.FORMAL_DEPENDENCY,
                source,
                "A template reservation requires every readonly formal"
            )
        val key = SpecializationKey(prototype.declarationId, readonly.map { SpecializationArgument.Constant(it.value) }, options)
        templateHeaders[key]?.let {
            it.requireCurrentDeclaration()
            return it
        }
        if (templateHeaders.size >= limits.maxTemplateHeaders)
            throw PreparationFactFailure(PreparationFactCode.UNPREPARED_TYPE, source, "Template header specialization budget exceeded")
        return prototype.reservePreparedHeader(key, readonly, source).also { templateHeaders[key] = it }
    }

    /** Arguments are the already closed, converted formal facts; this entry never evaluates syntax. */
    fun stageHeader(
        prototype: GenericDataTemplate,
        readonly: List<PreparedExpressionFact>,
        source: SourceSpan,
        options: GenerationOptions = generationOptions
    ): PreparedTemplateReservation {
        check(!discarded) { "Signature preparation session was discarded" }
        if (pending != null) {
            pending!!.discard()
            pending = null
            templateHeaders.clear()
            stagedLocalHeaders.clear()
        }
        try {
            return reserveHeader(prototype, readonly, source, options)
        } catch (failure: PreparationFactFailure) {
            templateHeaders.clear()
            throw failure
        }
    }

    /** Transfer to controlled declaration completion without inventing a successful header reader. */
    fun stagedHeaderBatch(): PreparedHeaderBatch {
        check(!discarded) { "Signature preparation session was discarded" }
        pending?.let {
            it.requireOpen()
            return it
        }
        return PreparedHeaderBatch(
            emptyList(),
            emptyList(),
            templateHeaders.values.toList(),
            stagedLocalHeaders,
            templateHeaders.values.map { DeclarationDomainStamp.captureRoots(listOf(it.prototype) + it.readonlyFacts.flatMap { fact -> fact.bound.descriptors.values }, it.source) }
        ).also { pending = it }
    }

    fun prepare(request: SignaturePreparationRequest): SignaturePreparationResult {
        check(!discarded) { "Signature preparation session was discarded" }
        if (pending != null) {
            pending!!.discard()
            pending = null
            templateHeaders.clear()
            stagedLocalHeaders.clear()
        }
        val result = prepareCandidates(request)
        if (result.diagnostics.isNotEmpty()) {
            templateHeaders.clear()
            stagedLocalHeaders.clear()
            return SignaturePreparationResult.Rejected(result.diagnostics)
        }
        if (result.completion.isNotEmpty() || templateHeaders.values.any { it.phase != HeaderPhase.COMPLETE }) {
            val domain = try {
                // Completion is atomic for the batch. Capture the union of the original
                // declarations and lexical roots once, sharing the reachable namespace graph.
                val roots = buildList<Any> {
                    addAll(request.candidates)
                    request.caller?.let(::add)
                    addAll(request.receiverTypes.values)
                    request.explicitReadonly.forEach { addAll(it.bound.descriptors.values) }
                    request.candidates.forEach { function ->
                        addAll(DeclarationLexicalSnapshot.capture(function, this@SignaturePreparationSession).domainRoots)
                    }
                }
                DeclarationDomainStamp.captureRoots(roots, request.source)
            } catch (failure: PreparationFactFailure) {
                templateHeaders.clear()
                stagedLocalHeaders.clear()
                return SignaturePreparationResult.Rejected(listOf(PreparationDiagnostic(failure.code, failure.source, failure.message.orEmpty(), failure.cause)))
            }
            val batch = PreparedHeaderBatch(
                result.declarations,
                result.completion,
                templateHeaders.values.toList(),
                domains = listOf(domain),
                productionOptions = generationOptions
            )
            pending = batch
            return SignaturePreparationResult.NeedsCompletion(result.completion, batch)
        }
        return SignaturePreparationResult.Ready(PreparedDeclarations(result.prepared))
    }

    /** No normal argument input or winner selection; H04 consumes these facts afterwards. */
    internal fun prepareReaderCall(
        owner: PreparedTemplateReservation,
        ownerLexical: DeclarationLexicalSnapshot,
        request: SignaturePreparationRequest
    ): HeaderCallPreparationResult {
        val before = LinkedHashMap(templateHeaders)
        try {
            requireHeaderReader(owner, request.source)
            DeclarationPreparationContext.forHeaderDeclaration(ownerLexical, owner, ownerLexical, source = request.source)
            if (ownerLexical.headerSession !== this) throw PreparationFactFailure(
                PreparationFactCode.UNPREPARED_TYPE,
                request.source,
                "Header call belongs to a foreign preparation session"
            )
            val result = prepareCandidates(request, HeaderDeclarationRead(owner, ownerLexical))
            if (result.diagnostics.isNotEmpty()) {
                templateHeaders.clear()
                templateHeaders.putAll(before)
                return HeaderCallPreparationResult.Rejected(result.diagnostics)
            }
            if (result.completion.isNotEmpty()) return HeaderCallPreparationResult.NeedsCompletion(result.completion)
            return HeaderCallPreparationResult.Prepared(ParameterMatcher.PreparedCallFacts(request, PreparedDeclarations(result.prepared)))
        } catch (failure: PreparationFactFailure) {
            templateHeaders.clear()
            templateHeaders.putAll(before)
            return HeaderCallPreparationResult.Rejected(listOf(PreparationDiagnostic(failure.code, failure.source, failure.message.orEmpty(), failure.cause)))
        }
    }

    private class CandidatePreparation(
        val declarations: List<CallableDeclarationId>,
        val prepared: List<PreparedCandidate>,
        val completion: List<DeclarationCompletionRequest>,
        val diagnostics: List<PreparationDiagnostic>
    )

    private fun prepareCandidates(request: SignaturePreparationRequest, reader: HeaderDeclarationRead? = null): CandidatePreparation {
        fun rejected(message: String) = CandidatePreparation(
            emptyList(),
            emptyList(),
            emptyList(),
            listOf(
                PreparationDiagnostic(PreparationFactCode.UNSUPPORTED_EXPRESSION, request.source, message)
            )
        )
        if (request.candidates.size > limits.maxCandidates) return rejected("Signature candidate budget exceeded")
        // Validate raw receivers/containers/input syntax before lexical capture consults any of
        // their declaration views. This is a check only; no member is restored or materialized.
        try {
            DeclarationDomainStamp.captureRoots(
                request.candidates + listOfNotNull(request.caller) +
                    request.receiverTypes.values + request.explicitReadonly.flatMap { it.bound.descriptors.values },
                request.source
            )
        } catch (failure: PreparationFactFailure) {
            return CandidatePreparation(
                emptyList(),
                emptyList(),
                emptyList(),
                listOf(
                    PreparationDiagnostic(failure.code, failure.source, failure.message.orEmpty(), failure.cause)
                )
            )
        }
        // Cached bodies are implementation artifacts, even if a consumer accidentally supplies them.
        val cached = Collections.newSetFromMap(IdentityHashMap<Function, Boolean>())
        request.candidates.forEach { cached.addAll(it.compiledFunctions.values) }
        val seen = hashSetOf<SymbolId>()
        val originals = request.candidates.filter { it !in cached && seen.add(it.declarationId) }
        val prepared = arrayListOf<PreparedCandidate>()
        val completion = arrayListOf<DeclarationCompletionRequest>()
        val diagnostics = arrayListOf<PreparationDiagnostic>()
        for (function in originals) {
            try {
                val lexical = DeclarationLexicalSnapshot.capture(function, this)
                if (lexical.formals.size > limits.maxFormals) return rejected("Signature formal budget exceeded")
                prepared.add(
                    if (reader == null && request.authorAccess == null) SpecializationPolicy.prepareDeclaredSignature(
                        function,
                        lexical,
                        request.explicitReadonly,
                        request.source,
                        request.receiverTypes,
                        limits.maxTypeDepth,
                        request.caller
                    )
                    else PureSignaturePreparation.prepare(
                        function,
                        lexical,
                        request.explicitReadonly,
                        request.source,
                        request.receiverTypes,
                        limits.maxTypeDepth,
                        request.caller,
                        reader,
                        request.authorAccess
                    )
                )
            } catch (failure: SignatureCompletion) {
                completion.add(failure.request)
            } catch (failure: PreparationFactFailure) {
                diagnostics.add(PreparationDiagnostic(failure.code, failure.source, failure.message.orEmpty(), failure.cause))
            }
        }
        return CandidatePreparation(originals.map { CallableDeclarationId(it.declarationId) }, prepared, completion, diagnostics)
    }

    fun discard() {
        pending?.discard()
        pending = null
        templateHeaders.clear()
        stagedLocalHeaders.clear()
        discarded = true
    }
}

/** Implementation of the explicit pure policy entry, sharing H02 facts and its type gate. */
internal object PureSignaturePreparation {
    fun prepare(
        function: Function,
        lexical: DeclarationLexicalSnapshot,
        supplied: List<PreparedExpressionFact>,
        source: SourceSpan,
        receiverTypes: Map<String, MCFPPType>,
        maxDepth: Int,
        caller: Function?,
        reader: HeaderDeclarationRead? = null,
        authorAccess: StructuredAuthorAccess? = null
    ): PreparedCandidate {
        val owner = function.owner
        val access = function.accessModifier
        val accessible = when {
            access == top.mcfpp.model.Member.AccessModifier.PUBLIC -> true
            caller == null -> false
            owner is top.mcfpp.model.compound.DataTemplate -> caller.accessTo(owner) >= access
            owner == null && access == top.mcfpp.model.Member.AccessModifier.PRIVATE -> authorAccess?.permits(function, caller) == true
            else -> owner != null && caller.owner === owner && access == top.mcfpp.model.Member.AccessModifier.PRIVATE
        }
        if (!accessible) throw PreparationFactFailure(
            PreparationFactCode.UNSUPPORTED_EXPRESSION,
            source,
            "Cannot access declaration method '${function.identifier}'"
        )
        if (lexical.formals.map { it.name }.distinct().size != lexical.formals.size)
            throw PreparationFactFailure(PreparationFactCode.FORMAL_DEPENDENCY, source, "Duplicate declaration formal name")
        val progress = arrayListOf<PreparedExpressionFact>()
        try {
            return prepareCandidate(function, lexical, supplied, source, receiverTypes, maxDepth, progress, reader)
        } catch (failure: PreparationFactFailure) {
            val target = failure.completion ?: throw failure
            throw SignatureCompletion(
                DeclarationCompletionRequest(
                    CallableDeclarationId(function.declarationId),
                    function, lexical, failure.source, failure.message.orEmpty(), supplied, progress,
                    progress.size == lexical.formals.count { it.readonly },
                    SignatureDeclarationStamp(
                        lexical.namespace,
                        function.identifier,
                        lexical.imports,
                        lexical.formals.map { it.defaultSyntax?.text },
                        DeclarationDomainStamp.capture(
                            lexical,
                            function,
                            failure.source,
                            listOfNotNull(caller) + receiverTypes.values
                        )
                    ),
                    target
                )
            )
        }
    }

    private fun prepareCandidate(
        function: Function,
        lexical: DeclarationLexicalSnapshot,
        supplied: List<PreparedExpressionFact>,
        source: SourceSpan,
        receiverTypes: Map<String, MCFPPType>,
        maxDepth: Int,
        facts: ArrayList<PreparedExpressionFact>,
        reader: HeaderDeclarationRead?
    ): PreparedCandidate {
        val id = CallableDeclarationId(function.declarationId)
        val readonly = lexical.formals.filter { it.readonly }
        val parameters = ((function as? Generic<*>)?.readOnlyParams ?: (function as? NativeFunction)?.readOnlyParams.orEmpty()).toList()
        val normal = function.normalParams.toList()
        fun inapplicable(message: String) = PreparedCandidate.Inapplicable(id, message, source)
        if (supplied.size > readonly.size) return inapplicable("Too many readonly arguments")
        if (parameters.drop(supplied.size).any { !it.hasDefault }) return inapplicable("Missing required readonly argument")
        val previous = linkedMapOf<String, DeclarationBinding.Bound>()
        val typeBindings = linkedMapOf<String, MCFPPType>()
        fun context(
            index: Int,
            previous: Map<String, DeclarationBinding.Bound> = emptyMap(),
            bindings: Map<String, MCFPPType> = emptyMap()
        ) = if (reader == null)
            DeclarationPreparationContext(lexical, index, previous, bindings)
        else DeclarationPreparationContext.forHeaderDeclaration(
            lexical,
            reader.owner,
            reader.lexical,
            index,
            previous,
            bindings,
            source
        )
        val receiverBinder = DeclarationBinding(context(0))
        receiverTypes.forEach { (name, type) -> typeBindings[name] = receiverBinder.preparedDeclaredType(type, source, maxDepth) }
        val readonlyFormals = arrayListOf<PreparedCompilerFormal>()
        fun binder(index: Int) = DeclarationBinding(context(index, previous, typeBindings))
        fun declared(type: MCFPPType, binder: DeclarationBinding, site: SourceSpan = source): MCFPPType {
            val facts = previous.mapValues { (_, value) ->
                top.mcfpp.model.function.ClosedReadonlyBinding(value.type, requireNotNull(value.constant), value.descriptors)
            }
            val resolved = SpecializationPolicy.structuredType(function, type, facts) ?: type
            return binder.preparedDeclaredType(resolved, site, maxDepth)
        }
        fun formal(parameter: FunctionParam, type: MCFPPType, isReadonly: Boolean): PreparedCompilerFormal {
            val defaults = linkedMapOf<TypeId, MCFPPType>()
            parameter.defaultTypes.forEach { (key, value) ->
                val frozen = binder(readonly.size).preparedDeclaredType(value, source, maxDepth)
                if (key != frozen.typeId) throw PreparationFactFailure(
                    PreparationFactCode.UNPREPARED_TYPE,
                    source,
                    "Default descriptor requires a fresh declaration domain"
                )
                defaults[key] = frozen
            }
            fun collect(current: MCFPPType) {
                if (defaults.putIfAbsent(current.typeId, current) != null) return
                when (current) {
                    is MCFPPTypeWithGeneric -> current.generic.forEach(::collect)
                    is MCFPPUnionType -> current.types.forEach(::collect)
                }
            }
            collect(type)
            fun proof(value: CompilerValue, depth: Int) {
                if (depth > maxDepth) throw PreparationFactFailure(
                    PreparationFactCode.NON_CLOSED_VALUE,
                    source,
                    "Default proof exceeds the preparation depth"
                )
                fun need(id: TypeId) {
                    val descriptor = defaults[id] ?: typeBindings.values.firstOrNull { it.typeId == id }
                        ?: listOf(
                            MCFPPBaseType.Int,
                            MCFPPBaseType.Float,
                            MCFPPBaseType.Bool,
                            MCFPPBaseType.String,
                            MCFPPConcreteType.Type,
                            MCFPPPrivateType.Null
                        ).firstOrNull { it.typeId == id }
                        ?: throw PreparationFactFailure(
                            PreparationFactCode.UNPREPARED_TYPE,
                            source,
                            "Default proof requires prepared descriptor $id"
                        )
                    collect(binder(readonly.size).preparedDeclaredType(descriptor, source, maxDepth))
                }
                when (value) {
                    is CompilerValue.Typed -> {
                        need(value.type)
                        proof(value.payload, depth + 1)
                    }
                    is CompilerValue.TypeValue -> need(value.id)
                    is CompilerValue.Sequence -> value.elements.forEach { proof(it, depth + 1) }
                    is CompilerValue.Record -> value.fields.values.forEach { proof(it, depth + 1) }
                    else -> Unit
                }
            }
            parameter.defaultValue?.let { proof(it, 0) }
            return PreparedCompilerFormal(
                parameter, parameter.identifier, type, isReadonly,
                parameter.hasDefault, parameter.defaultSyntax(), parameter.defaultValue, defaults
            )
        }
        for ((index, parameter) in parameters.withIndex()) {
            val bind = binder(index)
            val defaultSyntax = parameters[index].defaultSyntax() ?: readonly[index].defaultSyntax
            val site = defaultSyntax?.let { top.mcfpp.mni.expand.StructuredSourceFacts.span(it) } ?: source
            val target = declared(readonly[index].type, bind, site)
            val raw = supplied.getOrNull(index)?.bound ?: defaultSyntax?.let { bind.readonly(it, target) }
                ?: readonly[index].defaultValue?.let { proof ->
                    val proofType = (proof as? CompilerValue.Typed)?.type ?: target.typeId
                    val actual = if (proofType == target.typeId) target else readonly[index].defaultTypes[proofType]
                        ?: listOf(
                            MCFPPBaseType.Int,
                            MCFPPBaseType.Float,
                            MCFPPBaseType.Bool,
                            MCFPPBaseType.String,
                            MCFPPConcreteType.Type
                        ).firstOrNull { it.typeId == proofType }
                        ?: throw PreparationFactFailure(PreparationFactCode.UNPREPARED_TYPE, site, "Default value has no prepared source type")
                    DeclarationBinding.Bound(actual, proof, descriptors = readonly[index].defaultTypes)
                }
                ?: return inapplicable("Readonly default has no prepared value")
            val argument = PreparedExpressionFact.fromBound(raw, supplied.getOrNull(index)?.source ?: site, bind, maxDepth)
            if (TypeRelations.resolveImplicitConversion(argument.type, target) == null)
                return inapplicable("Readonly argument '$index' does not adapt to the declared type")
            val constrained = if (target == MCFPPBaseType.Any || target == MCFPPBaseType.Object) {
                argument.bound.copy(type = target, constant = CompilerValue.Typed(target.typeId, argument.value))
            } else bind.constrain(argument.bound, target)
            if (constrained.constant == null) return inapplicable("Readonly conversion has no closed compiler proof")
            val fact = PreparedExpressionFact.fromBound(constrained, argument.source, bind, maxDepth)
            facts.add(fact)
            previous[readonly[index].name] = fact.bound
            val payload = (fact.value as CompilerValue.Typed).payload
            if (payload is CompilerValue.TypeValue) typeBindings[readonly[index].name] = fact.bound.descriptors[payload.id]
                ?: throw PreparationFactFailure(PreparationFactCode.UNPREPARED_TYPE, site, "Type argument has no prepared descriptor")
            // Do not resolve another default's descriptors until all its predecessors are available.
            readonlyFormals.add(
                PreparedCompilerFormal(
                    parameter, readonly[index].name, target, true,
                    parameter.hasDefault, defaultSyntax,
                    readonly[index].defaultValue, fact.bound.descriptors
                )
            )
        }
        val bind = binder(readonly.size)
        val normals = normal.map { formal(it, declared(it.type, bind), false) }
        val result = declared(function.returnType, bind)
        (normals.map { it.type } + result).firstNotNullOfOrNull { TypeUsage.ordinaryDiagnostic(it) }?.let {
            throw PreparationFactFailure(PreparationFactCode.UNSUPPORTED_EXPRESSION, source, it)
        }
        val capturedReadonly = parameters.mapIndexed { index, parameter -> formal(parameter, readonlyFormals[index].type, true) }
        return PreparedCandidate.Applicable(
            PreparedCompilerSignature(
                id, function, function.owner?.inheritanceIdentity,
                lexical, capturedReadonly, facts, normals, result, source,
                SignatureDeclarationStamp(
                    lexical.namespace,
                    function.identifier,
                    lexical.imports,
                    (parameters + normal).map { it.defaultContext?.text }
                ),
                reader
            )
        )
    }
}
