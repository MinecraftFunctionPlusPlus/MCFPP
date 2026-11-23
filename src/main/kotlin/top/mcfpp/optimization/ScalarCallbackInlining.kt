package top.mcfpp.optimization

import top.mcfpp.optimization.mir.*

/** Expand private, straight-line score callbacks when the linked pack calls them only once. */
internal object ScalarCallbackInlining {
    private val returnHolder = Regex("""lambda_[0-9]+\.return\.[0-9a-z]+""")

    data class Result(val changed: Set<String> = emptySet(), val omitted: Set<String> = emptySet())

    fun run(program: LinkedMirProgram, callbacks: Set<String>, loops: Set<String>): Result {
        if (callbacks.isEmpty() || loops.isEmpty()) return Result()
        val analysis = program.analysis
        val bodies = callbacks.mapNotNull { target ->
            if (!analysis.exactlyCalls(target, 1)) return@mapNotNull null
            val code = program.bodies[target]?.filter { it.op !is MirInstruction.Comment && MirCodec.render(it).isNotBlank() }
                ?: return@mapNotNull null
            if (code.lastOrNull()?.op != MirInstruction.Return(0) || !code.dropLast(1).all { scoreCommand(it.op) }) return@mapNotNull null
            target to code.dropLast(1)
        }.toMap()
        if (bodies.isEmpty()) return Result()

        val changed = linkedSetOf<String>()
        val omitted = linkedSetOf<String>()
        for (id in loops) {
            val body = program.bodies[id] ?: continue
            val last = body.lastOrNull { it.op !is MirInstruction.Comment && MirCodec.render(it).isNotBlank() }
            if (last?.op != MirInstruction.Call(id, returning = true)) continue
            val output = buildList {
                var index = 0
                while (index < body.size) {
                    val statement = body[index++]
                    val call = statement.op as? MirInstruction.Call
                    if (call == null || call.returning || call.withClause != null || call.target !in bodies) {
                        add(statement)
                        continue
                    }
                    val expanded = bodies.getValue(call.target)
                    omitted.add(call.target)
                    changed.add(id)
                    val direct = directPredicate(expanded.lastOrNull()?.op, body.getOrNull(index), analysis)
                    if (direct == null) addAll(expanded)
                    else {
                        addAll(expanded.dropLast(1))
                        add(direct)
                        index++
                    }
                }
            }
            if (id in changed) program.replace(id, output)
        }
        omitted.forEach(program::remove)
        return Result(changed, omitted)
    }

    private fun directPredicate(producer: MirInstruction?, consumer: MirStatement?, analysis: MirAnalysis): MirStatement? {
        val stored = producer as? MirInstruction.Execute ?: return null
        val clause = stored.clauses.firstOrNull() as? ExecuteClause.StoreScore ?: return null
        val score = clause.score
        val branch = consumer?.op as? MirInstruction.Execute ?: return null
        if (stored.body != MirInstruction.ConditionResult || stored.clauses.size != 2 || clause.kind != StoreKind.SUCCESS ||
            score.objective != "mcfpp_boolean" || !returnHolder.matches(score.player) ||
            branch.clauses != listOf(ExecuteClause.IfScoreMatches(false, score, "1")) ||
            analysis.exactScoreHolderCounts[score.player] != 2 || analysis.hasBroadScoreAccess(score.objective)) return null
        return consumer.copy(op = branch.copy(clauses = stored.clauses.drop(1)))
    }

    private fun scoreCommand(op: MirInstruction): Boolean = when (op) {
        is MirInstruction.ScoreSet, is MirInstruction.ScoreOp, is MirInstruction.ScoreAdd -> true
        is MirInstruction.Execute -> op.body == MirInstruction.ConditionResult && op.clauses.size == 2 &&
            (op.clauses.first() as? ExecuteClause.StoreScore)?.kind == StoreKind.SUCCESS &&
            (op.clauses.last() is ExecuteClause.IfScoreMatches || op.clauses.last() is ExecuteClause.IfScoreCompare)
        else -> false
    }
}
