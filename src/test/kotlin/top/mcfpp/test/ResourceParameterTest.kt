package top.mcfpp.test

import org.junit.jupiter.api.io.TempDir
import top.mcfpp.Project
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.util.LogLevel
import top.mcfpp.util.LogProcessor
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ResourceParameterTest {
    @TempDir lateinit var directory: Path

    @Test fun validatesTheSelectedParameterInBothLowerings() {
        val predicate = directory.resolve("demo/predicate/available.json")
        predicate.parent.createDirectories()
        predicate.writeText("{}")
        for (legacy in listOf(false, true)) CompilationSession.runIsolated {
            val capture = LogProcessor.beginDiagnosticCapture()
            val warnings = capture.use {
                val forceLegacy = if (legacy) MCFPPStringTest.LEGACY_TYPE_EXPRESSION else ""
                MCFPPStringTest.readFromString("""
                    func effect(@Resource("effect") id: string): string { return id }
                    func lookup(@Resource("predicate") id: string): string { return id }
                    func lookup(id: int): int { return id }
                    func main() {
                        $forceLegacy
                        effect("speed")
                        effect("minecraft:not_an_effect")
                        lookup("demo:available")
                        lookup("demo:absent")
                        lookup(1)
                        external dynamicId: string = "demo:runtime"
                        lookup(dynamicId)
                    }
                """.trimIndent(), arrayOf("-ignoreStdLib"), version = "26.3") {
                    Project.config.dataPath = directory
                }
                capture.seal().diagnostics.filter { it.level == LogLevel.WARN }.map { it.message }
            }
            assertEquals(0, Project.errorCount)
            val resourceWarnings = warnings.filter { it.contains(" resource '") }
            assertEquals(2, resourceWarnings.size, warnings.joinToString("\n"))
            assertTrue(resourceWarnings.any { "minecraft:not_an_effect" in it })
            assertTrue(resourceWarnings.any { "demo:absent" in it })
        }
    }

    @Test fun rejectsMalformedResourceAnnotations() = CompilationSession.runIsolated {
        val capture = LogProcessor.beginDiagnosticCapture()
        val errors = capture.use {
            MCFPPStringTest.readFromString("""
                func wrongType(@Resource("effect") id: int) {}
                func missingKind(@Resource id: string) {}
                func duplicate(@Resource("effect") @Resource("dimension") id: string) {}
            """.trimIndent(), arrayOf("-ignoreStdLib"), version = "26.3")
            capture.seal().diagnostics.filter { it.level == LogLevel.ERROR }.map { it.message }
        }
        assertTrue(errors.any { "@Resource requires a string parameter" in it })
        assertTrue(errors.any { "@Resource requires one string literal" in it })
        assertTrue(errors.any { "Duplicate @Resource annotation" in it })
    }
}
