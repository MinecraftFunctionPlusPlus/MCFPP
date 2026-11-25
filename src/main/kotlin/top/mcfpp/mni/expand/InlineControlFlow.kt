package top.mcfpp.mni.expand

import top.mcfpp.mni.api.*

internal fun normalExit(block: Block): Boolean = block.statements().all { normalExit(it as ImmutableStmt) }

private fun normalExit(statement: ImmutableStmt): Boolean = when (val node = statement.node) {
    is StmtNode.Break, is StmtNode.Continue, is StmtNode.Yield, is StmtNode.CallbackReturn -> false
    is StmtNode.If -> normalExit(node.thenBlock) || (node.elseBlock?.let(::normalExit) ?: true)
    is StmtNode.ScopeBlock -> normalExit(node.block)
    is StmtNode.While -> {
        val condition = (node.condition as? ImmutableExpr<*>)?.node
        if (condition is ExprNode.Literal && condition.value == ConstantValue.Bool(true))
            containsBreak(node.body, node.region)
        else true
    }
    else -> true
}

private fun containsBreak(block: Block, region: RegionId): Boolean = block.statements().any { statement ->
    when (val node = (statement as ImmutableStmt).node) {
        is StmtNode.Break -> node.region == region
        is StmtNode.If -> containsBreak(node.thenBlock, region) ||
            (node.elseBlock?.let { containsBreak(it, region) } ?: false)
        is StmtNode.ScopeBlock -> containsBreak(node.block, region)
        is StmtNode.ForEachList -> containsBreak(node.body, region)
        else -> false
    }
}
