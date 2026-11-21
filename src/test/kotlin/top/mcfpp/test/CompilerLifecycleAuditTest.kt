package top.mcfpp.test

import top.mcfpp.Project
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.project.MniBuild
import top.mcfpp.project.StrictJsonValidator
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
        CompilationSession.runIsolated {
            Project.init()
            assertEquals(0, Project.errorCount)
        }
        assertNull(Project.libraryImportSession)
        assertTrue(Project.trees.isEmpty())
        assertTrue(Project.tokens.isEmpty())
    }
}
