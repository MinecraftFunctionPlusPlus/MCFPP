package top.mcfpp.optimization

import top.mcfpp.backend.NbtEncoding
import top.mcfpp.nbt.tags.CompoundTag

/** Seed freshly allocated frames with their literal arguments in a single NBT command. */
internal object FrameLiterals {
    private val stack = MinecraftLocation.Nbt("storage", "mcfpp:system", "stack_frame")
    private val top = MinecraftLocation.FrameSlot(0, "")
    private val empty = listOf("set", "value", "{}")
    private val member = Regex("[A-Za-z0-9_+-]+")
    private val staticKey = Regex(""""(?:[^"\\]|\\.)*"""")

    fun pushedLiteral(instruction: MinecraftInstruction): String? {
        if (instruction == MinecraftInstruction.Frame(true)) return "{}"
        val data = instruction as? MinecraftInstruction.Data ?: return null
        if (data.target != stack || data.operation != "modify" || data.suffix.size != 3 ||
            data.suffix.take(2) != listOf("prepend", "value")) return null
        val payload = data.suffix.last()
        if ("$(" in payload || !payload.startsWith('{')) return null
        return payload.takeIf { runCatching { NbtEncoding.parse(it) is CompoundTag }.getOrDefault(false) }
    }

    fun isLocalLiteral(instruction: MinecraftInstruction): Boolean {
        val write = instruction as? MinecraftInstruction.Data ?: return false
        val slot = write.target as? MinecraftLocation.FrameSlot ?: return false
        return slot.frame == 0 && slot.path.startsWith('.') && member.matches(slot.path.drop(1)) &&
            write.operation == "modify" && write.suffix.size == 3 && write.suffix.take(2) == listOf("set", "value")
    }

    fun run(input: List<MinecraftInstruction>): List<MinecraftInstruction> = buildList {
        var index = 0
        while (index < input.size) {
            val seed = input[index++]
            val enter = seed == MinecraftInstruction.Frame(true)
            val frame = if (enter) top else staticFrame(seed)
            if (frame == null) {
                add(seed)
                continue
            }

            val literals = mutableListOf<String>()
            val copies = mutableListOf<MinecraftInstruction>()
            val seen = hashSetOf<String>()
            val prefix = frame.render() + "."
            while (index < input.size) {
                val write = input[index] as? MinecraftInstruction.Data ?: break
                val address = write.target.render()
                if (write.operation != "modify" || !address.startsWith(prefix)) break
                val key = address.removePrefix(prefix)
                if (!member.matches(key) || !seen.add(key)) break
                val source = write.suffix
                when {
                    source.size == 3 && source.take(2) == listOf("set", "value") ->
                        literals.add("$key:${source[2]}")
                    source.size == 5 && source.take(3) == listOf("set", "from", "storage") &&
                        independentSource(frame, source[3], source[4]) -> copies.add(write)
                    else -> break
                }
                index++
            }
            val payload = literals.joinToString(",", "{", "}")
            add(when {
                literals.isEmpty() -> seed
                enter -> MinecraftInstruction.Data("modify", stack, listOf("prepend", "value", payload))
                else -> MinecraftInstruction.Data("modify", frame, listOf("set", "value", payload))
            })
            addAll(copies)
        }
    }

    private fun staticFrame(instruction: MinecraftInstruction): MinecraftLocation.Nbt? {
        val seed = instruction as? MinecraftInstruction.Data ?: return null
        val target = seed.target as? MinecraftLocation.Nbt ?: return null
        return target.takeIf { seed.operation == "modify" && seed.suffix == empty &&
            it.kind == "storage" && it.target == "mcfpp:frames" && staticKey.matches(it.path) }
    }

    /** Prepare the callee directly when its single literal argument was staged in the caller. */
    fun forwardCallerLiterals(body: List<MinecraftInstruction>): List<MinecraftInstruction> = buildList {
        var index = 0
        var nested = 0
        while (index < body.size) {
            val instruction = body[index]
            if (pushedLiteral(instruction) != null) nested++
            if (instruction == MinecraftInstruction.Frame(false)) nested--
            val write = body[index] as? MinecraftInstruction.Data
            val slot = write?.target as? MinecraftLocation.FrameSlot
            val seed = body.getOrNull(index + 1)
            val target = seed?.let(::staticFrame)
            val copy = body.getOrNull(index + 2) as? MinecraftInstruction.Data
            val argument = copy?.target as? MinecraftLocation.Nbt
            if (nested == 0 && write != null && slot != null && copy != null && isLocalLiteral(write) && target != null &&
                argument?.kind == target.kind && argument.target == target.target &&
                argument.path.startsWith(target.path + ".") && copy.operation == "modify" &&
                copy.suffix == listOf("set", "from") + MinecraftLowering.tokens(slot.render())) {
                val field = argument.path.removePrefix(target.path + ".")
                if (member.matches(field)) {
                    add(MinecraftInstruction.Data("modify", target,
                        listOf("set", "value", "{$field:${write.suffix.last()}}")))
                    index += 3
                    continue
                }
            }
            add(body[index++])
        }
    }

    // Reads from the caller or another storage cannot observe the new frame's seeded fields.
    private fun independentSource(frame: MinecraftLocation, storage: String, path: String): Boolean = when (frame) {
        is MinecraftLocation.FrameSlot -> storage != stack.target || path.startsWith("stack_frame[1].")
        is MinecraftLocation.Nbt -> storage != frame.target
        else -> false
    }
}
