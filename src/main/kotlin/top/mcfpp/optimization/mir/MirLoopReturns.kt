package top.mcfpp.optimization.mir

import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NoStackFunction
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.optimization.LoopReturns

/** Inline terminal helpers after command cleanup exposes their straight-line bodies. */
internal object MirLoopReturns {
    private const val MAX_INLINE_COMMANDS = 24

    /** Coalesce private tail targets using the call graph of the retained pack. */
    fun coalesce(program: LinkedMirProgram, writable: Set<String>, privateBlocks: Set<String>): Set<String> {
        val analysis = program.analysis
        val changed = linkedSetOf<String>()
        val pending = ArrayDeque(writable)
        val queued = writable.toMutableSet()
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            queued.remove(id)
            val body = program.bodies[id] ?: continue
            val code = body.withIndex().filterNot { it.value.op is MirInstruction.Comment }
            val end = code.lastOrNull() ?: continue
            val tail = tailTarget(end.value.op) ?: continue
            val branch = code.getOrNull(code.lastIndex - 1)
            val execute = branch?.value?.op as? MirInstruction.Execute
            val selected = execute?.let { tailTarget(it.body) }

            fun candidate(target: String): List<MirStatement>? {
                if (target == id || target !in privateBlocks || !analysis.exactlyCalls(target, 1) ||
                    analysis.directCallers(target).singleOrNull() != id) return null
                return program.bodies[target]
            }

            val arm = selected?.let(::candidate)
            val action = if (arm == null) null else diamond(arm, execute.clauses, tail, analysis)
            val inverse = if (code.size == 2) execute?.clauses?.singleOrNull()?.let(::invert) else null
            val target: String
            val replacement: List<MirStatement>
            if (action != null && selected != null && branch != null && execute != null) {
                target = selected
                replacement = body.toMutableList().apply {
                    this[branch.index] = branch.value.copy(op = execute.copy(body = action.op),
                        tags = branch.value.tags + action.tags, comment = branch.value.comment ?: action.comment)
                }
            } else if (inverse != null && branch != null && selected != null && arm != null &&
                canInline(body.size - 1, arm, analysis)) {
                target = selected
                replacement = body.take(branch.index) + branch.value.copy(
                    op = MirInstruction.Execute(listOf(inverse), end.value.op),
                    tags = branch.value.tags + end.value.tags, comment = branch.value.comment ?: end.value.comment,
                ) + body.subList(branch.index + 1, end.index) + arm + body.drop(end.index + 1)
            } else {
                target = tail
                val next = candidate(target) ?: continue
                if (!canInline(body.size - 1, next, analysis)) continue
                val first = next.first()
                replacement = body.take(end.index) + first.copy(tags = first.tags + end.value.tags,
                    comment = first.comment ?: end.value.comment) + next.drop(1) + body.drop(end.index + 1)
            }
            program.replace(id, replacement)
            program.remove(target)
            changed.add(id)
            for (caller in analysis.directCallers(id) + id) {
                if (caller in writable && queued.add(caller)) pending.add(caller)
            }
        }
        return changed.intersect(program.ids)
    }

    private fun tailTarget(op: MirInstruction): String? {
        val call = op as? MirInstruction.Call ?: return null
        if (!call.returning || call.withClause != null || call.target.startsWith('#') || "$(" in call.target) return null
        return StorageId.normalize(call.target)
    }

    private fun canInline(prefixSize: Int, next: List<MirStatement>, analysis: MirAnalysis): Boolean {
        if (next.size + prefixSize > MAX_INLINE_COMMANDS) return false
        val last = next.lastOrNull { it.op !is MirInstruction.Comment }?.op ?: return false
        return last !is MirInstruction.Execute && last.returns() && next.all {
            val effect = analysis.effects(it.op)
            it.op !is MirInstruction.Frame && !effect.unknown && effect.dynamicCallPrefixes.isEmpty()
        }
    }

    private fun diamond(
        arm: List<MirStatement>, conditions: List<ExecuteClause>, tail: String, analysis: MirAnalysis,
    ): MirStatement? {
        val code = arm.filterNot { it.op is MirInstruction.Comment }
        if (code.size != 2 || tailTarget(code.last().op) != tail || code.last().tags.isNotEmpty()) return null
        if (conditions.any { invert(it) == null && it !is ExecuteClause.IfPredicate }) return null
        val action = code.first()
        when (action.op) {
            is MirInstruction.DataModify, is MirInstruction.DataRemove, is MirInstruction.ScoreSet,
            is MirInstruction.ScoreAdd, is MirInstruction.ScoreOp -> Unit
            else -> return null
        }
        val condition = analysis.effects(MirInstruction.Execute(conditions, MirInstruction.ConditionResult))
        val effect = analysis.effects(action.op)
        if (condition.unknown || effect.unknown || effect.wildcardScoreObjectives.isNotEmpty() ||
            condition.wildcardScoreObjectives.isNotEmpty() || effect.scoreWrites.any { it in condition.scoreReads } ||
            effect.nbtWrites.any { write -> condition.nbtReads.any { read ->
                val a = write.nbtAddress()
                val b = read.nbtAddress()
                a != null && b != null && a.target == b.target && a.path.overlaps(b.path)
            } }) return null
        return action
    }

    private fun invert(clause: ExecuteClause): ExecuteClause? = when (clause) {
        is ExecuteClause.IfData -> clause.takeIf { it.target is MirLocation.NbtTarget.Storage }?.copy(negated = !clause.negated)
        is ExecuteClause.IfScoreMatches -> clause.takeUnless { it.score.isSelectorOrWildcard }?.copy(negated = !clause.negated)
        is ExecuteClause.IfScoreCompare -> clause.takeUnless { it.left.isSelectorOrWildcard || it.right.isSelectorOrWildcard }
            ?.copy(negated = !clause.negated)
        else -> null
    }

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
