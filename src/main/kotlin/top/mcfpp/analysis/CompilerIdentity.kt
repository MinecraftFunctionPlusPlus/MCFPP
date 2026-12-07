package top.mcfpp.analysis

import top.mcfpp.type.TypeId

/** Sealed identity values own their collections. Check erased children before hashing them. */
internal fun visitCompilerIdentityChildren(identity: Any?, visit: (Any) -> Unit) {
    fun types(items: Iterable<*>) {
        items.forEach {
            check(it is TypeId) { "Invalid compiler type identity" }
            visit(it)
        }
    }

    fun values(items: Iterable<*>) {
        items.forEach {
            check(it is CompilerValue) { "Invalid compiler value identity" }
            visit(it)
        }
    }

    when (identity) {
        is TypeId.Builtin, is TypeId.Declaration, is TypeId.Opaque,
        CompilerValue.NullValue, is CompilerValue.Integral, is CompilerValue.FloatBits,
        is CompilerValue.DoubleBits, is CompilerValue.Bool, is CompilerValue.Text, is CompilerValue.Nbt -> Unit
        is TypeId.Applied -> {
            visit(identity.constructor)
            types(identity.arguments)
        }
        is TypeId.Specialized -> {
            visit(identity.constructor)
            values(identity.arguments)
        }
        is TypeId.Union -> types(identity.alternatives)
        is CompilerValue.TypeValue -> visit(identity.id)
        is CompilerValue.Typed -> {
            visit(identity.type)
            visit(identity.payload)
        }
        is CompilerValue.Sequence -> values(identity.elements)
        is CompilerValue.Record -> (identity.fields as Map<*, *>).forEach { (key, value) ->
            check(key is String && value is CompilerValue) { "Invalid compiler record identity" }
            visit(value)
        }
        else -> error("Unsupported compiler identity")
    }
}

/** A synchronous capture validates each immutable identity graph once. */
internal class CompilerIdentityValidator {
    private val validated = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())

    fun validate(identity: Any?) {
        val root = identity ?: error("Unsupported compiler identity")
        if (root in validated) return
        val pending = ArrayDeque<Any>()
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        pending.add(root)
        while (pending.isNotEmpty()) {
            val next = pending.removeLast()
            if (next in validated || !visited.add(next)) continue
            visitCompilerIdentityChildren(next, pending::add)
        }
        validated.addAll(visited)
    }
}

internal fun requireCompilerIdentity(identity: Any?) = CompilerIdentityValidator().validate(identity)
