package top.mcfpp.doc

import com.alibaba.fastjson2.JSON
import top.mcfpp.mni.annotation.ConcreteOnly
import top.mcfpp.mni.annotation.DataOnly
import top.mcfpp.mni.annotation.MCFPPEntity
import top.mcfpp.mni.api.TemplateProcessor
import top.mcfpp.model.Namespace
import top.mcfpp.model.annotation.Annotation
import top.mcfpp.model.annotation.DataTemplateAnnotation
import top.mcfpp.model.annotation.FieldAnnotation
import top.mcfpp.model.annotation.FunctionAnnotation
import top.mcfpp.model.function.RESOURCE_PARAMETER_ANNOTATION
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.testing.TestAnnotation
import top.mcfpp.testing.registerTestAnnotations
import java.lang.classfile.ClassFile
import java.lang.classfile.attribute.SourceFileAttribute
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** A detached view of the compiler's registrations. Provider constructors and actions never run here. */
internal object EditorAnnotations {
    private val declaration = Regex("""\b(?:class|interface|object|fun|val)\s+(\p{javaJavaIdentifierStart}\p{javaJavaIdentifierPart}*)""")

    data class Parameter(val name: String, val type: String, val values: String? = null)
    data class Entry(
        val namespace: String, val name: String, val targets: List<String>,
        val signatures: List<List<Parameter>>?, val provider: String? = null,
        val sourceFile: String? = null, val sourceMember: String? = null,
        val testOnly: Boolean = false, val unique: Boolean = false, val parameterType: String? = null,
        val sourceLine: Int? = null, val sourceColumn: Int? = null,
    )

    fun writeBuiltins(path: Path, kotlinRoot: Path) {
        val tests = Namespace("mcfpp.test").also(::registerTestAnnotations)
        val entries = GlobalScope.stdNamespaces.values.flatMap(::describe) + describe(tests) +
            Entry("", RESOURCE_PARAMETER_ANNOTATION, listOf("PARAMETER"),
                listOf(listOf(Parameter("kind", "string", "resourceKind"))),
                sourceFile = "top/mcfpp/model/function/ResourceParameterSyntax.kt",
                sourceMember = "RESOURCE_PARAMETER_ANNOTATION", unique = true, parameterType = "string")
        Files.createDirectories(path.parent)
        val bundled = entries.map { entry -> bundleSource(entry, kotlinRoot, path.resolveSibling("kotlin-sources")) }
        Files.write(path, JSON.toJSONBytes(bundled.sortedWith(compareBy({ it.namespace }, { it.name }))))
    }

    private fun bundleSource(entry: Entry, root: Path, destination: Path): Entry {
        val file = entry.sourceFile ?: return entry
        val member = entry.sourceMember ?: return entry
        val input = root.resolve(file)
        if (!Files.isRegularFile(input)) return entry
        val position = Files.newBufferedReader(input).useLines { lines ->
            lines.withIndex().firstNotNullOfOrNull { (line, text) ->
                declaration.findAll(text).mapNotNull { it.groups[1] }.firstOrNull { it.value == member }
                    ?.let { line to it.range.first }
            }
        } ?: return entry
        val target = destination.resolve(file)
        Files.createDirectories(target.parent)
        Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING)
        return entry.copy(sourceLine = position.first, sourceColumn = position.second)
    }

    fun projectEntries(): List<Entry> = (GlobalScope.localNamespaces.values + GlobalScope.libNamespaces.values)
        .flatMap(::describe).distinctBy { it.namespace to it.name }.sortedWith(compareBy({ it.namespace }, { it.name }))

    private fun describe(namespace: Namespace): List<Entry> = buildList {
        val processors = namespace.templateProcessors.registrations()
        val names = processors.mapTo(hashSetOf()) { it.annotationName.substringAfter(':') }
        for (registration in processors) {
            add(Entry(namespace.identifier, registration.annotationName.substringAfter(':'), listOf("NAMED_DATA"),
                null, registration.processorClass.name, sourceFile(registration.processorClass), registration.processorClass.simpleName))
        }
        for ((name, clazz) in namespace.scope.annotations) {
            if (name !in names) add(describe(namespace.identifier, name, clazz))
        }
    }

    private fun describe(namespace: String, name: String, clazz: Class<out Annotation>): Entry {
        val testOnly = TestAnnotation::class.java.isAssignableFrom(clazz)
        val processor = TemplateProcessor::class.java.isAssignableFrom(clazz)
        val targets = when {
            testOnly -> listOf("TEST_FUNCTION")
            processor -> listOf("NAMED_DATA")
            FunctionAnnotation::class.java.isAssignableFrom(clazz) -> listOf("FUNCTION")
            DataTemplateAnnotation::class.java.isAssignableFrom(clazz) -> listOf("DATA", "NAMED_DATA")
            FieldAnnotation::class.java.isAssignableFrom(clazz) -> listOf("FIELD")
            clazz == ConcreteOnly::class.java || clazz == DataOnly::class.java -> listOf("DATA", "NAMED_DATA", "FIELD")
            else -> listOf("DATA", "NAMED_DATA", "FIELD", "FUNCTION")
        }
        val signatures = if (processor) null else clazz.declaredConstructors.asSequence()
            .filterNot { it.isSynthetic || clazz == MCFPPEntity::class.java && it.parameterCount != 0 }
            .map { constructor -> constructor.parameters.mapIndexed { index, parameter ->
                Parameter(if (parameter.isNamePresent) parameter.name else parameterName(clazz, index), type(parameter.type))
            } }.distinct().sortedBy { it.size }.toList()
        return Entry(namespace, name, targets, signatures, clazz.name,
            sourceFile(clazz), clazz.simpleName, testOnly, unique = clazz == top.mcfpp.mni.annotation.Run::class.java)
    }

    private fun sourceFile(clazz: Class<*>): String? = runCatching {
        val path = clazz.name.replace('.', '/')
        val bytes = clazz.getResourceAsStream("/$path.class")?.use { it.readAllBytes() } ?: return null
        val file = ClassFile.of().parse(bytes).attributes().filterIsInstance<SourceFileAttribute>()
            .firstOrNull()?.sourceFile()?.stringValue() ?: return null
        path.substringBeforeLast('/', "").let { directory -> if (directory.isEmpty()) file else "$directory/$file" }
    }.getOrNull()

    private fun parameterName(clazz: Class<*>, index: Int): String = when (clazz.simpleName) {
        "From" -> "className"
        "Name" -> if (index == 0) "name" else "version"
        "Disabled" -> "reason"
        "Test" -> "world"
        else -> "arg${index + 1}"
    }

    private fun type(type: Class<*>): String = when (type) {
        String::class.java -> "string"
        java.lang.Boolean::class.java, Boolean::class.javaPrimitiveType -> "bool"
        java.lang.Byte::class.java, Byte::class.javaPrimitiveType -> "byte"
        java.lang.Short::class.java, Short::class.javaPrimitiveType -> "short"
        java.lang.Integer::class.java, Int::class.javaPrimitiveType -> "int"
        java.lang.Long::class.java, Long::class.javaPrimitiveType -> "long"
        java.lang.Float::class.java, Float::class.javaPrimitiveType -> "float"
        java.lang.Double::class.java, Double::class.javaPrimitiveType -> "double"
        Map::class.java -> "object"
        else -> "any"
    }
}
