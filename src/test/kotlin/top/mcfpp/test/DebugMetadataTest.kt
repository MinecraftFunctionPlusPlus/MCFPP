package top.mcfpp.test

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import top.mcfpp.cli.ProjectCli
import top.mcfpp.debug.DebugValuePaths
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlin.test.Test

class DebugMetadataTest {
    @Test fun referenceSnapshotStillCompilesAndRunsInDebug(@TempDir root: Path) {
        val example = Path.of("../MCFPP-Example/05-score-nbt")
        val sandbox = System.getenv("DSB_JAR")?.let(Path::of)
            ?: Path.of("../mcfpp-language-support/intellij-plugin/src/main/resources/dps/datapack-sandbox-cli.jar")
        assumeTrue(Files.isRegularFile(example.resolve("mcfpp.toml")) && Files.isRegularFile(sandbox),
            "Example 05 and the Datapack Sandbox CLI are required")
        Files.copy(example.resolve("mcfpp.toml"), root.resolve("mcfpp.toml"))
        example.resolve("src").toFile().copyRecursively(root.resolve("src").toFile())

        for (cached in listOf(false, true)) {
            val output = StringWriter()
            val writer = PrintWriter(output, true)
            val result = ProjectCli.run(arrayOf("build", "--debug-info", "--reuse-build", "--offline"), writer, writer, root)
            assertEquals(0, result, output.toString())
            assertEquals(cached, "Build is up-to-date" in output.toString(), output.toString())
        }
        val metadata = JSON.parseObject(Files.readString(root.resolve("build/debug/mcfpp.debug.json")))
        assertEquals("26.3", metadata.getString("version"))
        val main = metadata.getJSONObject("functions").getJSONObject("showcase.references:main")
        val current = main.getJSONArray("locations").map { it as JSONObject }
            .filter { it.getJSONObject("point").getIntValue("line") == 14 }
            .flatMap { it.getJSONObject("point").getJSONArray("variables").map { variable -> variable as JSONObject } }
            .first { it.getString("name") == "current" }
        assertEquals("nbt", current.getString("kind"))
        assertTrue(current.getString("path").contains("current"))

        val java = Path.of(System.getProperty("java.home"), "bin",
            if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        val log = root.resolve("dsb.log")
        val process = ProcessBuilder(java.toString(), "--enable-native-access=ALL-UNNAMED", "-jar",
            sandbox.toAbsolutePath().toString(), "run", "--version", "26.3", "--pack", metadata.getString("pack"),
            "--load", "--strict",
            "--command", "data modify storage mcfpp:system stack_frame prepend value {}",
            "--command", "function showcase.references:main",
            "--command", "data remove storage mcfpp:system stack_frame[0]",
            "--assert", "output-exact:21", "--assert", "output-exact:missing is different from zero",
            "--assert", "output-exact:running")
            .redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Datapack Sandbox did not finish")
            assertEquals(0, process.exitValue(), Files.readString(log))
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    @Test fun debugBuildPublishesExecutableSourceLocationsAndRuntimeVariables() {
        val root = Files.createTempDirectory("mcfpp-debug-metadata-")
        try {
            Files.writeString(root.resolve("mcfpp.toml"), """
                schema = 1
                name = "debug"
                namespace = "debug_test"
                version = "26.3"
                sourcePath = "src"
                targetPath = "build"
                args = ["-ignoreStdLib"]
            """.trimIndent())
            Files.createDirectories(root.resolve("src"))
            val source = root.resolve("src/main.mcfpp")
            Files.writeString(source, "func main(){\nvar value = 1\nvalue += 2\nvar decimal:float=1.5\ndecimal+=0.5\n/say done\n}\n")
            val output = StringWriter()
            val writer = PrintWriter(output, true)
            for ((level, storage) in listOf(null to "mcfpp:frames", "-O0" to "mcfpp:system")) {
                val arguments = listOf("build", "--debug-info") + listOfNotNull(level)
                val result = ProjectCli.run(arguments.toTypedArray(), writer, writer, root)
                assertEquals(0, result, output.toString())
                val metadata = JSON.parseObject(Files.readString(root.resolve("build/debug/mcfpp.debug.json")))
                assertEquals(2, metadata.getIntValue("schema"))
                assertTrue(metadata.getJSONObject("entrypoints").isEmpty())
                assertEquals("26.3", metadata.getString("version"))
                assertTrue(metadata.getJSONObject("sources").containsKey(source.toString()))
                val main = metadata.getJSONObject("functions").getJSONObject("debug_test:main")
                val locations = main.getJSONArray("locations").map { it as JSONObject }
                assertTrue(locations.any { it.getJSONObject("point").getIntValue("line") == 3 && it.getBooleanValue("entry") })
                val variable = locations.first { it.getJSONObject("point").getIntValue("line") == 3 }
                    .getJSONObject("point").getJSONArray("variables").map { it as JSONObject }.single { it.getString("name") == "value" }
                assertEquals("score", variable.getString("kind"))
                val decimal = locations.first { it.getJSONObject("point").getIntValue("line") == 5 }
                    .getJSONObject("point").getJSONArray("variables").map { it as JSONObject }.single { it.getString("name") == "decimal" }
                assertEquals("storage $storage", decimal.getString("source"))
                val commands = Files.readAllLines(root.resolve("build/debug/debug/data/debug_test/function/main.mcfunction"))
                assertTrue(commands.any { it.contains("scoreboard players set") && it.endsWith(" 1") }, commands.joinToString("\n"))
                assertTrue(commands.any { it.contains(decimal.getString("source")) && it.contains(decimal.getString("path")) },
                    commands.joinToString("\n"))
            }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun watchPathsReadFieldsAndIndicesAndRejectCallsOrAssignments() {
        val values = mapOf("item" to mapOf("values" to listOf(2, 3)))
        assertEquals(3, DebugValuePaths.read(values, "item.values[1]"))
        assertEquals(3, DebugValuePaths.read(values, "item.values[-1]"))
        assertFails { DebugValuePaths.read(values, "item.clear()") }
        assertFails { DebugValuePaths.read(values, "item = 5") }
    }
}
