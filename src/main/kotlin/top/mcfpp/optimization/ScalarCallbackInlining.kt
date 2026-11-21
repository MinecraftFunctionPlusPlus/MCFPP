package top.mcfpp.optimization

/** Count linked references, including function names embedded in data and macro prefixes. */
internal class LinkedFunctionReferences(text: Map<String, String>) {
    private val resourceId = Regex("""#?[a-z0-9_.-]+:[a-z0-9_./-]+""")
    private val dynamicFunction = Regex("""\bfunction\s+(\S*\$\(\S+)""")
    private val references = text.values.asSequence().flatMap { resourceId.findAll(it) }
        .groupingBy { it.value.removePrefix("#") }.eachCount()
    private val dynamicPrefixes = text.filterKeys { it.endsWith(".mcfunction") }.values.asSequence()
        .flatMap { dynamicFunction.findAll(it) }.map { it.groupValues[1].substringBefore("$(") }.toSet()

    // The default namespace also has unqualified references in authored commands.
    fun exactly(target: String, count: Int): Boolean = !target.startsWith("minecraft:") &&
        references[target] == count && dynamicPrefixes.none(target::startsWith)
}

/** Expand private, straight-line score callbacks when the linked pack calls them only once in its code. */
internal object ScalarCallbackInlining {
    private val terminalReturn = MinecraftInstruction.Opaque("return 0")
    private val returnHolder = Regex("""lambda_[0-9]+\.return\.[0-9a-z]+""")

    data class Result(val replacements: Map<String, ByteArray> = emptyMap(), val omitted: Set<String> = emptySet())

    fun run(resources: Map<String, ByteArray>, callbacks: Map<String, String>, loops: Set<String>): Result {
        if (callbacks.isEmpty() || loops.isEmpty()) return Result()
        val text = resources.filterKeys { it.endsWith(".mcfunction") || it.endsWith(".json") }
            .mapValues { (_, bytes) -> bytes.decodeToString() }
        val references = LinkedFunctionReferences(text)
        val bodies = callbacks.mapNotNull { (target, path) ->
            if (!references.exactly(target, 1)) return@mapNotNull null
            val code = text[path]?.lineSequence()?.filter { it.isNotBlank() && !it.trimStart().startsWith('#') }
                ?.map(MinecraftLowering::lower)?.toList() ?: return@mapNotNull null
            if (code.lastOrNull() != terminalReturn || !code.dropLast(1).all(::scoreCommand)) return@mapNotNull null
            target to code.dropLast(1).map(MinecraftInstruction::render)
        }.toMap()
        if (bodies.isEmpty()) return Result()

        val replacements = linkedMapOf<String, ByteArray>()
        val omitted = linkedSetOf<String>()
        val scoreUses = hashMapOf<String, Int>()
        fun soleConsumer(holder: String): Boolean = scoreUses.getOrPut(holder) {
            val word = Regex.fromLiteral(holder)
            text.values.sumOf { word.findAll(it).count() }
        } == 2
        for (path in loops) {
            val lines = text[path]?.lines() ?: continue
            val loop = MinecraftLowering.lower(lines.lastOrNull { it.isNotBlank() && !it.trimStart().startsWith('#') } ?: continue)
            if (loop !is MinecraftInstruction.Call || !loop.returning || functionPath(loop.target) != path || loop.arguments.isNotEmpty()) continue
            var changed = false
            val output = buildList {
                var index = 0
                while (index < lines.size) {
                    val line = lines[index++]
                    val call = MinecraftLowering.lower(line) as? MinecraftInstruction.Call
                    if (call == null || call.returning || call.arguments.isNotEmpty() || call.target !in bodies) {
                        add(line)
                        continue
                    }
                    val expanded = bodies.getValue(call.target)
                    omitted.add(callbacks.getValue(call.target))
                    changed = true
                    val direct = directPredicate(expanded.lastOrNull(), lines.getOrNull(index), ::soleConsumer)
                    if (direct == null) addAll(expanded)
                    else {
                        addAll(expanded.dropLast(1))
                        add(direct)
                        index++
                    }
                }
            }
            if (changed) replacements[path] = output.joinToString("\n").toByteArray()
        }
        return Result(replacements, omitted)
    }

    fun functionPath(target: String): String = "${target.substringBefore(':')}/function/${target.substringAfter(':')}.mcfunction"

    /** Apply a private callback's final test directly to the immediately following action. */
    private fun directPredicate(producer: String?, consumer: String?, soleConsumer: (String) -> Boolean): String? {
        val stored = producer?.let(MinecraftLowering::tokens) ?: return null
        if (stored.take(4) != listOf("execute", "store", "success", "score")) return null
        val holder = stored.getOrNull(4)?.takeIf(returnHolder::matches) ?: return null
        val objective = stored.getOrNull(5)?.takeIf { it == "mcfpp_boolean" } ?: return null
        val branch = consumer?.let(MinecraftLowering::lower) as? MinecraftInstruction.Execute ?: return null
        if (branch.clauses != listOf("if", "score", holder, objective, "matches", "1") || !soleConsumer(holder)) return null
        return branch.copy(clauses = stored.drop(6)).render()
    }

    private fun scoreCommand(command: MinecraftInstruction): Boolean = when (command) {
        is MinecraftInstruction.ScoreSet, is MinecraftInstruction.ScoreOperation -> true
        is MinecraftInstruction.Opaque -> MinecraftLowering.tokens(command.text).let { tokens ->
            when (tokens.size) {
                6 -> tokens.take(2) == listOf("scoreboard", "players") && tokens[2] in setOf("add", "remove") && tokens[5].toIntOrNull() != null
                12, 13 -> tokens.take(4) == listOf("execute", "store", "success", "score") &&
                    tokens[6] in setOf("if", "unless") && tokens[7] == "score" &&
                    (tokens.size == 12 && tokens[10] == "matches" || tokens.size == 13 && tokens[10] in setOf("=", "<", "<=", ">", ">="))
                else -> false
            }
        }
        else -> false
    }
}
