package top.mcfpp.doc

import java.io.Serializable
import top.mcfpp.syntax.DocumentationCommentSyntax

/** Markdown and block tags from an MCFPP documentation comment. */
class Document @JvmOverloads constructor(
    val markdown: String = "",
    tags: Collection<DocumentTag> = emptyList(),
    val problems: List<DocumentProblem> = emptyList(),
) : Serializable {
    val tags = ArrayList(tags)
    val isEmpty: Boolean get() = markdown.isBlank() && tags.isEmpty()

    /** Portable comment contents, without the source language's /// delimiters. */
    fun toSource(): String = buildString {
        append(markdown)
        for (tag in tags) {
            if (isNotEmpty()) append('\n')
            append('@').append(tag.tag)
            val subject = when (tag) {
                is ParamTag -> tag.param
                is ThrowsTag -> tag.exception
                is ContextTag -> tag.context
                is PropertyTag -> tag.property
                else -> ""
            }
            if (subject.isNotEmpty()) append(' ').append(subject)
            if (tag.content.isNotEmpty()) append(' ').append(tag.content)
        }
    }

    fun copy(): Document = Document(markdown, tags, problems)

    companion object {
        /** Accepts either a /// comment block or its plain Markdown contents. */
        @JvmStatic
        fun parse(input: String): Document = parseContents(input, stripPrefix = true)

        /** Parses portable library text; literal /// inside Markdown remains literal. */
        @JvmStatic
        fun parseText(input: String): Document = parseContents(input, stripPrefix = false)

        private fun parseContents(input: String, stripPrefix: Boolean): Document {
            val lines = input.replace("\r\n", "\n").replace('\r', '\n').split('\n')
            val prefixed = stripPrefix && lines.filter { it.isNotBlank() }.all { it.trimStart().startsWith("///") }
            val body = arrayListOf<String>()
            val tags = arrayListOf<DocumentTag>()
            val problems = arrayListOf<DocumentProblem>()
            var tagName: String? = null
            var tagLine = 0
            val content = arrayListOf<String>()
            fun finishTag() {
                val name = tagName ?: return
                val value = content.joinToString("\n").trimEnd('\n')
                val parsed = DocumentTag.parse("$name $value")
                tags += parsed
                if (name in DocumentTag.knownTags && value.isBlank())
                    problems += DocumentProblem(tagLine, "@$name requires content")
                if (parsed is ContextTag && parsed.context.isNotEmpty() && parsed.context !in ContextTag.availableContexts)
                    problems += DocumentProblem(tagLine, "Unknown context: ${parsed.context}")
                tagName = null
                content.clear()
            }
            for ((index, line) in DocumentationCommentSyntax.lines(input, prefixed).withIndex()) {
                val tag = line.tag()
                if (tag != null) {
                    finishTag()
                    tagName = tag
                    tagLine = index + 1
                    content += line.tagContent()
                } else if (tagName != null) content += line.text() else body += line.text()
            }
            finishTag()
            return Document(body.joinToString("\n").trimEnd('\n'), tags, problems)
        }
    }
}

data class DocumentProblem(val line: Int, val message: String) : Serializable
