package top.mcfpp.library.syntax

import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.antlr.mcfppParser as Parser

/** Parses the sign with the magnitude so that each signed minimum remains valid. */
object IntegralLiteralSyntax {
    enum class Kind(val typeName: String, val range: LongRange) {
        BYTE("byte", Byte.MIN_VALUE.toLong()..Byte.MAX_VALUE.toLong()),
        SHORT("short", Short.MIN_VALUE.toLong()..Short.MAX_VALUE.toLong()),
        INT("int", Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()),
        LONG("long", Long.MIN_VALUE..Long.MAX_VALUE)
    }

    sealed interface Result {
        data class Value(val kind: Kind, val value: Long) : Result
        data class Invalid(val diagnostic: String) : Result
    }

    fun parse(syntax: ParseTree): Result? {
        var node = syntax
        var negate = false
        while (true) {
            val kind = when (node) {
                is Parser.NbtByteContext -> Kind.BYTE
                is Parser.NbtShortContext -> Kind.SHORT
                is Parser.NbtIntContext -> Kind.INT
                is Parser.NbtLongContext -> Kind.LONG
                else -> null
            }
            if (kind != null) {
                val raw = node.text
                // Two explicit signs are an operation on an already parsed literal.
                if (negate && raw.startsWith('-')) return null
                val text = if (negate) "-$raw" else raw
                val digits = if (kind == Kind.INT) text else text.dropLast(1)
                val value = digits.toLongOrNull()
                return if (value != null && value in kind.range) Result.Value(kind, value)
                else Result.Invalid("Integer literal '$text' is outside the range of ${kind.typeName}")
            }
            if (node is Parser.UnaryExpressionContext && node.SUB() != null) {
                if (negate) return null
                negate = true
                node = node.unaryExpression()
            } else {
                if (node.childCount != 1) return null
                node = node.getChild(0)
            }
        }
    }
}
