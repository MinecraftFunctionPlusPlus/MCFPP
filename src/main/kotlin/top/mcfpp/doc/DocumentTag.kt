package top.mcfpp.doc

import java.io.Serializable
import top.mcfpp.syntax.DocumentationCommentSyntax

abstract class DocumentTag : Serializable {
    abstract val tag: String
    abstract val content: String

    companion object{
        val knownTags = DocumentationCommentSyntax.TAG_NAMES.toSet()
        private val subjectSeparator = Regex("[ \\t\\n]+")

        fun parse(name: String, content: String): DocumentTag {
            fun withSubject(build: (String, String) -> DocumentTag): DocumentTag {
                val parts = content.split(subjectSeparator, limit = 2)
                return build(parts.first(), parts.getOrElse(1) { "" })
            }
            return when (name) {
                "since" -> SinceTag(content)
                "deprecated" -> DeprecatedTag(content)
                "see" -> SeeTag(content)
                "version" -> VersionTag(content)
                "author" -> AuthorTag(content)
                "base" -> BaseTag(content)
                "param" -> withSubject(::ParamTag)
                "return" -> ReturnTag(content)
                "throws" -> withSubject(::ThrowsTag)
                "context" -> withSubject(::ContextTag)
                "receiver" -> ReceiverTag(content)
                "property" -> withSubject(::PropertyTag)
                "constructor" -> ConstructorTag(content)
                "sample" -> SampleTag(content)
                else -> UnknownTag(name, content)
            }
        }
    }
}

data class SinceTag(override val content: String) : DocumentTag(){
    override val tag: String = "since"
}

data class ReceiverTag(override val content: String) : DocumentTag() { override val tag = "receiver" }
data class PropertyTag(val property: String, override val content: String) : DocumentTag() { override val tag = "property" }
data class ConstructorTag(override val content: String) : DocumentTag() { override val tag = "constructor" }
data class SampleTag(override val content: String) : DocumentTag() { override val tag = "sample" }
data class UnknownTag(override val tag: String, override val content: String) : DocumentTag()

data class DeprecatedTag(override val content: String) : DocumentTag(){
    override val tag: String = "deprecated"
}

data class SeeTag(override val content: String) : DocumentTag(){
    override val tag: String = "see"
}

data class VersionTag(override val content: String) : DocumentTag(){
    override val tag: String = "version"
}

data class AuthorTag(override val content: String) : DocumentTag(){
    override val tag: String = "author"
}

data class BaseTag(override val content: String) : DocumentTag() {
    override val tag: String = "base"
}

data class ParamTag(val param: String , override val content: String) : DocumentTag() {
    override val tag: String = "param"
}

data class ReturnTag(override val content: String) : DocumentTag() {
    override val tag: String = "return"
}

data class ThrowsTag(val exception: String, override val content: String) : DocumentTag() {
    override val tag: String = "throws"
}

data class ContextTag(val context: String, override val content: String) : DocumentTag() {
    override val tag: String = "context"

    companion object {
        val availableContexts = listOf("entity","pos","rotation","dimension")
    }
}
