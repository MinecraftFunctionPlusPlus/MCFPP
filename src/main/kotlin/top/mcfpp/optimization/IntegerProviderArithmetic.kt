package top.mcfpp.optimization

import top.mcfpp.analysis.ProviderOp
import top.mcfpp.command.MathProvider
/** Integer provider operators and range facts used to check their input domains. */
internal object IntegerProviderArithmetic {
    val intRange = Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
    val operations = setOf("+", "-", "*", "/", "%")

    fun nativeOp(operation: String): ProviderOp = when (operation) {
        "+" -> ProviderOp.ADD
        "-" -> ProviderOp.SUB
        "*" -> ProviderOp.MUL
        "/" -> ProviderOp.FLOOR_DIV
        "%" -> ProviderOp.FLOOR_MOD
        else -> error("Unsupported integer provider operation: $operation")
    }

    fun bounds(
        operation: String,
        left: LongRange,
        right: LongRange,
        rightExcluded: Set<Long> = emptySet(),
    ): LongRange? {
        val result = when (operation) {
            "+" -> left.first + right.first..left.last + right.last
            "-" -> left.first - right.last..left.last - right.first
            "*" -> endpoints(left, right, Long::times)
            "/", "%" -> {
                if (0L in right && 0L !in rightExcluded) return null
                if (operation == "%") return minOf(0L, right.first + 1)..maxOf(0L, right.last - 1)
                // An interval with holes still bounds the result, even when zero is excluded.
                val divisors = listOf(right.first, right.last, -1L, 1L).filter { it in right && it != 0L }
                if (divisors.isEmpty()) return null
                val quotients = divisors.flatMap { listOf(Math.floorDiv(left.first, it), Math.floorDiv(left.last, it)) }
                quotients.min()..quotients.max()
            }
            else -> return null
        }
        return result.takeIf { it.first in intRange && it.last in intRange } ?: intRange
    }

    fun callBounds(provider: MathProvider, arguments: List<LongRange>, excluded: List<Set<Long>>): LongRange? {
        val left = arguments[0]
        return when (provider) {
            MathProvider.MIN_INT -> minOf(left.first, arguments[1].first)..minOf(left.last, arguments[1].last)
            MathProvider.MAX_INT -> maxOf(left.first, arguments[1].first)..maxOf(left.last, arguments[1].last)
            MathProvider.ABS_INT -> 0L..intRange.last
            MathProvider.FLOOR_DIV, MathProvider.FLOOR_MOD -> bounds(
                if (provider == MathProvider.FLOOR_DIV) "/" else "%", left, arguments[1], excluded[1])
            MathProvider.POW_INT -> {
                val exponent = arguments[1]
                intRange.takeUnless { exponent.first < 0 || 0L in left && 0L in exponent &&
                    0L !in excluded[0] && 0L !in excluded[1] }
            }
            else -> null
        }
    }

    private fun endpoints(left: LongRange, right: LongRange, operation: (Long, Long) -> Long): LongRange {
        val values = listOf(operation(left.first, right.first), operation(left.first, right.last),
            operation(left.last, right.first), operation(left.last, right.last))
        return values.min()..values.max()
    }
}
