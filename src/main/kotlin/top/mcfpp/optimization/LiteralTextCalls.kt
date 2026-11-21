package top.mcfpp.optimization

import top.mcfpp.backend.NbtEncoding
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.IntTag
import top.mcfpp.nbt.tags.primitive.StringTag

/** Evaluate a text builder on its fresh frame when every argument and operation is known. */
internal class LiteralTextCalls(bodies: Map<String, List<MinecraftInstruction>>, builders: Set<String>) {
    private val field = Regex("[A-Za-z0-9_+-]+")
    private val step = Regex("""\.([A-Za-z0-9_+-]+)|\[([0-9]*)]""")
    private val input = listOf("storage", "mcfpp:system")
    private val literal = listOf("set", "value")
    private val capture = listOf("set", "from") + input + "stack_frame[0].return"
    private val start = MinecraftInstruction.Frame(true)
    private val end = MinecraftInstruction.Frame(false)
    private val programs = bodies.filterKeys { it in builders }.mapNotNull { (name, body) ->
        val active = body.filterNot { it is MinecraftInstruction.Comment }
        if (active.lastOrNull() != MinecraftInstruction.Opaque("return 1") || active.size > 128) return@mapNotNull null
        val writes = active.dropLast(1).map { localWrite(it) ?: return@mapNotNull null }
        name to writes
    }.toMap()

    fun run(body: List<MinecraftInstruction>): List<MinecraftInstruction> {
        if (programs.isEmpty()) return body
        return buildList {
            var index = 0
            while (index < body.size) {
                val folded = if (body[index] == start || frameSeed(body[index]) != null) fold(body, index) else null
                if (folded == null) add(body[index++]) else {
                    add(folded.first)
                    index = folded.second
                }
            }
        }
    }

    private fun fold(body: List<MinecraftInstruction>, startIndex: Int): Pair<MinecraftInstruction, Int>? {
        var index = startIndex + 1
        val arguments = mutableListOf<MinecraftInstruction.Data>()
        while (arguments.size < 128) {
            val write = localWrite(body.getOrNull(index)) ?: break
            val target = write.target as MinecraftLocation.FrameSlot
            if (!field.matches(target.path.drop(1)) || write.suffix.size != 3 || write.suffix.take(2) != literal) break
            arguments.add(write)
            index++
        }
        val call = body.getOrNull(index) as? MinecraftInstruction.Call ?: return null
        if (call.returning || call.arguments.isNotEmpty()) return null
        val writes = programs[call.target] ?: return null
        val result = body.getOrNull(index + 1) as? MinecraftInstruction.Data ?: return null
        val destination = result.target as? MinecraftLocation.FrameSlot ?: return null
        if (body.getOrNull(index + 2) != end || destination.frame != 1 ||
            !destination.path.startsWith('.') || !field.matches(destination.path.drop(1)) ||
            result.operation != "modify" || result.suffix != capture) return null

        val memory = Frame()
        val root = frameSeed(body[startIndex])?.let { memory.parse(it) as? CompoundTag ?: return null } ?: CompoundTag()
        if (arguments.any { !memory.write(root, it) } || writes.any { !memory.write(root, it) }) return null
        val value = root["return"] as? ListTag ?: return null
        val snbt = NbtEncoding.snbt(value)
        if (snbt.length > 16_384 || '\n' in snbt || '\r' in snbt) return null
        return result.copy(target = destination.copy(frame = 0), suffix = literal + snbt) to index + 3
    }

    private fun frameSeed(instruction: MinecraftInstruction): String? {
        val seed = instruction as? MinecraftInstruction.Data ?: return null
        return seed.suffix.getOrNull(2)?.takeIf {
            seed.operation == "modify" && seed.target == MinecraftLocation.Nbt(input[0], input[1], "stack_frame") &&
                seed.suffix.size == 3 && seed.suffix.take(2) == listOf("prepend", "value")
        }
    }

    private fun localWrite(instruction: MinecraftInstruction?): MinecraftInstruction.Data? {
        val command = instruction as? MinecraftInstruction.Data ?: return null
        val target = command.target as? MinecraftLocation.FrameSlot ?: return null
        return command.takeIf { command.operation == "modify" && target.frame == 0 && target.path.startsWith('.') }
    }

    private inner class Frame {
        private var remaining = 4096

        private fun charge(tag: Tag<*>, depth: Int = 0): Boolean {
            if (--remaining < 0 || depth > 64) return false
            return when (tag) {
                is CompoundTag -> tag.value.values.all { charge(it, depth + 1) }
                is ListTag -> tag.all { charge(it, depth + 1) }
                else -> true
            }
        }

        fun parse(text: String): Tag<*>? {
            if (text.length > 16_384) return null
            return runCatching { NbtEncoding.parse(text) }.getOrNull()?.takeIf { charge(it) }
        }

        private fun resolve(root: Tag<*>, path: String): List<Tag<*>>? {
            var position = 0
            var nodes = listOf(root)
            while (position < path.length) {
                val segment = step.matchAt(path, position) ?: return null
                position = segment.range.last + 1
                val name = segment.groups[1]?.value
                val index = segment.groups[2]?.value
                nodes = nodes.flatMap { node ->
                    when {
                        name != null -> listOf((node as? CompoundTag)?.get(name) ?: return null)
                        node !is ListTag -> return null
                        index == "" -> node
                        else -> listOf(index?.toIntOrNull()?.let(node::getOrNull) ?: return null)
                    }
                }
                remaining -= nodes.size
                if (remaining < 0 || nodes.isEmpty()) return null
            }
            return nodes
        }

        fun write(root: CompoundTag, command: MinecraftInstruction.Data): Boolean {
            val path = (command.target as MinecraftLocation.FrameSlot).path
            val fieldStart = path.lastIndexOf('.')
            val key = path.substring(fieldStart + 1)
            if (!field.matches(key)) return false
            val parents = resolve(root, path.substring(0, fieldStart)) ?: return false
            val suffix = command.suffix
            val mode = suffix.firstOrNull()
            val values = when {
                suffix.size == 3 && suffix.take(2) == literal -> listOf(parse(suffix[2]) ?: return false)
                suffix.size == 5 && suffix[1] in setOf("from", "string") && suffix.subList(2, 4) == input &&
                    suffix[4].startsWith("stack_frame[0].") ->
                    resolve(root, suffix[4].removePrefix("stack_frame[0]")) ?: return false
                else -> return false
            }
            val source = if (suffix[1] == "string") {
                val text = when (val value = values.singleOrNull()) {
                    is StringTag -> value.value
                    is IntTag -> value.value.toString()
                    else -> return false
                }
                listOf(StringTag(text))
            } else values
            // Snapshot the source before changing any target, including a self-copy.
            val copies = source.map { if (charge(it)) it.copy() else return false }
            return parents.all { parent ->
                if (parent !is CompoundTag) return false
                when (mode) {
                    "set" -> {
                        val value = copies.singleOrNull() ?: return false
                        if (!charge(value)) return false
                        parent.put(key, value.copy())
                    }
                    "append", "prepend" -> {
                        val list = parent[key] as? ListTag ?: return false
                        if (!copies.all { charge(it) }) return false
                        list.addAll(if (mode == "append") list.size else 0, copies.map { it.copy() })
                    }
                    else -> return false
                }
                true
            }
        }
    }
}
