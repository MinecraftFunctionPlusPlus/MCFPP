package top.mcfpp.optimization.mir

/** Checks whether moving a float provider preserves which inputs are in its domain. */
internal object MirFloatProviderDomain {
    fun unrestricted(node: Any?): Boolean {
        if (node is Number) return true
        if (node !is Map<*, *>) return false
        fun value(name: String) = unrestricted(node[name])
        fun optional(name: String) = name !in node || value(name)
        fun number(name: String) = (node[name] as? Number)?.toFloat()
        return when ((node["type"] as? String)?.removePrefix("minecraft:")) {
            "constant" -> value("value")
            "storage", "score" -> optional("fallback")
            "negate", "abs", "sin", "cos", "from_int", "ceil", "floor", "round", "truncate" -> value("input")
            "length", "add", "mul", "min", "max" -> (node["inputs"] as? List<*>)?.all(::unrestricted) == true
            "sub" -> value("left") && value("right")
            "div", "mod", "floor_div", "floor_mod" -> value("left") && number("right")?.let { it != 0f } == true
            "sqrt" -> number("input")?.let { it >= 0f } == true
            "conditional" -> value("on_true") && optional("on_false")
            "number_dispatcher" -> optional("default") &&
                (node["cases"] as? List<*>)?.all { it is Map<*, *> && unrestricted(it["value"]) } == true
            else -> false
        }
    }
}
