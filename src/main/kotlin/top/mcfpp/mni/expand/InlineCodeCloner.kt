package top.mcfpp.mni.expand

import top.mcfpp.mni.api.*

/** Remaps all local identities while preserving references to free captures. */
internal class InlineCodeCloner(private val expander: MacroExpander) {
    private val cloning = LinkedHashSet<CallbackId>()

    fun clonedMetadata(session: ExpansionSession, block: Block, frame: InlineCloneFrame): CodeMetadata {
        val metadata = (block as OwnedCode).metadata
        return session.arena.metadata(metadata.scopeId, frame.origin, mappedContext(metadata.executionContextId, frame))
    }

    fun convert(
        session: ExpansionSession,
        value: Expr<*>,
        target: TypeRef<*>,
        source: SourceSpan,
        metadata: CodeMetadata
    ): Expr<*> {
        if (value.type().sameType(target)) return value
        if (!target.isAssignableFrom(value.type()))
            expander.fail(session, source, "Inline argument type is not assignable to its parameter")
        return session.arena.expr(metadata, target, ExprNode.Convert(value, target, ConversionKind.IMPLICIT))
    }

    private fun metadata(session: ExpansionSession, scope: ScopeId, frame: InlineCloneFrame): CodeMetadata = session.arena.metadata(scope, frame.origin, frame.context)

    private fun mappedContext(context: ExecutionContextId?, frame: InlineCloneFrame): ExecutionContextId? = context?.let { frame.contexts[it] ?: it }

    fun cloneBlock(
        session: ExpansionSession,
        template: Block,
        parent: ScopeId,
        frame: InlineCloneFrame
    ): ImmutableBlock {
        val templateScope = (template as OwnedCode).metadata.scopeId
        val scope = frame.scopes.getOrPut(templateScope) { session.arena.childScope(parent) }
        val statements = template.statements().map {
            cloneStatement(session, it as ImmutableStmt, scope, frame)
        }
        return session.arena.block(metadata(session, scope, frame), statements)
    }

    private inner class Transform(
        private val session: ExpansionSession,
        private val scope: ScopeId,
        private val frame: InlineCloneFrame,
    ) : CodeIrNodeTransform {
        override fun block(node: Block): Block = cloneBlock(session, node, scope, frame)
        override fun expr(node: Expr<*>): Expr<*> = cloneExpression(session, node, scope, frame)
        override fun ref(node: Ref<*>): Ref<*> = cloneRef(session, node, scope, frame)
        override fun constant(node: Const<*>): Const<*> = session.arena.constant(expr(node.expr()), node.value())
        override fun callback(node: InlineFn<*>): InlineFn<*> = cloneCallback(session, node, scope, frame)
        override fun entityHandle(node: EntityHandle): EntityHandle = cloneEntity(session, node, scope, frame)
        override fun positionHandle(node: PositionHandle): PositionHandle = clonePosition(session, node, scope, frame)
        override fun rotationHandle(node: RotationHandle): RotationHandle = cloneRotation(session, node, scope, frame)
        override fun blockHandle(node: BlockHandle): BlockHandle = cloneBlockHandle(session, node, scope, frame)
        override fun region(node: RegionId): RegionId = region(node, frame)
        override fun address(node: AddressId, source: SourceSpan): AddressId = addresses(node, frame)
        override fun location(node: NodeLocation, source: SourceSpan): NodeLocation = cloneLocation(node, frame)
    }

    private fun cloneStatement(
        session: ExpansionSession,
        statement: ImmutableStmt,
        scope: ScopeId,
        frame: InlineCloneFrame
    ): ImmutableStmt {
        val node = statement.node
        val metadata = metadata(session, scope, frame)
        return when (node) {
            is StmtNode.LocalDecl -> {
                val local = node.local as ImmutableLocal<*>
                val initial = cloneExpression(session, node.initialValue, scope, frame)
                val fresh = session.arena.local(metadata, local.type(), local.hint(), session.arena.freshSymbol())
                frame.symbols[local.symbol] = InlineSymbolBinding.Reference(fresh)
                session.arena.stmt(metadata, StmtNode.LocalDecl(fresh, initial))
            }
            is StmtNode.CallbackReturn if node.region == frame.transformReturn -> {
                val value = node.value?.let { cloneExpression(session, it, scope, frame) }
                when (val mode = frame.returnMode) {
                    is InlineReturnMode.Yield -> {
                        val result = value ?: expander.fail(
                            session,
                            statement.source(),
                            "Inline value return requires an expression"
                        )
                        session.arena.stmt(metadata, StmtNode.Yield(mode.region, result))
                    }
                    is InlineReturnMode.VoidYield -> {
                        if (value != null) expander.fail(
                            session,
                            statement.source(),
                            "Void inline callback cannot return a value"
                        )
                        val bool = session.environment.types.boolType()
                        session.arena.stmt(
                            metadata,
                            StmtNode.Yield(
                                mode.region,
                                session.arena.expr(metadata, bool, ExprNode.Literal(ConstantValue.Bool(false)))
                            )
                        )
                    }
                }
            }
            is StmtNode.ExecuteAs -> {
                val targets = cloneEntitySet(session, node.targets, scope, frame)
                cloneContextStatement(
                    session, node.parentContext, node.context.id, node.body, scope, frame, metadata,
                    session.arena::executorContext,
                ) { parent, child, bodyScope, body ->
                    val childMetadata = session.arena.metadata(bodyScope, frame.origin, child.id)
                    StmtNode.ExecuteAs(targets, ImmutableEntityHandle(childMetadata, child.executor), body, parent, child)
                }
            }
            is StmtNode.At -> {
                val position = clonePosition(session, node.position, scope, frame)
                cloneContextStatement(
                    session, node.parentContext, node.context.id, node.body, scope, frame, metadata,
                    session.arena::positionContext,
                ) { parent, child, _, body ->
                    StmtNode.At(position, body, parent, child)
                }
            }
            is StmtNode.Rotated -> {
                val rotation = cloneRotation(session, node.rotation, scope, frame)
                cloneContextStatement(
                    session, node.parentContext, node.context.id, node.body, scope, frame, metadata,
                    session.arena::rotationContext,
                ) { parent, child, _, body ->
                    StmtNode.Rotated(rotation, body, parent, child)
                }
            }
            else -> session.arena.stmt(
                metadata,
                CodeIrRewriter.rewriteStandardStmtNode(node, statement.source(), Transform(session, scope, frame))
            )
        }
    }

    /**
     * Context statements allocate a fresh body scope and a fresh execution-context child, exactly
     * like a source insertion. Cloning keeps the handle graph inside the callback body; it never
     * copies the descriptor's context IDs or lets a self/position escape the cloned scope.
     */
    private fun cloneContextStatement(
        session: ExpansionSession,
        parentContext: ExecutionContextFrame,
        oldContextId: ExecutionContextId,
        bodyTemplate: Block,
        scope: ScopeId,
        frame: InlineCloneFrame,
        statementMetadata: CodeMetadata,
        allocateContext: (ExecutionContextFrame, ScopeId) -> ExecutionContextFrame,
        buildNode: (ExecutionContextFrame, ExecutionContextFrame, ScopeId, Block) -> StmtNode,
    ): ImmutableStmt {
        val parent = currentContextFrame(session, scope, frame, parentContext)
        val bodyScope = session.arena.childScope(scope)
        val child = allocateContext(parent, bodyScope)
        seedContext(bodyTemplate, oldContextId, bodyScope, child, frame)
        val previous = frame.context
        val body = try {
            frame.context = child.id
            cloneBlock(session, bodyTemplate, scope, frame)
        } finally {
            frame.context = previous
        }
        return session.arena.stmt(statementMetadata, buildNode(parent, child, bodyScope, body))
    }

    private fun currentContextFrame(
        session: ExpansionSession,
        scope: ScopeId,
        frame: InlineCloneFrame,
        original: ExecutionContextFrame
    ): ExecutionContextFrame {
        val current = frame.context
            ?: expander.fail(
                session,
                SourceSpan.unknown(),
                "An inline context statement has no parent execution context"
            )
        frame.contextFrames[original.id]?.let { return it }
        return try {
            session.arena.contextFrame(current, scope, SourceSpan.unknown())
        } catch (failure: CodeModelException) {
            expander.fail(
                session,
                failure.source,
                "An inline context statement cannot reconstruct its parent execution frame: ${failure.message}"
            )
        }
    }

    private fun seedContext(
        body: Block,
        contextId: ExecutionContextId,
        bodyScope: ScopeId,
        child: ExecutionContextFrame,
        frame: InlineCloneFrame
    ) {
        frame.contexts[contextId] = child.id
        frame.contextFrames[contextId] = child
        frame.scopes[(body as OwnedCode).metadata.scopeId] = bodyScope
    }

    private fun cloneExpression(
        session: ExpansionSession,
        expression: Expr<*>,
        scope: ScopeId,
        frame: InlineCloneFrame
    ): Expr<*> {
        val metadata = metadata(session, scope, frame)
        val type = expression.type()
        val node = (expression as ImmutableExpr<*>).node
        if (node is ExprNode.Read) return cloneRead(session, node.location, type, scope, frame)
        return session.arena.expr(
            metadata,
            type,
            CodeIrRewriter.rewriteExprNode(node, expression.source(), Transform(session, scope, frame))
        )
    }

    private fun cloneRead(
        session: ExpansionSession,
        location: NodeLocation,
        type: TypeRef<*>,
        scope: ScopeId,
        frame: InlineCloneFrame
    ): Expr<*> {
        return when (val binding = frame.symbols[location.root]) {
            is InlineSymbolBinding.Value -> {
                if (location.steps.isNotEmpty())
                    expander.fail(
                        session,
                        SourceSpan.unknown(),
                        "A compile-time inline value cannot carry a runtime location path"
                    )
                binding.expression
            }
            is InlineSymbolBinding.Reference, null -> session.arena.expr(
                metadata(session, scope, frame),
                type,
                ExprNode.Read(cloneLocation(location, frame))
            )
        }
    }

    private fun cloneRef(
        session: ExpansionSession,
        reference: Ref<*>,
        scope: ScopeId,
        frame: InlineCloneFrame
    ): Ref<*> {
        val metadata = metadata(session, scope, frame)
        return when (reference) {
            is ImmutableMinecraftScoreRef -> session.arena.scoreRef(
                metadata,
                reference.type(),
                cloneScoreTarget(session, reference.target, scope, frame),
                reference.objective
            )
            is ImmutableRef<*> -> session.arena.ref(metadata, reference.type(), cloneLocation(reference.location, frame))
            is ImmutableLocal<*> -> session.arena.ref(metadata, reference.type(), cloneLocation(reference.location, frame))
        }
    }

    private fun cloneMetadata(session: ExpansionSession, old: CodeMetadata, frame: InlineCloneFrame): CodeMetadata = session.arena.metadata(
        frame.scopes[old.scopeId] ?: old.scopeId,
        frame.origin,
        mappedContext(old.executionContextId, frame)
    )

    private fun cloneEntitySet(
        session: ExpansionSession,
        targets: EntitySet,
        scope: ScopeId,
        frame: InlineCloneFrame
    ): EntitySet {
        val descriptor = targets as? ImmutableEntitySet
            ?: expander.fail(session, targets.source(), "Unsupported inline entity collection")
        return session.arena.entitySet(metadata(session, scope, frame), descriptor.query)
    }

    private fun cloneEntity(
        session: ExpansionSession,
        entity: EntityHandle,
        scope: ScopeId,
        frame: InlineCloneFrame
    ): EntityHandle {
        val descriptor = entity as? ImmutableEntityHandle
            ?: expander.fail(session, entity.source(), "Unsupported inline entity handle")
        val metadata = cloneMetadata(session, descriptor.metadata, frame)
        val executor = frame.contexts[descriptor.executor] ?: descriptor.executor
        return ImmutableEntityHandle(metadata, executor)
    }

    private fun cloneScoreTarget(
        session: ExpansionSession,
        target: MinecraftScoreTarget,
        scope: ScopeId,
        frame: InlineCloneFrame
    ): MinecraftScoreTarget = when (target) {
        is MinecraftScoreTarget.Fixed -> target
        is MinecraftScoreTarget.Entity -> MinecraftScoreTarget.Entity(
            cloneEntity(session, target.entity, scope, frame)
        )
    }

    private fun clonePosition(
        session: ExpansionSession,
        position: PositionHandle,
        scope: ScopeId,
        frame: InlineCloneFrame
    ): PositionHandle {
        val descriptor = position as? ImmutablePositionHandle
            ?: expander.fail(session, position.source(), "Unsupported inline position handle")
        val metadata = cloneMetadata(session, descriptor.metadata, frame)
        val node = CodeIrRewriter.rewritePositionNode(descriptor.node, Transform(session, scope, frame)) {
            mappedContext(it, frame)
                ?: expander.fail(session, position.source(), "An inline current position lost its context")
        }
        return session.arena.position(metadata, node)
    }

    private fun cloneRotation(
        session: ExpansionSession,
        rotation: RotationHandle,
        scope: ScopeId,
        frame: InlineCloneFrame
    ): RotationHandle {
        val descriptor = rotation as? ImmutableRotationHandle
            ?: expander.fail(session, rotation.source(), "Unsupported inline rotation handle")
        val metadata = cloneMetadata(session, descriptor.metadata, frame)
        val node = CodeIrRewriter.rewriteRotationNode(descriptor.node, Transform(session, scope, frame)) {
            mappedContext(it, frame)
                ?: expander.fail(session, rotation.source(), "An inline current rotation lost its context")
        }
        return session.arena.rotation(metadata, node)
    }

    private fun cloneBlockHandle(
        session: ExpansionSession,
        block: BlockHandle,
        scope: ScopeId,
        frame: InlineCloneFrame
    ): BlockHandle {
        val descriptor = block as? ImmutableBlockHandle
            ?: expander.fail(session, block.source(), "Unsupported inline block handle")
        val metadata = cloneMetadata(session, descriptor.metadata, frame)
        return session.arena.blockHandle(metadata, clonePosition(session, descriptor.position, scope, frame))
    }

    private fun cloneCallback(
        session: ExpansionSession,
        callback: InlineFn<*>,
        parent: ScopeId,
        frame: InlineCloneFrame
    ): ImmutableInlineFn<*> {
        val descriptor = callback as? ImmutableInlineFn<*>
            ?: expander.fail(session, callback.source(), "Dynamic inline function values cannot be cloned")
        val target = descriptor.target as? InlineTarget.Body
            ?: expander.fail(
                session,
                callback.source(),
                "Static inline target '${descriptor.callbackId.declaration}' has no bound source body"
            )
        if (!cloning.add(descriptor.callbackId))
            expander.fail(
                session,
                callback.source(),
                "Recursive inline callback identity '${descriptor.callbackId.declaration}'"
            )
        try {
            val signature = descriptor.signature()
            if (target.parameters.size != signature.parameters().size)
                expander.fail(
                    session,
                    callback.source(),
                    "Nested inline callback parameters differ from its actual signature"
                )

            val scope = session.arena.childScope(parent)
            val bodyMetadata = metadata(session, scope, frame)
            // A nested callback descriptor is a value used at [parent]; its cloned body and
            // parameters live in the child scope, but the descriptor itself must remain visible
            // from the Insertion scope or a nested InlineCall fails lexical visibility.
            val descriptorMetadata = metadata(session, parent, frame)
            val parameters = target.parameters.mapIndexed { index, symbol ->
                val local = session.arena.local(
                    bodyMetadata,
                    signature.parameters()[index].type(),
                    "inlineCallbackParameter$index",
                    session.arena.freshSymbol()
                )
                frame.symbols[symbol] = InlineSymbolBinding.Reference(local)
                local.symbol
            }
            frame.scopes[(target.block as OwnedCode).metadata.scopeId] = scope
            val block = cloneBlock(session, target.block, scope, frame)
            val captureReferences = LinkedHashMap<SymbolId, Ref<*>>()
            target.captureReferences.forEach { (_, reference) ->
                // Capture capability belongs to the descriptor's use scope, not to the nested
                // body scope; otherwise the descriptor cannot carry it back to its InlineCall.
                val cloned = cloneRef(session, reference, parent, frame)
                captureReferences[referenceLocation(cloned).root] = cloned
            }
            val deferredCaptures = LinkedHashMap<SymbolId, Ref<*>>()
            target.deferredCaptures.forEach { (symbol, reference) ->
                // These keys are original source identities, not arena roots. The value is the
                // enclosing insertion's actual capability and must be remapped with the clone.
                deferredCaptures[symbol] = cloneRef(session, reference, parent, frame)
            }
            val returnRegion = region(target.returnRegion, frame)
            return session.arena.inline<Any?>(
                descriptorMetadata,
                signature,
                descriptor.callbackId,
                InlineTarget.Body(
                    parameters,
                    block,
                    returnRegion,
                    captureReferences,
                    target.deferred,
                    deferredCaptures
                )
            )
        } finally {
            cloning.remove(descriptor.callbackId)
        }
    }

    fun referenceLocation(reference: Ref<*>): NodeLocation =
        reference.symbolLocationOrNull() ?: error("An inline score reference has no symbol location")

    private fun cloneLocation(location: NodeLocation, frame: InlineCloneFrame): NodeLocation {
        val binding = frame.symbols[location.root]
        val base = when (binding) {
            is InlineSymbolBinding.Reference -> referenceLocation(binding.ref)
            is InlineSymbolBinding.Value -> throw IllegalStateException("A compile-time inline value has no location")
            null -> null
        }
        val steps = location.steps.map {
            when (it) {
                is LocationStep.CapturedIndex -> LocationStep.CapturedIndex(symbol(it.symbol, frame))
                is LocationStep.CapturedKey -> LocationStep.CapturedKey(symbol(it.symbol, frame))
                else -> it
            }
        }
        val prefix = if (base != null && location.capturedBase == null) base.steps else emptyList()
        val captured = location.capturedBase?.let { addresses(it, frame) } ?: base?.capturedBase
        return NodeLocation(
            base?.root ?: location.root,
            prefix + steps,
            mappedContext(base?.executionContextId ?: location.executionContextId, frame),
            location.writable && (base?.writable ?: true),
            captured
        )
    }

    private fun symbol(symbol: SymbolId, frame: InlineCloneFrame): SymbolId = when (val binding = frame.symbols[symbol]) {
        is InlineSymbolBinding.Reference -> {
            require(referenceLocation(binding.ref).steps.isEmpty()) { "A captured location component must be a root symbol" }
            referenceLocation(binding.ref).root
        }
        is InlineSymbolBinding.Value -> throw IllegalStateException("A compile-time inline value cannot be a location component")
        null -> symbol
    }

    private fun region(region: RegionId, frame: InlineCloneFrame): RegionId = frame.regions.getOrPut(region) { frame.arena.freshRegion() }

    private fun addresses(address: AddressId, frame: InlineCloneFrame): AddressId = frame.addresses.getOrPut(address) { frame.arena.freshAddress() }

}
