package top.mcfpp.compiler

/** The caller checks the exact compiler-owned collection shape before reading any content. */
@Suppress("UNCHECKED_CAST")
internal fun listRestoration(target: List<*>, saved: List<Any?>, fixedSize: Boolean = false): () -> Unit {
    val mutable = target as MutableList<Any?>
    return if (fixedSize) {
        { saved.forEachIndexed { index, element -> mutable[index] = element } }
    } else {
        {
            mutable.clear()
            mutable.addAll(saved)
        }
    }
}

/** Entries are kept in iteration order without hashing keys during capture. */
@Suppress("UNCHECKED_CAST")
internal fun mapRestoration(target: Map<*, *>, saved: List<Pair<Any?, Any?>>): () -> Unit {
    val mutable = target as MutableMap<Any?, Any?>
    return {
        mutable.clear()
        saved.forEach { (key, value) -> mutable[key] = value }
    }
}

@Suppress("UNCHECKED_CAST")
internal fun setRestoration(target: Set<*>, saved: List<Any?>): () -> Unit {
    val mutable = target as MutableSet<Any?>
    return {
        mutable.clear()
        mutable.addAll(saved)
    }
}

internal fun primitiveArrayRestoration(target: Any): () -> Unit = when (target) {
    is ByteArray -> {
        val saved = target.copyOf()
        val restore: () -> Unit = { saved.copyInto(target) }
        restore
    }
    is IntArray -> {
        val saved = target.copyOf()
        val restore: () -> Unit = { saved.copyInto(target) }
        restore
    }
    is LongArray -> {
        val saved = target.copyOf()
        val restore: () -> Unit = { saved.copyInto(target) }
        restore
    }
    else -> error("Unsupported primitive array")
}
