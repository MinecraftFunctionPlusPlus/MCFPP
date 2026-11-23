package top.mcfpp.test

import java.io.DataInputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isRegularFile
import kotlin.io.path.readLines
import kotlin.streams.asSequence
import kotlin.test.Test
import kotlin.test.assertTrue

/** Fast static guardrails enforcing repository architecture rules from AGENTS.md. */
class ArchitectureGuardrailsTest {
    companion object {
        private const val DEFAULT_MAX_LINES = 700
        private const val JAVA_21_MAJOR_VERSION = 65

        // Ratchet caps for pre-existing files above 700 lines: they may shrink, never grow.
        private val GRANDFATHERED_LINE_CAPS = mapOf(
            "src/main/kotlin/top/mcfpp/antlr/MCFPPExprVisitor.kt" to 1583,
            "src/main/kotlin/top/mcfpp/mni/expand/CodeArena.kt" to 1466,
            "src/main/kotlin/top/mcfpp/mni/minecraft/StdCommands.kt" to 1361,
            "src/main/kotlin/top/mcfpp/mni/expand/CompilerSourceIndex.kt" to 1359,
            "src/main/kotlin/top/mcfpp/antlr/MCFPPImVisitor.kt" to 1127,
            "src/main/kotlin/top/mcfpp/mni/expand/InlineExpander.kt" to 1038,
            "src/main/kotlin/top/mcfpp/analysis/PreparedTemplateHeaderReader.kt" to 1016,
            "src/main/kotlin/top/mcfpp/analysis/SignaturePreparation.kt" to 996,
            "src/main/kotlin/top/mcfpp/optimization/TemporaryCopies.kt" to 917,
            "src/main/kotlin/top/mcfpp/mni/expand/BindingEnvironment.kt" to 890,
            "src/main/kotlin/top/mcfpp/mni/expand/CodeValidator.kt" to 814,
            "src/main/kotlin/top/mcfpp/analysis/lambda/LambdaBinding.kt" to 810,
            "src/main/kotlin/top/mcfpp/mni/expand/SourceCodeBinder.kt" to 804,
            "src/main/kotlin/top/mcfpp/mni/expand/CompilerSourceBindings.kt" to 781,
            "src/main/kotlin/top/mcfpp/compiler/DeclarationSavepoint.kt" to 776,
            "src/main/kotlin/top/mcfpp/mni/expand/SourceBodyBinder.kt" to 760,
            "src/main/kotlin/top/mcfpp/antlr/MCFPPFieldVisitor.kt" to 754,
            "src/main/kotlin/top/mcfpp/library/api/SourceCompoundIndex.kt" to 748,
            "src/main/kotlin/top/mcfpp/model/compound/GenericDataTemplate.kt" to 739,
            "src/main/kotlin/top/mcfpp/model/scope/CompoundDataScope.kt" to 721,
            "src/main/kotlin/top/mcfpp/library/compiler/ExpressionProjection.kt" to 704,
        )
    }

    private fun repoRoot(): Path {
        var dir = Path.of("").toAbsolutePath().normalize()
        while (!Files.exists(dir.resolve("settings.gradle.kts")) && dir.parent != null) {
            dir = dir.parent
        }
        check(Files.exists(dir.resolve("settings.gradle.kts"))) { "Cannot locate MCFPP repository root from $dir" }
        return dir
    }

    @Test
    fun `source files stay within 700-line limit or grandfathered ratchet`() {
        val root = repoRoot()
        val sourceRoots = listOf(
            root.resolve("src/main"),
            root.resolve("mcfpp-library-model/src/main")
        ).filter { Files.isDirectory(it) }

        val violations = mutableListOf<String>()
        for (sourceRoot in sourceRoots) {
            Files.walk(sourceRoot).use { stream ->
                stream.asSequence()
                    .filter { it.isRegularFile() && (it.extension == "kt" || it.extension == "java") }
                    .forEach { file ->
                        val relative = root.relativize(file).invariantSeparatorsPathString
                        val lineCount = file.readLines().size
                        val cap = GRANDFATHERED_LINE_CAPS[relative] ?: DEFAULT_MAX_LINES
                        if (lineCount > cap) {
                            violations += "$relative has $lineCount lines (limit: $cap)"
                        }
                    }
            }
        }
        assertTrue(violations.isEmpty(), "File size guardrail violations:\n${violations.joinToString("\n")}")
    }

    @Test
    fun `antlr grammars live exclusively under src main antlr`() {
        val root = repoRoot()
        val allowedPrefix = "src/main/antlr/"
        val violations = Files.walk(root).use { stream ->
            stream.asSequence()
                .filter { path ->
                    val rel = root.relativize(path).invariantSeparatorsPathString
                    !rel.startsWith(".git/") && !rel.startsWith("build/") && !rel.startsWith(".gradle/")
                }
                .filter { it.isRegularFile() && it.extension == "g4" }
                .map { root.relativize(it).invariantSeparatorsPathString }
                .filterNot { it.startsWith(allowedPrefix) }
                .toList()
        }
        assertTrue(violations.isEmpty(), "Unexpected .g4 files outside $allowedPrefix: $violations")
    }

    @Test
    fun `reflection-based compiler state journals are not reintroduced`() {
        val root = repoRoot()
        val compilerDir = root.resolve("src/main/kotlin/top/mcfpp/compiler")
        if (!Files.isDirectory(compilerDir)) return
        val violations = Files.walk(compilerDir).use { stream ->
            stream.asSequence()
                .filter { it.isRegularFile() && it.extension == "kt" }
                .mapNotNull { file ->
                    val rel = root.relativize(file).invariantSeparatorsPathString
                    val text = Files.readString(file)
                    when {
                        file.fileName.toString().contains("Journal") -> "$rel (legacy Journal filename)"
                        text.contains("declaredFields") || text.contains("isAccessible = true") ||
                            text.contains("setAccessible(true)") -> "$rel (uses reflection field snapshotting)"
                        else -> null
                    }
                }
                .toList()
        }
        assertTrue(violations.isEmpty(), "Reflection-based compiler state journals must not be reintroduced:\n${violations.joinToString("\n")}")
    }

    @Test
    fun `mcfpp-syntax compiles to Java 21 bytecode or lower`() {
        val classesDir = repoRoot().resolve("mcfpp-syntax/build/classes/java/main")
        if (!Files.isDirectory(classesDir)) return
        val violations = mutableListOf<String>()
        Files.walk(classesDir).use { stream ->
            stream.asSequence()
                .filter { it.isRegularFile() && it.extension == "class" }
                .forEach { classFile ->
                    DataInputStream(Files.newInputStream(classFile)).use { input ->
                        val magic = input.readInt()
                        if (magic == 0xCAFEBABE.toInt()) {
                            input.readUnsignedShort() // minor
                            val major = input.readUnsignedShort()
                            if (major > JAVA_21_MAJOR_VERSION) {
                                violations += "${classesDir.relativize(classFile)} has classfile major $major (> $JAVA_21_MAJOR_VERSION / Java 21)"
                            }
                        }
                    }
                }
        }
        assertTrue(violations.isEmpty(), "mcfpp-syntax must stay Java 21 compatible:\n${violations.joinToString("\n")}")
    }
}
