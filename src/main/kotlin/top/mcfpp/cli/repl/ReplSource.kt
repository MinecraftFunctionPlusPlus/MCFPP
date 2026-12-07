package top.mcfpp.cli.repl

import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser.*
import top.mcfpp.syntax.DeclaredTypeSyntax

internal class ReplSource private constructor(private val pieces: List<Piece>) {
    constructor() : this(emptyList())

    private enum class Kind { NAMESPACE, IMPORT, ALIAS, STATEMENT, DECLARATION }

    private data class TypePart(val text: String, val reference: Boolean = false)
    private data class TypeSpelling(val parts: List<TypePart>) {
        fun expand(aliases: Map<String, TypeSpelling>, seen: Set<String> = emptySet()): String = buildString {
            for (part in parts) {
                val alias = if (part.reference && part.text !in seen) aliases[part.text] else null
                append(alias?.expand(aliases, seen + part.text) ?: part.text)
            }
        }
    }

    private data class Signature<T>(val name: String, val receiver: T?, val readonly: List<T>, val parameters: List<T>) {
        fun <R> mapTypes(transform: (T) -> R) = Signature(name, receiver?.let(transform), readonly.map(transform), parameters.map(transform))
    }

    private data class Piece(
        val submission: Int,
        val source: String,
        val index: Int,
        val start: Int,
        val end: Int,
        val kind: Kind,
        val header: String?,
        val signature: Signature<TypeSpelling>?,
        val alias: Pair<String, TypeSpelling>? = null,
    )

    fun add(input: ReplSyntax.Input.Ready, submission: Int): ReplSource {
        val next = pieces.toMutableList()
        val items = input.unit.replItem()
        val aliases = pieces.mapNotNull(Piece::alias).toMap() + items.mapNotNull { it.typealiasDeclaration()?.alias() }
        fun canonical(signature: Signature<TypeSpelling>) = signature.mapTypes { it.expand(aliases) }
        var annotations: ReplItemContext? = null
        for ((index, item) in items.withIndex()) {
            val declaration = item.typeDeclaration()?.declarations()
            if (declaration?.annotation() != null) {
                if (annotations == null) annotations = item
                continue
            }
            val kind = when {
                item.namespaceDeclaration() != null -> Kind.NAMESPACE
                item.importDeclaration() != null -> Kind.IMPORT
                item.typealiasDeclaration() != null -> Kind.ALIAS
                item.statement() != null -> Kind.STATEMENT
                else -> Kind.DECLARATION
            }
            val header = when (kind) {
                Kind.NAMESPACE -> item.namespaceDeclaration().namespacePath().text
                Kind.IMPORT -> item.importDeclaration().text.filterNot(Char::isWhitespace)
                else -> null
            }
            if (kind == Kind.NAMESPACE) {
                val previous = next.firstOrNull { it.kind == Kind.NAMESPACE }
                require(previous == null || previous.header == header) { "Use :reset before changing the session namespace" }
                if (previous != null) continue
            }
            if (kind == Kind.IMPORT && next.any { it.kind == kind && it.header == header }) continue
            val signature = declaration?.signature()
            val piece = Piece(submission, input.source, index, input.lexed.start((annotations ?: item).start),
                input.lexed.end(item.stop), kind, header, signature, item.typealiasDeclaration()?.alias())
            annotations = null
            val match = signature?.let(::canonical)
            val old = if (match == null) -1 else next.indexOfFirst { it.signature?.let(::canonical) == match }
            if (old == -1) next += piece else next[old] = piece
        }
        return ReplSource(next)
    }

    internal data class Location(val submission: Int, val line: Int, val column: Int)
    internal data class Rendered(val text: String, private val locations: List<Location>) {
        fun location(line: Int, column: Int): Location? =
            locations.getOrNull(line - 1)?.let { it.copy(column = it.column + column + 1) }
    }

    fun render(): Rendered {
        val ordered = pieces.sortedBy(Piece::kind)
        val output = StringBuilder()
        val locations = arrayListOf<Location>()
        var index = 0
        while (index < ordered.size) {
            val first = ordered[index]
            var last = first
            while (++index < ordered.size) {
                val next = ordered[index]
                if (last.submission != next.submission || last.index + 1 != next.index || last.end > next.start) break
                last = next
            }
            val source = first.source
            var line = source.take(first.start).count { it == '\n' } + 1
            val startOfLine = source.lastIndexOf('\n', first.start - 1) + 1
            val column = source.codePointCount(startOfLine, first.start)
            val lines = source.substring(first.start, last.end).trimEnd('\n', '\r').split('\n')
            for ((offset, text) in lines.withIndex()) {
                locations += Location(first.submission, line++, if (offset == 0) column else 0)
                output.appendLine(text)
            }
        }
        return Rendered(output.toString(), locations)
    }

    private fun DeclarationsContext.signature(): Signature<TypeSpelling>? {
        val part = functionDeclaration()?.functionDeclarationPart()
            ?: inlineFunctionDeclaration()?.functionDeclarationPart()
            ?: compileTimeFuncDeclaration()?.functionDeclarationPart()
            ?: nativeFuncDeclaration()?.functionDeclarationPart()
        if (part != null) return signature(part.Identifier().canonicalName, null, part.functionParams())
        extensionFunctionDeclaration()?.let { return signature(it.Identifier().canonicalName, it.type(), it.functionParams()) }
        nativeFuncDeclaration()?.receiverNativeFunctionDeclarationPart()?.let {
            return signature(it.Identifier()?.canonicalName ?: "map", it.type(), it.functionParams())
        }
        return null
    }

    private fun signature(name: String, receiver: TypeContext?, params: FunctionParamsContext): Signature<TypeSpelling> {
        val readonly = params.readOnlyParams()?.readOnlyParameterList()?.readOnlyParameter().orEmpty()
        val names = readonly.mapIndexed { index, parameter -> parameter.Identifier().canonicalName to "\u0000$index" }.toMap()
        return Signature(name, receiver?.spelling(names), readonly.map { it.type()?.spelling(names) ?: TypeSpelling(listOf(TypePart("type"))) },
            params.normalParams().parameterList()?.parameter().orEmpty().map { it.type().spelling(names) })
    }

    private fun TypealiasDeclarationContext.alias() = Identifier().canonicalName to type().spelling(emptyMap())

    private fun TypeContext.spelling(formals: Map<String, String>): TypeSpelling = TypeSpelling(buildList {
        DeclaredTypeSyntax.visitTokens(this@spelling) { token ->
            if (token.symbol.type != mcfppLexer.NL) {
                val reference = DeclaredTypeSyntax.isUnqualifiedReference(token)
                val formal = if (reference) formals[token.text] else null
                add(TypePart(formal ?: token.text, reference && formal == null))
            }
        }
    })
}
