package top.mcfpp.command

import top.mcfpp.optimization.mir.ExecuteClause
import top.mcfpp.optimization.mir.MirLocation

internal object ScoreComparison {
    fun between(left: String, right: String, operation: String): String {
        val test = if (operation == "!=") "unless" else "if"
        val relation = if (operation == "==" || operation == "!=") "=" else operation
        return "$test score $left $relation $right"
    }

    /** Keep the score test for inclusive extremes, since the score can be absent. */
    fun againstLiteral(operation: String, value: Int, literalOnLeft: Boolean = false, score: () -> String): String? {
        val (range, negated) = literalTest(operation, value, literalOnLeft) ?: return null
        return "${if (negated) "unless" else "if"} score ${score()} matches $range"
    }

    fun matches(operation: String, value: Int, literalOnLeft: Boolean = false,
                score: () -> MirLocation.Score): ExecuteClause.IfScoreMatches? {
        val (range, negated) = literalTest(operation, value, literalOnLeft) ?: return null
        return ExecuteClause.IfScoreMatches(negated, score(), range)
    }

    private fun literalTest(operation: String, value: Int, literalOnLeft: Boolean): Pair<String, Boolean>? {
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
        return range to (relation == "!=")
    }
}
