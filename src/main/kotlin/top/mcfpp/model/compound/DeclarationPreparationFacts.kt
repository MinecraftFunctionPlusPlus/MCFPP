package top.mcfpp.model.compound

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.type.TypeId

/** Immutable values and identity leaves; comparison never calls a compiler object's equals/hashCode. */
internal sealed class RawPreparationFact {
    class Identity internal constructor(val value: Any?) : RawPreparationFact() {
        override fun equals(other: Any?) = other is Identity && value === other.value
        override fun hashCode() = System.identityHashCode(value)
    }
    class Scalar internal constructor(val value: Any?) : RawPreparationFact() {
        init {
            check(value == null || value is String || value is Boolean || value is Long || value is Int) {
                "Invalid raw preparation scalar"
            }
        }
        override fun equals(other: Any?) = other is Scalar && value == other.value
        override fun hashCode() = value?.hashCode() ?: 0
    }

    /** Owned primitive input buffers avoid one boxed fact and list slot per source code point. */
    sealed class Buffer : RawPreparationFact() {
        class Bytes internal constructor(value: ByteArray) : Buffer() {
            private val data = value.copyOf()
            private val hash = data.contentHashCode()
            override fun equals(other: Any?) = other is Bytes && data.contentEquals(other.data)
            override fun hashCode() = hash
        }
        class Chars internal constructor(value: CharArray) : Buffer() {
            private val data = value.copyOf()
            private val hash = data.contentHashCode()
            override fun equals(other: Any?) = other is Chars && data.contentEquals(other.data)
            override fun hashCode() = hash
        }
        class Ints internal constructor(value: IntArray) : Buffer() {
            private val data = value.copyOf()
            private val hash = data.contentHashCode()
            override fun equals(other: Any?) = other is Ints && data.contentEquals(other.data)
            override fun hashCode() = hash
        }
    }
    class Sequence internal constructor(values: List<RawPreparationFact>) : RawPreparationFact() {
        val values: List<RawPreparationFact> = java.util.List.copyOf(values)
        private val hash = this.values.hashCode()
        override fun equals(other: Any?) = other is Sequence && hash == other.hash && values == other.values
        override fun hashCode() = hash
    }
    class Unordered internal constructor(values: List<RawPreparationFact>) : RawPreparationFact() {
        val values: List<RawPreparationFact> = java.util.List.copyOf(values)
        private val hash = this.values.sumOf { it.hashCode() }
        private val counts by lazy { this.values.groupingBy { it }.eachCount() }
        override fun equals(other: Any?): Boolean = other is Unordered && hash == other.hash && counts == other.counts
        override fun hashCode() = hash
    }

    companion object {
        private val absent = Scalar(null)
        private val enabled = Scalar(true)
        private val disabled = Scalar(false)

        fun identity(value: Any?) = Identity(value)
        fun scalar(value: Any?) = when (value) {
            null -> absent
            is Boolean -> if (value) enabled else disabled
            else -> Scalar(value)
        }
        fun buffer(value: ByteArray): RawPreparationFact = Buffer.Bytes(value)
        fun buffer(value: CharArray): RawPreparationFact = Buffer.Chars(value)
        fun buffer(value: IntArray): RawPreparationFact = Buffer.Ints(value)
        fun sequence(values: List<RawPreparationFact>) = Sequence(values)
        fun row(vararg values: RawPreparationFact) = Sequence(values.asList())
        fun unordered(values: List<RawPreparationFact>) = Unordered(values)

        fun closed(value: Any?): RawPreparationFact = ClosedFactCapture().closed(value)
    }
}

/** A capture shares closed facts by identity without retaining mutable compiler models. */
internal class ClosedFactCapture {
    private val facts = java.util.IdentityHashMap<Any, RawPreparationFact>()

    fun closed(value: Any?): RawPreparationFact {
        val identity = value ?: error("Template checkpoint cannot capture specialization payload")
        return facts[identity] ?: capture(identity).also { facts[identity] = it }
    }

    /** Sealed compiler payloads own their collections; validate erased members before use. */
    private fun capture(value: Any): RawPreparationFact {
        fun tagged(name: String, vararg values: RawPreparationFact) = RawPreparationFact.row(RawPreparationFact.scalar(name), *values)
        fun items(values: List<*>, convert: (Any?) -> RawPreparationFact) = RawPreparationFact.sequence(values.map(convert))
        return when (value) {
            CompilerValue.NullValue -> tagged("null")
            is CompilerValue.Integral -> tagged("int", RawPreparationFact.scalar(value.value))
            is CompilerValue.FloatBits -> tagged("float", RawPreparationFact.scalar(value.bits))
            is CompilerValue.DoubleBits -> tagged("double", RawPreparationFact.scalar(value.bits))
            is CompilerValue.Bool -> tagged("bool", RawPreparationFact.scalar(value.value))
            is CompilerValue.Text -> tagged("text", RawPreparationFact.scalar(value.value))
            is CompilerValue.Nbt -> tagged("nbt", RawPreparationFact.scalar(value.snbt))
            is CompilerValue.TypeValue -> tagged("type", closed(value.id))
            is CompilerValue.Typed -> tagged("typed", closed(value.type), closed(value.payload))
            is CompilerValue.Sequence -> tagged(
                "sequence",
                items(value.elements as List<*>) {
                    check(it is CompilerValue)
                    closed(it)
                }
            )
            is CompilerValue.Record -> tagged(
                "record",
                RawPreparationFact.unordered(
                    (value.fields as Map<*, *>).entries.map {
                        check(it.key is String && it.value is CompilerValue)
                        RawPreparationFact.row(RawPreparationFact.scalar(it.key), closed(it.value))
                    }
                )
            )
            is TypeId.Builtin -> tagged("builtin", RawPreparationFact.scalar(value.key))
            is TypeId.Declaration -> tagged("declaration", RawPreparationFact.scalar(value.kind), RawPreparationFact.scalar(value.namespace), RawPreparationFact.scalar(value.name))
            is TypeId.Opaque -> tagged("opaque", RawPreparationFact.scalar(value.declaration))
            is TypeId.Applied -> tagged(
                "applied",
                closed(value.constructor),
                items(value.arguments as List<*>) {
                    check(it is TypeId)
                    closed(it)
                }
            )
            is TypeId.Specialized -> tagged(
                "specialized",
                closed(value.constructor),
                items(value.arguments as List<*>) {
                    check(it is CompilerValue)
                    closed(it)
                }
            )
            is TypeId.Union -> tagged(
                "union",
                RawPreparationFact.unordered(
                    (value.alternatives as Set<*>).map {
                        check(it is TypeId)
                        closed(it)
                    }
                )
            )
            else -> error("Template checkpoint cannot capture specialization payload")
        }
    }
}

/** Raw declaration facts are independent snapshots. Original entities appear only as identity leaves. */
internal class DeclarationPreparationFacts internal constructor(owner: DataTemplate, values: Map<String, RawPreparationFact>) {
    val owner = RawPreparationFact.identity(owner)
    val values: Map<String, RawPreparationFact> = java.util.Collections.unmodifiableMap(LinkedHashMap(values))
    internal fun extended(additional: Map<String, RawPreparationFact>) = DeclarationPreparationFacts(
        owner.value as DataTemplate,
        LinkedHashMap(values).apply { putAll(additional) }
    )
    override fun equals(other: Any?) = other is DeclarationPreparationFacts && owner == other.owner && values == other.values
    override fun hashCode() = 31 * owner.hashCode() + values.hashCode()
}
