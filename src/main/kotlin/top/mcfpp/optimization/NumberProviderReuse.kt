package top.mcfpp.optimization

import java.util.IdentityHashMap
import top.mcfpp.analysis.PrimitiveTypes.float
import top.mcfpp.analysis.ProviderNode
import top.mcfpp.command.FloatProviders
import top.mcfpp.optimization.mir.MirFloatProviderDomain
import top.mcfpp.optimization.mir.MirJsonInspectors

/** Estimates the cost of expanding a provider graph and shares calls made by both return paths. */
internal class NumberProviderReuse(private val costs: CommandCostModel) {
    data class Call(val body: NumberProviderBodies.Template, val arguments: List<ProviderNode>)
    data class Plan(val result: ProviderNode, val stored: List<ProviderNode> = emptyList())
    data class Outputs(val results: List<ProviderNode>, val stored: List<ProviderNode> = emptyList())
    private val nodeCost = costs.command.takeIf { it > 0.0 } ?: 1.0

    fun fits(expression: ProviderNode): Boolean {
        if (expression.depth > ProviderNode.MAX_DEPTH) return false
        val seen = IdentityHashMap<ProviderNode, Boolean>()
        var operations = 0
        fun visit(node: ProviderNode) {
            if (seen.put(node, true) != null || node !is ProviderNode.Operation) return
            operations++
            node.operands.forEach(::visit)
        }
        visit(expression)
        // Compare duplicated expansion with the alternative of storing the graph's operations.
        val expanded = (expression.size - seen.size) * nodeCost
        return expanded <= operations * costs.storage
    }

    /** A shared slot is profitable only across eager uses and must preserve the computed float. */
    fun shareOutputs(expressions: List<ProviderNode>, firstSlot: Int): Outputs {
        if (expressions.size < 2 || expressions.any { it.depth > ProviderNode.MAX_DEPTH } ||
            expressions.sumOf { it.size } > 4096) return Outputs(expressions)
        var results = expressions
        val stored = arrayListOf<ProviderNode>()
        while (true) {
            val uses = linkedMapOf<ProviderNode.Operation, Int>()
            fun count(node: ProviderNode, into: MutableMap<ProviderNode.Operation, Int>) {
                if (node !is ProviderNode.Operation) return
                if (node.name in eagerFloatOperations) {
                    into.merge(node, 1, Int::plus)
                    node.operands.forEach { count(it, into) }
                } else if (node.name in lazyChoices) {
                    val arms = node.operands.filterIndexed { index, _ -> index % 2 != 0 || index == node.operands.lastIndex }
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
            }
            results.forEach { count(it, uses) }
            val candidate = uses.entries.asSequence().filter { (node, count) ->
                count > 1 && fits(node) && ((node.size - 1) * count - node.size) * nodeCost > costs.storage
            }.sortedByDescending { (node, count) -> (node.size - 1) * count - node.size }
                .firstOrNull { (node, _) ->
                    val expression = FloatProviders.render(node) { "{type:\"minecraft:storage\"}" }
                    MirFloatProviderDomain.unrestricted(MirJsonInspectors.parse(expression))
                }?.key ?: break
            val slot = ProviderNode.Input(firstSlot + stored.size)
            fun replace(node: ProviderNode): ProviderNode = when {
                node == candidate -> slot
                node is ProviderNode.Operation && node.name in lazyChoices -> node.copy(operands = node.operands.mapIndexed { index, operand ->
                    if (index % 2 != 0 || index == node.operands.lastIndex) replace(operand) else operand
                })
                node is ProviderNode.Operation && node.name in eagerFloatOperations -> node.copy(operands = node.operands.map(::replace))
                else -> node
            }
            results = results.map(::replace)
            stored += candidate
        }
        return Outputs(results, stored)
    }

    fun shareCalls(
        original: ProviderNode, test: ProviderNode, yes: ProviderNode, no: ProviderNode,
        calls: IdentityHashMap<ProviderNode, Call>, firstSlot: Int,
    ): Plan? {
        if (original.depth > ProviderNode.MAX_DEPTH) return null
        val yesNode = soleCall(yes, calls) ?: return null
        val noNode = soleCall(no, calls) ?: return null
        val left = calls.getValue(yesNode)
        val right = calls.getValue(noNode)
        if (left.body !== right.body || left.body.result != float || left.body.inputs.any { it != float }) return null

        val stored = arrayListOf<ProviderNode>()
        fun store(node: ProviderNode): ProviderNode.Input =
            ProviderNode.Input(firstSlot + stored.size).also { stored.add(node) }
        fun select(a: ProviderNode, b: ProviderNode): ProviderNode =
            ProviderNode.Operation("conditional", listOf(test, a, b))

        val arguments = left.arguments.zip(right.arguments).map { (a, b) ->
            if (a is ProviderNode.Input && a == b || a is ProviderNode.Literal && a == b) a else store(select(a, b))
        }
        val shared = store(left.body.bind(arguments).single())
        fun replace(root: ProviderNode, target: ProviderNode): ProviderNode {
            val rewritten = IdentityHashMap<ProviderNode, ProviderNode>()
            fun visit(node: ProviderNode): ProviderNode = rewritten.getOrPut(node) {
                when {
                    node === target -> shared
                    node is ProviderNode.Operation -> node.copy(operands = node.operands.map(::visit))
                    else -> node
                }
            }
            return visit(root)
        }
        val result = select(replace(yes, yesNode), replace(no, noNode))
        if (!fits(result) || stored.any { !fits(it) }) return null
        val savings = (original.size - result.size - stored.sumOf { it.size }) * nodeCost
        return Plan(result, stored).takeIf { savings > stored.size * costs.storage }
    }

    private fun soleCall(root: ProviderNode, calls: IdentityHashMap<ProviderNode, Call>): ProviderNode? {
        // Only cross strict arithmetic, so the selected path always evaluates this call.
        val seen = IdentityHashMap<ProviderNode, Boolean>()
        val pending = ArrayDeque(listOf(root))
        var result: ProviderNode? = null
        while (pending.isNotEmpty()) {
            val node = pending.removeLast()
            if (seen.put(node, true) != null) continue
            if (node in calls) {
                if (result != null) return null
                result = node
            } else if (node is ProviderNode.Operation && node.name in strictArithmetic) pending.addAll(node.operands)
        }
        return result
    }

    private companion object {
        val strictArithmetic = setOf("+", "-", "*")
        val eagerFloatOperations = strictArithmetic + setOf("/", "negate", "abs", "min", "max", "sin", "cos", "length")
        val lazyChoices = setOf("conditional", "number_dispatcher")
    }
}
