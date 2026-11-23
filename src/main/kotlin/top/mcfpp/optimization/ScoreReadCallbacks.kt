package top.mcfpp.optimization

import top.mcfpp.model.function.Function

/** Identifies the private entry for a synchronous read of a fixed scoreboard address. */
internal data class ScoreReadCallback(val body: String, val parameter: String, val temporary: String)

internal object ScoreReadCallbacks {
    private val concreteFrameMember = Regex("""stack_frame\[\d+\]\.([\w+-]+)(?:[.\[].*)?""")
    private val scoreTemporary = Regex("temp_[0-9]+")
    private val temporaryMention = Regex("""stack_frame\[\d+\]\.(temp_\d+)\b""")

    fun forward(
        functions: List<Function>, input: Map<String, List<MinecraftInstruction>>, macros: Collection<String>,
    ): Map<String, List<MinecraftInstruction>> {
        val callbacks = functions.mapNotNull { function ->
            function.scoreReadCallback?.let { function.namespaceID.toString() to it }
        }
        if (callbacks.isEmpty()) return input
        val output = input.toMutableMap()
        for ((entryId, callback) in callbacks) {
            val entry = output[entryId] ?: continue
            val body = output[callback.body] ?: continue
            val slot = MinecraftLocation.FrameSlot(0, ".${callback.parameter}")
            val temporary = MinecraftLocation.FrameSlot(0, ".${callback.temporary}")

            val entryCommands = entry.executable()
            if (entryCommands.firstOrNull()?.value != MinecraftInstruction.Frame(true) ||
                entryCommands.lastOrNull()?.value != MinecraftInstruction.Frame(false) ||
                entryCommands.getOrNull(entryCommands.size - 2)?.value != MinecraftInstruction.Call(callback.body)) continue
            val transfers = entryCommands.drop(1).dropLast(2)
            val argument = MinecraftInstruction.Data("modify", slot, listOf("set", "from") +
                MinecraftLowering.tokens(temporary.copy(frame = 1).render()))
            val transfer = transfers.singleOrNull { it.value == argument } ?: continue
            if (transfers.any { !frameArgument(it.value) }) continue

            val load = body.executable().firstOrNull() ?: continue
            val fetch = load.value as? MinecraftInstruction.Execute ?: continue
            val source = fetch.body as? MinecraftInstruction.Data ?: continue
            if (!fetch.loadsStorageScore() || source.target != slot || source.suffix !in listOf(emptyList(), listOf("1"))) continue
            // A failed read still writes a result to the register. Only move stores into scratch scores.
            if (!scoreTemporary.matches(fetch.clauses[3]) || fetch.clauses[4] !in setOf("mcfpp_temp", "mcfpp_default")) continue

            // Expression lowering can move the call into another function before this pass.
            val entryCall = MinecraftInstruction.Call(entryId)
            fun callsEntry(instruction: MinecraftInstruction) = (instruction as? MinecraftInstruction.Execute)?.body == entryCall
            val (callerId, caller) = output.entries.singleOrNull { (_, instructions) -> instructions.any(::callsEntry) } ?: continue
            val callerCommands = caller.executable()
            val branchIndex = callerCommands.indexOfFirst { callsEntry(it.value) }
            if (branchIndex < 2) continue
            val branch = callerCommands[branchIndex].value as MinecraftInstruction.Execute
            val test = branch.clauses
            if (test.size != 6 || test.take(2) != listOf("if", "score") || test.takeLast(2) != listOf("matches", "1")) continue
            val read = callerCommands[branchIndex - 2]
            val success = read.value as? MinecraftInstruction.Execute ?: continue
            val numeric = success.body as? MinecraftInstruction.Execute ?: continue
            if (success.clauses != listOf("store", "success", "score") + test.subList(2, 4) ||
                numeric.clauses != listOf("store", "result") + MinecraftLowering.tokens(temporary.render()) + listOf("int", "1") ||
                MinecraftLowering.tokens(numeric.body.render()).take(3) != listOf("scoreboard", "players", "get")) continue
            val clear = callerCommands[branchIndex - 1]
            if (clear.value != MinecraftInstruction.Execute(test.dropLast(1) + "0",
                    MinecraftInstruction.Data("remove", temporary, emptyList()))) continue

            // These are private slots and entry points. A function reference, macro or
            // storage access elsewhere cannot depend on the transport being removed.
            val emitted = output.values.asSequence().flatten().filterNot { it is MinecraftInstruction.Comment }
                .map { it.render() }.toList() + macros
            if (emitted.count { entryId in it } != 1 || emitted.count { callback.body in it } != 1 ||
                emitted.sumOf { temporaryMention.findAll(it).count { match -> match.groupValues[1] == callback.temporary } } != 3) continue
            val slots = setOf(callback.parameter, callback.temporary)
            if (!frameSlotsUnobserved(body.filterIndexed { index, _ -> index != load.index } +
                    transfers.filter { it != transfer }.map { it.value }, slots, output)) continue

            output[callerId] = caller.mapIndexedNotNull { index, instruction -> when (index) {
                read.index -> success.copy(body = numeric.copy(clauses = fetch.clauses))
                clear.index -> null
                else -> instruction
            } }
            output[entryId] = entry.filterIndexed { index, _ -> index != transfer.index }
            output[callback.body] = body.filterIndexed { index, _ -> index != load.index }
        }
        return output
    }

    private fun List<MinecraftInstruction>.executable() = withIndex().filterNot { it.value is MinecraftInstruction.Comment }

    private fun frameArgument(instruction: MinecraftInstruction): Boolean {
        val copy = instruction as? MinecraftInstruction.Data ?: return false
        val slot = copy.target as? MinecraftLocation.FrameSlot ?: return false
        return slot.frame == 0 && copy.operation == "modify" &&
            (copy.suffix.size == 5 && copy.suffix.take(3) == listOf("set", "from", "storage") ||
                copy.suffix.size == 3 && copy.suffix.take(2) == listOf("set", "value"))
    }

    private fun frameSlotsUnobserved(
        instructions: List<MinecraftInstruction>, slots: Set<String>, program: Map<String, List<MinecraftInstruction>>,
    ): Boolean {
        val visited = hashSetOf<String>()
        fun safe(instruction: MinecraftInstruction): Boolean {
            if (instruction is MinecraftInstruction.Comment || instruction is MinecraftInstruction.Frame) return true
            val tokens = MinecraftLowering.tokens(instruction.render())
            if ("predicate" in tokens || tokens.indices.any { index ->
                    val token = tokens[index]
                    if ("mcfpp:system" !in token) false else {
                        val path = tokens.getOrNull(index + 1)?.let(concreteFrameMember::matchEntire)
                        token != "mcfpp:system" || path == null || path.groupValues[1] in slots
                    }
                }) return false
            if (instruction is MinecraftInstruction.Opaque && tokens.firstOrNull() !in setOf("scoreboard", "say", "return"))
                return false
            if (instruction is MinecraftInstruction.Opaque && tokens.take(2) == listOf("return", "run") &&
                !safe(MinecraftLowering.lower(tokens.drop(2).joinToString(" ")))) return false
            if (instruction is MinecraftInstruction.Execute && !safe(instruction.body)) return false
            return tokens.zipWithNext().filter { it.first == "function" }.map { it.second }.all { target ->
                !target.startsWith('#') && (!visited.add(target) || program[target]?.all(::safe) == true)
            }
        }
        return instructions.all(::safe)
    }
}
