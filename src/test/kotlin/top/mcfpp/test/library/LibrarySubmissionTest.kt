package top.mcfpp.test.library

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import top.mcfpp.cli.ProjectCli
import top.mcfpp.cli.submissionDependencies
import top.mcfpp.library.format.CompoundCodec
import top.mcfpp.library.format.LibraryModelCodec
import top.mcfpp.library.format.NativeCodec
import top.mcfpp.library.model.FunctionDeclaration
import top.mcfpp.library.model.LibraryDependency
import top.mcfpp.library.model.LibraryType
import top.mcfpp.library.model.RuntimeRecord
import top.mcfpp.library.model.TagKey
import top.mcfpp.library.model.ValueDeclaration
import top.mcfpp.library.model.ValueRole
import top.mcfpp.library.syntax.PackageKey
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class LibrarySubmissionTest {
    @TempDir lateinit var temp: Path

    @Test fun `review export keeps lifecycle tags and rebinds imported pool methods`() {
        Files.writeString(temp.resolve("mcfpp.toml"), """
            schema = 1
            namespace = "review_probe"
            sourcePath = "src"
            version = "26.3"

            [library]
            coordinate = "fixture:pool"
            version = "1.0.0"

            [publish]
            license = "MIT"
        """.trimIndent())
        val src = Files.createDirectory(temp.resolve("src"))
        Files.writeString(src.resolve("pool.mcfpp"), """
            import mcfpp.minecraft.entity:*
            const pool = entityPool<ItemDisplay, State>("review_probe:pool")
            data State { var frame: int = 0 }

            @Load
            func boot() {
                pool.init({ id: "minecraft:overworld" }, 0 100 0)
            }

            @Tick
            func step() {
                pool.forEach { entry -> entry.remove() }
            }

            context(ctx: EntityContext)
            func register() {
                pool.add(ctx, { frame: 0 })
            }
        """.trimIndent())
        val messages = StringWriter()
        val output = PrintWriter(messages, true)
        assertEquals(0, ProjectCli.run(arrayOf("submit", "--dry-run", "--offline"), output, output, temp), messages.toString())
        val packageZip = temp.resolve(".mcfpp/submission/pool-1.0.0/pool-1.0.0-mcfpp.zip")
        val model = ZipFile(packageZip.toFile()).use { zip ->
            val bytes = zip.getInputStream(zip.getEntry("bin.mclib")).use { it.readAllBytes() }
            LibraryModelCodec(listOf(CompoundCodec, NativeCodec)).decode(bytes)
        }
        val tags = model.runtime.filterIsInstance<RuntimeRecord.TagContribution>().map { it.tag }.toSet()
        assertEquals(setOf(TagKey("minecraft", "load"), TagKey("minecraft", "tick")), tags)
        assertEquals(emptyList(), model.declarations.declarations.filterIsInstance<FunctionDeclaration>().filter { it.native != null })
        val global = model.declarations.declarations.filterIsInstance<ValueDeclaration>().single { it.role == ValueRole.GLOBAL }
        assertIs<LibraryType.Specialized>(model.tables.type(requireNotNull(global.type)))

        val consumer = Files.createDirectory(temp.resolve("consumer"))
        Files.copy(packageZip, consumer.resolve("pool.zip"))
        Files.writeString(consumer.resolve("mcfpp.toml"), """
            schema = 1
            namespace = "consumer"
            version = "26.3"
            sourcePath = "src"
            includes = ["pool.zip"]
        """.trimIndent())
        Files.writeString(Files.createDirectory(consumer.resolve("src")).resolve("main.mcfpp"), """
            import review_probe:register
            @Run
            func main() {
                const uuid = UUID("0-0-0-0-1")
                summon<ItemDisplay>(0 0 0, { item: { id: "minecraft:stone" }, UUID: uuid })
                entityByUUID(uuid).withEntityCtx { ctx ->
                    register()
                }
            }
        """.trimIndent())
        assertEquals(0, ProjectCli.run(arrayOf("build", "--offline"), output, output, consumer), messages.toString())
    }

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
