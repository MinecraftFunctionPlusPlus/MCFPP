package top.mcfpp.mni.expand

import top.mcfpp.mni.api.*

/** Shared structural traversal and node rewriting for MNI IR cloners and importers. */
internal interface CodeIrNodeTransform {
    fun block(node: Block): Block
    fun expr(node: Expr<*>): Expr<*>
    fun ref(node: Ref<*>): Ref<*>
    fun constant(node: Const<*>): Const<*>
    fun callback(node: InlineFn<*>): InlineFn<*>
    fun entityHandle(node: EntityHandle): EntityHandle
    fun positionHandle(node: PositionHandle): PositionHandle
    fun rotationHandle(node: RotationHandle): RotationHandle
    fun blockHandle(node: BlockHandle): BlockHandle
    fun region(node: RegionId): RegionId
    fun address(node: AddressId, source: SourceSpan): AddressId
    fun location(node: NodeLocation, source: SourceSpan): NodeLocation
}

internal object CodeIrRewriter {
    fun rewriteExprNode(node: ExprNode, source: SourceSpan, transform: CodeIrNodeTransform): ExprNode = when (node) {
        is ExprNode.Literal -> node
        is ExprNode.Read -> ExprNode.Read(transform.location(node.location, source))
        is ExprNode.ScoreRead -> ExprNode.ScoreRead(rewriteScoreTarget(node.target, transform), node.objective)
        is ExprNode.BlockMatches -> ExprNode.BlockMatches(transform.blockHandle(node.block), node.predicate)
        is ExprNode.Unary -> ExprNode.Unary(node.operator, transform.expr(node.operand))
        is ExprNode.Binary -> ExprNode.Binary(node.operator, transform.expr(node.left), transform.expr(node.right))
        is ExprNode.Convert -> ExprNode.Convert(transform.expr(node.value), node.target, node.kind)
        is ExprNode.Field -> ExprNode.Field(transform.expr(node.receiver), node.field)
        is ExprNode.Index -> ExprNode.Index(transform.expr(node.receiver), transform.expr(node.index))
        is ExprNode.Call -> ExprNode.Call(
            node.function,
            node.arguments.map { CallArgument(rewriteArgumentPayload(it.payload, transform)) },
            node.readonlyArguments,
            node.receiver?.let(transform::ref)
        )
        is ExprNode.MacroCall -> ExprNode.MacroCall(
            node.function,
            node.arguments.map { CallArgument(rewriteArgumentPayload(it.payload, transform)) },
            node.receiver?.let(transform::ref)
        )
        is ExprNode.ExprBlock -> ExprNode.ExprBlock(
            transform.block(node.block),
            node.resultType,
            transform.region(node.region)
        )
        is ExprNode.InlineCall -> ExprNode.InlineCall(
            transform.callback(node.callback),
            node.arguments.map { InlineArgument(rewriteArgumentPayload(it.payload, transform)) }
        )
    }

    fun rewriteStandardStmtNode(node: StmtNode, source: SourceSpan, transform: CodeIrNodeTransform): StmtNode = when (node) {
        is StmtNode.Assign -> StmtNode.Assign(transform.ref(node.destination), transform.expr(node.expression))
        is StmtNode.Eval -> StmtNode.Eval(transform.expr(node.expression))
        is StmtNode.If -> StmtNode.If(
            transform.expr(node.condition),
            transform.block(node.thenBlock),
            node.elseBlock?.let(transform::block)
        )
        is StmtNode.While -> StmtNode.While(
            transform.expr(node.condition),
            transform.block(node.body),
            transform.region(node.region)
        )
        is StmtNode.ForEachList -> StmtNode.ForEachList(transform.ref(node.head), transform.block(node.body))
        is StmtNode.ScopeBlock -> StmtNode.ScopeBlock(transform.block(node.block))
        is StmtNode.CallbackReturn -> StmtNode.CallbackReturn(
            transform.region(node.region),
            node.value?.let(transform::expr)
        )
        is StmtNode.Yield -> StmtNode.Yield(transform.region(node.region), transform.expr(node.value))
        is StmtNode.Break -> StmtNode.Break(transform.region(node.region))
        is StmtNode.Continue -> StmtNode.Continue(transform.region(node.region))
        is StmtNode.CaptureAddress -> StmtNode.CaptureAddress(
            transform.address(node.address, source),
            transform.location(node.location, source),
            node.type
        )
        is StmtNode.LocalDecl, is StmtNode.ExecuteAs, is StmtNode.At, is StmtNode.Rotated ->
            error("Statement node ${node::class.simpleName} requires caller-specific handling")
    }

    fun rewriteArgumentPayload(payload: ArgumentPayload, transform: CodeIrNodeTransform): ArgumentPayload = when (payload) {
        is ArgumentPayload.Value -> ArgumentPayload.Value(transform.expr(payload.expression))
        is ArgumentPayload.Reference -> ArgumentPayload.Reference(transform.ref(payload.reference))
        is ArgumentPayload.Constant -> ArgumentPayload.Constant(transform.constant(payload.constant))
        is ArgumentPayload.Inline -> ArgumentPayload.Inline(transform.callback(payload.callback))
    }

    fun rewriteScoreTarget(target: MinecraftScoreTarget, transform: CodeIrNodeTransform): MinecraftScoreTarget = when (target) {
        is MinecraftScoreTarget.Fixed -> target
        is MinecraftScoreTarget.Entity -> MinecraftScoreTarget.Entity(transform.entityHandle(target.entity))
    }

    fun rewritePositionNode(
        node: PositionNode,
        transform: CodeIrNodeTransform,
        mapContext: (ExecutionContextId) -> ExecutionContextId,
    ): PositionNode = when (node) {
        is PositionNode.Absolute -> node
        is PositionNode.Current -> PositionNode.Current(mapContext(node.context))
        is PositionNode.Entity -> PositionNode.Entity(transform.entityHandle(node.entity))
        is PositionNode.Offset -> PositionNode.Offset(transform.positionHandle(node.base), node.x, node.y, node.z)
        is PositionNode.LocalOffset -> PositionNode.LocalOffset(
            transform.positionHandle(node.base),
            transform.rotationHandle(node.rotation),
            node.left,
            node.up,
            node.forward
        )
    }

    fun rewriteRotationNode(
        node: RotationNode,
        transform: CodeIrNodeTransform,
        mapContext: (ExecutionContextId) -> ExecutionContextId,
    ): RotationNode = when (node) {
        is RotationNode.Absolute -> node
        is RotationNode.Current -> RotationNode.Current(mapContext(node.context))
        is RotationNode.Entity -> RotationNode.Entity(transform.entityHandle(node.entity))
    }

    fun visitChildren(code: Code, visit: (Code) -> Unit) {
        when (code) {
            is ImmutableExpr<*> -> when (val n = code.node) {
                is ExprNode.Unary -> visit(n.operand)
                is ExprNode.Binary -> { visit(n.left); visit(n.right) }
                is ExprNode.Convert -> visit(n.value)
                is ExprNode.Field -> visit(n.receiver)
                is ExprNode.Index -> { visit(n.receiver); visit(n.index) }
                is ExprNode.Call -> {
                    n.receiver?.let(visit)
                    n.arguments.forEach { visit(it.payload.code) }
                }
                is ExprNode.MacroCall -> n.arguments.forEach { visit(it.payload.code) }
                is ExprNode.ExprBlock -> visit(n.block)
                is ExprNode.InlineCall -> {
                    visit(n.callback)
                    n.arguments.forEach { visit(it.payload.code) }
                }
                is ExprNode.ScoreRead -> (n.target as? MinecraftScoreTarget.Entity)?.let { visit(it.entity) }
                is ExprNode.BlockMatches -> visit(n.block)
                is ExprNode.Literal, is ExprNode.Read -> Unit
            }
            is ImmutableStmt -> when (val n = code.node) {
                is StmtNode.ExecuteAs -> { visit(n.targets); visit(n.self); visit(n.body) }
                is StmtNode.At -> { visit(n.position); visit(n.body) }
                is StmtNode.Rotated -> { visit(n.rotation); visit(n.body) }
                is StmtNode.LocalDecl -> { visit(n.local); visit(n.initialValue) }
                is StmtNode.Assign -> { visit(n.destination); visit(n.expression) }
                is StmtNode.Eval -> visit(n.expression)
                is StmtNode.If -> { visit(n.condition); visit(n.thenBlock); n.elseBlock?.let(visit) }
                is StmtNode.While -> { visit(n.condition); visit(n.body) }
                is StmtNode.ForEachList -> { visit(n.head); visit(n.body) }
                is StmtNode.ScopeBlock -> visit(n.block)
                is StmtNode.CallbackReturn -> n.value?.let(visit)
                is StmtNode.Yield -> visit(n.value)
                is StmtNode.CaptureAddress, is StmtNode.Break, is StmtNode.Continue -> Unit
            }
            is ImmutableBlock -> code.statements().forEach(visit)
            is ImmutableValue<*> -> visit(code.expr())
            is ImmutableConst<*> -> visit(code.expr())
            is ImmutablePositionHandle -> when (val n = code.node) {
                is PositionNode.Absolute, is PositionNode.Current -> Unit
                is PositionNode.Entity -> visit(n.entity)
                is PositionNode.Offset -> visit(n.base)
                is PositionNode.LocalOffset -> { visit(n.base); visit(n.rotation) }
            }
            is ImmutableRotationHandle -> (code.node as? RotationNode.Entity)?.let { visit(it.entity) }
            is ImmutableBlockHandle -> visit(code.position)
            else -> Unit
        }
    }
}
