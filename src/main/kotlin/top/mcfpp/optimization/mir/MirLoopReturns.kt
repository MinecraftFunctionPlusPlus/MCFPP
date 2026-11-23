package top.mcfpp.optimization.mir

import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NoStackFunction
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.optimization.LoopReturns

/** Inline terminal helpers after command cleanup exposes their straight-line bodies. */
internal object MirLoopReturns {
    /** Fold a one-command arm after temporary copies and unused score reads have been removed. */
    fun inlineTerminalBranches(
        functions: List<Function>,
        program: LinkedMirProgram,
    ) {
        val bodies = functions.filterIsInstance<NoStackFunction>().filter {
            it.identifier.startsWith("loop_body_") || it.identifier.startsWith("foreach_element_")
        }
        if (bodies.isEmpty()) return
        val tagged = GlobalScope.functionTags.values.flatMap { it.functions }.mapTo(hashSetOf()) { it.namespaceID.toString() }
        val analysis = program.analysis
        fun privateTarget(id: String) = id !in tagged && analysis.exactlyCalls(id, 1)
        for (body in bodies) {
            val caller = body.parent.singleOrNull() as? NoStackFunction ?: continue
            val callerId = caller.namespaceID.toString()
            val bodyId = body.namespaceID.toString()
            val entry = program.bodies[callerId] ?: continue
            val callIndex = entry.indexOfFirst { it.op == MirInstruction.Call(bodyId) }
            if (callIndex < 0 || !privateTarget(bodyId) || !LoopReturns.canAbsorb(body)) continue
            val commands = program.bodies[bodyId] ?: continue
            val code = commands.withIndex().filterNot { it.value.op is MirInstruction.Comment }
            if (code.size < 2) continue
            val fallback = tailFunction(body, code.last().value.op) ?: continue
            val branch = code[code.lastIndex - 1]
            val guarded = branch.value.op as? MirInstruction.Execute ?: continue
            val selected = tailFunction(body, guarded.body) ?: continue
            if (guarded.clauses.singleOrNull().let { it !is ExecuteClause.IfScoreMatches && it !is ExecuteClause.IfScoreCompare &&
                    it !is ExecuteClause.IfData && it !is ExecuteClause.IfPredicate } || !LoopReturns.canAbsorb(selected) || !LoopReturns.canAbsorb(fallback)) continue
            val selectedId = selected.namespaceID.toString()
            val fallbackId = fallback.namespaceID.toString()
            if (!privateTarget(selectedId) || !privateTarget(fallbackId)) continue
            val selectedCode = program.bodies[selectedId]?.filterNot { it.op is MirInstruction.Comment } ?: continue
            val fallbackCode = program.bodies[fallbackId]?.filterNot { it.op is MirInstruction.Comment } ?: continue
            if (fallbackCode.size != 1 || fallbackCode.single().op != MirInstruction.Return(1)) continue
            if (selectedCode.size != 2 || selectedCode.last().op != MirInstruction.Return(1)) continue
            if (!LoopReturns.canMove(MirCodec.render(selectedCode.first()), selectedId) || selectedCode.first().op.returns()) continue
            if (code.dropLast(2).any { !LoopReturns.canMove(MirCodec.render(it.value), bodyId) || it.value.op.returns() }) continue

            val direct = commands.mapIndexedNotNull { index, instruction -> when (index) {
                code.last().index -> null
                branch.index -> instruction.copy(op = guarded.copy(body = selectedCode.first().op))
                else -> instruction
            } }
            program.replace(callerId, entry.take(callIndex) + direct + entry.drop(callIndex + 1))
            LoopReturns.absorb(caller, listOf(body, selected, fallback))
            program.remove(bodyId)
            program.remove(selectedId)
            program.remove(fallbackId)
        }
    }

    private fun tailFunction(body: NoStackFunction, instruction: MirInstruction): NoStackFunction? {
        val call = instruction as? MirInstruction.Call ?: return null
        if (!call.returning || call.withClause != null) return null
        return LoopReturns.findTail(call.target, body)?.takeIf { it.parent.singleOrNull() === body }
    }

}
