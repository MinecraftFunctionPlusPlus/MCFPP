package top.mcfpp.model.compound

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
            override fun equals(other: Any?) = other is Bytes && data.contentEquals(other.data)
            override fun hashCode() = data.contentHashCode()
        }
        class Chars internal constructor(value: CharArray) : Buffer() {
            private val data = value.copyOf()
            override fun equals(other: Any?) = other is Chars && data.contentEquals(other.data)
            override fun hashCode() = data.contentHashCode()
        }
        class Ints internal constructor(value: IntArray) : Buffer() {
            private val data = value.copyOf()
            override fun equals(other: Any?) = other is Ints && data.contentEquals(other.data)
            override fun hashCode() = data.contentHashCode()
        }
    }
    class Sequence internal constructor(values: List<RawPreparationFact>) : RawPreparationFact() {
        val values: List<RawPreparationFact> = java.util.List.copyOf(values)
        override fun equals(other: Any?) = other is Sequence && values == other.values
        override fun hashCode() = values.hashCode()
    }
    class Unordered internal constructor(values: List<RawPreparationFact>) : RawPreparationFact() {
        val values: List<RawPreparationFact> = java.util.List.copyOf(values)
        override fun equals(other: Any?): Boolean {
            if (other !is Unordered || values.size != other.values.size) return false
            val remaining = other.values.toMutableList()
            return values.all { value ->
                remaining.indexOf(value).let { index ->
                    if (index < 0) false else {
                        remaining.removeAt(index)
                        true
                    }
                }
            }
        }
        override fun hashCode() = values.sumOf { it.hashCode() }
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

        /** Sealed compiler payloads own their collections; validate erased members before use. */
        fun closed(value: Any?): RawPreparationFact {
            fun tagged(name: String, vararg values: RawPreparationFact) = row(scalar(name), *values)
            fun items(values: List<*>, convert: (Any?) -> RawPreparationFact) = sequence(values.map(convert))
            return when (value) {
                top.mcfpp.analysis.CompilerValue.NullValue -> tagged("null")
                is top.mcfpp.analysis.CompilerValue.Integral -> tagged("int", scalar(value.value))
                is top.mcfpp.analysis.CompilerValue.FloatBits -> tagged("float", scalar(value.bits))
                is top.mcfpp.analysis.CompilerValue.DoubleBits -> tagged("double", scalar(value.bits))
                is top.mcfpp.analysis.CompilerValue.Bool -> tagged("bool", scalar(value.value))
                is top.mcfpp.analysis.CompilerValue.Text -> tagged("text", scalar(value.value))
                is top.mcfpp.analysis.CompilerValue.Nbt -> tagged("nbt", scalar(value.snbt))
                is top.mcfpp.analysis.CompilerValue.TypeValue -> tagged("type", closed(value.id))
                is top.mcfpp.analysis.CompilerValue.Typed -> tagged("typed", closed(value.type), closed(value.payload))
                is top.mcfpp.analysis.CompilerValue.Sequence -> tagged(
                    "sequence",
                    items(value.elements as List<*>) {
                        check(it is top.mcfpp.analysis.CompilerValue)
                        closed(it)
                    }
                )
                is top.mcfpp.analysis.CompilerValue.Record -> tagged(
                    "record",
                    unordered(
                        (value.fields as Map<*, *>).entries.map {
                            check(it.key is String && it.value is top.mcfpp.analysis.CompilerValue)
                            row(scalar(it.key), closed(it.value))
                        }
                    )
                )
                is TypeId.Builtin -> tagged("builtin", scalar(value.key))
                is TypeId.Declaration -> tagged("declaration", scalar(value.kind), scalar(value.namespace), scalar(value.name))
                is TypeId.Opaque -> tagged("opaque", scalar(value.declaration))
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
                        check(it is top.mcfpp.analysis.CompilerValue)
                        closed(it)
                    }
                )
                is TypeId.Union -> tagged(
                    "union",
                    unordered(
                        (value.alternatives as Set<*>).map {
                            check(it is TypeId)
                            closed(it)
                        }
                    )
                )
                is TypeId.Selector -> tagged(
                    "selector",
                    scalar(value.limit),
                    scalar(value.isName),
                    value.entities?.let { names ->
                        items(names as List<*>) {
                            check(it is String)
                            scalar(it)
                        }
                    } ?: scalar(null)
                )
                else -> error("Template checkpoint cannot capture specialization payload")
            }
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
