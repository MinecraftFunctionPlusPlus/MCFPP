package top.mcfpp.optimization

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import com.alibaba.fastjson2.JSONReader
import top.mcfpp.command.Command

/** A closed reference descriptor written to a compiler-managed local. */
internal class ReferenceDescriptorAssignment(text: String) : Command(text)

internal object DeadReferenceDescriptors {
    fun run(
        input: Map<String, List<MinecraftInstruction>>,
        macros: Map<String, String>,
        marked: Map<String, Set<Int>>,
    ): Map<String, List<MinecraftInstruction>> {
        if (marked.isEmpty()) return input
        val candidates = marked.mapValues { (owner, indices) ->
            indices.mapNotNull { index ->
                val data = input.getValue(owner)[index] as? MinecraftInstruction.Data
                val target = data?.target as? MinecraftLocation.FrameSlot
                if (target?.frame == 0 && FrameStorageAccess.namedMember.matches(target.path) && data.operation == "modify" &&
                    data.suffix.size == 3 && data.suffix.take(2) == listOf("set", "value"))
                    index to target.path.drop(1).removeSurrounding("\"") else null
            }.toMap()
        }.filterValues { it.isNotEmpty() }
        if (candidates.isEmpty()) return input

        val bodies = MinecraftFrameObservations(input, macros).bodies
        val observed = mutableSetOf<String>()
        val opaque = mutableSetOf<String>()
        val calls = mutableMapOf<String, Set<String>>()
        for ((id, body) in bodies) {
            for ((index, instruction) in body.withIndex()) {
                if (instruction is MinecraftInstruction.Comment || instruction is MinecraftInstruction.Frame) continue
                // A descriptor literal may itself name another frame slot through its storage address.
                val text = if (index in candidates[id].orEmpty()) (instruction as MinecraftInstruction.Data).suffix.last()
                    else instruction.render()
                if (!FrameStorageAccess.inspect(text, observed)) return input
                if ("$(" in text || "predicate" in MinecraftLowering.tokens(text)) opaque.add(id)
            }
            calls[id] = body.flatMap(ContextRegionFusion::calls).toSet()
        }

        fun inspectable(owner: String): Boolean {
            val visited = mutableSetOf<String>()
            val pending = ArrayDeque(listOf(owner))
            while (pending.isNotEmpty()) {
                val id = pending.removeFirst()
                if (!visited.add(id)) continue
                if (id in opaque) return false
                pending.addAll(calls[id] ?: return false)
            }
            return true
        }

        return input.mapValues { (id, body) ->
            val dead = candidates[id]?.filterValues { it !in observed }.orEmpty()
            if (dead.isEmpty() || !inspectable(id)) body else body.filterIndexed { index, _ -> index !in dead }
        }
    }
}

/** Find named frame slots, including paths embedded in provider and text compounds. */
internal object FrameStorageAccess {
    private const val storage = "mcfpp:system"
    private const val key = "[\\p{L}\\p{N}_+-]+"
    val namedMember = Regex("""\.(?:$key|"$key")""")
    private val frameField = Regex("""^(?:stack_frame|"stack_frame"|'stack_frame')\[-?\d+]\.(?:($key)|"($key)"|'($key)')(?=$|[.\[\{])""")
    private val rootField = Regex("""^(?:($key)|"($key)"|'($key)')(?=$|[.\[\{])""")
    private val frameOnly = Regex("""stack_frame(?:\[-?\d+])?""")

    /** Unknown storage paths can expose every member in a frame. */
    fun inspect(text: String, observed: MutableSet<String>): Boolean {
        if (storage !in text && "interpret" !in text && "\\u" !in text) return true
        val tokens = MinecraftLowering.tokens(text)
        for ((index, token) in tokens.withIndex()) {
            if (token == storage && tokens.getOrNull(index - 1) == "storage") {
                val path = tokens.getOrNull(index + 1) ?: return false
                if (frameOnly.matches(path) && tokens.getOrNull(index - 2) == "data" &&
                    tokens.getOrNull(index - 3) in setOf("if", "unless")) continue
                if (path == "stack_frame" && tokens.getOrNull(index - 2) == "modify" &&
                    (tokens.drop(index + 2).take(2) == listOf("prepend", "value") ||
                        tokens.drop(index + 2) == listOf("set", "value", "[]"))) continue
                if (!inspectPath(path, observed)) return false
            } else if (storage in token || token.firstOrNull() in listOf('{', '[') &&
                ("interpret" in token || "\\u" in token)) {
                val payload = runCatching { JSON.parse(token, JSONReader.Feature.AllowUnQuotedFieldNames) }.getOrNull()
                    ?: return false
                if (!inspectPayload(payload, observed)) return false
            }
        }
        return true
    }

    private fun inspectPayload(payload: Any?, observed: MutableSet<String>): Boolean = when (payload) {
        // Interpreting NBT as a text component can create a storage lookup at run time.
        is JSONObject -> (payload["interpret"] == null || payload["interpret"] == false) && (payload["storage"] != storage ||
            (payload["nbt"] as? String ?: payload["path"] as? String)?.let { inspectPath(it, observed) } == true) &&
            payload.entries.all { (name, value) -> name == "storage" || inspectPayload(value, observed) }
        is List<*> -> payload.all { inspectPayload(it, observed) }
        is String -> storage !in payload
        else -> true
    }

    private fun inspectPath(path: String, observed: MutableSet<String>): Boolean {
        val member = frameField.find(path)?.groupValues?.drop(1)?.firstOrNull(String::isNotEmpty)
        if (member != null) {
            observed.add(member)
            return true
        }
        val root = rootField.find(path)?.groupValues?.drop(1)?.firstOrNull(String::isNotEmpty)
        return root != null && root != "stack_frame"
    }
}
