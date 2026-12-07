package top.mcfpp.optimization.mir

import com.alibaba.fastjson2.JSONObject
import com.alibaba.fastjson2.JSON
import top.mcfpp.command.CommandTag
import top.mcfpp.nbt.tags.CompoundTag

/** Forward one-use score values and materialized boolean conditions. */
internal object MirCopyPropagationScores {
    fun forwardIntConditions(program: LinkedMirProgram, id: String, facts: MirStorageFacts,
                             privateScores: Set<MirLocation.Score>) {
        val body = program.bodies[id] ?: return
        if (body.none { (it.op as? MirInstruction.Execute)?.body is MirInstruction.DataGet }) return
        val analysis = program.analysis
        val output = mutableListOf<MirStatement>()
        for (statement in body) {
            val previous = output.previousExecutable()
            val read = output.getOrNull(previous)?.op as? MirInstruction.Execute
            val store = read?.clauses?.singleOrNull() as? ExecuteClause.StoreScore
            val get = read?.body as? MirInstruction.DataGet
            val execute = statement.op as? MirInstruction.Execute
            if (store?.kind == StoreKind.RESULT && store.score.objective == "mcfpp_default" &&
                get != null && get.scale in setOf(null, "1") && execute != null &&
                singleUse(store.score, analysis, privateScores) && facts.isPresentInt(get.target)) {
                val index = execute.clauses.indexOfFirst { it !is ExecuteClause.StoreScore }
                val test = execute.clauses.getOrNull(index) as? ExecuteClause.IfScoreMatches
                val value = test?.range?.toIntOrNull()
                val address = get.target.nbtAddress()
                if (test?.score == store.score && value != null && address?.target is MirLocation.NbtTarget.Storage) {
                    val path = integerMatch(address, value, facts)
                    if (path != null) {
                        val clauses = execute.clauses.toMutableList()
                        clauses[index] = ExecuteClause.IfData(test.negated, address.target, path)
                        val replacement = statement.copy(op = execute.copy(clauses = clauses))
                            .withMetadataFrom(output.removeAt(previous))
                        output += replacement
                        facts.advance(replacement)
                        continue
                    }
                }
            }
            output += statement
            facts.advance(statement)
        }
        program.replace(id, output)
    }

    private fun integerMatch(address: MirLocation.Nbt, value: Int, facts: MirStorageFacts): NbtPath? {
        val path = address.path
        if (path.rootFilter != null || path.segments.any { it !is NbtSegment.Field && it !is NbtSegment.Index }) return null
        val field = path.segments.lastOrNull() as? NbtSegment.Field ?: return null
        val tag = CompoundTag(field.name to value)
        val parent = path.segments.dropLast(1)
        return when (val last = parent.lastOrNull()) {
            null -> NbtPath(rootFilter = tag, segments = emptyList())
            is NbtSegment.Field -> NbtPath(segments = parent + NbtSegment.Filter(tag, NbtSegment.Filter.Placement.ATTACHED))
            // An index cannot carry a compound matcher. A list filter is equivalent for a proven singleton.
            is NbtSegment.Index -> if (last.index == 0 &&
                facts.isSingletonList(address.copy(path = NbtPath(segments = parent.dropLast(1)))))
                NbtPath(segments = parent.dropLast(1) + NbtSegment.Filter(tag)) else null
            else -> null
        }
    }

    fun forwardIntDisplays(
        program: LinkedMirProgram, id: String, facts: MirStorageFacts, privateScores: Set<MirLocation.Score>,
    ) {
        val body = program.bodies[id] ?: return
        val analysis = program.analysis
        val output = mutableListOf<MirStatement>()
        for (statement in body) {
            val display = statement.op as? MirInstruction.Tellraw
            if (display != null && display.kind == DisplayKind.TELLRAW && !display.returning) {
                val previous = output.previousExecutable()
                val read = output.getOrNull(previous)?.op as? MirInstruction.Execute
                val store = read?.clauses?.singleOrNull() as? ExecuteClause.StoreScore
                val get = read?.body as? MirInstruction.DataGet
                val address = get?.target?.nbtAddress()
                val storage = address?.target as? MirLocation.NbtTarget.Storage
                val score = scoreComponent(display)?.second
                if (store?.kind == StoreKind.RESULT && get?.scale == "1" && storage != null &&
                    address.path.segments.isNotEmpty() && facts.isPresentInt(get.target) &&
                    store.score.objective == "mcfpp_default" && score?.get("name") == store.score.player &&
                    score["objective"] == store.score.objective && singleUse(store.score, analysis, privateScores)) {
                    val payload = JSONObject.of("type", "nbt", "nbt", address.path.renderOperand(),
                        "storage", storage.storage, "plain", true).toJSONString()
                    output += statement.copy(op = display.copy(payload = payload)).withMetadataFrom(output.removeAt(previous))
                    continue
                }
            }
            output += statement
            facts.advance(statement)
        }
        program.replace(id, output)
    }

    fun forwardScoreCopies(
        input: List<MirStatement>,
        analysis: MirAnalysis,
        scalarReturns: Map<String, MirLocation.Score>,
        privateScores: Set<MirLocation.Score> = emptySet(),
    ): List<MirStatement> {
        val output = mutableListOf<MirStatement>()
        for ((position, statement) in input.withIndex()) {
            val execute = statement.op as? MirInstruction.Execute
            val last = output.previousExecutable()
            val before = output.previousExecutable(last)
            val snapshot = output.getOrNull(last)
            val capture = snapshot?.op as? MirInstruction.ScoreOp
            val write = statement.op as? MirInstruction.DataModify
            val compute = write?.source as? DataSource.Compute
            if (snapshot != null && CommandTag.EXECUTOR_SCORE_SNAPSHOT in snapshot.tags &&
                capture?.op == "=" && capture.source.player == "@s" && compute != null &&
                singleUse(capture.target, analysis, privateScores)) {
                val expr = MirJsonInspectors.replaceProviderScore(compute.expr, capture.target, capture.source)
                if (expr != null) {
                    output.removeAt(last)
                    output += merge(statement.copy(op = write.copy(source = compute.copy(expr = expr))), snapshot)
                    continue
                }
            }
            val ret = if (execute != null) directReturnCondition(execute, output.getOrNull(last),
                output.getOrNull(before), scalarReturns, analysis) else null
            if (ret != null) {
                val removed = output.removeAt(last)
                output += merge(statement.copy(op = ret), removed)
                continue
            }

            val condition = storedCondition(output.getOrNull(last)?.op)
            val direct = if (execute != null && condition != null && singleUse(condition.first, analysis, privateScores))
                replaceCondition(execute, condition.first, condition.second) else null
            if (direct != null) {
                output += merge(statement.copy(op = direct), output.removeAt(last))
                continue
            }
            val branch = if (execute != null) directCondition(execute, output.getOrNull(before),
                output.getOrNull(last), analysis, privateScores) else null
            if (branch != null) {
                val removed = listOf(output.removeAt(last), output.removeAt(before))
                output += merge(statement.copy(op = branch), *removed.toTypedArray())
                continue
            }

            val copy = statement.op as? MirInstruction.ScoreOp
            val replacement = if (copy?.op == "=" && singleUse(copy.source, analysis, privateScores) && fixed(copy.target)) {
                when (val previous = output.getOrNull(last)?.op) {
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
                val removed = output.removeAt(last)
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
            (op.clauses.singleOrNull() as? ExecuteClause.StoreScore)?.score else storedCondition(op)?.first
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
            val last = previousExecutable()
            val reset = getOrNull(last)?.op as? MirInstruction.ScoreSet
            val target = reset?.target
            val condition = if (target?.objective == "mcfpp_boolean") materializedCondition(target, reset, statement.op) else null
            if (target != null && condition != null && clauseScores(condition.single()).isNotEmpty() &&
                fixed(target) && condition.none { clause -> clauseScores(clause).any { it == target || !fixed(it) } }) {
                val removed = removeAt(last)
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

    fun storedCondition(op: MirInstruction?): Pair<MirLocation.Score, List<ExecuteClause>>? {
        val execute = op as? MirInstruction.Execute ?: return null
        val save = execute.clauses.firstOrNull() as? ExecuteClause.StoreScore ?: return null
        if (save.kind != StoreKind.SUCCESS || execute.body != MirInstruction.ConditionResult) return null
        val condition = execute.clauses.drop(1)
        if (condition.isEmpty() || condition.any { !readsScore(it) ||
                clauseScores(it).any { score -> !fixed(score) || score == save.score } ||
                "$(" in MirCodec.render(MirStatement(MirInstruction.Execute(listOf(it), MirInstruction.ConditionResult))) })
            return null
        return save.score to condition
    }

    fun replaceCondition(
        branch: MirInstruction.Execute, score: MirLocation.Score, condition: List<ExecuteClause>,
    ): MirInstruction.Execute? {
        val test = branch.clauses.firstOrNull() as? ExecuteClause.IfScoreMatches ?: return null
        if (test.score != score || test.range != "1" && test.range != "0") return null
        val clauses = if (test.negated == (test.range == "0")) condition else {
            val clause = condition.singleOrNull() ?: return null
            listOf(when (clause) {
                is ExecuteClause.IfData -> clause.copy(negated = !clause.negated)
                is ExecuteClause.IfScoreMatches -> clause.copy(negated = !clause.negated)
                is ExecuteClause.IfScoreCompare -> clause.copy(negated = !clause.negated)
                is ExecuteClause.IfEntity -> clause.copy(negated = !clause.negated)
                is ExecuteClause.IfPredicate -> clause.copy(negated = !clause.negated)
                else -> return null
            })
        }
        return branch.copy(clauses = clauses + branch.clauses.drop(1))
    }

    fun forwardLinkedConditions(
        program: LinkedMirProgram, id: String, privateScores: Set<MirLocation.Score>,
        usage: MirTemporaryStorageUsage,
    ) {
        val body = program.bodies[id] ?: return
        val analysis = program.analysis
        val executable = body.withIndex().filterNot { it.value.op is MirInstruction.Comment }
        val rewritten = body.toMutableList<MirStatement?>()
        for ((index, materialization) in executable.withIndex()) {
            if (rewritten[materialization.index] == null) continue
            val (score, condition) = storedCondition(materialization.value.op) ?: continue
            if (!privateScore(score, analysis, privateScores) || condition.size != 1) continue
            val first = executable.getOrNull(index + 1) ?: continue
            val positive = first.value.op as? MirInstruction.Execute ?: continue
            if (positive.body.returns() && singleUse(score, analysis, privateScores)) {
                val branch = replaceCondition(positive, score, condition) ?: continue
                rewritten[materialization.index] = null
                rewritten[first.index] = first.value.copy(op = branch).withMetadataFrom(materialization.value)
                continue
            }
            if (positive.clauses != listOf(ExecuteClause.IfScoreMatches(false, score, "1")) ||
                positive.body.returns()) continue

            val next = executable.getOrNull(index + 2) ?: continue
            val load = executable.getOrNull(index + 3)
            val transport = MirCopyPropagationStorage.booleanRoundTrip(next.value, load?.value, score, analysis)
            if (transport != null && !privateFrameTransport(body, id, next.index, requireNotNull(load).index, analysis, usage))
                continue
            val alias = transport ?: (next.value.op as? MirInstruction.ScoreOp)?.takeIf {
                it.op == "=" && it.source == score && it.target.objective == score.objective
            }
            if (alias != null && !singleUse(alias.target, analysis, privateScores)) continue
            val second = executable.getOrNull(index + when {
                transport != null -> 4
                alias != null -> 3
                else -> 2
            }) ?: continue
            val negative = second.value.op as? MirInstruction.Execute ?: continue
            val negativeScore = alias?.target ?: score
            val test = negative.clauses.firstOrNull() as? ExecuteClause.IfScoreMatches ?: continue
            if (test.score != negativeScore || test.negated != (test.range == "1") ||
                test.range !in setOf("0", "1")) continue
            if (!analysis.allEffectsMatch(positive) {
                    score !in it.scoreWrites && it.wildcardScoreObjectives.none { obj -> obj == "*" || obj == score.objective }
                }) continue

            val foldBoth = analysis.exactScoreHolderCounts[score.player] == 3 &&
                stableAfter(condition.single(), positive, analysis)
            if (foldBoth) {
                rewritten[materialization.index] = null
                rewritten[first.index] = first.value.copy(op = positive.copy(clauses = condition))
                    .withMetadataFrom(materialization.value)
            }
            if (!foldBoth && alias == null) continue
            val branch = if (foldBoth) replaceCondition(negative, negativeScore, condition) ?: continue
                else negative.copy(clauses = listOf(test.copy(score = score)) + negative.clauses.drop(1))
            val removed = buildList {
                if (alias != null) {
                    add(next.value)
                    rewritten[next.index] = null
                }
                if (transport != null && load != null) {
                    add(load.value)
                    rewritten[load.index] = null
                }
            }
            rewritten[second.index] = second.value.copy(op = branch).withMetadataFrom(*removed.toTypedArray())
        }
        program.replace(id, rewritten.filterNotNull())
    }

    private fun privateFrameTransport(
        body: List<MirStatement>, owner: String, save: Int, load: Int,
        analysis: MirAnalysis, usage: MirTemporaryStorageUsage,
    ): Boolean {
        val slot = ((body[save].op as MirInstruction.Execute).clauses.single() as ExecuteClause.StoreNbt).location
        if (usage.hasOnlyStoreAndLoad(slot)) return true
        val member = slot.frameSlot()?.tail?.fixedFieldChain()?.singleOrNull() ?: return false
        val frames = body.take(save).mapNotNull { it.op as? MirInstruction.Frame }
        val depth = frames.fold(0) { depth, frame -> depth + if (frame.enter) 1 else -1 }
        if (depth != 1 || frames.firstOrNull()?.enter != true) return false
        val replacement = body.filterIndexed { index, _ -> index != save && index != load }
        return analysis.checkFrameIsolation(owner, unusedMember = member, checkFrameDepth = false,
            replacements = mapOf(owner to replacement))
    }

    private fun stableAfter(clause: ExecuteClause, command: MirInstruction, analysis: MirAnalysis): Boolean {
        val scoreReads = clauseScores(clause)
        val data = when (clause) {
            is ExecuteClause.IfData -> clause.takeIf {
                it.target is MirLocation.NbtTarget.Storage && it.path.fixedFieldChain() != null
            } ?: return false
            is ExecuteClause.IfScoreCompare, is ExecuteClause.IfScoreMatches -> null
            else -> return false
        }
        return analysis.allEffectsMatch(command) { effect ->
            scoreReads.none { it in effect.scoreWrites || it.objective in effect.wildcardScoreObjectives ||
                "*" in effect.wildcardScoreObjectives } && (data == null || effect.nbtWrites.none {
                val address = it.nbtAddress()
                address?.target == data.target && address.path.overlaps(data.path)
            })
        }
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

    private fun merge(replacement: MirStatement, vararg removed: MirStatement) = replacement.withMetadataFrom(*removed)
}
