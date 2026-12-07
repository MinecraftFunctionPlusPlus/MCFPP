package top.mcfpp.mni.expand

import top.mcfpp.mni.api.*

internal class CodeTypeValidator(private val fail: (Code, String) -> Nothing) {
    private val types = linkedMapOf<TypeKey, ImmutableTypeRef<*>>()
    private var graph: FrozenTypeGraph? = null

    fun type(ref: TypeRef<*>, code: Code): ImmutableTypeRef<*> {
        val descriptor = ref as ImmutableTypeRef<*>
        if (types[descriptor.key] === descriptor) return descriptor
        val owner = descriptor.graph
        if (owner != null) {
            if (!owner.owns(descriptor)) fail(code, "Type is not a canonical frozen handle")
            if (graph != null && graph !== owner) fail(code, "Type belongs to another frozen domain")
            if (graph == null && types.isNotEmpty()) fail(code, "Type belongs to another frozen domain")
            graph = owner
        } else if (graph != null) fail(code, "Type belongs to another frozen domain")
        val previous = types.putIfAbsent(descriptor.key, descriptor)
        if (previous != null && previous.kind != descriptor.kind) fail(code, "Conflicting descriptors for one actual type")
        return previous ?: descriptor
    }

    fun nonVoid(ref: TypeRef<*>, code: Code) =
        if (type(ref, code).kind == TypeKind.VOID) fail(code, "A value cannot have void type") else Unit

    fun same(expected: TypeRef<*>, actual: TypeRef<*>, code: Code) {
        type(expected, code)
        type(actual, code)
        if (!expected.sameType(actual)) fail(code, "Actual type mismatch: expected ${expected.name()}, got ${actual.name()}")
    }

    fun assignable(expected: TypeRef<*>, actual: TypeRef<*>, code: Code) {
        type(actual, code)
        if (!type(expected, code).isAssignableFrom(actual)) fail(code, "Actual type is not assignable to ${expected.name()}")
    }

}
