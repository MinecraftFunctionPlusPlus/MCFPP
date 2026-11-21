package top.mcfpp.optimization

import top.mcfpp.model.function.Function

internal data class NbtReadCallback(
    val body: String,
    val parameter: String,
    val temporary: String,
    val source: MinecraftLocation.Nbt,
)

/** Final frame planning uses the actual linked commands, including authored functions and macros. */
internal object LinkedFramePlanning {
    private val exit = MinecraftInstruction.Frame(false)

    fun replacements(
        resources: Map<String, ByteArray>,
        writable: Set<String>,
        functions: List<Function>,
        config: OptimizationConfig,
    ): Map<String, ByteArray> {
        val text = resources.filterKeys { it.endsWith(".mcfunction") || it.endsWith(".json") }
            .mapValues { it.value.decodeToString() }
        val paths = text.keys.filter { "/function/" in it && it.endsWith(".mcfunction") }
            .associateBy { it.replaceFirst("/function/", ":").removeSuffix(".mcfunction") }
        val input = paths.mapValues { (_, path) ->
            text.getValue(path).lineSequence().filter(String::isNotBlank).map(MinecraftLowering::lower).toList()
        }
        val output = input.toMutableMap()
        val mutable = paths.filterValues { it in writable }.keys
        if (config.enabled(PassIds.COPIES)) {
            val references = LinkedFunctionReferences(text)
            for (function in functions) {
                val callback = function.nbtReadCallback ?: continue
                val entry = function.namespaceID.toString()
                if (entry !in mutable || !references.exactly(entry, 1)) continue
                moveRead(output, mutable, entry, callback, text.values)
            }
        }
        FrameValues.run(output, mutable, config)
        val requiredFrames = functions.filter { it.hasRequiredFrameStorage() }.mapTo(hashSetOf()) { it.namespaceID.toString() }
        if (config.enabled(PassIds.FRAMES)) for (id in mutable - requiredFrames) {
            val body = output.getValue(id)
            val first = body.indexOfFirst { it !is MinecraftInstruction.Comment }
            val last = body.indexOfLast { it !is MinecraftInstruction.Comment }
            if (first < 0 || first >= last || FrameLiterals.pushedLiteral(body[first]) == null || body[last] != exit) continue
            var depth = 0
            val work = FrameLiterals.forwardCallerLiterals(body.subList(first + 1, last)).filter { instruction ->
                val local = depth == 0 && FrameLiterals.isLocalLiteral(instruction)
                if (FrameLiterals.pushedLiteral(instruction) != null) depth++
                if (instruction == exit) depth--
                !local
            }
            val replacement = body.take(first) + work + body.drop(last + 1)
            output[id] = replacement
            if (!FrameIsolation.check(output, id)) output[id] = body
        }
        return output.filter { (id, body) -> body != input[id] }.map { (id, body) ->
            paths.getValue(id) to body.joinToString("\n", postfix = "\n") { it.render() }.encodeToByteArray()
        }.toMap()
    }

    private fun moveRead(
        program: MutableMap<String, List<MinecraftInstruction>>,
        writable: Set<String>,
        entry: String,
        callback: NbtReadCallback,
        linkedText: Collection<String>,
    ) {
        val transferBody = program.getValue(entry)
        if (transferBody.firstOrNull()?.let(FrameLiterals::pushedLiteral) == null || transferBody.lastOrNull() != exit ||
            transferBody.getOrNull(transferBody.lastIndex - 1) != MinecraftInstruction.Call(callback.body)) return
        val temporary = MinecraftLocation.FrameSlot(0, ".${callback.temporary}")
        val transfer = MinecraftInstruction.Data("modify", MinecraftLocation.FrameSlot(0, ".${callback.parameter}"),
            listOf("set", "from") + MinecraftLowering.tokens(temporary.copy(frame = 1).render()))
        val transfers = transferBody.drop(1).dropLast(2)
        if (transfers.count { it == transfer } != 1 || transfers.any {
                val data = it as? MinecraftInstruction.Data
                data?.operation != "modify" || (data.target as? MinecraftLocation.FrameSlot)?.frame != 0 ||
                    data.suffix.take(2) !in listOf(listOf("set", "value"), listOf("set", "from"))
            }) return

        val call = MinecraftInstruction.Call(entry)
        val (owner, commands) = program.entries.singleOrNull { (id, body) -> id in writable &&
            body.any { (it as? MinecraftInstruction.Execute)?.body == call } } ?: return
        val executable = commands.withIndex().filterNot { it.value is MinecraftInstruction.Comment }
        if (executable.firstOrNull()?.value?.let(FrameLiterals::pushedLiteral) == null) return
        val at = executable.indexOfFirst { (it.value as? MinecraftInstruction.Execute)?.body == call }
        if (at < 4) return
        val branch = executable[at].value as MinecraftInstruction.Execute
        val test = branch.clauses
        if (test.size != 6 || test.take(2) != listOf("if", "score") || test.takeLast(2) != listOf("matches", "1")) return
        val score = MinecraftLocation.Score(test[2], test[3])
        val remove = MinecraftInstruction.Data("remove", temporary, emptyList())
        val address = MinecraftLowering.tokens(callback.source.render())
        val read = MinecraftInstruction.Data("modify", temporary, listOf("set", "from") + address)
        val sequence = executable.subList(at - 4, at)
        if (sequence.map { it.value } != listOf(remove, MinecraftInstruction.ScoreSet(score, "0"),
                MinecraftInstruction.Execute(listOf("store", "success", "score", score.player, score.objective), read),
                MinecraftInstruction.Execute(test.dropLast(1) + "0", remove))) return

        val scoreWord = Regex("""(?<![\w.+-])${Regex.escape(score.player)}(?![\w.+-])""")
        val objective = Regex.escape(score.objective)
        val wildcardScore = Regex("""\bscoreboard\s+players\s+(?:\S+\s+|operation\s+\S+\s+\S+\s+\S+\s+)\*(?:\s+$objective(?=\s|$)|\s*$)""")
        val scoreUsed = linkedText.sumOf { scoreWord.findAll(it).count() } != 4 ||
            linkedText.any { text -> text.lineSequence().any(wildcardScore::containsMatchIn) }
        val condition = listOf("if", "data") + address
        val guard = MinecraftInstruction.Opaque("execute store success score ${score.render()} ${condition.joinToString(" ")}")
        val removed = sequence.mapTo(hashSetOf()) { it.index }
        val branchIndex = executable[at].index
        program[owner] = buildList {
            for ((index, instruction) in commands.withIndex()) {
                if (index in removed) continue
                if (index != branchIndex) add(instruction)
                else if (scoreUsed) {
                    add(guard)
                    add(branch)
                } else add(branch.copy(clauses = condition))
            }
        }
        program[entry] = transferBody.map {
            if (it == transfer) transfer.copy(suffix = listOf("set", "from") + address) else it
        }
        if (!FrameIsolation.check(program, owner, unusedMember = callback.temporary, checkFrameDepth = false)) {
            program[owner] = commands
            program[entry] = transferBody
        }
    }
}
