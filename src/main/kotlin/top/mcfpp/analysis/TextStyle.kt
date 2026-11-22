package top.mcfpp.analysis

import top.mcfpp.backend.NbtEncoding
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPType
import top.mcfpp.util.NBTUtil.toJava

/** Public text properties read the style of the first component, with Minecraft defaults. */
enum class TextStyle(val key: String, val default: CompilerValue = CompilerValue.Bool(false)) {
    COLOR("color", CompilerValue.Text("white")),
    FONT("font", CompilerValue.Text("minecraft:default")),
    INSERTION("insertion", CompilerValue.Text("")),
    BOLD("bold"),
    ITALIC("italic"),
    UNDERLINED("underlined"),
    STRIKETHROUGH("strikethrough"),
    OBFUSCATED("obfuscated");

    val type: MCFPPType
        get() = if (default is CompilerValue.Text) MCFPPBaseType.String else MCFPPBaseType.Bool

    internal fun constant(snapshot: CompilerValue): CompilerValue? {
        val payload = (snapshot as? CompilerValue.Typed)?.payload ?: snapshot
        val nbt = payload as? CompilerValue.Nbt ?: return null
        val tag = runCatching { NbtEncoding.parse(nbt.snbt) }.getOrNull() as? ListTag ?: return null
        return read(tag)
    }

    internal fun read(components: ListTag): CompilerValue? {
        val field = (components.firstOrNull() as? CompoundTag)?.get(key) ?: return default
        return if (default is CompilerValue.Bool) (field.toJava() as? Number)?.let { CompilerValue.Bool(it.toInt() != 0) }
        else (field as? StringTag)?.let { CompilerValue.Text(it.value) }
    }

    companion object {
        fun named(key: String): TextStyle? = entries.firstOrNull { it.key == key }
    }
}
