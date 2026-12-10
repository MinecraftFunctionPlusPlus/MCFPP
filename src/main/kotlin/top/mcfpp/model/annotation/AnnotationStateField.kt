package top.mcfpp.model.annotation

import kotlin.reflect.KMutableProperty0
import kotlin.reflect.KProperty0

/** A provider declares the backing properties that comprise its compiler-owned state. */
class AnnotationStateField internal constructor(private val property: KProperty0<*>, internal val compilerFact: Boolean = false) {
    val name: String get() = property.name
    internal val isMutable: Boolean get() = property is KMutableProperty0<*>
    internal fun read(): Any? = property.get()

    /** Mutable slots retain their original references during an in-place transaction rollback. */
    internal fun restore(value: Any?) {
        @Suppress("UNCHECKED_CAST")
        (property as? KMutableProperty0<Any?>)?.set(value)
    }

    /** Portable shells must already contain the right immutable values. */
    internal fun restorePortable(value: Any?) {
        if (property is KMutableProperty0<*>) restore(value)
        else if (!sameImmutableState(read(), value))
            throw AnnotationCopyException("Immutable annotation state '$name' differs from its allocated shell")
    }

    private fun sameImmutableState(left: Any?, right: Any?): Boolean = left === right || when (left) {
        is String, is Boolean, is Byte, is Short, is Int, is Long, is Float, is Double, is Char,
        is top.mcfpp.analysis.CompilerValue, is top.mcfpp.type.TypeId -> left == right
        is List<*> -> right is List<*> && left.size == right.size &&
            left.indices.all { index -> sameImmutableState(left[index], right[index]) }
        is Set<*> -> right is Set<*> && left.size == right.size &&
            left.all { item -> right.any { candidate -> sameImmutableState(item, candidate) } }
        is Map<*, *> -> right is Map<*, *> && left.size == right.size &&
            left.entries.all { (key, value) -> right.containsKey(key) && sameImmutableState(value, right[key]) }
        else -> false
    }
}
