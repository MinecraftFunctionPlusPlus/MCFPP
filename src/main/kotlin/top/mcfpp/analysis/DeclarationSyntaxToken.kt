package top.mcfpp.analysis

import org.antlr.v4.runtime.CharStream
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonToken
import org.antlr.v4.runtime.Token
import org.antlr.v4.runtime.TokenSource
import org.antlr.v4.runtime.misc.Interval
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.library.compiler.ProjectionSource

/** Admits compiler-owned token sources before consulting their public source APIs. */
internal class DeclarationSyntaxToken private constructor(
    val token: CommonToken,
    val lexer: TokenSource?,
    val stream: CharStream?,
    val name: String,
    val start: Int,
    val stop: Int,
    val line: Int,
    val column: Int,
    private val text: String,
) {
    fun spelling(): String = text

    companion object {
        // CharStreams selects a representation by code point width. Capture its actual classes
        // through the public factory so the compiler never depends on private ANTLR fields.
        private val sourceClasses: Set<Class<*>> = listOf("a", "\u0100", "\uD83D\uDE80")
            .mapTo(hashSetOf()) { CharStreams.fromString(it).javaClass }

        private fun requireSource(input: CharStream) {
            check(input is ProjectionSource || input.javaClass in sourceClasses) {
                "Unsupported declaration character stream"
            }
        }

        fun sourceInput(input: CharStream): Pair<String, String> {
            requireSource(input)
            if (input is ProjectionSource) return input.sourceName to input.text
            val count = input.size()
            return input.sourceName to if (count == 0) "" else input.getText(Interval.of(0, count - 1))
        }

        fun read(value: Token?): DeclarationSyntaxToken {
            check(value?.javaClass === CommonToken::class.java) { "Unsupported syntax token" }
            val token = value as CommonToken
            val lexer = token.tokenSource
            val stream = token.inputStream
            val projected = lexer is ProjectionSource
            check(lexer == null || lexer.javaClass === mcfppLexer::class.java || projected) {
                "Unsupported declaration token source"
            }
            check(lexer == null || if (projected) lexer === stream else lexer.inputStream === stream) {
                "Mismatched declaration lexer input"
            }
            stream?.let(::requireSource)
            return DeclarationSyntaxToken(token, lexer, stream, stream?.sourceName ?: "<declaration>",
                token.startIndex, token.stopIndex, token.line, token.charPositionInLine, token.text.orEmpty())
        }
    }
}
