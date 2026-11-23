package top.mcfpp.optimization

import top.mcfpp.optimization.mir.LinkedMirProgram
import top.mcfpp.optimization.mir.MirAnalysis

/** Keep an integer fold accumulator in a score across the private loop's back edge. */
internal object FoldAccumulatorScores {
    private val accumulator = MinecraftLocation.FrameSlot(0, ".accumulator")
    private val initial = MinecraftLocation.FrameSlot(0, ".initial")
    private val result = MinecraftLocation.FrameSlot(0, ".return")
    private val source = MinecraftLocation.FrameSlot(0, ".source")
    private val storage = listOf("storage", "mcfpp:system")
    private val entryPath = Regex("""\.(?:source|temp_\d+)\[0]""")
    private val scoreWord = Regex("""[^\s@*]+""")
    private const val objective = "mcfpp_default"

    fun run(program: LinkedMirProgram, wrappers: Set<String>, inlinedLoops: Set<String>) {
        if (wrappers.isEmpty() || inlinedLoops.isEmpty()) return
        val analysis = program.analysis
        fun code(id: String) = program.bodies[id]?.let(program.legacy::lowerAll)
            ?.filterNot { it is MinecraftInstruction.Comment || it is MinecraftInstruction.Opaque && it.text.isBlank() }
        val changed = linkedMapOf<String, List<MinecraftInstruction>>()
        for (path in wrappers) {
            val wrapper = code(path) ?: continue
            if (wrapper.size !in 4..5 || wrapper[0] != copy(accumulator, initial) || wrapper[wrapper.lastIndex - 1] != copy(result, accumulator) ||
                wrapper.last() != MinecraftInstruction.Opaque("return 1")) continue
            val callIndex = wrapper.lastIndex - 2
            val call = wrapper[callIndex] as? MinecraftInstruction.Call ?: continue
            val loopPath = call.target
            if (call.returning || call.arguments.isNotEmpty() || loopPath !in inlinedLoops || !analysis.exactlyCalls(call.target, 2)) continue
            val loop = code(loopPath) ?: continue
            if (loop.size < 6 || loop.last() != call.copy(returning = true)) continue
            val remove = loop[loop.lastIndex - 1] as? MinecraftInstruction.Data ?: continue
            val entry = remove.target as? MinecraftLocation.FrameSlot ?: continue
            if (remove.operation != "remove" || remove.suffix.isNotEmpty() || entry.frame != 0 || !entryPath.matches(entry.path)) continue
            val workList = entry.copy(path = entry.path.removeSuffix("[0]"))
            val setup = wrapper.subList(1, callIndex)
            val expectedSetup = if (workList == source) emptyList() else listOf(copy(workList, source))
            if (setup != expectedSetup) continue
            val guard = MinecraftInstruction.Execute(listOf("unless", "data") + MinecraftLowering.tokens(entry.render()),
                MinecraftInstruction.Opaque("return 0"))
            if (loop.first() != guard) continue
            val carry = load(loop[1], accumulator) ?: continue
            val returned = saved(loop[loop.lastIndex - 2]) ?: continue
            val work = loop.subList(2, loop.size - 3)
            if (!work.all { load(it, entry) != null || scoreOperation(it) }) continue
            if (analysis.exactScoreHolderCounts[carry.player] != analysis.scoreHolderCount(loopPath, carry.player) || analysis.hasBroadScoreAccess(objective)) continue

            val reduction = foldCopies(work, carry, returned, loopPath, analysis)
            val carryWrite = if (carry == returned) emptyList() else listOf(MinecraftInstruction.ScoreOperation(carry, "=", returned))
            changed[loopPath] = listOf(guard) + (reduction ?: work + carryWrite) + loop.takeLast(2)
            val initialLoad = MinecraftInstruction.Execute(listOf("store", "result", "score", carry.player, carry.objective),
                MinecraftInstruction.Data("get", initial, listOf("1")))
            val saveResult = MinecraftInstruction.Execute(listOf("store", "result") + MinecraftLowering.tokens(result.render()) + listOf("int", "1"),
                MinecraftInstruction.Opaque("scoreboard players get ${carry.render()}"))
            changed[path] = listOf(initialLoad) + setup + listOf(call, saveResult, wrapper.last())
        }
        program.updateLegacy(changed)
    }

    private fun foldCopies(
        work: List<MinecraftInstruction>, carry: MinecraftLocation.Score, returned: MinecraftLocation.Score,
        path: String, analysis: MirAnalysis,
    ): List<MinecraftInstruction>? {
        val arithmetic = work.lastOrNull() as? MinecraftInstruction.ScoreOperation ?: return null
        if (arithmetic.target != returned || arithmetic.operation !in setOf("+=", "-=", "*=", "/=", "%=")) return null
        var cursor = returned
        var start = work.lastIndex
        val copies = linkedSetOf<MinecraftLocation.Score>()
        while (cursor != carry) {
            val copy = work.getOrNull(start - 1) as? MinecraftInstruction.ScoreOperation ?: return null
            if (copy.operation != "=" || copy.target != cursor || !copies.add(cursor)) return null
            cursor = copy.source
            start--
        }
        if (copies.isEmpty() || arithmetic.source in copies) return null
        for (score in copies) {
            val uses = if (score == returned) 3 else 2
            if (analysis.exactScoreHolderCounts[score.player] != uses || analysis.scoreHolderCount(path, score.player) != uses) return null
        }
        return work.take(start) + arithmetic.copy(target = carry)
    }

    private fun copy(target: MinecraftLocation.FrameSlot, source: MinecraftLocation.FrameSlot) =
        MinecraftInstruction.Data("modify", target, listOf("set", "from") + MinecraftLowering.tokens(source.render()))

    private fun load(command: MinecraftInstruction, from: MinecraftLocation.FrameSlot): MinecraftLocation.Score? {
        val load = command as? MinecraftInstruction.Execute ?: return null
        if (!load.loadsStorageScore() || load.body != MinecraftInstruction.Data("get", from, listOf("1"))) return null
        return score(load.clauses[3], load.clauses[4])
    }

    private fun saved(command: MinecraftInstruction): MinecraftLocation.Score? {
        val store = command as? MinecraftInstruction.Execute ?: return null
        if (store.clauses != listOf("store", "result") + storage + listOf("stack_frame[0].accumulator", "int", "1")) return null
        val tokens = MinecraftLowering.tokens(store.body.render())
        if (tokens.size != 5 || tokens.take(3) != listOf("scoreboard", "players", "get")) return null
        return score(tokens[3], tokens[4])
    }

    private fun score(holder: String, objective: String): MinecraftLocation.Score? =
        MinecraftLocation.Score(holder, objective).takeIf { objective == this.objective && scoreWord.matches(holder) }

    private fun scoreOperation(command: MinecraftInstruction): Boolean = when (command) {
        is MinecraftInstruction.ScoreOperation -> scoreWord.matches(command.target.player) && scoreWord.matches(command.source.player)
        is MinecraftInstruction.ScoreSet -> scoreWord.matches(command.target.player)
        is MinecraftInstruction.Opaque -> MinecraftLowering.tokens(command.text).let { tokens ->
            tokens.size == 6 && tokens.take(2) == listOf("scoreboard", "players") && tokens[2] in setOf("add", "remove") &&
                scoreWord.matches(tokens[3]) && tokens[5].toIntOrNull() != null
        }
        else -> false
    }
}
