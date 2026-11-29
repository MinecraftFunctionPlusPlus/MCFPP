package top.mcfpp.optimization.mir

internal object MirScoreReadStores {
    private const val fullRange = "${Int.MIN_VALUE}..${Int.MAX_VALUE}"

    fun foldPresence(program: LinkedMirProgram, id: String, privateHelpers: Set<String>) {
        val body = program.bodies[id] ?: return
        val analysis = program.analysis
        val rewritten = buildList<MirStatement> {
            for (statement in body) {
                val index = previousExecutable()
                val previous = getOrNull(index)
                val read = previous?.op as? MirInstruction.Execute
                val success = read?.clauses?.getOrNull(0) as? ExecuteClause.StoreScore
                val result = read?.clauses?.getOrNull(1)
                val get = read?.body as? MirInstruction.ScoreGet
                val branch = statement.op as? MirInstruction.Execute
                if (previous == null || read == null || success == null || result == null || get == null ||
                    branch == null || read.clauses.size != 2 || success.kind != StoreKind.SUCCESS ||
                    !fixed(success.score) || !success.score.player.isTemporaryHolder() || !fixed(get.target) ||
                    get.target == success.score || !validResult(result, success.score, get.target) ||
                    analysis.exactScoreHolderCounts[success.score.player] != 2 ||
                    analysis.hasBroadScoreAccess(success.score.objective)) {
                    add(statement)
                    continue
                }
                val match = ExecuteClause.IfScoreMatches(false, get.target, fullRange)
                val direct = MirCopyPropagationScores.replaceCondition(branch, success.score, listOf(match))
                if (direct == null) {
                    add(statement)
                    continue
                }
                val numeric = (result as? ExecuteClause.StoreScore)?.score
                val exactValue = numeric != null && numeric.player.isTemporaryHolder() &&
                    !analysis.hasBroadScoreAccess(numeric.objective)
                val replacement = if (numeric != null && exactValue && direct.clauses == listOf(match))
                    forwardValue(program, id, direct.body, numeric, get.target, privateHelpers) else null
                if (replacement != null) {
                    removeAt(index)
                    add(statement.copy(op = direct.copy(body = replacement.op)).withMetadataFrom(previous, replacement))
                } else if (numeric != null && exactValue && analysis.exactScoreHolderCounts[numeric.player] == 1) {
                    removeAt(index)
                    add(statement.copy(op = direct).withMetadataFrom(previous))
                } else {
                    this[index] = previous.copy(op = read.copy(clauses = listOf(result)))
                    add(statement.copy(op = direct))
                }
            }
        }
        program.replace(id, rewritten)
    }

    private fun forwardValue(
        program: LinkedMirProgram, owner: String, action: MirInstruction,
        value: MirLocation.Score, source: MirLocation.Score, privateHelpers: Set<String>,
    ): MirStatement? {
        val analysis = program.analysis
        var call = action as? MirInstruction.Call
        var commands = listOf(MirStatement(action))
        val wrappers = mutableListOf<MirStatement>()
        val visited = hashSetOf(owner)
        while (call != null) {
            val target = StorageId.normalize(call.target)
            if (!MirReferenceCalls.plainCall(call) || !visited.add(target) ||
                target !in privateHelpers || !analysis.exactlyCalls(target, 1)) return null
            commands = program.bodies[target]?.filterNot { it.op is MirInstruction.Comment } ?: return null
            val single = commands.singleOrNull()
            call = single?.op as? MirInstruction.Call
            if (call != null && single != null) wrappers += single
        }
        val uses = analysis.exactScoreHolderCounts[value.player]
        if (commands.size == 1 && uses == 2) {
            val statement = commands.single()
            val display = MirCopyPropagationScores.forwardDisplay(statement.op, value, source) ?: return null
            return statement.copy(op = display).withMetadataFrom(*wrappers.toTypedArray()).takeUnless { display.returning }
        }

        val write = commands.lastOrNull()?.op as? MirInstruction.ScoreOp ?: return null
        val add = commands.getOrNull(commands.lastIndex - 1)?.op as? MirInstruction.ScoreAdd ?: return null
        if (write != MirInstruction.ScoreOp(source, "=", add.target) || add.delta < 0) return null
        val register = add.target
        when (commands.size) {
            2 -> if (register != value || uses != 3) return null
            3 -> if (commands.first().op != MirInstruction.ScoreOp(register, "=", value) || uses != 2 ||
                !register.player.isTemporaryHolder() || analysis.exactScoreHolderCounts[register.player] != 3 ||
                analysis.hasBroadScoreAccess(register.objective)) return null
            else -> return null
        }
        return commands.last().copy(op = add.copy(target = source))
            .withMetadataFrom(*(wrappers + commands.dropLast(1)).toTypedArray())
    }

    private fun fixed(score: MirLocation.Score) =
        !score.isSelectorOrWildcard && "$(" !in score.player && "$(" !in score.objective

    private fun validResult(clause: ExecuteClause, success: MirLocation.Score, source: MirLocation.Score) = when (clause) {
        is ExecuteClause.StoreScore -> clause.kind == StoreKind.RESULT && fixed(clause.score) &&
            clause.score != success && clause.score != source
        is ExecuteClause.StoreNbt -> clause.kind == StoreKind.RESULT &&
            clause.location.nbtAddress()?.target is MirLocation.NbtTarget.Storage
        else -> false
    }

    fun combine(program: LinkedMirProgram, excluded: Set<String> = emptySet()) {
        for ((id, body) in program.bodies) {
            if (id in excluded) continue
            program.replace(id, body.map { statement ->
                val combined = combine(statement.op)
                if (combined === statement.op) statement else statement.copy(op = combined)
            })
        }
    }

    private fun combine(instruction: MirInstruction): MirInstruction {
        val outer = instruction as? MirInstruction.Execute ?: return instruction
        val success = outer.clauses.singleOrNull() as? ExecuteClause.StoreScore ?: return instruction
        val inner = outer.body as? MirInstruction.Execute ?: return instruction
        val get = inner.body as? MirInstruction.ScoreGet ?: return instruction
        if (success.kind != StoreKind.SUCCESS || success.score.isSelectorOrWildcard ||
            get.target.isSelectorOrWildcard) return instruction
        val result = inner.clauses.singleOrNull()
        val separateDestination = when (result) {
            is ExecuteClause.StoreScore -> result.kind == StoreKind.RESULT && result.score != success.score &&
                !result.score.isSelectorOrWildcard
            is ExecuteClause.StoreNbt -> result.kind == StoreKind.RESULT &&
                result.location.nbtAddress()?.target is MirLocation.NbtTarget.Storage
            else -> false
        }
        return if (separateDestination) MirInstruction.Execute(outer.clauses + inner.clauses, get) else instruction
    }
}
