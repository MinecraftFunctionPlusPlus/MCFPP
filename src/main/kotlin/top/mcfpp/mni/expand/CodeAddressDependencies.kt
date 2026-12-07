package top.mcfpp.mni.expand

import top.mcfpp.mni.api.*
import java.util.IdentityHashMap

/** Determines which nodes declare or depend on a captured address or context. */
internal class CodeAddressDependencies {
    private val addressDependencies = IdentityHashMap<Code, Boolean>()

    /** A subtree declaring addresses or execution contexts cannot be shared as an ordinary free value. */
    fun hasAddress(code: Code): Boolean = addressDependencies[code] ?: when (code) {
        is ImmutableExpr<*> -> when (val n = code.node) {
            is ExprNode.Read -> n.location.capturedBase != null
            is ExprNode.ScoreRead -> (n.target as? MinecraftScoreTarget.Entity)?.let { hasAddress(it.entity) } == true
            is ExprNode.BlockMatches -> hasAddress(n.block)
            is ExprNode.Literal -> false
            is ExprNode.Unary -> hasAddress(n.operand)
            is ExprNode.Binary -> hasAddress(n.left) || hasAddress(n.right)
            is ExprNode.Convert -> hasAddress(n.value)
            is ExprNode.Field -> hasAddress(n.receiver)
            is ExprNode.Index -> hasAddress(n.receiver) || hasAddress(n.index)
            is ExprNode.Call -> n.receiver?.let(::hasAddress) == true || n.arguments.any { hasAddress(it.payload.code) }
            is ExprNode.MacroCall -> n.arguments.any { hasAddress(it.payload.code) }
            is ExprNode.ExprBlock -> hasAddress(n.block)
            is ExprNode.InlineCall -> hasAddress(n.callback) || n.arguments.any { hasAddress(it.payload.code) }
        }
        is ImmutableStmt -> when (val n = code.node) {
            is StmtNode.CaptureAddress -> true
            is StmtNode.ExecuteAs, is StmtNode.At, is StmtNode.Rotated -> true
            is StmtNode.LocalDecl -> hasAddress(n.initialValue)
            is StmtNode.Assign -> hasAddress(n.destination) || hasAddress(n.expression)
            is StmtNode.Eval -> hasAddress(n.expression)
            is StmtNode.If -> hasAddress(n.condition) || hasAddress(n.thenBlock) || n.elseBlock?.let(::hasAddress) == true
            is StmtNode.While -> hasAddress(n.condition) || hasAddress(n.body)
            is StmtNode.ForEachList -> hasAddress(n.head) || hasAddress(n.body)
            is StmtNode.ScopeBlock -> hasAddress(n.block)
            is StmtNode.CallbackReturn -> n.value?.let(::hasAddress) == true
            is StmtNode.Yield -> hasAddress(n.value)
            is StmtNode.Break, is StmtNode.Continue -> false
        }
        is ImmutableBlock -> code.statements().any(::hasAddress)
        is ImmutableValue<*> -> hasAddress(code.expr())
        is ImmutableConst<*> -> hasAddress(code.expr())
        is ImmutableRef<*> -> code.location.capturedBase != null
        is ImmutableLocal<*> -> false
        is ImmutableMinecraftScoreRef -> (code.target as? MinecraftScoreTarget.Entity)?.let { hasAddress(it.entity) } == true
        is ImmutableEntitySet, is ImmutableEntityHandle -> false
        is ImmutablePositionHandle -> when (val n = code.node) {
            is PositionNode.Absolute, is PositionNode.Current -> false
            is PositionNode.Entity -> hasAddress(n.entity)
            is PositionNode.Offset -> hasAddress(n.base)
            is PositionNode.LocalOffset -> hasAddress(n.base) || hasAddress(n.rotation)
        }
        is ImmutableRotationHandle -> (code.node as? RotationNode.Entity)?.let { hasAddress(it.entity) } == true
        is ImmutableBlockHandle -> hasAddress(code.position)
        is ImmutableInlineFn<*> -> (code.target as? InlineTarget.Body)?.let { body ->
            hasAddress(body.block) ||
                body.captureReferences.values.any { hasAddress(it) } ||
                body.deferredCaptures.values.any { hasAddress(it) }
        } == true
    }.also { addressDependencies[code] = it }
}
