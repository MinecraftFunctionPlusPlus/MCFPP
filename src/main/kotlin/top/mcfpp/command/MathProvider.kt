package top.mcfpp.command

import top.mcfpp.analysis.ProviderNode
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
        ABS_INT, ABS_FLOAT -> op("abs", operands)
        MIN_INT, MIN_FLOAT -> op("min", operands)
        MAX_INT, MAX_FLOAT -> op("max", operands)
        TRUNCATE -> op("truncate", operands)
        HYPOT_2, HYPOT_3 -> op("length", operands)
        FLOOR_DIV -> op("floor_div", operands)
        FLOOR_MOD -> op("floor_mod", operands)
        POW_INT, POW_FLOAT -> op("pow", operands)
        POW_FLOAT_INT, NROOT -> signedPower(operands[0], operands[1])
        else -> op(implementation, operands)
    }

    /** Keep the zero seeded by a separately materialized call for these invalid inputs. */
    fun inlineExpression(operands: List<ProviderNode>): ProviderNode {
        val result = expression(operands)
        val x = operands[0]
        return when (this) {
            SQRT -> op("conditional", listOf(op("float:>=", listOf(x, zeroFloat)), result, zeroFloat))
            POW_FLOAT, POW_FLOAT_INT -> {
                val y = operands[1]
                if (isNonzeroLiteral(x) || isNonzeroLiteral(y)) return result
                val exponentZero = if (this == POW_FLOAT_INT) equalsZero("int", y, zeroInt)
                    else equalsZero("float", y, zeroFloat)
                val undefined = op("all_of", listOf(equalsZero("float", x, zeroFloat), exponentZero))
                op("conditional", listOf(undefined, zeroFloat, result))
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
        val exponent = op("from_int", listOf(n))
        val negative = op("inverted", listOf(op("float:>=", listOf(x, zeroFloat))))
        if (this == NROOT) {
            val root = op("pow", listOf(op("abs", listOf(x)), op("/", listOf(ProviderNode.Literal("1.0"), exponent))))
            val parity = op("%", listOf(n, two))
            val odd = op("int:==", listOf(parity, one, one))
            val signAllowed = op("any_of", listOf(op("inverted", listOf(negative)), odd))
            val valid = op("all_of", listOf(op("int:>=", listOf(n, two)), signAllowed))
            val signed = op("conditional", listOf(negative, op("negate", listOf(root)), root))
            return op("conditional", listOf(valid, signed, zeroFloat))
        }
        val magnitude = op("pow", listOf(op("abs", listOf(x)), exponent))
        // Converting the exponent to float can round away the low bit of a large integer.
        val parity = op("floor_mod", listOf(n, two))
        val odd = op("int:==", listOf(parity, one, one))
        val negativeOdd = op("all_of", listOf(negative, odd))
        return op("conditional", listOf(negativeOdd, op("negate", listOf(magnitude)), op("pow", listOf(x, exponent))))
    }

    companion object {
        private val byImplementation = entries.associateBy { it.implementation }
        private val zeroFloat = ProviderNode.Literal("0.0")
        private val zeroInt = ProviderNode.Literal("0")
        private val one = ProviderNode.Literal("1")
        private val two = ProviderNode.Literal("2")

        fun find(implementation: String): MathProvider? = byImplementation[implementation]

        private fun isNonzeroLiteral(node: ProviderNode) =
            node is ProviderNode.Literal && node.text.toDoubleOrNull()?.let { it != 0.0 } == true

        private fun equalsZero(type: String, node: ProviderNode, zero: ProviderNode) =
            op("$type:==", listOf(node, zero, zero))

        private fun op(name: String, operands: List<ProviderNode>) = ProviderNode.Operation(name, operands)
    }
}
