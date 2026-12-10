package top.mcfpp.command

import top.mcfpp.Project
import top.mcfpp.analysis.ProviderNode
import top.mcfpp.analysis.ProviderOp
import top.mcfpp.analysis.ValueCheckRelation
import top.mcfpp.analysis.PrimitiveTypes.float
import top.mcfpp.analysis.PrimitiveTypes.int
import top.mcfpp.type.TypeId

/** The scalar provider expressions shared by the MathData backend and Typed IR fusion. */
internal enum class MathProvider(val implementation: String, val result: TypeId, vararg arguments: TypeId) {
    ABS_INT("absInt", int, int),
    ABS_FLOAT("absFloat", float, float),
    MIN_INT("minInt", int, int, int),
    MAX_INT("maxInt", int, int, int),
    MIN_FLOAT("minFloat", float, float, float),
    MAX_FLOAT("maxFloat", float, float, float),
    FLOOR("floor", float, float),
    CEIL("ceil", float, float),
    TRUNCATE("trunc", float, float),
    ROUND("round", float, float),
    SQRT("sqrt", float, float),
    SIN("sin", float, float),
    COS("cos", float, float),
    POW_INT("powInt", int, int, int),
    POW_FLOAT_INT("powFloatInt", float, float, int),
    POW_FLOAT("powFloat", float, float, float),
    NROOT("nroot", float, float, int),
    HYPOT_2("hypot2", float, float, float),
    HYPOT_3("hypot3", float, float, float, float),
    FLOOR_DIV("floorDiv", int, int, int),
    FLOOR_MOD("floorMod", int, int, int);

    val inputs = arguments.toList()

    fun expression(operands: List<ProviderNode> = inputs.indices.map { ProviderNode.Input(it) }): ProviderNode = when (this) {
        ABS_INT, ABS_FLOAT -> op(ProviderOp.ABS, operands)
        MIN_INT, MIN_FLOAT -> op(ProviderOp.MIN, operands)
        MAX_INT, MAX_FLOAT -> op(ProviderOp.MAX, operands)
        FLOOR -> op(ProviderOp.FLOOR, operands)
        CEIL -> op(ProviderOp.CEIL, operands)
        TRUNCATE -> op(ProviderOp.TRUNCATE, operands)
        ROUND -> op(ProviderOp.ROUND, operands)
        SQRT -> op(ProviderOp.SQRT, operands)
        SIN -> op(ProviderOp.SIN, operands)
        COS -> op(ProviderOp.COS, operands)
        HYPOT_2, HYPOT_3 -> op(ProviderOp.LENGTH, operands)
        FLOOR_DIV -> op(ProviderOp.FLOOR_DIV, operands)
        FLOOR_MOD -> op(ProviderOp.FLOOR_MOD, operands)
        POW_INT, POW_FLOAT -> op(ProviderOp.POW, operands)
        POW_FLOAT_INT, NROOT -> signedPower(operands[0], operands[1])
    }

    /** Keep the zero seeded by a separately materialized call for these invalid inputs. */
    fun inlineExpression(operands: List<ProviderNode>): ProviderNode {
        val result = expression(operands)
        if (!Project.config.behavior.checkedMath) return result
        val x = operands[0]
        return when (this) {
            SQRT -> ProviderNode.Conditional(
                ProviderNode.ValueCheck(floating = true, ValueCheckRelation.AT_LEAST, x, zeroFloat),
                result,
                zeroFloat,
            )
            POW_FLOAT, POW_FLOAT_INT -> {
                val y = operands[1]
                if (isNonzeroLiteral(x) || isNonzeroLiteral(y)) return result
                val exponentZero = if (this == POW_FLOAT_INT) equalsZero(floating = false, y, zeroInt)
                    else equalsZero(floating = true, y, zeroFloat)
                val undefined = op(ProviderOp.ALL_OF, listOf(equalsZero(floating = true, x, zeroFloat), exponentZero))
                ProviderNode.Conditional(undefined, zeroFloat, result)
            }
            else -> result
        }
    }

    fun argumentError(knownFloat: (Int) -> Float?, knownInt: (Int) -> Int?): String? = when (this) {
        SQRT -> if ((knownFloat(0) ?: 0f) < 0f) "sqrt requires x >= 0" else null
        ABS_INT -> if (knownInt(0) == Int.MIN_VALUE) "abs result exceeds the int range" else null
        POW_INT -> when {
            (knownInt(1) ?: 0) < 0 -> "Integer pow requires a nonnegative exponent"
            knownInt(0) == 0 && knownInt(1) == 0 -> "pow(0, 0) is undefined"
            else -> null
        }
        POW_FLOAT_INT, POW_FLOAT -> if (knownFloat(0) == 0f && (knownFloat(1) == 0f || knownInt(1) == 0))
            "pow(0, 0) is undefined" else null
        NROOT -> when {
            (knownInt(1) ?: 2) < 2 -> "nroot requires n >= 2"
            (knownFloat(0) ?: 0f) < 0f && knownInt(1)?.rem(2) == 0 -> "An even root requires x >= 0"
            else -> null
        }
        FLOOR_DIV, FLOOR_MOD -> if (knownInt(1) == 0) "Division by zero" else null
        else -> null
    }

    private fun signedPower(x: ProviderNode, n: ProviderNode): ProviderNode {
        val exponent = op(ProviderOp.FROM_INT, listOf(n))
        val negative = op(ProviderOp.INVERTED, listOf(
            ProviderNode.ValueCheck(floating = true, ValueCheckRelation.AT_LEAST, x, zeroFloat)
        ))
        if (this == NROOT) {
            val root = op(ProviderOp.POW, listOf(op(ProviderOp.ABS, listOf(x)), op(ProviderOp.DIV, listOf(oneFloat, exponent))))
            val parity = op(ProviderOp.MOD, listOf(n, two))
            val odd = ProviderNode.ValueCheck(floating = false, ValueCheckRelation.EQUAL, parity, one)
            val signAllowed = op(ProviderOp.ANY_OF, listOf(op(ProviderOp.INVERTED, listOf(negative)), odd))
            val valid = op(ProviderOp.ALL_OF, listOf(
                ProviderNode.ValueCheck(floating = false, ValueCheckRelation.AT_LEAST, n, two),
                signAllowed,
            ))
            val signed = ProviderNode.Conditional(negative, op(ProviderOp.NEGATE, listOf(root)), root)
            return ProviderNode.Conditional(valid, signed, zeroFloat)
        }
        val magnitude = op(ProviderOp.POW, listOf(op(ProviderOp.ABS, listOf(x)), exponent))
        // Converting the exponent to float can round away the low bit of a large integer.
        val parity = op(ProviderOp.FLOOR_MOD, listOf(n, two))
        val odd = ProviderNode.ValueCheck(floating = false, ValueCheckRelation.EQUAL, parity, one)
        val negativeOdd = op(ProviderOp.ALL_OF, listOf(negative, odd))
        return ProviderNode.Conditional(negativeOdd, op(ProviderOp.NEGATE, listOf(magnitude)), op(ProviderOp.POW, listOf(x, exponent)))
    }

    companion object {
        private val byImplementation = entries.associateBy { it.implementation }
        private val zeroFloat = ProviderNode.Literal(0.0f)
        private val oneFloat = ProviderNode.Literal(1.0f)
        private val zeroInt = ProviderNode.Literal(0L)
        private val one = ProviderNode.Literal(1L)
        private val two = ProviderNode.Literal(2L)

        fun find(implementation: String): MathProvider? = byImplementation[implementation]

        private fun isNonzeroLiteral(node: ProviderNode): Boolean =
            node is ProviderNode.Literal && !node.isZero

        private fun equalsZero(floating: Boolean, node: ProviderNode, zero: ProviderNode) =
            ProviderNode.ValueCheck(floating, ValueCheckRelation.EQUAL, node, zero)

        private fun op(op: ProviderOp, operands: List<ProviderNode>) = ProviderNode.Operation(op, operands)
    }
}
