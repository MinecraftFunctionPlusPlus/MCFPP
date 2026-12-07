package top.mcfpp.test.library

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import top.mcfpp.cli.submissionDependencies
import top.mcfpp.library.model.LibraryDependency
import top.mcfpp.library.syntax.PackageKey
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LibrarySubmissionTest {
    @TempDir lateinit var temp: Path

    @Test fun `publication pins referenced compiler identities without changing project ranges`() {
        val lock = temp.resolve("mcfpp.lock")
        Files.writeString(lock, """
            [[packages]]
            id = "fixture:helper"
            version = "1.0.0"
            features = ["extra"]
            artifacts = [{ type = "compiler.mcfpp.library", classifier = "mcfpp" }]
        """.trimIndent())
        val declared = mapOf("fixture:helper" to "^1.0.0", "fixture:companion" to "^2.0.0")
        val used = LibraryDependency(PackageKey("fixture:helper", "1.0.0"), "mcfpp")
        assertEquals(
            mapOf("fixture:helper" to mapOf("version" to "1.0.0", "optional" to false, "features" to listOf("extra")),
                "fixture:companion" to "^2.0.0"),
            submissionDependencies(declared, listOf(used), lock),
        )
        assertEquals("^1.0.0", declared["fixture:helper"])
        assertFailsWith<IllegalArgumentException> { submissionDependencies(declared, listOf(used.copy(classifier = "other")), lock) }
        assertFailsWith<IllegalArgumentException> {
            submissionDependencies(declared, listOf(used.copy(library = PackageKey("fixture:helper", "1.1.0"))), lock)
        }
    }
}
