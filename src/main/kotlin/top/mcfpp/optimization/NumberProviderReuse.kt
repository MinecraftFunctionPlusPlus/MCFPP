package top.mcfpp.optimization

import java.util.IdentityHashMap
import top.mcfpp.analysis.ProviderNode
import top.mcfpp.analysis.ProviderOp

/** Estimates the cost of expanding a provider graph and shares repeated unrestricted subexpressions. */
internal class NumberProviderReuse(private val costs: CommandCostModel) {
    data class Outputs(val results: List<ProviderNode>, val stored: List<ProviderNode> = emptyList())
    private val nodeCost = costs.command.takeIf { it > 0.0 } ?: 1.0

    fun fits(expression: ProviderNode): Boolean {
        if (expression.depth > ProviderNode.MAX_DEPTH) return false
        val seen = IdentityHashMap<ProviderNode, Boolean>()
        var operations = 0
        fun visit(node: ProviderNode) {
            if (seen.put(node, true) != null) return
            if (node !is ProviderNode.Literal && node !is ProviderNode.Input) operations++
            node.children.forEach(::visit)
        }
        visit(expression)
        // Compare duplicated expansion with the alternative of storing the graph's operations.
        val expanded = (expression.size - seen.size) * nodeCost
        return expanded <= operations * costs.storage
    }

    /** A shared slot is profitable only across eager uses and must preserve the computed float. */
    fun shareOutputs(expressions: List<ProviderNode>, firstSlot: Int): Outputs {
        if (expressions.isEmpty() || expressions.any { it.depth > ProviderNode.MAX_DEPTH } ||
            expressions.sumOf { it.size } > 4096) return Outputs(expressions)
        var results = expressions
        val stored = arrayListOf<ProviderNode>()
        while (true) {
            val uses = linkedMapOf<ProviderNode.Operation, Int>()
            fun count(node: ProviderNode, into: MutableMap<ProviderNode.Operation, Int>) {
                when (node) {
                    is ProviderNode.Operation -> if (node.op.eagerFloat) {
                        into.merge(node, 1, Int::plus)
                        node.operands.forEach { count(it, into) }
                    }
                    is ProviderNode.Conditional -> intersectArms(listOf(node.onTrue, node.onFalse), into, ::count)
                    is ProviderNode.Dispatcher -> intersectArms(node.cases.map { it.second } + node.default, into, ::count)
                    else -> Unit
                }
            }
            results.forEach { count(it, uses) }
            val candidate = uses.entries.asSequence().filter { (node, count) ->
                count > 1 && fits(node) && ((node.size - 1) * count - node.size) * nodeCost > costs.storage
            }.sortedByDescending { (node, count) -> (node.size - 1) * count - node.size }
                .firstOrNull { (node, _) -> unrestricted(node) }?.key ?: break
            val slot = ProviderNode.Input(firstSlot + stored.size)
            fun replace(node: ProviderNode): ProviderNode = when {
                node == candidate -> slot
                node is ProviderNode.Conditional -> node.copy(onTrue = replace(node.onTrue), onFalse = replace(node.onFalse))
                node is ProviderNode.Dispatcher -> node.copy(
                    cases = node.cases.map { (c, v) -> c to replace(v) },
                    default = replace(node.default),
                )
                node is ProviderNode.Operation && node.op.eagerFloat -> node.copy(operands = node.operands.map(::replace))
                else -> node
            }
            results = results.map(::replace)
            stored += candidate
        }
        return Outputs(results, stored)
    }

    private fun intersectArms(
        arms: List<ProviderNode>,
        into: MutableMap<ProviderNode.Operation, Int>,
        count: (ProviderNode, MutableMap<ProviderNode.Operation, Int>) -> Unit,
    ) {
        val common = linkedMapOf<ProviderNode.Operation, Int>()
        count(arms.first(), common)
        for (arm in arms.drop(1)) {
            val frequencies = hashMapOf<ProviderNode.Operation, Int>()
            count(arm, frequencies)
            common.entries.removeIf { (candidate, _) -> candidate !in frequencies }
            common.replaceAll { candidate, frequency -> minOf(frequency, frequencies.getValue(candidate)) }
        }
        common.forEach { (candidate, frequency) -> into.merge(candidate, frequency, Int::plus) }
    }

    private fun unrestricted(node: ProviderNode, depth: Int = 0): Boolean {
        if (depth > 64) return false
        return when (node) {
            is ProviderNode.Input -> true
            is ProviderNode.Literal -> node.isFinite
            is ProviderNode.ValueCheck -> unrestricted(node.value, depth + 1) && unrestricted(node.bound, depth + 1)
            is ProviderNode.Conditional -> unrestricted(node.condition, depth + 1) &&
                unrestricted(node.onTrue, depth + 1) && unrestricted(node.onFalse, depth + 1)
            is ProviderNode.Dispatcher -> node.cases.all { (condition, value) ->
                unrestricted(condition, depth + 1) && unrestricted(value, depth + 1)
            } && unrestricted(node.default, depth + 1)
            is ProviderNode.Operation -> when (node.op) {
                ProviderOp.ADD, ProviderOp.SUB, ProviderOp.MUL, ProviderOp.NEGATE, ProviderOp.ABS,
                ProviderOp.SIN, ProviderOp.COS, ProviderOp.LENGTH, ProviderOp.MIN, ProviderOp.MAX,
                ProviderOp.FROM_INT, ProviderOp.CEIL, ProviderOp.FLOOR, ProviderOp.ROUND, ProviderOp.TRUNCATE,
                ProviderOp.INVERTED, ProviderOp.ALL_OF, ProviderOp.ANY_OF ->
                    node.operands.all { unrestricted(it, depth + 1) }
                ProviderOp.DIV, ProviderOp.MOD, ProviderOp.FLOOR_DIV, ProviderOp.FLOOR_MOD ->
                    unrestricted(node.operands[0], depth + 1) && isNonZeroFiniteLiteral(node.operands[1])
                ProviderOp.SQRT -> isNonNegativeFiniteLiteral(node.operands[0])
                ProviderOp.POW -> unrestricted(node.operands[0], depth + 1) &&
                    unrestricted(node.operands[1], depth + 1) &&
                    (isNonZeroFiniteLiteral(node.operands[0]) || isNonZeroFiniteLiteral(node.operands[1]))
                ProviderOp.FROM_FLOAT -> false
            }
        }
    }

    private fun isNonZeroFiniteLiteral(node: ProviderNode): Boolean =
        node is ProviderNode.Literal && node.isFinite && !node.isZero

    private fun isNonNegativeFiniteLiteral(node: ProviderNode): Boolean =
        node is ProviderNode.Literal && node.isFinite && node.asFloat >= 0f
}
