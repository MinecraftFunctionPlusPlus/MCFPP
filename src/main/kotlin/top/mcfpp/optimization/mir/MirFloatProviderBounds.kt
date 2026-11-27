package top.mcfpp.optimization.mir

/** Bounds for providers whose materialized value can be substituted without losing a fallback. */
internal object MirFloatProviderBounds {
    private data class Range(val low: Float, val high: Float) {
        fun combine(other: Range, operation: (Float, Float) -> Float): Range? {
            val values = listOf(operation(low, other.low), operation(low, other.high),
                operation(high, other.low), operation(high, other.high))
            if (values.any { !it.isFinite() }) return null
            return Range(values.min(), values.max())
        }

        fun union(other: Range) = Range(minOf(low, other.low), maxOf(high, other.high))
    }

    private val zero = Range(0f, 0f)
    private val integers = Range(Int.MIN_VALUE.toFloat(), Int.MAX_VALUE.toFloat())
    private val floats = Range(-Float.MAX_VALUE, Float.MAX_VALUE)

    fun isFinite(node: Any?, source: Pair<Any?, Any?>? = null): Boolean {
        val known = source?.let { (reference, value) -> bounds(value, null)?.let { reference to it } }
        return bounds(node, known) != null
    }

    private fun bounds(node: Any?, known: Pair<Any?, Range>?): Range? {
        if (known != null && node == known.first) return known.second
        if (node is Number) return node.toFloat().takeIf(Float::isFinite)?.let { Range(it, it) }
        if (node !is Map<*, *>) return null
        fun value(key: String) = bounds(node[key], known)
        val type = (node["type"] as? String)?.removePrefix("minecraft:")
        return when (type) {
            "constant" -> value("value")
            "storage" -> if ("fallback" in node && value("fallback") == null) null else floats
            "score" -> if ("fallback" in node) value("fallback")?.union(integers) else integers
            "from_int" -> if (value("input") == null) null else integers
            "negate" -> value("input")?.let { Range(-it.high, -it.low) }
            "abs" -> value("input")?.let { Range(0f, maxOf(kotlin.math.abs(it.low), kotlin.math.abs(it.high))) }
            "sub", "div", "mod" -> {
                val left = value("left") ?: return null
                val right = value("right") ?: return null
                when {
                    type == "sub" -> left.combine(right, Float::minus)
                    right.low <= 0f && right.high >= 0f -> null
                    type == "div" -> left.combine(right, Float::div)
                    else -> {
                        val limit = maxOf(kotlin.math.abs(right.low), kotlin.math.abs(right.high))
                        Range(-limit, limit)
                    }
                }
            }
            "add", "mul", "min", "max" -> {
                val inputs = node["inputs"] as? List<*> ?: return null
                val operation: (Float, Float) -> Float = when (type) {
                    "add" -> Float::plus
                    "mul" -> Float::times
                    "min" -> ::minOf
                    else -> ::maxOf
                }
                var result = bounds(inputs.firstOrNull(), known) ?: return null
                for (input in inputs.drop(1))
                    result = result.combine(bounds(input, known) ?: return null, operation) ?: return null
                result
            }
            "conditional" -> {
                if (!safePredicate(node["condition"], known)) return null
                val alternative = if ("on_false" in node) value("on_false") ?: return null else zero
                value("on_true")?.union(alternative)
            }
            "number_dispatcher" -> {
                val cases = node["cases"] as? List<*> ?: return null
                var result = if ("default" in node) value("default") ?: return null else zero
                for (case in cases) {
                    if (case !is Map<*, *> || !safePredicate(case["condition"], known)) return null
                    result = result.union(bounds(case["value"], known) ?: return null)
                }
                result
            }
            else -> null
        }
    }

    private fun safePredicate(node: Any?, known: Pair<Any?, Range>?): Boolean {
        if (node !is Map<*, *>) return false
        return when ((node["type"] as? String)?.removePrefix("minecraft:")) {
            "inverted" -> safePredicate(node["term"], known)
            "all_of", "any_of" -> (node["terms"] as? List<*>)?.all { safePredicate(it, known) } == true
            "float_value_check", "int_value_check" -> {
                val test = node["test"]
                bounds(node["value"], known) != null && if (test is Map<*, *> && "type" !in test)
                    test.values.all { bounds(it, known) != null } else bounds(test, known) != null
            }
            else -> false
        }
    }
}
