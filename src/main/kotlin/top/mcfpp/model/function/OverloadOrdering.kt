package top.mcfpp.model.function

/** Rank both live and frozen declarations with the same conversion and specificity rules. */
internal data class RankedOverload<C, T>(
    val declaration: C,
    val ranks: List<Int>,
    val targets: List<T>,
    val defaults: Int
)

internal object OverloadOrdering {
    fun <C, T> best(matches: List<RankedOverload<C, T>>, isSubtype: (T, T) -> Boolean): List<RankedOverload<C, T>> {
        fun better(left: RankedOverload<C, T>, right: RankedOverload<C, T>): Boolean {
            if (left.ranks.size != right.ranks.size) return false
            val ranks = left.ranks.zip(right.ranks)
            if (ranks.all { (a, b) -> a <= b } && ranks.any { (a, b) -> a < b }) return true
            if (left.ranks != right.ranks || left.targets.size != right.targets.size) return false
            val targets = left.targets.zip(right.targets)
            if (!targets.all { (a, b) -> isSubtype(a, b) }) return false
            if (targets.any { (a, b) -> !isSubtype(b, a) }) return true
            return left.defaults < right.defaults
        }
        return matches.filter { candidate -> matches.none { it !== candidate && better(it, candidate) } }
    }
}
