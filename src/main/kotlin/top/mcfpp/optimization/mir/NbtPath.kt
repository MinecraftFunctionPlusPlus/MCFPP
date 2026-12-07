package top.mcfpp.optimization.mir

import top.mcfpp.backend.isSimpleNbtField
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.nbt.tags.CompoundTag

sealed interface NbtSegment {
    data class Field(val name: String) : NbtSegment
    data class Index(val index: Int) : NbtSegment
    data object AllElements : NbtSegment

    data class Filter(val tag: CompoundTag, val placement: Placement = Placement.LIST) : NbtSegment {
        enum class Placement { LIST, ATTACHED, DOTTED }
    }
}

data class NbtPath(val rootFilter: CompoundTag? = null, val segments: List<NbtSegment>) {
    private var sourceSpelling: String? = null

    private constructor(rootFilter: CompoundTag?, segments: List<NbtSegment>, source: String?) : this(rootFilter, segments) {
        sourceSpelling = source
    }

    fun render(): String = renderPath(allowDollar = false)

    /** Commands share operand spelling with generated macro and provider payloads. */
    internal fun renderOperand(): String = sourceSpelling ?: renderPath(allowDollar = true)

    internal fun inFrame(frame: Int): NbtPath {
        val spelling = sourceSpelling?.let { tail ->
            val separator = if (segments.firstOrNull() is NbtSegment.Field) "." else ""
            "stack_frame[$frame]$separator$tail"
        }
        return NbtPath(null, listOf(NbtSegment.Field("stack_frame"), NbtSegment.Index(frame)) + segments, spelling)
    }

    private fun renderPath(allowDollar: Boolean): String = buildString {
        rootFilter?.let { append(NbtEncoding.snbt(it)) }
        for (segment in segments) when (segment) {
            is NbtSegment.Field -> {
                if (isNotEmpty()) append('.')
                appendField(segment.name, allowDollar)
            }
            is NbtSegment.Index -> append('[').append(segment.index).append(']')
            NbtSegment.AllElements -> append("[]")
            is NbtSegment.Filter -> {
                val snbt = NbtEncoding.snbt(segment.tag)
                when (segment.placement) {
                    NbtSegment.Filter.Placement.LIST -> append('[').append(snbt).append(']')
                    NbtSegment.Filter.Placement.ATTACHED -> append(snbt)
                    NbtSegment.Filter.Placement.DOTTED -> append('.').append(snbt)
                }
            }
        }
    }

    /** A filter may match any candidate at its depth. A shorter address may contain the longer one. */
    fun overlaps(other: NbtPath): Boolean {
        var left = 0
        var right = 0
        while (left < segments.size && right < other.segments.size) {
            val a = segments[left]
            val b = other.segments[right]
            if (a.isCompoundMatch()) left++
            else if (b.isCompoundMatch()) right++
            else {
                if (a != b && !(a.isListMatch() && b.isElement()) && !(b.isListMatch() && a.isElement())) return false
                left++
                right++
            }
        }
        return true
    }

    /** Exact structural ancestry. An unconstrained root contains every filtered root. */
    fun isPrefixOf(other: NbtPath): Boolean {
        if (rootFilter != null && rootFilter != other.rootFilter) return false
        var index = 0
        for (segment in segments) {
            while (other.segments.getOrNull(index)?.isCompoundMatch() == true && other.segments[index] != segment) index++
            if (other.segments.getOrNull(index++) != segment) return false
        }
        return true
    }

    fun asFrameSlot(): Pair<Int, NbtPath>? {
        if (firstField() != "stack_frame") return null
        val index = (segments.getOrNull(1) as? NbtSegment.Index)?.index ?: return null
        if (index < 0) return null
        val tail = sourceSpelling?.substringAfter(']')
        return index to NbtPath(null, segments.drop(2),
            if (segments.getOrNull(2) is NbtSegment.Field) tail?.removePrefix(".") else tail)
    }

    fun fixedFieldChain(): List<String>? {
        if (rootFilter != null) return null
        return segments.map { (it as? NbtSegment.Field)?.name ?: return null }
    }

    /** Compound matching is equality for scalar tags. Collection patterns match subsets. */
    internal fun matchingScalar(value: top.mcfpp.nbt.tags.Tag<*>): NbtPath? {
        if (value.value !is Number && value.value !is String) return null
        val field = segments.lastOrNull() as? NbtSegment.Field ?: return null
        if (rootFilter != null || segments.any { it !is NbtSegment.Field && (it !is NbtSegment.Index || it.index < 0) }) return null
        val pattern = CompoundTag(field.name to value)
        val parent = segments.dropLast(1)
        return when (parent.lastOrNull()) {
            null -> NbtPath(pattern, emptyList())
            is NbtSegment.Field -> NbtPath(segments = parent + NbtSegment.Filter(pattern, NbtSegment.Filter.Placement.ATTACHED))
            else -> null
        }
    }

    fun firstField(): String? =
        if (rootFilter == null) (segments.firstOrNull() as? NbtSegment.Field)?.name else null

    private fun NbtSegment.isCompoundMatch() = this is NbtSegment.Filter && placement != NbtSegment.Filter.Placement.LIST
    private fun NbtSegment.isListMatch() = this is NbtSegment.AllElements || this is NbtSegment.Filter && !isCompoundMatch()
    private fun NbtSegment.isElement() = this is NbtSegment.Index || isListMatch()

    private fun StringBuilder.appendField(name: String, allowDollar: Boolean) {
        if (name.isSimpleNbtField(allowDollar)) {
            append(name)
            return
        }
        append('"')
        for (char in name) {
            when (char) {
                '"', '\\' -> append('\\').append(char)
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000c' -> append("\\f")
                else -> append(char)
            }
        }
        append('"')
    }

    internal companion object {
        fun parsed(root: CompoundTag?, segments: List<NbtSegment>, source: String) = NbtPath(root, segments, source)
    }
}

object NbtPathParser {
    fun parse(text: String): NbtPath? = if (text.isEmpty() || "$(" in text) null else Scanner(text).parse()

    private class Scanner(private val text: String) {
        private var cursor = 0
        private val next: Char? get() = text.getOrNull(cursor)

        fun parse(): NbtPath? {
            val root = if (next == '{') compound() ?: return null else null
            val segments = mutableListOf<NbtSegment>()
            if (root == null && next != '[') segments += field() ?: return null
            while (next != null) {
                val segment = when (next) {
                    '.' -> {
                        cursor++
                        if (next == '{') filter(NbtSegment.Filter.Placement.DOTTED) else field()
                    }
                    '[' -> bracket()
                    '{' -> if (segments.lastOrNull() is NbtSegment.Field)
                        filter(NbtSegment.Filter.Placement.ATTACHED) else null
                    else -> null
                } ?: return null
                segments += segment
            }
            return NbtPath.parsed(root, segments.toList(), text)
        }

        private fun field(): NbtSegment.Field? {
            val name = when (val quote = next) {
                '"', '\'' -> quoted(quote)
                else -> unquoted()
            } ?: return null
            return NbtSegment.Field(name)
        }

        private fun quoted(quote: Char): String? {
            cursor++
            return buildString {
                while (cursor < text.length) {
                    when (val char = text[cursor++]) {
                        quote -> return toString()
                        '\\' -> append(escape() ?: return null)
                        else -> append(char)
                    }
                }
                return null
            }
        }

        private fun escape(): Char? {
            return when (val char = text.getOrNull(cursor++)) {
                '\\', '"', '\'' -> char
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'b' -> '\b'
                'f' -> '\u000c'
                'u' -> {
                    var code = 0
                    repeat(4) {
                        val digit = text.getOrNull(cursor++)?.digitToIntOrNull(16) ?: return null
                        code = code * 16 + digit
                    }
                    code.toChar()
                }
                else -> null
            }
        }

        private fun unquoted(): String? {
            val start = cursor
            while (cursor < text.length) {
                val code = text.codePointAt(cursor)
                if (!Character.isLetterOrDigit(code) && text[cursor] !in "_+$-") break
                cursor += Character.charCount(code)
            }
            return if (cursor > start) text.substring(start, cursor) else null
        }

        private fun bracket(): NbtSegment? {
            cursor++
            val segment = when (next) {
                ']' -> NbtSegment.AllElements
                '{' -> filter(NbtSegment.Filter.Placement.LIST)
                else -> {
                    val start = cursor
                    if (next == '-' || next == '+') cursor++
                    while (next?.let { it in '0'..'9' } == true) cursor++
                    text.substring(start, cursor).toIntOrNull()?.let(NbtSegment::Index)
                }
            }
            if (next != ']' || segment == null) return null
            cursor++
            return segment
        }

        private fun filter(placement: NbtSegment.Filter.Placement) =
            compound()?.let { NbtSegment.Filter(it, placement) }

        private fun compound(): CompoundTag? {
            val start = cursor
            val closes = ArrayDeque<Char>()
            var quote: Char? = null
            while (cursor < text.length) {
                val ch = text[cursor++]
                if (quote != null) {
                    if (ch == '\\') cursor++ else if (ch == quote) quote = null
                    continue
                }
                when (ch) {
                    '"', '\'' -> quote = ch
                    '{' -> closes.addLast('}')
                    '[' -> closes.addLast(']')
                    '}', ']' -> {
                        if (closes.removeLastOrNull() != ch) return null
                        if (closes.isEmpty())
                            return runCatching { NbtEncoding.parse(text.substring(start, cursor)) as? CompoundTag }.getOrNull()
                    }
                }
            }
            return null
        }
    }
}

object StorageId {
    fun normalize(raw: String): String = if (':' in raw) raw else "minecraft:$raw"
}
