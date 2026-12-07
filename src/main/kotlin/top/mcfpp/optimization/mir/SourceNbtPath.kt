package top.mcfpp.optimization.mir

import top.mcfpp.backend.isSimpleNbtField
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.lib.IntPath
import top.mcfpp.lib.IteratorPath
import top.mcfpp.lib.MemberPath
import top.mcfpp.lib.NBTPath
import top.mcfpp.lib.NBTPredicatePath

/** Lower structured addresses directly. Only raw path fragments need the command grammar. */
internal fun NBTPath.toMirPath(): NbtPath? {
    if (pathList.isEmpty() || pathList.first() !is MemberPath) return null
    val segments = ArrayList<NbtSegment>(pathList.size)
    for (segment in pathList) {
        segments += when (segment) {
            is MemberPath -> {
                if (StorageAccess.snapshot(segment.value) == null) return null
                val name = segment.value.value.value
                if (!name.isSimpleNbtField(allowDollar = true)) return parseRawPath()
                NbtSegment.Field(name)
            }
            is IntPath -> {
                if (StorageAccess.snapshot(segment.value) == null) return null
                NbtSegment.Index(segment.value.value)
            }
            is IteratorPath -> NbtSegment.AllElements
            is NBTPredicatePath -> return parseRawPath()
            else -> return null
        }
    }
    return NbtPath(segments = segments)
}

private fun NBTPath.parseRawPath(): NbtPath? {
    val operand = pathToCommandPart()
    return if (operand.isMacro) null else NbtPathParser.parse(operand.toString())
}
