package top.mcfpp.test

import org.junit.jupiter.api.io.TempDir
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.compiler.CompilationPipeline
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.io.DatapackCreator
import top.mcfpp.project.MniBuild
import top.mcfpp.project.StrictJsonValidator
import top.mcfpp.util.LogLevel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CompilerLifecycleAuditTest {
    @Test
    fun strictJsonValidatorRejectsDuplicateKeysCommentsAndTrailingTokens() {
        StrictJsonValidator.validate("""{"schema":1,"mni":[],"mcfpp":{"a:b":"1.0.0"}}""", "valid.json")
        assertFailsWith<IllegalArgumentException> {
            StrictJsonValidator.validate("""{"schema":1,"schema":1}""", "dup.json")
        }
        assertFailsWith<IllegalArgumentException> {
            StrictJsonValidator.validate("""{"schema":1,//comment
"mni":[]}""", "comment.json")
        }
        assertFailsWith<IllegalArgumentException> {
            StrictJsonValidator.validate("""{"schema":1,}""", "trailing-comma.json")
        }
        assertFailsWith<IllegalArgumentException> {
            StrictJsonValidator.validate("""{"schema":1} {}""", "trailing-token.json")
        }
        assertFailsWith<IllegalArgumentException> {
            StrictJsonValidator.validate("   ", "empty.json")
        }
    }

    @Test
    fun mniBuildAcceptsJdk25AndNewer() {
        val temp = Files.createTempDirectory("mcfpp-jdk-check")
        try {
            val javac = if (System.getProperty("os.name").startsWith("Windows")) "javac.exe" else "javac"
            fun fakeJdk(name: String, version: String): java.nio.file.Path {
                val home = temp.resolve(name)
                Files.createDirectories(home.resolve("bin"))
                Files.writeString(home.resolve("bin/$javac"), "")
                Files.writeString(home.resolve("release"), "JAVA_VERSION=\"$version\"\n")
                return home
            }
            assertFalse(MniBuild.isSupportedJdk(fakeJdk("jdk21", "21.0.6")))
            assertTrue(MniBuild.isSupportedJdk(fakeJdk("jdk25", "25.0.4")))
            assertTrue(MniBuild.isSupportedJdk(fakeJdk("jdk26", "26.0.1")))
            assertTrue(MniBuild.isSupportedJdk(fakeJdk("jdk27", "27")))
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun compilationSessionCleansUpAndRestoresStateOnClose() {
        val original = Project.config
        CompilationSession.runIsolated {
            Project.init()
            Project.readProject()
            assertEquals(0, Project.errorCount)
            val sessionConfig = Project.config
            val library = requireNotNull(Project.libraryImportSession)
            val outer = CompilationSession.currentState.checkpoint()
            val failure = assertFailsWith<IllegalStateException> {
                CompilationSession.runIsolated { nested ->
                    nested.configure(ProjectConfig(name = "nested"))
                    Project.init()
                    Project.readProject()
                    assertEquals("nested", Project.config.name)
                    assertNotSame(library, Project.libraryImportSession)
                    assertFailsWith<IllegalStateException> { outer.restore() }
                    assertEquals("nested", Project.config.name)
                    error("Nested compilation failed")
                }
            }
            assertEquals("Nested compilation failed", failure.message)
            assertSame(sessionConfig, Project.config)
            assertSame(library, Project.libraryImportSession)
        }
        assertSame(original, Project.config)
        assertNull(Project.libraryImportSession)
        assertTrue(Project.trees.isEmpty())
        assertTrue(Project.tokens.isEmpty())
    }

    @Test
    fun isolatedSessionsCompileDifferentProjectsOnTwoThreads(@TempDir workspace: Path) {
        val barrier = CyclicBarrier(2)
        fun compile(name: String, number: Int): Callable<String> = Callable {
            val root = workspace.resolve(name)
            val sources = Files.createDirectories(root.resolve("src"))
            val output = root.resolve("build")
            Files.writeString(sources.resolve("main.mcfpp"), """
                func main() {
                    var handle = scoreRef("#$name", "mcfpp_default")
                    handle.set($number)
                    /say $name
                }
            """.trimIndent())
            CompilationSession.runIsolated(LogLevel.ERROR) { session ->
                session.configure(ProjectConfig(
                    version = "26.3", rootNamespace = "isolated", name = name,
                    root = root, sourcePath = sources, targetPath = output,
                ))
                barrier.await(30, TimeUnit.SECONDS)
                Project.init()
                Project.readProject()
                CompilationPipeline.compileSources()
                assertEquals(0, Project.errorCount)
                assertEquals(name, Project.config.name)
                DatapackCreator.createDatapack(output.toString())
                Files.readString(output.resolve("$name/data/isolated/function/main.mcfunction"))
            }
        }

        Executors.newFixedThreadPool(2).use { pool ->
            val first = pool.submit(compile("first", 12))
            val second = pool.submit(compile("second", 34))
            val firstCommands = first.get()
            val secondCommands = second.get()
            assertContains(firstCommands, "scoreboard players set #first mcfpp_default 12")
            assertContains(secondCommands, "scoreboard players set #second mcfpp_default 34")
            assertContains(firstCommands, "say first")
            assertContains(secondCommands, "say second")
            assertFalse("#second" in firstCommands)
            assertFalse("#first" in secondCommands)
        }
    }
}
