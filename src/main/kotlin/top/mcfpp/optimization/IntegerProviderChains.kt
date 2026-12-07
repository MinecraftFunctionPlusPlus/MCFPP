package top.mcfpp.optimization

import top.mcfpp.analysis.*
import top.mcfpp.analysis.PrimitiveTypes.int
import top.mcfpp.optimization.IntegerProviderArithmetic.intRange

/** Fuse integer arithmetic when at least four operations can share one command. */
internal object IntegerProviderChains {
    private data class Expression(val node: ProviderNode, val bounds: LongRange, val operations: List<Int> = emptyList())

    fun run(ir: TypedIR): TypedIR {
        val uses = ir.blocks.flatMap { block ->
            block.instructions.flatMap { it.references() } + when (val exit = block.terminator) {
                is Terminator.Return -> exit.value?.resultReferences().orEmpty()
                is Terminator.Branch -> exit.condition.resultReferences()
                else -> emptySet()
            }
        }.groupingBy { it }.eachCount()
        val blocks = ir.blocks.map { fuse(it, uses) }
        if (blocks.indices.all { blocks[it] === ir.blocks[it] }) return ir
        val rewritten = ir.copy(blocks = blocks)
        return rewritten.copy(runtimeValues = RuntimeValues.analyze(rewritten))
    }

    private fun fuse(block: BasicBlock, uses: Map<Int, Int>): BasicBlock {
        val available = mutableMapOf<Int, Expression>()
        val candidates = mutableMapOf<Int, Expression>()
        val bounds = mutableMapOf<Int, LongRange>()
        val inputs = linkedMapOf<ValueRef.Result, Int>()
        val directConsumers = block.directWriteOrReturnResults()
        fun operand(value: ValueRef, expand: Boolean): Expression? = when (value) {
            is ValueRef.Constant -> (value.value as? CompilerValue.Integral)?.value?.takeIf { it in intRange }
                ?.let { Expression(ProviderNode.Literal(it.toString()), it..it) }
            is ValueRef.Result -> available[value.instruction]?.takeIf { expand && uses[value.instruction] == 1 }
                ?: Expression(ProviderNode.Input(inputs.getOrPut(value) { inputs.size }), bounds[value.instruction] ?: intRange)
            else -> null
        }
        for (instruction in block.instructions) when (instruction) {
            is Instruction.Binary -> {
                val op = instruction.operation
                if (instruction.type != int || instruction.left.type != int || instruction.right.type != int ||
                    op !in IntegerProviderArithmetic.operations) continue
                val expand = instruction.left != instruction.right
                val left = operand(instruction.left, expand) ?: continue
                val right = operand(instruction.right, expand) ?: continue
                val range = IntegerProviderArithmetic.bounds(op, left.bounds, right.bounds) ?: continue
                bounds[instruction.result] = range
                val node = ProviderNode.Operation(IntegerProviderArithmetic.nativeName(op), listOf(left.node, right.node))
                if (node.depth > ProviderNode.MAX_DEPTH) continue
                val expression = Expression(node, range, left.operations + right.operations + instruction.result)
                available[instruction.result] = expression
                if (expression.operations.size >= 4 && uses[instruction.result] == 1 &&
                    directConsumers[instruction.result]?.type == int) candidates[instruction.result] = expression
            }
            is Instruction.Read, is SourceMark -> Unit
            else -> available.clear()
        }
        if (candidates.isEmpty()) return block

        val removed = hashSetOf<Int>()
        val replacements = hashMapOf<Int, NumberProvider>()
        val byIndex = inputs.keys.toList()
        for ((result, expression) in candidates.entries.toList().asReversed()) {
            if (result in removed) continue
            removed.addAll(expression.operations.dropLast(1))
            val indices = linkedMapOf<ValueRef, Int>()
            fun bind(node: ProviderNode): ProviderNode = when (node) {
                is ProviderNode.Input -> ProviderNode.Input(indices.getOrPut(byIndex[node.index]) { indices.size })
                is ProviderNode.Operation -> node.copy(operands = node.operands.map(::bind))
                is ProviderNode.Literal -> node
            }
            replacements[result] = NumberProvider(result, int, bind(expression.node), indices.keys.toList())
        }
        return block.copy(instructions = block.instructions.mapNotNull { instruction ->
            val result = instruction.resultId()
            if (result in removed) null else replacements[result] ?: instruction
        })
    }
}
