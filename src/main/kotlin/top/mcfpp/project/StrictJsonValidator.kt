package top.mcfpp.project

/**
 * RFC 8259 strict JSON validator with duplicate object key detection and trailing-token rejection.
 * Rejects comments, trailing commas, single-quoted strings, and duplicate keys without requiring Jackson.
 */
internal object StrictJsonValidator {
    fun validate(text: String, sourceName: String) {
        val parser = Parser(text, sourceName)
        parser.skipWhitespace()
        if (parser.eof()) throw IllegalArgumentException("$sourceName: empty JSON document")
        parser.parseValue()
        parser.skipWhitespace()
        if (!parser.eof()) throw IllegalArgumentException("$sourceName: unexpected trailing JSON at offset ${parser.pos}")
    }

    private class Parser(private val text: String, private val sourceName: String) {
        var pos = 0

        fun eof(): Boolean = pos >= text.length

        private fun fail(message: String): Nothing =
            throw IllegalArgumentException("$sourceName: $message at offset $pos")

        fun skipWhitespace() {
            while (pos < text.length) {
                when (text[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        fun parseValue() {
            skipWhitespace()
            if (eof()) fail("unexpected end of JSON input")
            when (text[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> expectLiteral("true")
                'f' -> expectLiteral("false")
                'n' -> expectLiteral("null")
                '-', in '0'..'9' -> parseNumber()
                else -> fail("unexpected character '${text[pos]}'")
            }
        }

        private fun parseObject() {
            pos++ // '{'
            skipWhitespace()
            if (!eof() && text[pos] == '}') {
                pos++
                return
            }
            val keys = HashSet<String>()
            while (true) {
                skipWhitespace()
                if (eof() || text[pos] != '"') fail("expected string object key")
                val key = parseString()
                if (!keys.add(key)) fail("duplicate JSON key '$key'")
                skipWhitespace()
                if (eof() || text[pos] != ':') fail("expected ':' after key '$key'")
                pos++
                parseValue()
                skipWhitespace()
                if (eof()) fail("unterminated JSON object")
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return
                    }
                    else -> fail("expected ',' or '}' in object")
                }
            }
        }

        private fun parseArray() {
            pos++ // '['
            skipWhitespace()
            if (!eof() && text[pos] == ']') {
                pos++
                return
            }
            while (true) {
                parseValue()
                skipWhitespace()
                if (eof()) fail("unterminated JSON array")
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return
                    }
                    else -> fail("expected ',' or ']' in array")
                }
            }
        }

        private fun parseString(): String {
            pos++ // opening '"'
            val out = StringBuilder()
            while (pos < text.length) {
                val c = text[pos++]
                when {
                    c == '"' -> return out.toString()
                    c == '\\' -> {
                        if (eof()) fail("unterminated escape sequence")
                        when (val esc = text[pos++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) fail("incomplete unicode escape")
                                val hex = text.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16) ?: fail("invalid unicode escape '\\u$hex'")
                                out.append(code.toChar())
                                pos += 4
                            }
                            else -> fail("invalid escape character '\\$esc'")
                        }
                    }
                    c < ' ' -> fail("unescaped control character in string")
                    else -> out.append(c)
                }
            }
            fail("unterminated JSON string")
        }

        private fun parseNumber() {
            if (text[pos] == '-') pos++
            if (eof()) fail("invalid number")
            if (text[pos] == '0') {
                pos++
            } else if (text[pos] in '1'..'9') {
                while (!eof() && text[pos] in '0'..'9') pos++
            } else {
                fail("invalid number")
            }
            if (!eof() && text[pos] == '.') {
                pos++
                if (eof() || text[pos] !in '0'..'9') fail("expected digit after decimal point")
                while (!eof() && text[pos] in '0'..'9') pos++
            }
            if (!eof() && (text[pos] == 'e' || text[pos] == 'E')) {
                pos++
                if (!eof() && (text[pos] == '+' || text[pos] == '-')) pos++
                if (eof() || text[pos] !in '0'..'9') fail("expected digit in exponent")
                while (!eof() && text[pos] in '0'..'9') pos++
            }
        }

        private fun expectLiteral(literal: String) {
            if (!text.regionMatches(pos, literal, 0, literal.length)) fail("expected '$literal'")
            pos += literal.length
        }
    }
}
