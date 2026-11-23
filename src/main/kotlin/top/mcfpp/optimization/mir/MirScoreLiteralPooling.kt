package top.mcfpp.optimization.mir

import top.mcfpp.command.CommandTag

/** Share compiler literals after the linker has removed unreachable functions. */
internal object MirScoreLiteralPooling {
    private const val objective = "mcfpp_const"
    private val arithmetic = setOf("*=", "/=", "%=")
    private data class Literal(val owner: String, val definition: Int, val value: Int, val uses: List<Int>)

    fun run(program: LinkedMirProgram, writable: Set<String>, load: String) {
        val tag = program.json("minecraft/tags/function/load.json") as? Map<*, *> ?: return
        val entries = tag["values"] as? List<*> ?: return
        if (entries.none { (if (it is Map<*, *>) it["id"] else it) == load } || load !in program.ids) return
        val analysis = program.analysis
        if (analysis.usesObjective(objective) || analysis.hasBroadScoreAccess(objective)) return
        val literals = writable.flatMap { owner ->
            collect(owner, program.bodies.getValue(owner), analysis)
        }.groupBy { it.value }.filterValues { it.size > 1 }
        // The extra objective costs a startup command.
        if (literals.values.sumOf { it.size - 1 } <= 1) return

        for ((id, definitions) in literals.values.flatten().groupBy { it.owner }) {
            val body = program.bodies.getValue(id).toMutableList()
            for (literal in definitions) for (use in literal.uses) {
                val statement = body[use]
                val op = statement.op as MirInstruction.ScoreOp
                body[use] = statement.copy(op = op.copy(source = MirLocation.Score("#${literal.value}", objective)))
            }
            val removed = definitions.mapTo(hashSetOf()) { it.definition }
            program.replace(id, body.filterIndexed { index, _ -> index !in removed })
        }
        val startup = listOf(MirCodec.parse("scoreboard objectives add $objective dummy")) +
            literals.keys.sorted().map { MirStatement(MirInstruction.ScoreSet(MirLocation.Score("#$it", objective), it)) }
        program.replace(load, startup + program.bodies.getValue(load))
    }

    private fun collect(owner: String, body: List<MirStatement>, analysis: MirAnalysis): List<Literal> {
        val operands = body.mapIndexedNotNull { index, statement ->
            val op = statement.op as? MirInstruction.ScoreOp ?: return@mapIndexedNotNull null
            if (op.op in arithmetic && op.source != op.target) op.source to index else null
        }.groupBy({ it.first }, { it.second })
        return body.mapIndexedNotNull { index, statement ->
            val set = statement.op as? MirInstruction.ScoreSet ?: return@mapIndexedNotNull null
            if (CommandTag.SCORE_LITERAL_ASSIGNMENT !in statement.tags || set.target.objective != "mcfpp_default" ||
                !set.target.player.isTemporaryHolder() || analysis.hasBroadScoreAccess(set.target.objective)) return@mapIndexedNotNull null
            val uses = operands[set.target] ?: return@mapIndexedNotNull null
            if (uses.first() <= index || analysis.exactScoreHolderCounts[set.target.player] != uses.size + 1) return@mapIndexedNotNull null
            if (body.subList(index + 1, uses.last()).any { statement ->
                statement.op !is MirInstruction.Comment && statement.op !is MirInstruction.ScoreSet && statement.op !is MirInstruction.ScoreOp
            }) return@mapIndexedNotNull null
            Literal(owner, index, set.value, uses)
        }
    }
}
