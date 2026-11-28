package top.mcfpp.doc

import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import top.mcfpp.Project
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.language.VersionPreprocessor
import java.lang.reflect.Method
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString

internal object EditorNativeDeclarations {
    fun locations(root: Path, destination: Path, methods: List<Method>): List<Map<String, Any>> {
        val providers = methods.groupBy { "${it.declaringClass.name}.${it.name}" }
        return Files.walk(root).use { files ->
            files.filter { it.toString().endsWith(".mcfpp") }.sorted().toList().flatMap { path ->
                val text = Files.readString(path)
                if (providers.keys.none(text::contains)) return@flatMap emptyList()
                val relative = root.relativize(path)
                val active = VersionPreprocessor.process(text, Project.config.version)
                val parser = mcfppParser(CommonTokenStream(mcfppLexer(CharStreams.fromString(active, path.toString()))))
                val declarations = parser.compilationUnit().typeDeclaration().mapNotNull { declaration ->
                    val native = declaration.declarations()?.nativeFuncDeclaration() ?: return@mapNotNull null
                    val name = native.functionDeclarationPart()?.Identifier()?.symbol ?: return@mapNotNull null
                    val method = providers[native.javaRefer().text]?.singleOrNull() ?: return@mapNotNull null
                    mapOf("binding" to EditorValueMembersExporter.binding(method), "name" to name.text,
                        "source" to mapOf("path" to relative.invariantSeparatorsPathString, "line" to name.line - 1,
                            "column" to name.charPositionInLine, "length" to name.text.length))
                }
                if (declarations.isNotEmpty()) {
                    val target = destination.resolve(relative)
                    Files.createDirectories(target.parent)
                    Files.writeString(target, text)
                }
                declarations
            }
        }
    }
}
