package top.mcfpp.optimization.mir

import com.alibaba.fastjson2.JSONObject
import top.mcfpp.command.FloatProviders

/** Forward one-use score values and materialized boolean conditions. */
internal object MirCopyPropagationScores {
    fun forwardScoreCopies(
        input: List<MirStatement>,
        analysis: MirAnalysis,
        scalarReturns: Map<String, MirLocation.Score>,
    ): List<MirStatement> {
        val output = mutableListOf<MirStatement>()
        for ((position, statement) in input.withIndex()) {
            val data = statement.op as? MirInstruction.DataModify
            val provider = if (data != null) forwardProvider(data, output.lastOrNull(), output.getOrNull(output.lastIndex - 1), analysis) else null
            if (provider != null) {
                val removed = output.removeAt(output.lastIndex)
                output += merge(statement.copy(op = provider), removed)
                continue
            }

            val execute = statement.op as? MirInstruction.Execute
            val ret = if (execute != null) directReturnCondition(execute, output.lastOrNull(),
                output.getOrNull(output.lastIndex - 1), scalarReturns, analysis) else null
            if (ret != null) {
                val removed = output.removeAt(output.lastIndex)
                output += merge(statement.copy(op = ret), removed)
                continue
            }

            val branch = if (execute != null) directCondition(execute, output.getOrNull(output.lastIndex - 1),
                output.lastOrNull(), analysis) else null
            if (branch != null) {
                val removed = listOf(output.removeAt(output.lastIndex), output.removeAt(output.lastIndex))
                output += merge(statement.copy(op = branch), *removed.toTypedArray())
                continue
            }

            val copy = statement.op as? MirInstruction.ScoreOp
            val replacement = if (copy?.op == "=" && analysis.exactScoreHolderCounts[copy.source.player] == 2 && fixed(copy.target)) {
                when (val previous = output.lastOrNull()?.op) {
                    is MirInstruction.ScoreSet -> if (previous.target == copy.source &&
                        input.drop(position + 1).none { writesScore(it.op, copy.target) }) previous.copy(target = copy.target) else null
                    is MirInstruction.Execute -> {
                        val save = previous.clauses.singleOrNull() as? ExecuteClause.StoreScore
                        val get = previous.body as? MirInstruction.DataGet
                        if (save?.kind == StoreKind.RESULT && save.score == copy.source && get != null)
                            previous.copy(clauses = listOf(ExecuteClause.StoreScore(StoreKind.RESULT, copy.target)))
                        else null
                    }
                    else -> null
                }
            } else null
            if (replacement != null) {
                val removed = output.removeAt(output.lastIndex)
                output += merge(statement.copy(op = replacement), removed)
                continue
            }
            output += statement
        }
        return storeScoreConditions(output)
    }

    private fun forwardProvider(
        command: MirInstruction.DataModify,
        assignment: MirStatement?,
        producer: MirStatement?,
        analysis: MirAnalysis,
    ): MirInstruction.DataModify? {
        val compute = command.source as? DataSource.Compute ?: return null
        if (command.mode != DataModifyMode.SET || compute.valueType != "float") return null
        val copy = assignment?.op as? MirInstruction.ScoreOp ?: return null
        if (copy.op != "=" || analysis.exactScoreHolderCounts[copy.target.player] != 2 ||
            !copy.source.player.isTemporaryHolder() || !definesScore(producer?.op, copy.source)) return null
        val expression = MirJsonInspectors.parse(compute.expr)
        val from = scoreProvider(copy.target)
        if (!contains(expression, from)) return null
        val updated = replace(expression, from, scoreProvider(copy.source)) ?: return null
        return command.copy(source = DataSource.Compute("float", MirJsonInspectors.renderProvider(updated)))
    }

    private fun directReturnCondition(
        branch: MirInstruction.Execute,
        assignment: MirStatement?,
        producer: MirStatement?,
        returns: Map<String, MirLocation.Score>,
        analysis: MirAnalysis,
    ): MirInstruction.Execute? {
        val copy = assignment?.op as? MirInstruction.ScoreOp ?: return null
        val call = producer?.op as? MirInstruction.Call ?: return null
        val returned = returns[StorageId.normalize(call.target)] ?: returns[call.target] ?: return null
        if (call.returning || call.withClause != null || copy.op != "=" || copy.source != returned ||
            copy.target.objective != "mcfpp_boolean" || !copy.target.player.isTemporaryHolder() ||
            analysis.exactScoreHolderCounts[copy.target.player] != 2) return null
        if (branch.clauses != listOf(ExecuteClause.IfScoreMatches(false, copy.target, "1"))) return null
        return branch.copy(clauses = listOf(ExecuteClause.IfScoreMatches(false, returned, "1")))
    }

    private fun directCondition(
        branch: MirInstruction.Execute,
        initializer: MirStatement?,
        materialization: MirStatement?,
        analysis: MirAnalysis,
    ): MirInstruction.Execute? {
        val reset = initializer?.op as? MirInstruction.ScoreSet ?: return null
        if (reset.value != 0 || analysis.exactScoreHolderCounts[reset.target.player] != 3 ||
            branch.clauses != listOf(ExecuteClause.IfScoreMatches(false, reset.target, "1"))) return null
        val condition = materializedCondition(reset.target, reset, materialization?.op) ?: return null
        return branch.copy(clauses = condition)
    }

    private fun storeScoreConditions(input: List<MirStatement>): List<MirStatement> = buildList {
        for (statement in input) {
            val reset = lastOrNull()?.op as? MirInstruction.ScoreSet
            val target = reset?.target
            val condition = if (target?.objective == "mcfpp_boolean") materializedCondition(target, reset, statement.op) else null
            if (target != null && condition != null && condition.firstOrNull()?.let(::readsScore) == true &&
                fixed(target) && condition.none { clause -> clauseScores(clause).any { it == target || !fixed(it) } }) {
                val removed = removeAt(lastIndex)
                val store = ExecuteClause.StoreScore(StoreKind.SUCCESS, target)
                add(merge(statement.copy(op = MirInstruction.Execute(listOf(store) + condition, MirInstruction.ConditionResult)), removed))
                continue
            }
            add(statement)
        }
    }

    private fun materializedCondition(
        score: MirLocation.Score,
        initializer: MirInstruction?,
        materialization: MirInstruction?,
    ): List<ExecuteClause>? {
        if (initializer != MirInstruction.ScoreSet(score, 0)) return null
        val guarded = materialization as? MirInstruction.Execute ?: return null
        if (guarded.body != MirInstruction.ScoreSet(score, 1) || guarded.clauses.size != 1) return null
        return guarded.clauses.takeIf { readsScore(it.single()) }
    }

    private fun readsScore(clause: ExecuteClause): Boolean = clause is ExecuteClause.IfData ||
        clause is ExecuteClause.IfPredicate || clause is ExecuteClause.IfEntity ||
        clause is ExecuteClause.IfScoreMatches || clause is ExecuteClause.IfScoreCompare

    private fun clauseScores(clause: ExecuteClause): List<MirLocation.Score> = when (clause) {
        is ExecuteClause.IfScoreMatches -> listOf(clause.score)
        is ExecuteClause.IfScoreCompare -> listOf(clause.left, clause.right)
        else -> emptyList()
    }

    private fun definesScore(op: MirInstruction?, score: MirLocation.Score): Boolean = when (op) {
        is MirInstruction.ScoreSet -> op.target == score
        is MirInstruction.ScoreAdd -> op.target == score && op.delta >= 0
        else -> false
    }

    private fun writesScore(op: MirInstruction, score: MirLocation.Score): Boolean = when (op) {
        is MirInstruction.ScoreSet -> op.target == score
        is MirInstruction.ScoreAdd -> op.target == score
        is MirInstruction.ScoreOp -> op.target == score || op.op == "><" && op.source == score
        is MirInstruction.Execute -> op.clauses.any { (it as? ExecuteClause.StoreScore)?.score == score }
        else -> false
    }

    private fun fixed(score: MirLocation.Score) = !score.isSelectorOrWildcard &&
        "$(" !in score.player && "$(" !in score.objective

    private fun scoreProvider(score: MirLocation.Score): Any? = MirJsonInspectors.parse(
        FloatProviders.scoreProvider(score.player, score.objective))

    private fun contains(node: Any?, target: Any?): Boolean = when (node) {
        null -> false
        target -> true
        is Map<*, *> -> node.values.any { contains(it, target) }
        is List<*> -> node.any { contains(it, target) }
        else -> false
    }

    private fun replace(node: Any?, from: Any?, to: Any?): Any? {
        if (node == from) return to
        return when (node) {
            is JSONObject -> JSONObject().apply { node.forEach { (key, value) -> put(key, replace(value, from, to)) } }
            is Map<*, *> -> node.entries.associate { it.key to replace(it.value, from, to) }
            is List<*> -> node.map { replace(it, from, to) }
            else -> node
        }
    }

    private fun merge(replacement: MirStatement, vararg removed: MirStatement): MirStatement = MirStatement(
        replacement.op,
        replacement.tags + removed.flatMap { it.tags },
        replacement.comment ?: removed.firstNotNullOfOrNull { it.comment },
    )
}
