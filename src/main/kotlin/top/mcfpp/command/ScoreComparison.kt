package top.mcfpp.command

internal object ScoreComparison {
    fun between(left: String, right: String, operation: String): String {
        val test = if (operation == "!=") "unless" else "if"
        val relation = if (operation == "==" || operation == "!=") "=" else operation
        return "$test score $left $relation $right"
    }

    /** Keep the score test for inclusive extremes, since the score can be absent. */
    fun againstLiteral(operation: String, value: Int, literalOnLeft: Boolean = false, score: () -> String): String? {
        val relation = if (literalOnLeft) when (operation) {
            "<" -> ">"
            "<=" -> ">="
            ">" -> "<"
            ">=" -> "<="
            else -> operation
        } else operation
        val range = when (relation) {
            "==", "!=" -> value.toString()
            "<" -> if (value == Int.MIN_VALUE) return null else "..${value - 1}"
            ">" -> if (value == Int.MAX_VALUE) return null else "${value + 1}.."
            "<=" -> "..$value"
            ">=" -> "$value.."
            else -> return null
        }
        val test = if (relation == "!=") "unless" else "if"
        return "$test score ${score()} matches $range"
    }
}
