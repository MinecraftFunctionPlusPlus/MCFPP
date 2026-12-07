package top.mcfpp.cli.repl

import top.mcfpp.library.syntax.lookupName
import org.antlr.v4.runtime.ParserRuleContext
import org.jline.reader.Candidate
import org.jline.reader.Completer
import org.jline.reader.CompletingParsedLine
import org.jline.reader.EOFError
import org.jline.reader.Highlighter
import org.jline.reader.LineReader
import org.jline.reader.Parser
import org.jline.utils.AttributedString
import org.jline.utils.AttributedStringBuilder
import org.jline.utils.AttributedStyle
import top.mcfpp.antlr.mcfppLexer as L
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.antlr.singleExpression

internal class ReplEditor(
    private val version: String,
    private val symbols: () -> ReplSymbols,
) : Parser, Highlighter, Completer {
    private val builtins by lazy { ReplBuiltinMembers() }
    private var previousBuffer: String? = null
    private var previousSpans = emptyList<ReplSyntax.Span>()

    override fun parse(line: String, cursor: Int, context: Parser.ParseContext): CompletingParsedLine {
        if (context == Parser.ParseContext.ACCEPT_LINE && !isReplCommand(line) && ReplSyntax.read(line, version) == ReplSyntax.Input.Incomplete)
            throw EOFError(-1, -1, "Incomplete MCFPP input")
        // JLine's editable buffer counts code points. Kotlin string slices use UTF-16 offsets.
        val position = if (context == Parser.ParseContext.COMPLETE || context == Parser.ParseContext.ACCEPT_LINE) {
            line.offsetByCodePoints(0, cursor.coerceIn(0, line.codePointCount(0, line.length)))
        } else cursor.coerceIn(0, line.length)
        var start = position
        var end = position
        while (start > 0 && identifierPart(line.codePointBefore(start))) start -= Character.charCount(line.codePointBefore(start))
        while (end < line.length && identifierPart(line.codePointAt(end))) end += Character.charCount(line.codePointAt(end))
        if (start > 0 && line[start - 1] == ':' && isReplCommand(line)) start--
        return Word(line, position, start, end)
    }

    override fun highlight(reader: LineReader, buffer: String): AttributedString = styled(buffer)

    internal fun styled(buffer: String): AttributedString {
        if (isReplCommand(buffer)) return AttributedString(buffer, keyword)
        val styled = AttributedStringBuilder()
        var offset = 0
        for (span in spans(buffer)) {
            styled.append(buffer.substring(offset, span.start), AttributedStyle.DEFAULT)
            styled.append(buffer.substring(span.start, span.end), style(span.type))
            offset = span.end
        }
        return styled.append(buffer.substring(offset), AttributedStyle.DEFAULT).toAttributedString()
    }

    override fun complete(reader: LineReader, line: org.jline.reader.ParsedLine, candidates: MutableList<Candidate>) {
        val word = line as Word
        val prefix = word.word().take(word.wordCursor())
        candidates += suggestions(word.buffer, word.start, word.position, word.end)
            .filter { it.name.startsWith(prefix) }.distinctBy { it.name }.sortedBy { it.name }
            .map { Candidate(it.name, it.name, it.kind, it.type, null, null, false) }
    }

    internal fun suggestions(buffer: String, start: Int, cursor: Int, end: Int): List<ReplSymbols.Entry> {
        val before = buffer.substring(0, start)
        if (isReplCommand(buffer)) return replCommands.keys.map { ReplSymbols.Entry(it, "REPL") }
        if (spans(buffer).any { cursor > it.start && cursor <= it.end && style(it.type) in nonCodeStyles }) return emptyList()
        val state = symbols()
        val currentLine = before.substringAfterLast('\n')
        val inImport = importPrefix.matches(currentLine)
        val qualifier = qualified.find(before)?.groupValues?.get(1)
        if (qualifier != null) return state.namespaces[qualifier]?.values.orEmpty().toList()
        if (inImport) {
            val namespacePrefix = currentLine.substringAfter("import").trimStart()
            return state.namespaces.keys.filter { it.startsWith(namespacePrefix) }
                .mapNotNull { it.removePrefix(namespacePrefix).substringBefore('.').takeIf(String::isNotEmpty) }
                .map { ReplSymbols.Entry(it, "namespace") }
        }
        val local = localEntries(buffer.replaceRange(start, end, completionMarker), start)
        val receiver = receiverExpression.find(before)?.groupValues?.get(1)
        if (receiver != null) {
            val chain = receiver.split(chainSeparator)
            var type = (local[chain.first()] ?: state.visible[chain.first()])?.type ?: return emptyList()
            for (member in chain.drop(1)) type = members(type, state, local).firstOrNull { it.name == member }?.type ?: return emptyList()
            return members(type, state, local)
        }
        return local.values.toList() + state.visible.values +
            ReplSyntax.keywords.map { ReplSymbols.Entry(it, "keyword") } +
            state.namespaces.keys.map { ReplSymbols.Entry(it.substringBefore('.'), "namespace") }
    }

    private fun members(type: String, state: ReplSymbols, local: Map<String, ReplSymbols.Entry>): List<ReplSymbols.Entry> {
        val name = type.substringBefore('<').removeSuffix("?")
        val canonical = (local[name] ?: state.visible[name])?.takeIf { it.kind == "type" }?.type ?: name
        return state.members[canonical]?.values.orEmpty().toList() + builtins.members(canonical)
    }

    private fun localEntries(source: String, position: Int): Map<String, ReplSymbols.Entry> {
        val lexed = ReplSyntax.lex(source)
        val closers = ArrayDeque<String>()
        for (span in lexed.spans) when (span.type) {
            L.LCURL, L.MultiLineStrExprStart, L.OrgCommandExprStart, L.COMMAND_BLOCK_OPEN -> closers.addLast("}")
            L.LPAREN -> closers.addLast(")")
            L.LSQUARE, L.NBT_BYTE_ARRAY_BEGIN, L.NBT_INT_ARRAY_BEGIN, L.NBT_LONG_ARRAY_BEGIN -> closers.addLast("]")
            L.RCURL, L.RPAREN, L.RSQUARE -> if (closers.isNotEmpty()) closers.removeLast() else Unit
        }
        val closed = if (closers.isEmpty()) lexed else ReplSyntax.lex(source + "\n" + closers.reversed().joinToString("\n"))
        val tree = ReplSyntax.parse(closed, arrayListOf(), editor = true)
        val entries = linkedMapOf<String, ReplSymbols.Entry>()
        fun add(token: org.antlr.v4.runtime.Token?, kind: String, type: String?) {
            if (token == null || token.tokenIndex < 0 || token.text == completionMarker || closed.start(token) >= position) return
            entries[token.text] = ReplSymbols.Entry(token.text, kind, type)
        }
        fun visit(node: ParserRuleContext) {
            if (closed.start(node.start) > position) return
            val scope = node is P.BlockContext || node is P.CurlBlockContext || node is P.InlineLambdaContext ||
                node is P.TemplateBodyContext || node is P.TypeDeclarationContext
            if (scope && node.stop != null && closed.end(node.stop) < position) return
            when (node) {
                is P.FieldDeclarationContext -> add(node.Identifier()?.symbol, "variable", node.type()?.text ?: node.expression()?.let(::infer))
                is P.ParameterContext -> add(node.Identifier()?.symbol, "parameter", node.type()?.text)
                is P.ReadOnlyParameterContext -> add(node.Identifier()?.symbol, "parameter", node.type()?.text ?: "type")
                is P.ContextParameterContext -> add(node.Identifier()?.symbol, "parameter", node.type()?.text)
                is P.LambdaParameterContext -> add(node.Identifier()?.symbol, "parameter", node.type()?.text)
            }
            node.children.orEmpty().filterIsInstance<ParserRuleContext>().forEach(::visit)
        }
        visit(tree)
        return entries
    }

    private fun infer(expression: P.ExpressionContext): String? {
        val text = expression.text
        return when {
            text.startsWith("[") -> "list"
            text.startsWith("\"") || text.startsWith("'") -> "string"
            text == "true" || text == "false" -> "bool"
            text.toIntOrNull() != null -> "int"
            text.toFloatOrNull() != null -> "float"
            else -> singleExpression<P.FunctionCallContext>(expression)?.namespaceID()?.lookupName
        }
    }

    private fun spans(buffer: String): List<ReplSyntax.Span> {
        if (previousBuffer != buffer) {
            previousBuffer = buffer
            previousSpans = ReplSyntax.lex(buffer).spans
        }
        return previousSpans
    }

    private data class Word(val buffer: String, val position: Int, val start: Int, val end: Int) : CompletingParsedLine {
        override fun word() = buffer.substring(start, end)
        override fun wordCursor() = position - start
        override fun wordIndex() = 0
        override fun words() = listOf(word())
        override fun line() = buffer
        override fun cursor() = buffer.codePointCount(0, position)
        override fun escape(candidate: CharSequence, complete: Boolean) = candidate
        override fun rawWordCursor() = buffer.codePointCount(start, position)
        override fun rawWordLength() = buffer.codePointCount(start, end)
    }

    companion object {
        private val keyword = AttributedStyle.DEFAULT.foreground(AttributedStyle.CYAN).bold()
        private val type = AttributedStyle.DEFAULT.foreground(AttributedStyle.BLUE).bold()
        private val literal = AttributedStyle.DEFAULT.foreground(AttributedStyle.GREEN)
        private val comment = AttributedStyle.DEFAULT.faint()
        private val command = AttributedStyle.DEFAULT.foreground(AttributedStyle.YELLOW)
        private val interpolation = AttributedStyle.DEFAULT.foreground(AttributedStyle.MAGENTA)
        private val nonCodeStyles = setOf(comment, literal, command)
        private const val completionMarker = "__mcfpp_completion__"
        private const val identifier = "[\\p{L}_][\\p{L}\\p{Nd}_]*"
        private val qualified = Regex("($identifier(?:\\.$identifier)*):$")
        private val importPrefix = Regex("\\s*import\\s+(?:$identifier(?:\\.$identifier)*\\.?)?")
        private val receiverExpression = Regex("($identifier(?:\\??\\.$identifier)*)\\??\\.\\s*$")
        private val chainSeparator = Regex("\\??\\.")
        private fun identifierPart(code: Int) = code == '_'.code || Character.isLetterOrDigit(code)

        private fun style(token: Int): AttributedStyle = when (token) {
            in L.VEC..L.LONGARRAY, L.VecType -> type
            in L.TRUE..L.NULL, in L.NBTByte..L.FloatConstant, L.LineString, L.RelativeValue, L.TargetSelector,
            L.TRIPLE_QUOTE_OPEN, L.TRIPLE_QUOTE_CLOSE, L.MultiLineStrText, L.MultiLineStringQuote,
            L.DOUBLE_QUOTE_OPEN, L.DOUBLE_QUOTE_CLOSE -> literal
            in L.THIS..L.NAMESPACE -> keyword
            L.LINE_COMMENT, L.DOC_COMMENT -> comment
            L.OrgCommandText, L.COMMAND_BLOCK_OPEN -> command
            L.MultiLineStrExprStart, L.OrgCommandExprStart -> interpolation
            else -> AttributedStyle.DEFAULT
        }
    }
}
