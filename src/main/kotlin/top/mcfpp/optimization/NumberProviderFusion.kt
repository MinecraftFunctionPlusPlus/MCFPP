package top.mcfpp.optimization

import top.mcfpp.Project
import top.mcfpp.analysis.*
import top.mcfpp.command.FloatProviders
import top.mcfpp.type.MCFPPBaseType

/**
 * Plan native provider trees after scalar optimization and inlining have finished.
 * Keep SSA definitions for flow/type analysis; lowering omits the selected materializations
 * and expands those definitions at their sole use.
 * Native nested providers propagate non-finite intermediates until the enclosing evaluation.
 */
internal class NumberProviderFusion(private val bodies: NumberProviderBodies) : FunctionPass {
    override val id = PassIds.PROVIDERS

    fun shareBeforeInlining(ir: TypedIR, context: PassContext): TypedIR {
        if (!FloatProviders.enabled || Project.config.debugInfo || !context.config.enabled(id) ||
            !context.config.enabled(PassIds.COPIES) || !context.config.enabled(PassIds.COMMON, 2) ||
            ir.blocks.none { it.terminator is Terminator.Branch }) return ir
        val seen = hashSetOf<SymbolId>()
        val hasSharedCallee = ir.blocks.asSequence().flatMap { it.instructions.asSequence() }
            .filterIsInstance<Instruction.Call>().any { it.declaration in context.module && !seen.add(it.declaration) }
        if (!hasSharedCallee) return ir
        // A site-by-site inlining decision can obscure one of the two calls.
        val shared = NumberProviderConditionals(ir, context, bodies).run(sharedReturnsOnly = true)
        if (shared !== ir) {
            context.invalidateAnalyses()
            context.trace("$id: shared calls", ir, shared)
        }
        return shared
    }

    override fun run(ir: TypedIR, context: PassContext): TypedIR {
        if (!FloatProviders.enabled || !context.config.enabled(id)) return ir
        val optimizeCopies = context.config.enabled(PassIds.COPIES) && !Project.config.debugInfo
        val rewritten = if (optimizeCopies)
            NumberProviderConditionals(ir, context, bodies).run() else ir
        val simplified = if (rewritten !== ir && context.config.enabled(PassIds.CONTROL))
            ControlFlowSimplification().run(rewritten, context) else rewritten
        val current = if (optimizeCopies) IntegerProviderChains.run(simplified) else simplified
        val float = MCFPPBaseType.Float.typeId
        val arithmetic = setOf("+", "-", "*", "/", "%")
        val consumers = arithmetic + setOf("==", "!=", "<", "<=", ">", ">=")
        fun fixedFloat(location: Location): Boolean = location.frameOffset == 0 &&
            location.place.path.isEmpty() && current.declarations[location.place.root]?.declaredType == float
        // Count consuming instructions, including uses outside the current block.
        val uses = current.blocks.flatMap { block ->
            block.instructions.flatMap { it.references() } + when (val exit = block.terminator) {
                is Terminator.Return -> exit.value?.resultReferences().orEmpty()
                is Terminator.Branch -> exit.condition.resultReferences()
                else -> emptySet()
            }
        }.groupingBy { it }.eachCount()
        val fused = linkedSetOf<Int>()
        val directReadUses = mutableMapOf<Int, Int>()
        for (block in current.blocks) {
            val available = mutableSetOf<Int>()
            val reads = mutableSetOf<Int>()
            fun fuse(value: ValueRef?) {
                val result = (value as? ValueRef.Result)?.instruction ?: return
                if (uses[result] == 1 && result in available) fused.add(result)
            }
            for (instruction in block.instructions) when (instruction) {
                is Instruction.Binary -> {
                    if (instruction.left.type == float && instruction.right.type == float &&
                        instruction.operation in consumers) {
                        if (instruction.left != instruction.right) {
                            fuse(instruction.left)
                            fuse(instruction.right)
                        }
                        for (result in instruction.references()) if (result in reads)
                            directReadUses.merge(result, 1, Int::plus)
                        if (instruction.type == float && instruction.operation in arithmetic)
                            available.add(instruction.result)
                    }
                }
                is Instruction.Read -> if (optimizeCopies && instruction.type == float && fixedFloat(instruction.location))
                    reads.add(instruction.result) else Unit
                is Instruction.Declare, is Instruction.Promote -> Unit
                // Preserve calls, writes, address captures and opaque commands as boundaries.
                else -> {
                    if (optimizeCopies && instruction is Instruction.Write && fixedFloat(instruction.location))
                        fuse(instruction.value)
                    available.clear()
                    reads.clear()
                }
            }
            if (optimizeCopies) fuse((block.terminator as? Terminator.Return)?.value)
        }
        return current.copy(fusedFloatResults = fused, borrowedFloatReads = directReadUses.filter { (result, count) ->
            uses[result] == count
        }.keys)
    }
}
