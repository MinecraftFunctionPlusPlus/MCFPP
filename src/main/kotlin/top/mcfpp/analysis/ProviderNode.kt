package top.mcfpp.analysis

internal enum class ValueCheckRelation { AT_MOST, AT_LEAST, EQUAL }

internal enum class ProviderOp(val mcName: String, val eagerFloat: Boolean = false) {
    ADD("add", eagerFloat = true),
    SUB("sub", eagerFloat = true),
    MUL("mul", eagerFloat = true),
    DIV("div", eagerFloat = true),
    MOD("mod"),
    FLOOR_DIV("floor_div"),
    FLOOR_MOD("floor_mod"),
    POW("pow", eagerFloat = true),
    FROM_INT("from_int", eagerFloat = true),
    FROM_FLOAT("from_float"),
    NEGATE("negate", eagerFloat = true),
    ABS("abs", eagerFloat = true),
    FLOOR("floor", eagerFloat = true),
    CEIL("ceil", eagerFloat = true),
    TRUNCATE("truncate", eagerFloat = true),
    ROUND("round", eagerFloat = true),
    SQRT("sqrt", eagerFloat = true),
    SIN("sin", eagerFloat = true),
    COS("cos", eagerFloat = true),
    MIN("min", eagerFloat = true),
    MAX("max", eagerFloat = true),
    LENGTH("length", eagerFloat = true),
    INVERTED("inverted"),
    ALL_OF("all_of"),
    ANY_OF("any_of"),
}

/** Operands are indexed into NumberProvider.inputs so ordinary IR visitors see every read. */
internal sealed class ProviderNode(val children: List<ProviderNode> = emptyList()) {
    val size: Double = 1.0 + children.sumOf { it.size }
    val depth: Int = 1 + (children.maxOfOrNull { it.depth } ?: 0)

    data class Literal(val value: Number) : ProviderNode() {
        val isZero: Boolean
            get() = when (value) {
                is Float -> value == 0f
                is Double -> value == 0.0
                else -> value.toLong() == 0L
            }
        val asLong: Long?
            get() = when (value) {
                is Long -> value
                is Int -> value.toLong()
                else -> null
            }
        val asFloat: Float
            get() = when (value) {
                is Float -> value
                is Double -> value.toFloat()
                else -> value.toLong().toFloat()
            }
        val isFinite: Boolean
            get() = when (value) {
                is Float -> value.isFinite()
                is Double -> value.isFinite()
                else -> true
            }
    }

    data class Input(val index: Int) : ProviderNode()

    data class ValueCheck(
        val floating: Boolean,
        val relation: ValueCheckRelation,
        val value: ProviderNode,
        val bound: ProviderNode,
    ) : ProviderNode(listOf(value, bound))

    data class Conditional(
        val condition: ProviderNode,
        val onTrue: ProviderNode,
        val onFalse: ProviderNode,
    ) : ProviderNode(listOf(condition, onTrue, onFalse))

    data class Dispatcher(
        val cases: List<Pair<ProviderNode, ProviderNode>>,
        val default: ProviderNode,
    ) : ProviderNode(cases.flatMap { listOf(it.first, it.second) } + default)

    data class Operation(val op: ProviderOp, val operands: List<ProviderNode>) : ProviderNode(operands)

    fun mapChildren(transform: (ProviderNode) -> ProviderNode): ProviderNode = when (this) {
        is Literal, is Input -> this
        is ValueCheck -> copy(value = transform(value), bound = transform(bound))
        is Conditional -> copy(condition = transform(condition), onTrue = transform(onTrue), onFalse = transform(onFalse))
        is Dispatcher -> copy(cases = cases.map { (c, v) -> transform(c) to transform(v) }, default = transform(default))
        is Operation -> copy(operands = operands.map(transform))
    }

    companion object {
        const val MAX_DEPTH = 24
    }
}

internal data class NumberProvider(
    val result: Int,
    val type: top.mcfpp.type.TypeId,
    val expression: ProviderNode,
    val inputs: List<ValueRef>,
    val materialize: Boolean = false,
) : Instruction
