package top.mcfpp.optimization.mir

import com.alibaba.fastjson2.JSONObject
import com.alibaba.fastjson2.JSON

/** Forward one-use score values and materialized boolean conditions. */
internal object MirCopyPropagationScores {
    fun forwardScoreCopies(
        input: List<MirStatement>,
        analysis: MirAnalysis,
        scalarReturns: Map<String, MirLocation.Score>,
        privateScores: Set<MirLocation.Score> = emptySet(),
    ): List<MirStatement> {
        val output = mutableListOf<MirStatement>()
        for ((position, statement) in input.withIndex()) {
            val execute = statement.op as? MirInstruction.Execute
            val ret = if (execute != null) directReturnCondition(execute, output.lastOrNull(),
                output.getOrNull(output.lastIndex - 1), scalarReturns, analysis) else null
            if (ret != null) {
                val removed = output.removeAt(output.lastIndex)
                output += merge(statement.copy(op = ret), removed)
                continue
            }

            val branch = if (execute != null) directCondition(execute, output.getOrNull(output.lastIndex - 1),
                output.lastOrNull(), analysis, privateScores) else null
            if (branch != null) {
                val removed = listOf(output.removeAt(output.lastIndex), output.removeAt(output.lastIndex))
                output += merge(statement.copy(op = branch), *removed.toTypedArray())
                continue
            }

            val copy = statement.op as? MirInstruction.ScoreOp
            val replacement = if (copy?.op == "=" && singleUse(copy.source, analysis, privateScores) && fixed(copy.target)) {
                when (val previous = output.lastOrNull()?.op) {
                    is MirInstruction.ScoreSet -> if (previous.target == copy.source &&
                        input.drop(position + 1).none { writesScore(it.op, copy.target) }) previous.copy(target = copy.target) else null
                    is MirInstruction.Execute -> {
                        val save = previous.clauses.singleOrNull() as? ExecuteClause.StoreScore
                        val get = previous.body as? MirInstruction.DataGet
                        if (save?.kind == StoreKind.RESULT && save.score == copy.source && get != null &&
                            copy.source.objective == copy.target.objective)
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
        return storeScoreConditions(forwardTemporaryCopies(output, analysis, privateScores))
    }

    private data class PendingCopy(
        val index: Int,
        val source: MirLocation.Score,
        val version: Int,
        val sourceInitialized: Boolean,
    )

    fun forwardTemporaryCopies(
        input: List<MirStatement>,
        analysis: MirAnalysis,
        privateScores: Set<MirLocation.Score> = emptySet(),
    ): List<MirStatement> {
        val output = mutableListOf<MirStatement?>()
        val pending = mutableMapOf<MirLocation.Score, PendingCopy>()
        val versions = mutableMapOf<MirLocation.Score, Int>()
        val initialized = mutableSetOf<MirLocation.Score>()
        for (statement in input) {
            var current = statement
            var effect = analysis.effects(current.op)
            if (effect.scoreBarrier()) {
                pending.clear()
                versions.clear()
                initialized.clear()
            } else {
                for (score in effect.scoreReads) {
                    val previous = pending.remove(score) ?: continue
                    if (versions.getOrDefault(previous.source, 0) != previous.version ||
                        score in effect.scoreWrites ||
                        current.op is MirInstruction.Execute && previous.source in effect.scoreWrites) continue
                    val op = forwardRead(current.op, score, previous) ?: continue
                    val rewritten = analysis.effects(op)
                    if (score in rewritten.scoreReads) continue
                    val removed = output[previous.index]!!
                    output[previous.index] = null
                    current = merge(current.copy(op = op), removed)
                    effect = rewritten
                }
                effect.scoreWrites.forEach {
                    pending.remove(it)
                    versions[it] = output.size + 1
                }
                val assignment = current.op as? MirInstruction.ScoreOp
                if (assignment?.op == "=" && fixed(assignment.source) && assignment.target != assignment.source &&
                    singleUse(assignment.target, analysis, privateScores)) {
                    val source = assignment.source
                    pending[assignment.target] = PendingCopy(output.size, source, versions.getOrDefault(source, 0),
                        source in initialized)
                }
                initializedScore(current.op)?.let(initialized::add)
                if (current.op.returns()) {
                    pending.clear()
                    versions.clear()
                    initialized.clear()
                }
            }
            output += current
        }
        return output.filterNotNull()
    }

    private fun MirEffects.scoreBarrier() = unknown || calledTargets.isNotEmpty() ||
        dynamicCallPrefixes.isNotEmpty() || wildcardScoreObjectives.isNotEmpty()

    private fun initializedScore(op: MirInstruction): MirLocation.Score? = when (op) {
        is MirInstruction.ScoreSet -> op.target
        is MirInstruction.ScoreAdd -> op.target
        is MirInstruction.ScoreOp -> op.target
        is MirInstruction.Execute -> if (op.body is MirInstruction.DataGet)
            (op.clauses.singleOrNull() as? ExecuteClause.StoreScore)?.score else null
        else -> null
    }

    private fun singleUse(score: MirLocation.Score, analysis: MirAnalysis, privateScores: Set<MirLocation.Score>) =
        analysis.exactScoreHolderCounts[score.player] == 2 && privateScore(score, analysis, privateScores)

    private fun privateScore(score: MirLocation.Score, analysis: MirAnalysis, privateScores: Set<MirLocation.Score>) =
        fixed(score) && (score.player.isTemporaryHolder() || score in privateScores) &&
            !analysis.hasBroadScoreAccess(score.objective)

    private val rhsOperations = setOf("=", "+=", "-=", "*=", "/=", "%=")

    private fun forwardRead(op: MirInstruction, from: MirLocation.Score, copy: PendingCopy): MirInstruction? {
        val to = copy.source
        val existingTemporaryForward = from.player.isTemporaryHolder() &&
            (op is MirInstruction.Tellraw || op is MirInstruction.ScoreOp && op.op == "=")
        // Assignment produces a score even when its source is absent. Conditions,
        // score reads and number providers must see a score that already exists.
        if (!copy.sourceInitialized && !existingTemporaryForward) return null
        return when (op) {
            is MirInstruction.ScoreOp -> op.takeIf { it.source == from && it.op in rhsOperations }?.copy(source = to)
            is MirInstruction.ScoreGet -> op.takeIf { it.target == from }?.copy(target = to)
            is MirInstruction.Tellraw -> forwardDisplay(op, from, to)
            is MirInstruction.DataModify -> (op.source as? DataSource.Compute)?.let { source ->
                MirJsonInspectors.replaceProviderScore(source.expr, from, to)?.let { expr ->
                    op.copy(source = source.copy(expr = expr))
                }
            }
            is MirInstruction.Execute -> {
                val clauses = op.clauses.map { clause -> when (clause) {
                    is ExecuteClause.IfScoreMatches -> clause.copy(score = replaceScore(clause.score, from, to))
                    is ExecuteClause.IfScoreCompare -> clause.copy(left = replaceScore(clause.left, from, to),
                        right = replaceScore(clause.right, from, to))
                    else -> clause
                } }
                val body = forwardRead(op.body, from, copy) ?: op.body
                op.copy(clauses = clauses, body = body).takeUnless { it == op }
            }
            else -> null
        }
    }

    private fun replaceScore(score: MirLocation.Score, from: MirLocation.Score, to: MirLocation.Score) =
        if (score == from) to else score

    private fun scoreComponent(op: MirInstruction): Pair<JSONObject, JSONObject>? {
        val display = op as? MirInstruction.Tellraw ?: return null
        val component = MirJsonInspectors.parseObject(display.payload) ?: return null
        val score = component["score"] as? JSONObject ?: return null
        if (component.keys != setOf("type", "score") || component["type"] != "score" ||
            score.keys != setOf("name", "objective")) return null
        return component to score
    }

    fun forwardDisplay(op: MirInstruction, from: MirLocation.Score, to: MirLocation.Score): MirInstruction.Tellraw? {
        val (component, score) = scoreComponent(op) ?: return null
        if (score["name"] != from.player || score["objective"] != from.objective) return null
        val next = JSONObject(component)
        next["score"] = JSONObject(score).apply {
            this["name"] = to.player
            this["objective"] = to.objective
        }
        return (op as MirInstruction.Tellraw).copy(payload = JSON.toJSONString(next))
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
            copy.target.objective != "mcfpp_boolean" || !singleUse(copy.target, analysis, emptySet())) return null
        if (branch.clauses != listOf(ExecuteClause.IfScoreMatches(false, copy.target, "1"))) return null
        return branch.copy(clauses = listOf(ExecuteClause.IfScoreMatches(false, returned, "1")))
    }

    private fun directCondition(
        branch: MirInstruction.Execute,
        initializer: MirStatement?,
        materialization: MirStatement?,
        analysis: MirAnalysis,
        privateScores: Set<MirLocation.Score>,
    ): MirInstruction.Execute? {
        val reset = initializer?.op as? MirInstruction.ScoreSet ?: return null
        if (reset.value != 0 || analysis.exactScoreHolderCounts[reset.target.player] != 3 ||
            !privateScore(reset.target, analysis, privateScores) ||
            branch.clauses != listOf(ExecuteClause.IfScoreMatches(false, reset.target, "1"))) return null
        val condition = materializedCondition(reset.target, reset, materialization?.op) ?: return null
        return branch.copy(clauses = condition)
    }

    private fun storeScoreConditions(input: List<MirStatement>): List<MirStatement> = buildList {
        for (statement in input) {
            val reset = lastOrNull()?.op as? MirInstruction.ScoreSet
            val target = reset?.target
            val condition = if (target?.objective == "mcfpp_boolean") materializedCondition(target, reset, statement.op) else null
            if (target != null && condition != null && clauseScores(condition.single()).isNotEmpty() &&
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

    private fun writesScore(op: MirInstruction, score: MirLocation.Score): Boolean = when (op) {
        is MirInstruction.ScoreSet -> op.target == score
        is MirInstruction.ScoreAdd -> op.target == score
        is MirInstruction.ScoreOp -> op.target == score || op.op == "><" && op.source == score
        is MirInstruction.Execute -> op.clauses.any { (it as? ExecuteClause.StoreScore)?.score == score }
        else -> false
    }

    private fun fixed(score: MirLocation.Score) = !score.isSelectorOrWildcard &&
        "$(" !in score.player && "$(" !in score.objective

    private fun merge(replacement: MirStatement, vararg removed: MirStatement): MirStatement = MirStatement(
        replacement.op,
        replacement.tags + removed.flatMap { it.tags },
        replacement.comment ?: removed.firstNotNullOfOrNull { it.comment },
    )
}
