package top.mcfpp.optimization

import com.alibaba.fastjson2.JSON
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.ByteTag
import top.mcfpp.nbt.tags.primitive.StringTag

/** Simplify text only at its display boundary. Stored text retains its component structure. */
internal object TextCommandRendering {
    fun compact(instruction: MinecraftInstruction): MinecraftInstruction = when (instruction) {
        is MinecraftInstruction.Execute -> instruction.copy(body = compact(instruction.body))
        is MinecraftInstruction.Opaque -> {
            val text = instruction.text
            val returning = text.startsWith("return run ")
            val command = if (returning) text.removePrefix("return run ") else text
            val parts = if (command.startsWith("tellraw ") || command.startsWith("title "))
                MinecraftLowering.tokens(command) else emptyList()
            val displaysText = parts.size == 3 && parts.first() == "tellraw" ||
                parts.size == 4 && parts.first() == "title" && parts[2] in setOf("title", "subtitle", "actionbar")
            val plain = if (displaysText && !parts.last().startsWith('"'))
                runCatching { plainText(NbtEncoding.parse(parts.last())) }.getOrNull() else null
            // Legacy formatting is evaluated within each text leaf.
            if (plain == null || '\u00a7' in plain) instruction else MinecraftInstruction.Opaque(
                (if (returning) "return run " else "") + parts.dropLast(1).joinToString(" ") + " " + JSON.toJSONString(plain))
        }
        else -> instruction
    }

    private fun plainText(tag: Tag<*>, depth: Int = 0): String? {
        if (depth > 32) return null
        return when (tag) {
            is StringTag -> tag.value
            is ListTag -> {
                if (tag.isEmpty()) return null
                buildString { for (child in tag) append(plainText(child, depth + 1) ?: return null) }
            }
            is CompoundTag -> {
                if (tag.value.keys.any { it !in setOf("text", "type", "extra") }) return null
                val text = (tag["text"] as? StringTag)?.value ?: return null
                if (tag["type"] != null && (tag["type"] as? StringTag)?.value != "text") return null
                val extra = tag["extra"] ?: return text
                if (extra !is ListTag) return null
                text + (plainText(extra, depth + 1) ?: return null)
            }
            else -> null
        }
    }

    /** Interpreted NBT can contain new frame reads. A plain NBT component only reads its address. */
    fun storageReadsStayInside(payload: String, allowed: (String) -> Boolean): Boolean {
        fun safe(value: Tag<*>?, depth: Int): Boolean {
            if (depth > 32) return false
            return when (value) {
                is StringTag -> true
                is ListTag -> value.all { safe(it, depth + 1) }
                is CompoundTag -> {
                    val content = when {
                        value["text"] is StringTag -> setOf("text")
                        value["keybind"] is StringTag -> setOf("keybind")
                        value["score"] is CompoundTag -> setOf("score")
                        value["nbt"] is StringTag && value["storage"] is StringTag &&
                            (value["interpret"] == null || value["interpret"] == ByteTag(0)) -> {
                            if ((value["storage"] as StringTag).value == "mcfpp:system" &&
                                !allowed((value["nbt"] as StringTag).value)) return false
                            setOf("nbt", "storage", "plain", "interpret")
                        }
                        else -> return false
                    }
                    value.value.keys.all { it in content || it == "type" ||
                        it in setOf("extra", "separator") && safe(value[it], depth + 1) }
                }
                else -> false
            }
        }
        return runCatching { safe(NbtEncoding.parse(payload), 0) }.getOrDefault(false)
    }
}
