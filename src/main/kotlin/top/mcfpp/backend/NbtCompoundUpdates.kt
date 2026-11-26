package top.mcfpp.backend

import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag

/** Apply literal data modifications to a private copy of a compound. */
internal fun CompoundTag.setNbtField(fields: List<String>, value: Tag<*>): Boolean {
    var parent = this
    for (field in fields.dropLast(1)) {
        parent = when (val child = parent[field]) {
            null -> CompoundTag().also { parent.put(field, it) }
            is CompoundTag -> child
            else -> return false
        }
    }
    parent.put(fields.last(), value.copy())
    return true
}

internal fun CompoundTag.mergeNbtFields(source: CompoundTag) {
    for ((key, incoming) in source.value) {
        val old = this[key]
        if (old is CompoundTag && incoming is CompoundTag) old.mergeNbtFields(incoming)
        else put(key, incoming.copy())
    }
}
