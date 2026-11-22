package top.mcfpp.analysis

import top.mcfpp.model.scope.*
import top.mcfpp.type.*

/** Shared terminal/boundary admission. Reading a span never calls a source or stream getter. */
internal class DeclarationSyntaxToken private constructor(
    val token: org.antlr.v4.runtime.CommonToken,
    val pair: org.antlr.v4.runtime.misc.Pair<*, *>,
    val lexer: Any?,
    val stream: Any?,
    val name: String,
    val start: Int,
    val stop: Int,
    val line: Int,
    val column: Int,
    private val text: String?,
    private val buffer: Any?,
    private val size: Int
) {
    fun spelling(): String {
        text?.let { return it }
        if (start < 0 || stop < start || start >= size) return ""
        return buildString {
            for (index in start..minOf(stop, size - 1)) when (val data = buffer) {
                is ByteArray -> append((data[index].toInt() and 255).toChar())
                is CharArray -> append(data[index])
                is IntArray -> appendCodePoint(data[index])
                is StringBuilder -> append(data[index])
            }
        }
    }
    companion object {
        private fun slot(owner: Any, name: String): Any? {
            var type: Class<*>? = owner.javaClass
            while (type != null) {
                val field = type.declaredFields.firstOrNull { it.name == name && !java.lang.reflect.Modifier.isStatic(it.modifiers) }
                if (field != null) {
                    check(field.trySetAccessible()) { "Cannot read syntax backing slot '$name'" }
                    return field.get(owner)
                }
                type = type.superclass
            }
            error("Missing syntax backing slot '$name'")
        }
        fun projectionInput(value: Any): Pair<String, StringBuilder> {
            check(value.javaClass === top.mcfpp.library.compiler.ProjectionSource::class.java) {
                "Unsupported declaration projection source"
            }
            val name = slot(value, "label") as? String ?: error("Invalid projection source name")
            val buffer = slot(value, "buffer")
            check(buffer?.javaClass === StringBuilder::class.java) { "Invalid projection source buffer" }
            return name to (buffer as StringBuilder)
        }
        fun read(value: org.antlr.v4.runtime.Token?): DeclarationSyntaxToken {
            check(value?.javaClass === org.antlr.v4.runtime.CommonToken::class.java) { "Unsupported syntax token" }
            val token = value as org.antlr.v4.runtime.CommonToken
            val source = slot(token, "source")
            check(source?.javaClass === org.antlr.v4.runtime.misc.Pair::class.java) { "Unsupported token source pair" }
            val pair = source as org.antlr.v4.runtime.misc.Pair<*, *>
            val lexer = pair.a
            val stream = pair.b
            val projected = lexer?.javaClass === top.mcfpp.library.compiler.ProjectionSource::class.java
            check(lexer == null || lexer.javaClass === top.mcfpp.antlr.mcfppLexer::class.java || projected) {
                "Unsupported declaration token source"
            }
            // Lexer.getSourceName() reads _input, which need not equal the token's source pair.
            check(lexer == null || if (projected) lexer === stream else slot(lexer, "_input") === stream) {
                "Mismatched declaration lexer input"
            }
            var name = "<declaration>"
            var buffer: Any? = null
            var size = 0
            if (projected) {
                val input = projectionInput(requireNotNull(stream))
                name = input.first
                buffer = input.second
                size = input.second.length
            } else if (stream != null) {
                val shape = stream.javaClass
                val slotName = when (shape) {
                    streamClass("CodePoint8BitCharStream") -> "byteArray"
                    streamClass("CodePoint16BitCharStream") -> "charArray"
                    streamClass("CodePoint32BitCharStream") -> "intArray"
                    else -> error("Unsupported declaration character stream")
                }
                name = slot(stream, "name") as? String ?: error("Invalid character stream name")
                size = slot(stream, "size") as? Int ?: error("Invalid character stream size")
                buffer = slot(stream, slotName)
                val length = when (slotName) {
                    "byteArray" -> (buffer as? ByteArray)?.size
                    "charArray" -> (buffer as? CharArray)?.size
                    else -> (buffer as? IntArray)?.size
                }
                check(length != null && size in 0..length) { "Invalid character stream buffer" }
            }
            fun integer(name: String) = slot(token, name) as? Int ?: error("Invalid token slot '$name'")
            val text = slot(token, "text")
            check(text == null || text is String) { "Invalid token text" }
            integer("type")
            integer("channel")
            integer("index")
            return DeclarationSyntaxToken(
                token, pair, lexer, stream, name, integer("start"), integer("stop"),
                integer("line"), integer("charPositionInLine"), text as String?, buffer, size
            )
        }
        private fun streamClass(name: String): Class<*> = Class.forName(
            "org.antlr.v4.runtime.CodePointCharStream\$$name",
            false,
            DeclarationSyntaxToken::class.java.classLoader
        )
    }
}
