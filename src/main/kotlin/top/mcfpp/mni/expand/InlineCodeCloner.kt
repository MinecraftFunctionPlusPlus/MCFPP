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
            is StmtNode.Assign -> session.arena.stmt(
                metadata,
                StmtNode.Assign(
                    cloneRef(session, node.destination, scope, frame),
                    cloneExpression(session, node.expression, scope, frame)
                )
            )
            is StmtNode.Eval -> session.arena.stmt(
                metadata,
                StmtNode.Eval(cloneExpression(session, node.expression, scope, frame))
            )
            is StmtNode.If -> session.arena.stmt(
                metadata,
                StmtNode.If(
                    cloneExpression(session, node.condition, scope, frame),
                    cloneBlock(session, node.thenBlock, scope, frame),
                    node.elseBlock?.let { cloneBlock(session, it, scope, frame) }
                )
            )
            is StmtNode.While -> session.arena.stmt(
                metadata,
                StmtNode.While(
                    cloneExpression(session, node.condition, scope, frame),
                    cloneBlock(session, node.body, scope, frame),
                    region(node.region, frame)
                )
            )
            is StmtNode.ForEachList -> session.arena.stmt(metadata,
                StmtNode.ForEachList(cloneRef(session, node.head, scope, frame), cloneBlock(session, node.body, scope, frame)))
            is StmtNode.ScopeBlock -> session.arena.stmt(
                metadata,
                StmtNode.ScopeBlock(cloneBlock(session, node.block, scope, frame))
            )
            is StmtNode.Yield -> session.arena.stmt(
                metadata,
                StmtNode.Yield(region(node.region, frame), cloneExpression(session, node.value, scope, frame))
            )
            is StmtNode.CallbackReturn -> {
                if (node.region == frame.transformReturn) {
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
                } else session.arena.stmt(
                    metadata,
                    StmtNode.CallbackReturn(
                        region(node.region, frame),
                        node.value?.let { cloneExpression(session, it, scope, frame) }
                    )
                )
            }
            is StmtNode.Break -> session.arena.stmt(metadata, StmtNode.Break(region(node.region, frame)))
            is StmtNode.Continue -> session.arena.stmt(metadata, StmtNode.Continue(region(node.region, frame)))
            is StmtNode.CaptureAddress -> session.arena.stmt(
                metadata,
                StmtNode.CaptureAddress(
                    addresses(node.address, frame),
                    cloneLocation(node.location, frame),
                    node.type
                )
            )
            is StmtNode.ExecuteAs -> cloneExecuteAs(session, node, scope, frame, metadata)
            is StmtNode.At -> cloneAt(session, node, scope, frame, metadata)
            is StmtNode.Rotated -> cloneRotated(session, node, scope, frame, metadata)
        }
    }

    /**
     * Context statements allocate a fresh body scope and a fresh execution-context child, exactly
     * like a source insertion. Cloning keeps the handle graph inside the callback body; it never
     * copies the descriptor's context IDs or lets a self/position escape the cloned scope.
     */
    private fun cloneExecuteAs(
        session: ExpansionSession,
        node: StmtNode.ExecuteAs,
        scope: ScopeId,
        frame: InlineCloneFrame,
        statementMetadata: CodeMetadata
    ): ImmutableStmt {
        val parent = currentContextFrame(session, scope, frame, node.parentContext)
        val bodyScope = session.arena.childScope(scope)
        val child = session.arena.executorContext(parent, bodyScope)
        val targets = cloneEntitySet(session, node.targets, scope, frame)
        seedContext(session, node, bodyScope, child, frame)
        val previous = frame.context
        val body = try {
            frame.context = child.id
            cloneBlock(session, node.body, scope, frame)
        } finally {
            frame.context = previous
        }
        val childMetadata = session.arena.metadata(bodyScope, frame.origin, child.id)
        val self = ImmutableEntityHandle(childMetadata, child.executor)
        return session.arena.stmt(
            statementMetadata,
            StmtNode.ExecuteAs(targets, self, body, parent, child)
        )
    }

    private fun cloneAt(
        session: ExpansionSession,
        node: StmtNode.At,
        scope: ScopeId,
        frame: InlineCloneFrame,
        statementMetadata: CodeMetadata
    ): ImmutableStmt {
        val parent = currentContextFrame(session, scope, frame, node.parentContext)
        val position = clonePosition(session, node.position, scope, frame)
        val bodyScope = session.arena.childScope(scope)
        val child = session.arena.positionContext(parent, bodyScope)
        seedContext(session, node, bodyScope, child, frame)
        val previous = frame.context
        val body = try {
            frame.context = child.id
            cloneBlock(session, node.body, scope, frame)
        } finally {
            frame.context = previous
        }
        return session.arena.stmt(statementMetadata, StmtNode.At(position, body, parent, child))
    }

    private fun cloneRotated(
        session: ExpansionSession,
        node: StmtNode.Rotated,
        scope: ScopeId,
        frame: InlineCloneFrame,
        statementMetadata: CodeMetadata
    ): ImmutableStmt {
        val parent = currentContextFrame(session, scope, frame, node.parentContext)
        val rotation = cloneRotation(session, node.rotation, scope, frame)
        val bodyScope = session.arena.childScope(scope)
        val child = session.arena.rotationContext(parent, bodyScope)
        seedContext(session, node, bodyScope, child, frame)
        val previous = frame.context
        val body = try {
            frame.context = child.id
            cloneBlock(session, node.body, scope, frame)
        } finally {
            frame.context = previous
        }
        return session.arena.stmt(statementMetadata, StmtNode.Rotated(rotation, body, parent, child))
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
        session: ExpansionSession,
        node: Any,
        bodyScope: ScopeId,
        child: ExecutionContextFrame,
        frame: InlineCloneFrame
    ) {
        val body = when (node) {
            is StmtNode.ExecuteAs -> node.body
            is StmtNode.At -> node.body
            is StmtNode.Rotated -> node.body
            else -> throw IllegalStateException("Not an execution-context statement")
        }
        frame.contexts[
            when (node) {
                is StmtNode.ExecuteAs -> node.context.id
                is StmtNode.At -> node.context.id
                is StmtNode.Rotated -> node.context.id
                else -> throw IllegalStateException("Not an execution-context statement")
            }
        ] = child.id
        frame.contextFrames[
            when (node) {
                is StmtNode.ExecuteAs -> node.context.id
                is StmtNode.At -> node.context.id
                is StmtNode.Rotated -> node.context.id
                else -> throw IllegalStateException("Not an execution-context statement")
            }
        ] = child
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
        return when (val node = (expression as ImmutableExpr<*>).node) {
            is ExprNode.Literal -> session.arena.expr(metadata, type, ExprNode.Literal(node.value))
            is ExprNode.Read -> cloneRead(session, node.location, type, scope, frame)
            is ExprNode.ScoreRead -> session.arena.expr(
                metadata,
                type,
                ExprNode.ScoreRead(cloneScoreTarget(session, node.target, scope, frame), node.objective)
            )
            is ExprNode.BlockMatches -> session.arena.expr(
                metadata,
                type,
                ExprNode.BlockMatches(cloneBlockHandle(session, node.block, scope, frame), node.predicate)
            )
            is ExprNode.Unary -> session.arena.expr(
                metadata,
                type,
                ExprNode.Unary(node.operator, cloneExpression(session, node.operand, scope, frame))
            )
            is ExprNode.Binary -> session.arena.expr(
                metadata,
                type,
                ExprNode.Binary(
                    node.operator,
                    cloneExpression(session, node.left, scope, frame),
                    cloneExpression(session, node.right, scope, frame)
                )
            )
            is ExprNode.Convert -> session.arena.expr(
                metadata,
                type,
                ExprNode.Convert(
                    cloneExpression(session, node.value, scope, frame),
                    node.target,
                    node.kind
                )
            )
            is ExprNode.Field -> session.arena.expr(
                metadata,
                type,
                ExprNode.Field(
                    cloneExpression(session, node.receiver, scope, frame),
                    node.field
                )
            )
            is ExprNode.Index -> session.arena.expr(
                metadata,
                type,
                ExprNode.Index(
                    cloneExpression(session, node.receiver, scope, frame),
                    cloneExpression(session, node.index, scope, frame)
                )
            )
            is ExprNode.Call -> session.arena.expr(
                metadata,
                type,
                ExprNode.Call(
                    node.function,
                    node.arguments.map { cloneArgument(session, it, scope, frame) },
                    node.readonlyArguments.map { TypedConstant(it.type, it.value, it.source) },
                    node.receiver?.let { cloneRef(session, it, scope, frame) }
                )
            )
            is ExprNode.MacroCall -> session.arena.expr(
                metadata,
                type,
                ExprNode.MacroCall(
                    node.function,
                    node.arguments.map { cloneArgument(session, it, scope, frame) }, node.receiver?.let { cloneRef(session, it, scope, frame) }
                )
            )
            is ExprNode.ExprBlock -> {
                val target = region(node.region, frame)
                session.arena.expr(
                    metadata,
                    type,
                    ExprNode.ExprBlock(
                        cloneBlock(session, node.block, scope, frame),
                        node.resultType,
                        target
                    )
                )
            }
            is ExprNode.InlineCall -> session.arena.expr(
                metadata,
                type,
                ExprNode.InlineCall(
                    cloneCallback(session, node.callback, scope, frame),
                    node.arguments.map { InlineArgument(cloneArgumentPayload(session, it.payload, scope, frame)) }
                )
            )
        }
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

    private fun cloneArgument(
        session: ExpansionSession,
        argument: CallArgument,
        scope: ScopeId,
        frame: InlineCloneFrame
    ): CallArgument = CallArgument(cloneArgumentPayload(session, argument.payload, scope, frame))

    private fun cloneArgumentPayload(
        session: ExpansionSession,
        payload: ArgumentPayload,
        scope: ScopeId,
        frame: InlineCloneFrame
    ): ArgumentPayload = when (payload) {
        is ArgumentPayload.Value -> ArgumentPayload.Value(cloneExpression(session, payload.expression, scope, frame))
        is ArgumentPayload.Reference -> ArgumentPayload.Reference(cloneRef(session, payload.reference, scope, frame))
        is ArgumentPayload.Constant -> ArgumentPayload.Constant(
            session.arena.constant(cloneExpression(session, payload.constant.expr(), scope, frame), payload.constant.value())
        )
        is ArgumentPayload.Inline -> ArgumentPayload.Inline(cloneCallback(session, payload.callback, scope, frame))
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
        val node = when (val node = descriptor.node) {
            is PositionNode.Absolute -> node
            is PositionNode.Current -> PositionNode.Current(
                mappedContext(node.context, frame)
                    ?: expander.fail(session, position.source(), "An inline current position lost its context")
            )
            is PositionNode.Entity -> PositionNode.Entity(cloneEntity(session, node.entity, scope, frame))
            is PositionNode.Offset -> PositionNode.Offset(
                clonePosition(session, node.base, scope, frame),
                node.x,
                node.y,
                node.z
            )
            is PositionNode.LocalOffset -> PositionNode.LocalOffset(
                clonePosition(session, node.base, scope, frame),
                cloneRotation(session, node.rotation, scope, frame),
                node.left,
                node.up,
                node.forward
            )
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
        val node = when (val node = descriptor.node) {
            is RotationNode.Absolute -> node
            is RotationNode.Current -> RotationNode.Current(
                mappedContext(node.context, frame)
                    ?: expander.fail(session, rotation.source(), "An inline current rotation lost its context")
            )
            is RotationNode.Entity -> RotationNode.Entity(cloneEntity(session, node.entity, scope, frame))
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
    private fun root(symbol: SymbolId, frame: InlineCloneFrame): SymbolId = when (val binding = frame.symbols[symbol]) {
        is InlineSymbolBinding.Reference -> referenceLocation(binding.ref).root
        is InlineSymbolBinding.Value -> throw IllegalStateException("A compile-time inline value cannot be captured as a location")
        null -> symbol
    }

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
