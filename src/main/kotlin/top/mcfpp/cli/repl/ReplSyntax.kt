package top.mcfpp.cli.repl

import org.antlr.v4.runtime.BaseErrorListener
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.RecognitionException
import org.antlr.v4.runtime.Recognizer
import org.antlr.v4.runtime.Token
import org.antlr.v4.runtime.misc.Interval
import top.mcfpp.language.VersionPreprocessor
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser

internal object ReplSyntax {
    data class Problem(val line: Int, val column: Int, val message: String, val atEnd: Boolean = false)
    data class Span(val type: Int, val start: Int, val end: Int)
    data class Lexed(
        val tokens: CommonTokenStream,
        val spans: List<Span>,
        val offsets: IntArray,
        val problems: List<Problem>,
        val openMultiline: Boolean,
    ) {
        fun start(token: Token): Int = offsets[token.startIndex.coerceIn(0, offsets.lastIndex)]
        fun end(token: Token): Int = offsets[(token.stopIndex + 1).coerceIn(0, offsets.lastIndex)]
    }

    sealed interface Input {
        data object Empty : Input
        data object Incomplete : Input
        data class Invalid(val problem: Problem) : Input
        data class Ready(val source: String, val lexed: Lexed, val unit: mcfppParser.ReplUnitContext) : Input
    }

    // Use the generated lexer for strings, interpolation, command modes and identifier boundaries.
    // Capture skipped comments for coloring and keep the lexer usable after a stray closing brace.
    fun lex(source: String): Lexed {
        val offsets = IntArray(source.codePointCount(0, source.length) + 1)
        for (i in 0 until offsets.lastIndex) offsets[i + 1] = offsets[i] + Character.charCount(source.codePointAt(offsets[i]))
        val comments = arrayListOf<Span>()
        val errors = arrayListOf<Problem>()
        val lexer = object : mcfppLexer(CharStreams.fromString(source)) {
            override fun skip() {
                if (inputStream.getText(Interval.of(_tokenStartCharIndex, charIndex - 1)).startsWith("//"))
                    comments += Span(LINE_COMMENT, offsets[_tokenStartCharIndex], offsets[charIndex])
                super.skip()
            }

            override fun popMode(): Int = if (_modeStack.isEmpty) {
                errors += Problem(_tokenStartLine, _tokenStartCharPositionInLine, "Unexpected '}'")
                _mode
            } else super.popMode()
        }
        lexer.removeErrorListeners()
        lexer.addErrorListener(listener(errors))
        val tokens = CommonTokenStream(lexer).apply { fill() }
        val spans = tokens.tokens.filter { it.type != Token.EOF && it.startIndex <= it.stopIndex }.map {
            Span(it.type, offsets[it.startIndex], offsets[it.stopIndex + 1])
        } + comments
        if (lexer._mode == mcfppLexer.InterpolatedLineString) {
            val quote = tokens.tokens.last { it.type == mcfppLexer.DOUBLE_QUOTE_OPEN }
            errors += Problem(quote.line, quote.charPositionInLine, "Unclosed string literal")
        }
        val openMultiline = lexer._mode in listOf(mcfppLexer.MultiLineString, mcfppLexer.CommandBlock) ||
            lexer._modeStack.contains(mcfppLexer.MultiLineString) || lexer._modeStack.contains(mcfppLexer.CommandBlock)
        return Lexed(tokens, spans.sortedBy(Span::start), offsets, errors, openMultiline)
    }

    fun read(raw: String, version: String): Input {
        val source = try {
            VersionPreprocessor.process(raw, version)
        } catch (failure: VersionPreprocessor.Error) {
            return if (failure.message == "Missing #endif") Input.Incomplete
            else Input.Invalid(Problem(failure.line, 0, failure.message.orEmpty()))
        }
        val lexed = lex(source)
        lexed.problems.firstOrNull()?.let { return Input.Invalid(it) }
        if (lexed.openMultiline) return Input.Incomplete
        if (lexed.tokens.tokens.none { it.type !in ignored }) return Input.Empty
        val errors = arrayListOf<Problem>()
        val unit = parse(lexed, errors)
        if (errors.isNotEmpty()) {
            return if (errors.all(Problem::atEnd)) Input.Incomplete else Input.Invalid(errors.first { !it.atEnd })
        }
        if (unit.replItem().lastOrNull()?.typeDeclaration()?.declarations()?.annotation() != null) return Input.Incomplete
        return Input.Ready(source, lexed, unit)
    }

    fun parse(lexed: Lexed, errors: MutableList<Problem>, editor: Boolean = false): mcfppParser.ReplUnitContext {
        lexed.tokens.seek(0)
        return mcfppParser(lexed.tokens).apply {
            removeErrorListeners()
            addErrorListener(listener(errors, lexed.tokens.tokens.lastOrNull { it.type !in ignored }?.tokenIndex))
            if (editor) enableEditorRecovery()
        }.replUnit()
    }

    val keywords: Set<String> = (mcfppLexer.THIS..mcfppLexer.NULL)
        .mapNotNull { mcfppLexer.VOCABULARY.getLiteralName(it)?.removeSurrounding("'") }.toSet() + "data"

    private val ignored = setOf(mcfppLexer.NL, mcfppLexer.SEMICOLON, Token.EOF)

    private fun listener(errors: MutableList<Problem>, lastToken: Int? = null) = object : BaseErrorListener() {
        override fun syntaxError(recognizer: Recognizer<*, *>, offendingSymbol: Any?, line: Int, charPositionInLine: Int,
            msg: String, e: RecognitionException?) {
            val token = offendingSymbol as? Token
            val atEnd = token?.type == Token.EOF || (token?.type == mcfppLexer.NL && token.tokenIndex > (lastToken ?: -1))
            errors += Problem(line, charPositionInLine, msg, atEnd)
        }
    }
}
