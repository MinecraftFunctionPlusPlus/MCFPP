package top.mcfpp.mni.expand

import top.mcfpp.mni.api.*
import java.util.IdentityHashMap

/** Imports one tree with fresh local identities and explicitly mapped external capabilities. */
internal class CodeImporter(
    private val targetArena: CodeArena,
    private val source: CodeArena,
    private val sourceScope: ScopeId,
    private val targetScope: ScopeId,
    private val origin: Origin?,
    private val external: Map<SymbolId, Ref<*>>,
    private val externalContexts: Map<ExecutionContextId, ExecutionContextFrame>
) {
    private val copied = IdentityHashMap<Code, Code>()
    private val readOwners = IdentityHashMap<Code, Ref<*>>()
    private val symbols = linkedMapOf<SymbolId, SymbolId>()
    private val regions = linkedMapOf<RegionId, RegionId>()
    private val addresses = linkedMapOf<AddressId, AddressId>()
    private val addressUses = linkedMapOf<AddressId, SourceSpan>()
    private val mappedScopes = linkedMapOf(sourceScope to targetScope)
    private val contexts = linkedMapOf<ExecutionContextId, ExecutionContextId>()
    private val executors = linkedMapOf<ExecutionContextId, ExecutionContextId>()
    private val positions = linkedMapOf<ExecutionContextId, ExecutionContextId>()
    private val rotations = linkedMapOf<ExecutionContextId, ExecutionContextId>()
    private val dimensions = linkedMapOf<ExecutionContextId, ExecutionContextId>()
    private val anchors = linkedMapOf<ExecutionContextId, ExecutionContextId>()
    private val scanned = java.util.Collections.newSetFromMap(IdentityHashMap<Code, Boolean>())
    private val addressDependencies = CodeAddressDependencies()
    private var prepared = false

    init {
        externalContexts.forEach { (old, target) ->
            val site = origin?.callSite ?: SourceSpan.unknown()
            if (!source.hasContextFrame(old, site)) throw CodeModelException(site, "Context binding has no source frame")
            val original = source.contextFrame(old, sourceScope, site)
            targetArena.useFrame(target, targetScope, site)
            bindComponent(contexts, original.id, target.id)
            bindComponent(executors, original.id, target.executor)
            bindComponent(executors, original.executor, target.executor)
            bindComponent(positions, original.id, target.position)
            bindComponent(positions, original.position, target.position)
            bindComponent(rotations, original.id, target.rotation)
            bindComponent(rotations, original.rotation, target.rotation)
            bindComponent(dimensions, original.id, target.dimension)
            bindComponent(dimensions, original.dimension, target.dimension)
            bindComponent(anchors, original.id, target.anchor)
            bindComponent(anchors, original.anchor, target.anchor)
        }
    }

    private fun bindComponent(bindings: MutableMap<ExecutionContextId, ExecutionContextId>, old: ExecutionContextId, target: ExecutionContextId) {
        val previous = bindings[old]
        require(previous == null || previous == target) { "Context binding changes an already bound component" }
        bindings[old] = target
    }

    private fun component(old: ExecutionContextId, bindings: Map<ExecutionContextId, ExecutionContextId>): ExecutionContextId = bindings[old] ?: old.also { require(it.session == targetArena.sessionId) { "Free execution component requires an explicit target frame" } }

    private fun frame(old: ExecutionContextFrame): ExecutionContextFrame = ExecutionContextFrame(
        requireNotNull(context(old.id)),
        component(old.executor, executors),
        component(old.position, positions),
        component(old.rotation, rotations),
        component(old.dimension, dimensions),
        component(old.anchor, anchors)
    )

    private fun prepareContext(parent: ExecutionContextFrame, child: ExecutionContextFrame, body: Block) {
        if (child.id in contexts) throw CodeModelException(body.source(), "Duplicate or externally replaced context declaration")
        // Parent components are captured before allocating the newly established component.
        val mappedParent = frame(parent)
        val next = targetArena.freshExecutionContext()
        contexts[child.id] = next
        executors[child.id] = if (child.executor == child.id) next else mappedParent.executor
        positions[child.id] = if (child.position == child.id) next else mappedParent.position
        rotations[child.id] = if (child.rotation == child.id) next else mappedParent.rotation
        dimensions[child.id] = if (child.dimension == child.id) next else mappedParent.dimension
        anchors[child.id] = if (child.anchor == child.id) next else mappedParent.anchor
        targetArena.registerContext(frame(child), scope((body as OwnedCode).metadata.scopeId))
    }

    private fun externalHandle(code: Code): Boolean {
        val owner = (code as OwnedCode).metadata
        if ((
                code is EntitySet ||
                    code is EntityHandle ||
                    code is PositionHandle ||
                    code is RotationHandle ||
                    code is BlockHandle ||
                    code is ImmutableMinecraftScoreRef
                ) &&
            !targetArena.ownsHandle(code)
        ) return false
        return source === targetArena &&
            external.isEmpty() &&
            externalContexts.isEmpty() &&
            (
                code is Expr<*> ||
                    code is MacroInput ||
                    code is EntitySet ||
                    code is EntityHandle ||
                    code is PositionHandle ||
                    code is RotationHandle ||
                    code is BlockHandle
                ) &&
            !source.isVisible(sourceScope, owner.scopeId) &&
            targetArena.isVisible(owner.scopeId, targetScope) &&
            !addressDependencies.hasAddress(code)
    }

    private fun prepareSymbolBinding(symbol: SymbolId, span: SourceSpan) {
        when (val reference = external[symbol]) {
            is ImmutableMinecraftScoreRef -> throw CodeModelException(
                span,
                "A score reference cannot replace a captured index or key symbol"
            )
            is ImmutableRef<*> -> require(
                reference.location.steps.isEmpty() &&
                    reference.location.executionContextId == null &&
                    reference.location.capturedBase == null
            ) {
                "Captured binding requires a root reference without an execution context"
            }
            is ImmutableLocal<*>, null -> Unit
        }
    }

    private fun prepareLocation(location: NodeLocation, code: OwnedCode) {
        source.use(location, code.metadata.scopeId, code.source())
        location.steps.forEach { step ->
            when (step) {
                is LocationStep.CapturedIndex -> prepareSymbolBinding(step.symbol, code.source())
                is LocationStep.CapturedKey -> prepareSymbolBinding(step.symbol, code.source())
                else -> Unit
            }
        }
        val type = when (code) {
            is Ref<*> -> code.type()
            is Expr<*> -> code.type()
            else -> null
        }
        scoreBinding(location, code.source(), type, code is Ref<*>)?.let {
            if (code is ImmutableStmt && code.node is StmtNode.CaptureAddress)
                throw CodeModelException(code.source(), "A score reference cannot replace a captured symbol address")
        }
        location.capturedBase?.let { addressUses.putIfAbsent(it, code.source()) }
    }

    /** A whole REF parameter can retain the actual score address; symbol paths cannot represent that address. */
    private fun scoreBinding(location: NodeLocation, span: SourceSpan, type: TypeRef<*>?, reference: Boolean = false): ImmutableMinecraftScoreRef? {
        val score = external[location.root] as? ImmutableMinecraftScoreRef ?: return null
        if (location.steps.isNotEmpty() || location.capturedBase != null)
            throw CodeModelException(span, "A score reference binding requires a root location without suffix or captured address")
        if (reference && !location.writable)
            throw CodeModelException(span, "A score reference binding cannot preserve a read-only reference capability")
        if (type != null && !type.sameType(score.type()))
            throw CodeModelException(span, "External score reference binding has another type")
        return score
    }

    private fun prepare(code: Code) {
        if (!scanned.add(code)) return
        val owner = (code as OwnedCode).metadata
        val arena = targetArena.relatedArena(owner.sessionId, code.source())
        arena.checkOpen(code.source())
        arena.useProjectionFields(code, owner.scopeId)
        if (externalHandle(code)) return
        when (code) {
            is ImmutableExpr<*> -> when (val n = code.node) {
                is ExprNode.ExprBlock -> {
                    regions.getOrPut(n.region, targetArena::freshRegion)
                    prepare(n.block)
                }
                is ExprNode.Read -> prepareLocation(n.location, code)
                else -> CodeIrRewriter.visitChildren(code, ::prepare)
            }
            is ImmutableStmt -> {
                when (val n = code.node) {
                    is StmtNode.ExecuteAs -> prepareContext(n.parentContext, n.context, n.body)
                    is StmtNode.At -> prepareContext(n.parentContext, n.context, n.body)
                    is StmtNode.Rotated -> prepareContext(n.parentContext, n.context, n.body)
                    is StmtNode.CaptureAddress -> {
                        if (n.address.session != source.sessionId || n.address in addresses)
                            throw CodeModelException(code.source(), "Duplicate or foreign captured address declaration")
                        addresses[n.address] = targetArena.freshAddress()
                        prepareLocation(n.location, code)
                    }
                    is StmtNode.LocalDecl -> {
                        val symbol = (n.local as ImmutableLocal<*>).symbol
                        require(symbol !in symbols) { "Duplicate local declaration" }
                        symbols[symbol] = targetArena.freshSymbol()
                    }
                    is StmtNode.While -> regions.getOrPut(n.region, targetArena::freshRegion)
                    else -> Unit
                }
                CodeIrRewriter.visitChildren(code, ::prepare)
            }
            is ImmutableInlineFn<*> -> (code.target as? InlineTarget.Body)?.let { body ->
                body.parameters.forEach { symbols.getOrPut(it, targetArena::freshSymbol) }
                body.captures.forEach { prepareSymbolBinding(it, code.source()) }
                body.captureReferences.values.forEach { capture -> prepare(capture) }
                body.deferredCaptures.values.forEach { capture -> prepare(capture) }
                regions.getOrPut(body.returnRegion, targetArena::freshRegion)
                prepare(body.block)
            }
            is ImmutableLocal<*> -> {
                prepareLocation(code.location, code)
                readOwners[code.load()] = code
            }
            is ImmutableRef<*> -> {
                prepareLocation(code.location, code)
                readOwners[code.load()] = code
            }
            is ImmutableMinecraftScoreRef -> {
                (code.target as? MinecraftScoreTarget.Entity)?.let { prepare(it.entity) }
                readOwners[code.load()] = code
            }
            is ImmutableEntitySet, is ImmutableEntityHandle -> Unit
            else -> CodeIrRewriter.visitChildren(code, ::prepare)
        }
    }

    private fun scope(old: ScopeId): ScopeId = mappedScopes.getOrPut(old) {
        require(old.session == source.sessionId && source.isVisible(sourceScope, old)) { "Scope escapes imported tree" }
        targetArena.childScope(scope(requireNotNull(source.scopeParent(old))))
    }

    private fun context(old: ExecutionContextId?): ExecutionContextId? = old?.let {
        contexts[it] ?: it.also {
            require(it.session == targetArena.sessionId) { "Free execution context requires an explicit target frame" }
        }
    }

    private fun meta(code: OwnedCode): CodeMetadata {
        val oldScope = code.metadata.scopeId
        val destination = if (source.isVisible(sourceScope, oldScope)) scope(oldScope) else {
            require(
                code is Expr<*> ||
                    code is MacroInput ||
                    code is EntitySet ||
                    code is EntityHandle ||
                    code is PositionHandle ||
                    code is RotationHandle ||
                    code is BlockHandle
            ) { "Scope escapes imported tree" }
            targetScope
        }
        return targetArena.metadata(destination, origin ?: code.metadata.origin, context(code.metadata.executionContextId))
    }

    private fun referenceScope(code: OwnedCode): ScopeId = if (source.isVisible(sourceScope, code.metadata.scopeId))
        scope(code.metadata.scopeId) else targetScope

    private fun sameLocation(first: NodeLocation, second: NodeLocation): Boolean = first == second && first.writable == second.writable

    private fun symbol(old: SymbolId): SymbolId = symbols[old] ?: external[old]?.let { reference ->
        when (reference) {
            is ImmutableRef<*> -> {
                require(reference.location.steps.isEmpty() && reference.location.executionContextId == null && reference.location.capturedBase == null) {
                    "Captured binding requires a root reference without an execution context"
                }
                reference.location.root
            }
            is ImmutableLocal<*> -> reference.symbol
            is ImmutableMinecraftScoreRef -> throw CodeModelException(reference.source(), "A score reference cannot replace a captured index or key symbol")
        }
    } ?: old.also { require(it.session == targetArena.sessionId) { "Free binding requires an explicit target reference" } }

    private fun region(old: RegionId): RegionId = regions[old] ?: old.also {
        require(it.session == targetArena.sessionId) { "Control region escapes imported tree" }
    }

    private fun address(old: AddressId, span: SourceSpan): AddressId = addresses[old]
        ?: throw CodeModelException(span, "Captured address declaration is outside the imported tree")

    private fun location(old: NodeLocation, span: SourceSpan): NodeLocation {
        val binding = external[old.root]
        val base = when (binding) {
            is ImmutableRef<*> -> binding.location
            is ImmutableLocal<*> -> binding.location
            is ImmutableMinecraftScoreRef -> throw CodeModelException(span, "A score reference cannot be represented by a symbol location")
            null -> null
        }
        if (base != null && old.executionContextId != null && old.executionContextId !in externalContexts)
            require(base.executionContextId == context(old.executionContextId)) { "External binding changes execution context" }
        val steps = old.steps.map {
            when (it) {
                is LocationStep.CapturedIndex -> LocationStep.CapturedIndex(symbol(it.symbol))
                is LocationStep.CapturedKey -> LocationStep.CapturedKey(symbol(it.symbol))
                else -> it
            }
        }
        val executionContext = when {
            base != null -> base.executionContextId
            old.executionContextId != null && old.executionContextId in contexts && old.executionContextId !in externalContexts -> context(old.executionContextId)
            old.root !in symbols && old.root.session == targetArena.sessionId -> old.executionContextId
            else -> context(old.executionContextId)
        }
        // A free alias may stand for an already captured physical location. Preserve that
        // frozen base instead of re-deriving it; relative steps compose on top of it.
        val capturedBase = old.capturedBase?.let { address(it, span) } ?: base?.capturedBase
        return NodeLocation(
            base?.root ?: symbol(old.root),
            (if (old.capturedBase == null) base?.steps.orEmpty() else emptyList()) + steps,
            executionContext,
            old.writable && (base?.writable ?: true),
            capturedBase
        )
    }

    private val transform = object : CodeIrNodeTransform {
        override fun block(node: Block): Block = copy(node) as Block
        override fun expr(node: Expr<*>): Expr<*> = copy(node) as Expr<*>
        override fun ref(node: Ref<*>): Ref<*> = copy(node) as Ref<*>
        override fun constant(node: Const<*>): Const<*> = copy(node) as Const<*>
        override fun callback(node: InlineFn<*>): InlineFn<*> = copy(node) as InlineFn<*>
        override fun entityHandle(node: EntityHandle): EntityHandle = copy(node) as EntityHandle
        override fun positionHandle(node: PositionHandle): PositionHandle = copy(node) as PositionHandle
        override fun rotationHandle(node: RotationHandle): RotationHandle = copy(node) as RotationHandle
        override fun blockHandle(node: BlockHandle): BlockHandle = copy(node) as BlockHandle
        override fun region(node: RegionId): RegionId = this@CodeImporter.region(node)
        override fun address(node: AddressId, source: SourceSpan): AddressId = this@CodeImporter.address(node, source)
        override fun location(node: NodeLocation, source: SourceSpan): NodeLocation = this@CodeImporter.location(node, source)
    }

    @Suppress("UNCHECKED_CAST")
    fun copy(code: Code): Code {
        if (!prepared) {
            prepare(code)
            require(symbols.keys.none { it in external }) { "Internal declaration cannot be replaced by an external binding" }
            addressUses.forEach { (old, span) -> address(old, span) }
            prepared = true
        }
        copied[code]?.let { return it }
        if (externalHandle(code)) {
            targetArena.use(code, targetScope)
            copied[code] = code
            return code
        }
        readOwners[code]?.let { owner ->
            copy(owner)
            return requireNotNull(copied[code])
        }
        // Immutable free handles denote captured addresses/components, not new declarations.
        if ((code is EntitySet || code is EntityHandle || code is PositionHandle || code is RotationHandle || code is BlockHandle) &&
            targetArena.ownsHandle(code) &&
            source === targetArena
        ) {
            val owner = code as OwnedCode
            if (targetArena.isVisible(owner.metadata.scopeId, referenceScope(owner)) &&
                context(owner.metadata.executionContextId) == owner.metadata.executionContextId
            ) {
                copied[code] = code
                return code
            }
        }
        val result: Code = when (code) {
            is ImmutableLocal<*> -> {
                val mapped = symbols[code.symbol]
                if (mapped == null) freeRef(code, code.location) else
                    targetArena.local(meta(code), code.type(), code.hint(), mapped).also { copied[code.load()] = it.load() }
            }
            is ImmutableRef<*> -> freeRef(code, code.location)
            is ImmutableMinecraftScoreRef -> {
                val target = CodeIrRewriter.rewriteScoreTarget(code.target, transform)
                val mapped = meta(code)
                val unchangedTarget = target === code.target ||
                    (
                        target is MinecraftScoreTarget.Entity &&
                            code.target is MinecraftScoreTarget.Entity &&
                            target.entity === code.target.entity
                        )
                val result = if (targetArena.ownsHandle(code) &&
                    unchangedTarget &&
                    code.metadata.sessionId == targetArena.sessionId &&
                    mapped.executionContextId == code.metadata.executionContextId &&
                    targetArena.isVisible(code.metadata.scopeId, mapped.scopeId)
                ) code
                else targetArena.scoreRef(mapped, code.type(), target, code.objective)
                copied[code.load()] = result.load()
                result
            }
            is ImmutableEntitySet -> targetArena.entitySet(meta(code), code.query)
            is ImmutableEntityHandle -> targetArena.handle(ImmutableEntityHandle(meta(code), component(code.executor, executors)))
            is ImmutablePositionHandle -> targetArena.position(
                meta(code),
                CodeIrRewriter.rewritePositionNode(code.node, transform) { component(it, positions) }
            )
            is ImmutableRotationHandle -> targetArena.rotation(
                meta(code),
                CodeIrRewriter.rewriteRotationNode(code.node, transform) { component(it, rotations) }
            )
            is ImmutableBlockHandle -> targetArena.blockHandle(meta(code), copy(code.position) as PositionHandle)
            is ImmutableValue<*> -> {
                val expression = copy(code.expr()) as Expr<Any?>
                if (expression === code.expr()) code else targetArena.value(expression)
            }
            is ImmutableConst<*> -> targetArena.constant(copy(code.expr()) as Expr<Any?>, code.value())
            is ImmutableInlineFn<*> -> {
                val target = when (val body = code.target) {
                    is InlineTarget.Declared -> body
                    is InlineTarget.Body -> {
                        fun copyCapture(reference: Ref<*>): Ref<*> {
                            val location = targetArena.locationOf(reference)
                            val externalBinding = external[location.root]
                            return when (externalBinding) {
                                is ImmutableRef<*>, is ImmutableLocal<*> -> {
                                    // A cross-session alias stands for the caller's whole
                                    // capability. Keep the child metadata at its root only;
                                    // the parent alias map reapplies steps/context/address on
                                    // export, so they must not be duplicated into child paths.
                                    val base = targetArena.locationOf(externalBinding)
                                    targetArena.ref(
                                        meta(code),
                                        reference.type(),
                                        NodeLocation(base.root, writable = location.writable && base.writable)
                                    )
                                }
                                is ImmutableMinecraftScoreRef -> throw CodeModelException(
                                    reference.source(),
                                    "A score capture cannot be represented by a symbol alias"
                                )
                                null -> copy(reference) as Ref<*>
                            }
                        }
                        val copiedReferences = LinkedHashMap<SymbolId, Ref<*>>()
                        body.captureReferences.forEach { (_, reference) ->
                            val copiedReference = copyCapture(reference)
                            copiedReferences[targetArena.locationOf(copiedReference).root] = copiedReference
                        }
                        val copiedDeferred = LinkedHashMap<SymbolId, Ref<*>>()
                        body.deferredCaptures.forEach { (symbol, reference) ->
                            // Keys are original source identities; only the capability value is remapped.
                            copiedDeferred[symbol] = copyCapture(reference)
                        }
                        val copiedCaptures = body.captures.map(::symbol).toSet()
                            require(
                                copiedReferences.keys == copiedCaptures &&
                                    copiedDeferred.values.all { targetArena.locationOf(it).root in copiedCaptures }
                            ) {
                                "Imported inline capture capability differs from its declared captures"
                            }
                        InlineTarget.Body(
                            body.parameters.map(::symbol),
                            copy(body.block) as Block,
                            region(body.returnRegion),
                            copiedReferences,
                            body.deferred,
                            copiedDeferred
                        )
                    }
                }
                targetArena.inline<Any?>(meta(code), code.signature(), code.callbackId, target)
            }
            is ImmutableExpr<*> -> {
                val n = code.node
                if (n is ExprNode.Read) scoreBinding(n.location, code.source(), code.type())?.let { binding ->
                    copied[code] = binding.load()
                    return binding.load()
                }
                val mappedLocation = (n as? ExprNode.Read)?.let { location(it.location, code.source()) }
                val mappedScore = (n as? ExprNode.ScoreRead)?.let { CodeIrRewriter.rewriteScoreTarget(it.target, transform) }
                if (n is ExprNode.Read &&
                    sameLocation(n.location, requireNotNull(mappedLocation)) &&
                    code.metadata.sessionId == targetArena.sessionId &&
                    targetArena.isVisible(code.metadata.scopeId, referenceScope(code))
                ) {
                    targetArena.use(code, referenceScope(code))
                    code
                } else if (n is ExprNode.ScoreRead &&
                    code.metadata.sessionId == targetArena.sessionId &&
                    targetArena.isVisible(code.metadata.scopeId, referenceScope(code)) &&
                    context(code.metadata.executionContextId) == code.metadata.executionContextId &&
                    (
                        mappedScore === n.target ||
                            (
                                mappedScore is MinecraftScoreTarget.Entity &&
                                    n.target is MinecraftScoreTarget.Entity &&
                                    mappedScore.entity === n.target.entity
                                )
                        )
                ) {
                    targetArena.use(code, referenceScope(code))
                    code
                } else targetArena.expr(
                    meta(code),
                    code.type(),
                    if (n is ExprNode.ScoreRead) ExprNode.ScoreRead(requireNotNull(mappedScore), n.objective)
                    else CodeIrRewriter.rewriteExprNode(n, code.source(), transform)
                )
            }
            is ImmutableStmt -> targetArena.stmt(
                meta(code),
                when (val n = code.node) {
                    is StmtNode.ExecuteAs -> StmtNode.ExecuteAs(
                        copy(n.targets) as EntitySet,
                        copy(n.self) as EntityHandle,
                        copy(n.body) as Block,
                        frame(n.parentContext),
                        frame(n.context)
                    )
                    is StmtNode.At -> StmtNode.At(copy(n.position) as PositionHandle, copy(n.body) as Block, frame(n.parentContext), frame(n.context))
                    is StmtNode.Rotated -> StmtNode.Rotated(copy(n.rotation) as RotationHandle, copy(n.body) as Block, frame(n.parentContext), frame(n.context))
                    is StmtNode.LocalDecl -> StmtNode.LocalDecl(copy(n.local) as Local<*>, copy(n.initialValue) as Expr<*>)
                    else -> CodeIrRewriter.rewriteStandardStmtNode(n, code.source(), transform)
                }
            )
            is ImmutableBlock -> targetArena.block(meta(code), code.statements().map { copy(it) as Stmt })
        }
        copied[code] = result
        return result
    }

    private fun freeRef(code: Ref<*>, oldLocation: NodeLocation): Code {
        val owned = code as OwnedCode
        scoreBinding(oldLocation, code.source(), code.type(), reference = true)?.let { binding ->
            copied[code.load()] = binding.load()
            return binding
        }
        val mapped = location(oldLocation, code.source())
        val scope = referenceScope(owned)
        val binding = external[oldLocation.root]
        val bindingLocation = when (binding) {
            is ImmutableRef<*> -> binding.location
            is ImmutableLocal<*> -> binding.location
            is ImmutableMinecraftScoreRef -> throw CodeModelException(code.source(), "A score reference cannot be represented by a symbol location")
            null -> null
        }
        if (binding != null && oldLocation.capturedBase == null && oldLocation.steps.isEmpty())
            require(code.type().sameType(binding.type())) { "External reference binding has another type" }
        val result = if (binding != null && oldLocation.capturedBase == null && oldLocation.steps.isEmpty() && sameLocation(mapped, requireNotNull(bindingLocation))) {
            binding
        } else if (owned.metadata.sessionId == targetArena.sessionId &&
            sameLocation(oldLocation, mapped) &&
            targetArena.isVisible(owned.metadata.scopeId, scope)
        ) {
            targetArena.use(code, scope)
            code
        } else targetArena.ref(targetArena.metadata(scope, origin ?: owned.metadata.origin, mapped.executionContextId), code.type(), mapped)
        copied[code.load()] = result.load()
        return result
    }
}
