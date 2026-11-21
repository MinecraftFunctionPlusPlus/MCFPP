package top.mcfpp.optimization

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import com.alibaba.fastjson2.JSONReader
import top.mcfpp.analysis.EffectAnalysis

/** A scheduler frame is redundant if every reachable access stays inside a callback's own frame. */
internal object SchedulerFrameElision {
    fun run(functions: Map<String, List<MinecraftInstruction>>, scheduler: String): Map<String, List<MinecraftInstruction>> {
        val body = functions[scheduler] ?: return functions
        if (body.firstOrNull() != MinecraftInstruction.Frame(true) || body.lastOrNull() != MinecraftInstruction.Frame(false))
            return functions
        val withoutFrame = body.drop(1).dropLast(1)
        val rewritten = functions + (scheduler to withoutFrame)
        return if (FrameIsolation.check(rewritten, scheduler)) rewritten else functions
    }
}

/** Check a closed call graph against the frames it opens itself. */
internal object FrameIsolation {
    private val system = Regex("""\bmcfpp:system\b""")
    private val frame = Regex("""(?:storage mcfpp:system |storage:"mcfpp:system",path:")stack_frame\[([0-9]+)]\.""")
    private val textFrame = Regex("""stack_frame\[([0-9]+)]\..+""")
    private val escapedAddress = Regex("""\\[uUx][A-Fa-f0-9]""")

    fun check(functions: Map<String, List<MinecraftInstruction>>, entry: String,
              framedTarget: String? = null, unusedMember: String? = null, checkFrameDepth: Boolean = true): Boolean =
        Analysis(functions, framedTarget, unusedMember, checkFrameDepth).visit(entry)

    fun readsOutsideStorage(expression: String, storage: String): Boolean = provider(parse(expression), storage)

    private class Analysis(val functions: Map<String, List<MinecraftInstruction>>, val framedTarget: String?,
                           val unusedMember: String?, val checkFrameDepth: Boolean) {
        private val visited = hashSetOf<Pair<String, Int>>()
        private val pending = ArrayDeque<Pair<String, Int>>()

        fun visit(entry: String): Boolean {
            pending.add(entry to 0)
            while (pending.isNotEmpty()) {
                val call = pending.removeFirst()
                if (visited.add(call) && !validBody(call.first, call.second)) return false
            }
            return true
        }

        private fun validBody(id: String, incoming: Int): Boolean {
            val body = functions[id] ?: return false
            // Ordinary recursion at the same depth shares one proof. A recursive frame push
            // may give a callback access to the retained caller frame and uses the usual path.
            if (incoming > 32 || id == framedTarget && incoming == 0) return false
            var depth = incoming
            for (command in body) {
                val seed = FrameLiterals.pushedLiteral(command)
                if (seed != null) {
                    if (unusedMember != null) {
                        val accessed = hashSetOf<String>()
                        if (!FrameStorageAccess.inspect(seed, accessed) || unusedMember in accessed) return false
                    }
                    if (checkFrameDepth) depth++
                } else if (command == MinecraftInstruction.Frame(false)) {
                    if (checkFrameDepth) {
                        if (depth == incoming) return false
                        depth--
                    }
                } else if (!valid(command, depth, incoming)) return false
            }
            return depth == incoming
        }

        private fun valid(command: MinecraftInstruction, depth: Int, incoming: Int): Boolean {
            if (command is MinecraftInstruction.Comment) return true
            val text = command.render()
            if (unusedMember != null) {
                val accessed = hashSetOf<String>()
                if (!FrameStorageAccess.inspect(text, accessed) || unusedMember in accessed) return false
            }
            val parts = MinecraftLowering.tokens(text)
            if (command is MinecraftInstruction.Opaque && parts.firstOrNull() == "tellraw") {
                return "$(" !in text && parts.size == 3 && parts[1] in setOf("@a", "@s") &&
                    TextCommandRendering.storageReadsStayInside(parts[2]) { path ->
                        !checkFrameDepth ||
                            textFrame.matchEntire(path)?.groupValues?.get(1)?.toIntOrNull()?.let { it < depth } == true
                    }
            }
            val frames = frame.findAll(text).toList()
            if ("$(" in text || escapedAddress.containsMatchIn(text) ||
                parts.any { it.startsWith('@') && it !in setOf("@s", "@a") } ||
                checkFrameDepth && (system.findAll(text).count() != frames.size || frames.any {
                    it.groupValues[1].toIntOrNull()?.let { index -> index >= depth } != false
                })) return false
            return when (command) {
                is MinecraftInstruction.ScoreSet, is MinecraftInstruction.ScoreOperation -> true
                is MinecraftInstruction.Data -> {
                    !command.suffix.contains("compute") || command.suffix.size == 5 &&
                        command.suffix.first() in setOf("set", "append") &&
                        command.suffix.subList(1, 3) == listOf("compute", "default") && provider(parse(command.suffix.last()))
                }
                is MinecraftInstruction.Call -> command.arguments.isEmpty() && (!command.returning || depth == incoming) &&
                    pending.add(command.target to depth)
                is MinecraftInstruction.Execute -> clauses(command.clauses) && valid(command.body, depth, incoming)
                is MinecraftInstruction.Opaque -> when (parts.firstOrNull()) {
                    "say" -> true
                    "scoreboard" -> EffectAnalysis.createsLiteralScoreObjective(text) || parts.getOrNull(1) == "players" && when (parts.getOrNull(2)) {
                        "get" -> parts.size == 5
                        "add", "remove" -> parts.size == 6 && parts[5].toIntOrNull() != null
                        else -> false
                    }
                    "return" -> depth == incoming && parts.size == 2 && parts[1].toIntOrNull() != null
                    "execute" -> clauses(parts.drop(1))
                    else -> false
                }
                else -> false // A nested push or pop cannot balance all execution paths.
            }
        }
    }

    private fun clauses(parts: List<String>): Boolean = when (parts.firstOrNull()) {
        "as" -> parts.size == 2 && (parts[1] == "@s" || runCatching { java.util.UUID.fromString(parts[1]) }.isSuccess)
        "if", "unless" -> when (parts.getOrNull(1)) {
            "score" -> parts.size == 6 && parts[4] == "matches" || parts.size == 7 && parts[4] in setOf("=", "<", "<=", ">", ">=")
            "data" -> parts.size == 5 && parts[2] in setOf("entity", "storage")
            "predicate" -> parts.size == 3 && predicate(parse(parts[2]))
            else -> false
        }
        "store" -> parts.getOrNull(1) in setOf("result", "success") && when (parts.getOrNull(2)) {
            "score" -> parts.size == 5 || parts.size > 5 && clauses(parts.drop(5))
            "storage" -> parts.size == 7 || parts.size > 7 && clauses(parts.drop(7))
            else -> false
        }
        else -> false
    }

    private fun parse(text: String): Any? = runCatching { JSON.parse(text, JSONReader.Feature.AllowUnQuotedFieldNames) }.getOrNull()

    private fun predicate(value: Any?, excludedStorage: String? = null): Boolean = value is JSONObject &&
        value.getString("type") in setOf("minecraft:int_value_check", "minecraft:float_value_check") &&
        provider(value["value"], excludedStorage) && when (val test = value["test"]) {
            is JSONObject -> test.values.all { provider(it, excludedStorage) }
            else -> provider(test, excludedStorage)
        }

    private fun provider(value: Any?, excludedStorage: String? = null): Boolean = when (value) {
        is Number -> true
        is JSONObject -> when (value.getString("type")) {
            "minecraft:storage" -> value["storage"] is String && value["storage"] != excludedStorage && value["path"] is String &&
                (!value.containsKey("fallback") || provider(value["fallback"], excludedStorage))
            "minecraft:score" -> (value["target"] as? JSONObject)?.getString("type") == "minecraft:fixed" &&
                (!value.containsKey("fallback") || provider(value["fallback"], excludedStorage))
            "minecraft:add", "minecraft:mul" -> (value["inputs"] as? List<*>)?.all { provider(it, excludedStorage) } == true
            "minecraft:sub", "minecraft:div", "minecraft:mod" -> provider(value["left"], excludedStorage) && provider(value["right"], excludedStorage)
            "minecraft:from_int", "minecraft:from_float", "minecraft:negate" -> provider(value["input"], excludedStorage)
            "minecraft:conditional" -> predicate(value["condition"], excludedStorage) &&
                provider(value["on_true"], excludedStorage) && provider(value["on_false"], excludedStorage)
            else -> false
        }
        else -> false
    }
}
