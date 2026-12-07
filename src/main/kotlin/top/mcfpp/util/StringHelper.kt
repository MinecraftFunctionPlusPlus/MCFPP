package top.mcfpp.util

object StringHelper {

    @JvmStatic
    fun String.toCamelCase(capitalizeFirstLetter: Boolean = false): String {
        return split('_', '-', '.').mapIndexed { index, part ->
            when {
                index == 0 && !capitalizeFirstLetter -> part
                else -> part.replaceFirstChar { it.uppercase() }
            }
        }.joinToString("")
    }

    @JvmStatic
    fun String.toSnakeCase(): String {
        return buildString(length + 4) {
            var index = 0
            while (index < this@toSnakeCase.length) {
                val code = this@toSnakeCase.codePointAt(index)
                val char = this@toSnakeCase[index]
                when {
                    code > 127 -> append("-u").append(code.toString(16)).append('-')
                    char in 'A'..'Z' -> {
                        if (index > 0) append('_')
                        append(char.lowercaseChar())
                    }
                    char in 'a'..'z' || char in '0'..'9' || char in "_-." -> append(char)
                    else -> append('u').append(code.toString(16))
                }
                index += Character.charCount(code)
            }
        }
    }

    @JvmStatic
    fun String.pathToNamespace(): String{
        return this.replace("\\", ".").replace("/", ".")
    }

    @JvmStatic
    fun String.splitNamespaceID(): Pair<String?, String> {
        var escaped = false
        val separator = indexOfFirst {
            if (it == '`') escaped = !escaped
            it == ':' && !escaped
        }
        val sourceName = if (separator < 0) this else substring(separator + 1)
        return (if (separator < 0) null else substring(0, separator)) to top.mcfpp.syntax.IdentifierSyntax.canonicalName(sourceName)
    }

    @JvmStatic
    fun Pair<Number?, Number?>.toRangeStr(): String{
        return buildString {
            if(first != null) append(first)
            append("..")
            if(second != null) append(second)
        }
    }

    @JvmStatic
    fun String.splitMNIParam(): Pair<String, String?>{
        val s = this.split("=", limit = 2).map { it.trim() }
        if(s.size == 1){
            return Pair(s[0], "")
        }
        return Pair(s[0], s[1])
    }

    @JvmStatic
    fun String.addEscapes(): String{
        return this.replace("\\", "\\\\").replace("\"", "\\\"")
    }
}
