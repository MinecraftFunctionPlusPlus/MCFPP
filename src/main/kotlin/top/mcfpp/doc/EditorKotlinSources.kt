package top.mcfpp.doc

import java.lang.classfile.ClassFile
import java.lang.classfile.ClassModel
import java.lang.classfile.attribute.SourceFileAttribute
import java.lang.classfile.instruction.LineNumber
import java.lang.invoke.MethodType
import java.lang.reflect.Method
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.invariantSeparatorsPathString

/** Uses the JVM descriptor and debug positions to identify the authored overload. */
internal class EditorKotlinSources(private val root: Path, private val destination: Path) {
    data class Location(val path: String, val line: Int, val column: Int, val documentation: String)

    private val classes = mutableMapOf<Class<*>, ClassModel?>()
    private data class Source(val text: String, val lineStarts: List<Int>)

    private val sources = mutableMapOf<Path, Source>()

    fun find(method: Method): Location? {
        val owner = method.declaringClass
        val model = classes.getOrPut(owner) {
            val name = owner.name.replace('.', '/') + ".class"
            owner.getResourceAsStream("/$name")?.use { ClassFile.of().parse(it.readAllBytes()) }
        } ?: return null
        val descriptor = MethodType.methodType(method.returnType, method.parameterTypes.toList()).descriptorString()
        val code = model.methods().singleOrNull {
            it.methodName().equalsString(method.name) && it.methodType().equalsString(descriptor)
        }?.code()?.orElse(null) ?: return null
        val sourceFile = model.attributes().filterIsInstance<SourceFileAttribute>().singleOrNull() ?: return null
        val relative = Path.of(owner.packageName.replace('.', '/'), sourceFile.sourceFile().stringValue())
        val source = root.resolve(relative)
        if (!relative.toString().endsWith(".kt") || !Files.isRegularFile(source)) return null
        val (text, lineStarts) = sources.getOrPut(relative) {
            val target = destination.resolve(relative)
            Files.createDirectories(target.parent)
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
            val text = Files.readString(source)
            Source(text, listOf(0) + text.indices.filter { text[it] == '\n' }.map { it + 1 })
        }
        val firstLine = code.elementList().filterIsInstance<LineNumber>().firstOrNull()?.line()?.minus(1) ?: return null
        val lineEnd = lineStarts.getOrNull(firstLine + 1) ?: text.length
        val header = functionHeader.findAll(text).takeWhile { it.range.first < lineEnd }.lastOrNull() ?: return null
        val name = header.groups[1] ?: return null
        if (name.value != method.name) return null
        fun lineAt(offset: Int) = lineStarts.binarySearch(offset).let { if (it >= 0) it else -it - 2 }
        val line = lineAt(name.range.first)
        val column = name.range.first - lineStarts[line]
        val documentation = documentation(text.lines(), lineAt(header.range.first))
        return Location(relative.invariantSeparatorsPathString, line, column, documentation)
    }

    private fun documentation(lines: List<String>, line: Int): String {
        val annotationStart = (line - 1 downTo 0).firstOrNull { index ->
            val text = lines[index].trim()
            text.endsWith("*/") || text.isEmpty() || text.startsWith("fun ") || text == "}"
        } ?: return ""
        if (!lines[annotationStart].trimEnd().endsWith("*/")) return ""
        val start = (annotationStart downTo 0).firstOrNull { lines[it].trimStart().startsWith("/**") } ?: return ""
        return lines.subList(start, annotationStart + 1).joinToString("\n") {
            it.trim().removePrefix("/**").removeSuffix("*/").removePrefix("*").trim()
        }.trim()
    }

    private companion object {
        val functionHeader = Regex("""\bfun\s+(?:<[^{}()]*?>\s+)?(?:[^\s(]+\.)?`?([\w$]+)`?\s*\(""")
    }
}
