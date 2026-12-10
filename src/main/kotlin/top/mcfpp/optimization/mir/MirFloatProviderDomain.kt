package top.mcfpp.optimization.mir

/** Checks whether moving a float provider preserves which inputs are in its domain. */
internal object MirFloatProviderDomain {
    fun unrestricted(node: Any?, requireFallback: Boolean = false): Boolean = unrestricted(node, requireFallback, depth = 0)

    private fun unrestricted(node: Any?, requireFallback: Boolean, depth: Int): Boolean {
        if (depth > 64) return false
        if (node is Number) return node.toFloat().isFinite()
        if (node !is Map<*, *>) return false
        fun value(name: String) = unrestricted(node[name], requireFallback, depth + 1)
        fun optional(name: String) = name !in node || value(name)
        fun number(name: String): Float? = when (val raw = node[name]) {
            is Number -> raw.toFloat().takeIf { it.isFinite() }
            is Map<*, *> -> if ((raw["type"] as? String)?.removePrefix("minecraft:") == "constant")
                (raw["value"] as? Number)?.toFloat()?.takeIf { it.isFinite() } else null
            else -> null
        }
        fun predicate(pred: Any?, predDepth: Int): Boolean {
            if (predDepth > 64 || pred !is Map<*, *>) return false
            return when ((pred["type"] as? String)?.removePrefix("minecraft:")) {
                "inverted" -> predicate(pred["term"], predDepth + 1)
                "all_of", "any_of" -> (pred["terms"] as? List<*>)?.all { predicate(it, predDepth + 1) } == true
                "int_value_check", "float_value_check" -> {
                    val test = pred["test"]
                    unrestricted(pred["value"], requireFallback, depth + 1) &&
                        if (test is Map<*, *> && "type" !in test) {
                            test.keys.all { it == "min" || it == "max" } &&
                                test.values.all { unrestricted(it, requireFallback, depth + 1) }
                        } else unrestricted(test, requireFallback, depth + 1)
                }
                else -> false
            }
        }
        return when ((node["type"] as? String)?.removePrefix("minecraft:")) {
            "constant" -> node["value"] is Number && value("value")
            "storage", "score" -> if (requireFallback) "fallback" in node && value("fallback") else optional("fallback")
            "negate", "abs", "sin", "cos", "from_int", "ceil", "floor", "round", "truncate" -> value("input")
            "length", "add", "mul", "min", "max" -> (node["inputs"] as? List<*>)?.let {
                it.isNotEmpty() && it.all { item -> unrestricted(item, requireFallback, depth + 1) }
            } == true
            "sub" -> value("left") && value("right")
            "div", "mod", "floor_div", "floor_mod" -> value("left") && number("right")?.let { it != 0f } == true
            "sqrt" -> number("input")?.let { it >= 0f } == true
            "conditional" -> predicate(node["condition"], depth + 1) && value("on_true") && optional("on_false")
            "number_dispatcher" -> optional("default") &&
                (node["cases"] as? List<*>)?.all {
                    it is Map<*, *> && predicate(it["condition"], depth + 1) &&
                        unrestricted(it["value"], requireFallback, depth + 1)
                } == true
            else -> false
        }
    }
}
