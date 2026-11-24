package top.mcfpp.optimization.mir

/** Index direct uses and observers of private NBT transports in the retained program. */
internal class MirTemporaryStorageUsage(effects: Sequence<MirEffects>, functions: Set<String>) {
    private class Node {
        val children = mutableMapOf<NbtSegment, Node>()
        var uses = 0
        var valueRead = false
    }

    private val storage = mutableMapOf<MirLocation.NbtTarget.Storage, Node>()
    private val dynamic = mutableMapOf<MirLocation.NbtTarget.Storage, MutableSet<NbtPath>>()
    private var opaque = false

    init {
        for (effect in effects) {
            if (effect.unknown || effect.dynamicCallPrefixes.isNotEmpty() || effect.calledTargets.any { it !in functions })
                opaque = true
            effect.nbtReads.forEach { record(it, valueRead = it in effect.nbtValueReads) }
            effect.nbtWrites.forEach { record(it, valueRead = false) }
        }
    }

    fun hasOnlyStoreAndLoad(location: MirLocation): Boolean {
        if (opaque) return false
        val address = location.nbtAddress() ?: return false
        val target = address.target as? MirLocation.NbtTarget.Storage ?: return false
        val path = canonical(target, address.path)
        if (dynamic[target]?.any(path::overlaps) == true) return false
        var node = storage[target] ?: return false
        for (segment in path.segments) {
            if (node.valueRead) return false
            node = node.children[segment] ?: return false
        }
        return node.uses == 2 && node.children.isEmpty()
    }

    private fun record(location: MirLocation, valueRead: Boolean) {
        val address = location.nbtAddress() ?: return
        val target = address.target as? MirLocation.NbtTarget.Storage ?: return
        val path = canonical(target, address.path)
        val filter = path.segments.indexOfFirst { it is NbtSegment.Filter }
        if (path.rootFilter != null || filter >= 0 || NbtSegment.AllElements in path.segments) {
            // A filter can inspect fields that are outside the address selected by its suffix.
            val observed = when {
                path.rootFilter != null -> NbtPath(segments = emptyList())
                filter >= 0 -> path.copy(segments = path.segments.take(filter))
                else -> path
            }
            dynamic.getOrPut(target) { hashSetOf() }.add(observed)
            return
        }
        var node = storage.getOrPut(target) { Node() }
        for (segment in path.segments) node = node.children.getOrPut(segment) { Node() }
        node.uses++
        node.valueRead = node.valueRead || valueRead
    }

    private fun canonical(target: MirLocation.NbtTarget.Storage, path: NbtPath): NbtPath {
        // Push and pop can expose the same frame under different indices.
        if (target.storage != SYSTEM_STORAGE || path.segments.firstOrNull() != NbtSegment.Field("stack_frame")) return path
        return when (path.segments.getOrNull(1)) {
            is NbtSegment.Index -> path.copy(segments = path.segments.take(1) + NbtSegment.Index(0) + path.segments.drop(2))
            else -> path
        }
    }
}
