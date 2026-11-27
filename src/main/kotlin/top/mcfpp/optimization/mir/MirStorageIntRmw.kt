package top.mcfpp.optimization.mir

import top.mcfpp.command.FloatProviders
import top.mcfpp.optimization.IntegerProviderArithmetic

/** Replace private score arithmetic between a proven integer storage read and write. */
internal object MirStorageIntRmw {
    private val operations = mapOf("+=" to "+", "-=" to "-", "*=" to "*")

    fun run(program: LinkedMirProgram, writable: Set<String>, framed: Set<String>) {
        for (id in writable) {
            val body = program.bodies[id] ?: continue
            if (body.none { (it.op as? MirInstruction.Execute)?.body is MirInstruction.ScoreGet }) continue
            val facts = MirStorageFacts(program.bodies, id, id in framed, trackIntegerBounds = true)
            val analysis = program.analysis
            val executable = body.indices.filter { body[it].op !is MirInstruction.Comment }
            val output = body.toMutableList<MirStatement?>()
            var index = 0
            while (index < executable.size) {
                val first = executable[index]
                val match = fold(body, executable, index, facts, analysis)
                if (match == null) {
                    facts.advance(body[first])
                    index++
                    continue
                }
                val replaced = executable.subList(index, match.end + 1)
                for (position in replaced) {
                    facts.advance(body[position])
                    output[position] = null
                }
                val last = replaced.last()
                output[last] = body[last].copy(op = match.op)
                    .withMetadataFrom(*replaced.dropLast(1).map(body::get).toTypedArray())
                index = match.end + 1
            }
            program.replace(id, output.filterNotNull())
        }
    }

    private data class Match(val end: Int, val op: MirInstruction.DataModify)

    private fun fold(body: List<MirStatement>, executable: List<Int>, start: Int,
                     facts: MirStorageFacts, analysis: MirAnalysis): Match? {
        val load = body[executable[start]].op as? MirInstruction.Execute ?: return null
        val store = load.clauses.singleOrNull() as? ExecuteClause.StoreScore ?: return null
        val temporary = store.score
        if (store.kind != StoreKind.RESULT || !temporary.player.isTemporaryHolder() ||
            "$(" in temporary.objective || analysis.hasBroadScoreAccess(temporary.objective)) return null
        val get = load.body as? MirInstruction.DataGet ?: return null
        if (get.scale !in setOf(null, "1")) return null
        val source = fixedStorage(get.target) ?: return null
        if (!facts.isPresentInt(get.target)) return null
        var bounds = facts.intBounds(get.target) ?: return null
        var expression = FloatProviders.storageProvider(source.storage, source.path.renderOperand())
        val occurrences = analysis.exactScoreHolderCounts[temporary.player] ?: return null
        // The provider is left associative, so each arithmetic command adds one level.
        if (occurrences !in 3..25) return null
        val end = start + occurrences - 1
        if (end >= executable.size) return null
        for (index in start + 1 until end) {
            val op = body[executable[index]].op
            val update = when (op) {
                is MirInstruction.ScoreAdd -> {
                    if (op.target != temporary || op.delta < 0) return null
                    val delta = op.delta.toLong() * if (op.isRemove) -1 else 1
                    Update("+", delta.toString(), delta..delta)
                }
                is MirInstruction.ScoreOp -> {
                    if (op.target != temporary || op.source.player == temporary.player ||
                        op.source.isSelectorOrWildcard || "$(" in op.source.render()) return null
                    Update(operations[op.op] ?: return null,
                        FloatProviders.scoreProvider(op.source.player, op.source.objective),
                        facts.scoreBounds(op.source) ?: return null)
                }
                else -> return null
            }
            bounds = IntegerProviderArithmetic.bounds(update.op, bounds, update.bounds) ?: return null
            expression = FloatProviders.arithmeticProvider(expression, update.provider, update.op)
        }
        val save = body[executable[end]].op as? MirInstruction.Execute ?: return null
        val target = save.clauses.singleOrNull() as? ExecuteClause.StoreNbt ?: return null
        if (target.kind != StoreKind.RESULT || target.valueType != "int" || target.scale != "1" ||
            save.body != MirInstruction.ScoreGet(temporary) || fixedStorage(target.location) == null) return null
        return Match(end, MirInstruction.DataModify(target.location, DataModifyMode.SET,
            source = DataSource.Compute("integer", expression)))
    }

    private data class Update(val op: String, val provider: String, val bounds: LongRange)
    private data class Address(val storage: String, val path: NbtPath)

    private fun fixedStorage(location: MirLocation): Address? {
        val address = location.nbtAddress() ?: return null
        val storage = (address.target as? MirLocation.NbtTarget.Storage)?.storage ?: return null
        val path = address.path
        if ("$(" in storage || path.rootFilter != null || path.segments.isEmpty() ||
            path.segments.any { it !is NbtSegment.Field && !(it is NbtSegment.Index && it.index >= 0) }) return null
        return Address(storage, path)
    }
}
