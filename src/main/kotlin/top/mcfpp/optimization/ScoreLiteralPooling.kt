package top.mcfpp.optimization

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import top.mcfpp.command.Command

/** Provenance for a fixed literal emitted by the typed backend. */
internal class ScoreLiteralAssignment(text: String) : Command(text)

/** Share literals after linking, so removed functions do not increase the load cost. */
internal object ScoreLiteralPooling {
    private const val objective = "mcfpp_const"
    private val temporary = Regex("""\btemp_[0-9]+\b""")
    private val scoreArithmetic = setOf("*=", "/=", "%=")

    private data class Literal(val path: String, val definition: Int, val value: Int, val uses: List<Int>)

    fun replacements(
        resources: Map<String, ByteArray>,
        assignments: Map<String, Set<String>>,
        load: String,
    ): Map<String, ByteArray> {
        val loadPath = "${load.substringBefore(':')}/function/${load.substringAfter(':')}.mcfunction"
        val loadTag = resources["minecraft/tags/function/load.json"] ?: return emptyMap()
        val entries = runCatching { JSON.parseObject(loadTag).getJSONArray("values") }.getOrNull() ?: return emptyMap()
        if (entries.none { (if (it is JSONObject) it.getString("id") else it) == load } || loadPath !in resources) return emptyMap()

        val text = resources.filterKeys { it.endsWith(".mcfunction") || it.endsWith(".json") }
            .mapValues { (_, data) -> data.toString(Charsets.UTF_8) }
        if (text.values.any { objective in it } || text.filterKeys { it.endsWith(".mcfunction") }.values.any(::canResetPool)) return emptyMap()
        val mentions = text.values.asSequence().flatMap { temporary.findAll(it) }.groupingBy { it.value }.eachCount()
        val bodies = assignments.keys.intersect(text.keys).associateWith { text.getValue(it).lines() }
        val literals = bodies.flatMap { (path, lines) -> collect(path, lines, assignments.getValue(path), mentions) }
            .groupBy { it.value }.filterValues { it.size > 1 }
        // The extra scoreboard objective counts as a command too.
        if (literals.values.sumOf { it.size - 1 } <= 1) return emptyMap()

        val changed = linkedMapOf<String, ByteArray>()
        for ((path, definitions) in literals.values.flatten().groupBy { it.path }) {
            val lines = bodies.getValue(path).toMutableList()
            for (literal in definitions) {
                for (use in literal.uses) {
                    val operation = MinecraftLowering.lower(lines[use]) as MinecraftInstruction.ScoreOperation
                    lines[use] = operation.copy(source = MinecraftLocation.Score("#${literal.value}", objective)).render()
                }
            }
            val removed = definitions.mapTo(hashSetOf()) { it.definition }
            changed[path] = lines.filterIndexed { index, _ -> index !in removed }.joinToString("\n").toByteArray()
        }
        val startup = buildString {
            appendLine("scoreboard objectives add $objective dummy")
            literals.keys.sorted().forEach { appendLine("scoreboard players set #$it $objective $it") }
        }
        changed[loadPath] = startup.toByteArray() + (changed[loadPath] ?: resources.getValue(loadPath))
        return changed
    }

    private fun collect(path: String, lines: List<String>, assignments: Set<String>, mentions: Map<String, Int>): List<Literal> {
        val commands = lines.map(MinecraftLowering::lower)
        val operands = commands.withIndex().mapNotNull { (index, instruction) ->
            val operation = instruction as? MinecraftInstruction.ScoreOperation ?: return@mapNotNull null
            if (operation.operation in scoreArithmetic && operation.source != operation.target) operation.source to index else null
        }.groupBy({ it.first }, { it.second })
        return commands.withIndex().mapNotNull { (index, instruction) ->
            val set = instruction as? MinecraftInstruction.ScoreSet ?: return@mapNotNull null
            if (lines[index] !in assignments || set.target.objective != "mcfpp_default") return@mapNotNull null
            val uses = operands[set.target] ?: return@mapNotNull null
            if (uses.first() <= index || mentions[set.target.player] != uses.size + 1) return@mapNotNull null
            if (commands.subList(index + 1, uses.last()).any {
                it !is MinecraftInstruction.Comment && it !is MinecraftInstruction.ScoreSet && it !is MinecraftInstruction.ScoreOperation
            }) return@mapNotNull null
            Literal(path, index, set.value.toIntOrNull() ?: return@mapNotNull null, uses)
        }
    }

    private fun canResetPool(body: String): Boolean = body.lineSequence().any { line ->
        val command = line.trimStart()
        if (command.startsWith('#') || "scoreboard" !in command) return@any false
        val tokens = MinecraftLowering.tokens(command.removePrefix("$"))
        val scoreboard = tokens.indexOfFirst { it == "scoreboard" || it == "minecraft:scoreboard" }
        if (scoreboard < 0) return@any false
        val arguments = tokens.drop(scoreboard + 1)
        command.startsWith('$') || "*" in arguments ||
            arguments.size == 3 && arguments.take(2) == listOf("players", "reset") && arguments[2].startsWith('#')
    }
}
