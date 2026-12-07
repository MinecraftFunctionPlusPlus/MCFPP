package top.mcfpp.library.syntax

import org.antlr.v4.runtime.Token
import top.mcfpp.antlr.mcfppParser as Parser

/** Scalar type literals share their parsed values between the compiler and the library bridge. */
data class ScalarTypeLiteral(val primitiveKey: String, val constant: ConstantValue) {
    companion object {
        fun parse(site: Parser.LiteralTypeContext): ScalarTypeLiteral {
            site.LineString()?.let { return ScalarTypeLiteral("string", ConstantValue.Text(decodeString(it.symbol))) }
            site.nbtBool()?.let { return ScalarTypeLiteral("bool", ConstantValue.Bool(it.TRUE() != null)) }
            when (val integral = IntegralLiteralSyntax.parse(site)) {
                is IntegralLiteralSyntax.Result.Value ->
                    return ScalarTypeLiteral(integral.kind.typeName, ConstantValue.Integral(integral.value))
                is IntegralLiteralSyntax.Result.Invalid -> throw IllegalArgumentException(integral.diagnostic)
                null -> Unit
            }
            val text = site.text
            return when (text.lastOrNull()?.lowercaseChar()) {
                'f' -> {
                    val value = text.dropLast(1).toFloatOrNull()
                    require(value != null && value.isFinite()) { "Float literal '$text' is outside the range of float" }
                    ScalarTypeLiteral("float", ConstantValue.FloatBits(value.toRawBits()))
                }
                else -> {
                    val value = text.removeSuffix("d").removeSuffix("D").toDoubleOrNull()
                    require(value != null && value.isFinite()) { "Double literal '$text' is outside the range of double" }
                    ScalarTypeLiteral("double", ConstantValue.DoubleBits(value.toRawBits()))
                }
            }
        }

        fun decodeString(token: Token): String = decodeString(token.text)

        fun decodeString(text: String): String {
            require(text.length >= 2 && text.first() == text.last() && text.first() in "\"'") { "Invalid quoted string" }
            return buildString {
                var index = 1
                while (index < text.lastIndex) {
                    val character = text[index++]
                    if (character != '\\') {
                        append(character)
                        continue
                    }
                    require(index < text.lastIndex) { "Incomplete string escape" }
                    val escaped = text[index++]
                    append(when (escaped) {
                        '\\', text.first() -> escaped
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        'b' -> '\b'
                        'f' -> '\u000c'
                        '$' -> {
                            require(text.getOrNull(index) == '{') { "Invalid string escape" }
                            escaped
                        }
                        'u' -> {
                            require(index + 4 <= text.lastIndex) { "Incomplete Unicode escape" }
                            val code = text.substring(index, index + 4).toIntOrNull(16)
                            require(code != null) { "Invalid Unicode escape" }
                            index += 4
                            code.toChar()
                        }
                        else -> throw IllegalArgumentException("Invalid string escape")
                    })
                }
            }
        }

        fun quote(value: String): String = buildString {
            append('"')
            value.forEachIndexed { index, character ->
                when (character) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    '\b' -> append("\\b")
                    '\u000c' -> append("\\f")
                    '$' -> {
                        if (value.getOrNull(index + 1) == '{') append('\\')
                        append(character)
                    }
                    else -> if (character.isISOControl()) append("\\u").append(character.code.toString(16).padStart(4, '0'))
                        else append(character)
                }
            }
            append('"')
        }
    }
}
