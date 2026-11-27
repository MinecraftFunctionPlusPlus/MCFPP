package top.mcfpp.backend

import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.StringTag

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

internal fun CompoundTag.appendNbtStrings(key: String, values: List<String>): Boolean {
    if (values.isEmpty()) return true
    val current = this[key]
    if (current != null && (current !is ListTag || current.value.any { it !is StringTag })) return false
    val existing = (current as? ListTag)?.value.orEmpty().filterIsInstance<StringTag>()
    val names = existing.mapTo(hashSetOf()) { it.value }
    put(key, ListTag(existing + values.filter(names::add).map(::StringTag)))
    return true
}
