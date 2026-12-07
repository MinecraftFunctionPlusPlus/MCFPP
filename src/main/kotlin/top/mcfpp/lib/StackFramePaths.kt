package top.mcfpp.lib

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.nbt.MCString
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.optimization.mir.NbtPathParser

private data class FrameIndex(val step: Int, val depth: Int)

private fun NBTPath.systemRootMember(): String? {
    if ((source as? StorageSource)?.storage != "mcfpp:system") return null
    val member = (pathList.firstOrNull() as? MemberPath)?.value ?: return null
    return if (StorageAccess.snapshot(member) == null) null else member.value.value
}

internal val NBTPath.isStackFramePath: Boolean
    get() {
        val name = systemRootMember() ?: return false
        return name == "stack_frame" || name.startsWith("stack_frame[")
    }

private fun NBTPath.frameIndex(): FrameIndex? {
    val name = systemRootMember() ?: return null
    if (name == "stack_frame") {
        val index = (pathList.getOrNull(1) as? IntPath)?.value ?: return null
        return if (StorageAccess.snapshot(index) != null && index.value >= 0) FrameIndex(1, index.value) else null
    }
    // An explicit raw NBT path component can carry both the field and its index.
    if ('[' !in name) return null
    val (depth, tail) = NbtPathParser.parse(name)?.asFrameSlot() ?: return null
    return if (tail.segments.isEmpty()) FrameIndex(0, depth) else null
}

internal val NBTPath.stackFrameDepth: Int get() = frameIndex()?.depth ?: 0

internal fun NBTPath.offsetStackFrame(offset: Int): NBTPath = clone().apply {
    if (offset == 0) return@apply
    val index = frameIndex() ?: return@apply
    val depth = index.depth + offset
    pathList[index.step] = if (index.step == 1) IntPath(MCInt(depth))
        else MemberPath(MCString(StringTag("stack_frame[$depth]")))
}

/** Rendered addresses occur in debugger metadata and captured MNI operands. Preserve the suffix verbatim. */
internal fun offsetStackFrameAddress(address: String, offset: Int): String {
    val prefix = "storage mcfpp:system stack_frame["
    if (offset == 0 || !address.startsWith(prefix)) return address
    val end = address.indexOf(']', prefix.length)
    if (end <= prefix.length) return address
    val digits = address.substring(prefix.length, end)
    if (digits.any { it !in '0'..'9' }) return address
    val depth = digits.toIntOrNull() ?: return address
    return address.replaceRange(prefix.length, end, (depth + offset).toString())
}
