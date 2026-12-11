package top.mcfpp.test

import com.alibaba.fastjson2.JSON
import org.junit.jupiter.api.io.TempDir
import top.mcfpp.cli.ProjectCli
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.project.ProjectTemplates
import top.mcfpp.test.util.DatapackSandbox263
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.util.LogProcessor
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class McfppTestWorldTest {
    @Test
    fun typedConstAndInlineFixturesAreDiscoveredAndAvailableBeforeLoad(@TempDir root: Path) {
        val project = ProjectTemplates.create(root, false)
        val fixtures = Files.createDirectories(root.resolve("fixtures"))
        Files.writeString(fixtures.resolve("scene.json"), """
            {"world":{"fixtures":["blocks.json"],"players":[{"name":"MCFPPTest","position":[12,70,5],"yaw":90}]}}
        """.trimIndent())
        Files.writeString(fixtures.resolve("blocks.json"), """{"blocks":[{"id":"minecraft:gold_block","pos":[1,70,0]}]}""")
        val sources = Files.createDirectories(root.resolve("src/test/mcfpp"))
        Files.writeString(sources.resolve("world.mcfpp"), """
            namespace worldtest
            import mcfpp.test:*

            const scene: Scene = { fixture: "fixtures/scene.json" }
            const reason = "waiting"
            const initial = 3

            data Scene {
                var fixture: string
            }
            data Counts<Size: int = initial + 1> {
                var count: int
            }

            func offset(base: int = initial + 2): int { return base; }
            func shifted<Base: int = initial + 1, Extra: int = Base + 1>(amount: int = Extra): int {
                return amount;
            }

            @Load
            func inspectWorld() {
                /execute if entity @a[name=MCFPPTest,x=12,y=70,z=5,distance=..0.2,y_rotation=89..91] if block 1 70 0 minecraft:gold_block run setblock 0 70 0 minecraft:diamond_block
            }

            @Test(scene)
            func first() {
                /execute unless block 0 70 0 minecraft:diamond_block run scoreboard players add #failures mcfpp_test 1
                assertEquals(5, offset())
                assertEquals(5, shifted())
                assertEquals(8, shifted<initial + 4>())
                var counts: Counts<> = { count: 4 }
                assertEquals(4, counts.count)
            }

            @Test(scene)
            @Disabled(reason)
            func second() { fail("disabled test ran"); }

            @Test({ fixture: "fixtures/scene.json" })
            func inlineWorld() {
                /execute unless block 0 70 0 minecraft:diamond_block run scoreboard players add #failures mcfpp_test 1
            }

            @Test
            func defaultWorld() {
                /execute unless entity @a[name=MCFPPTest,x=0,y=64,z=0,distance=..0.2] run scoreboard players add #failures mcfpp_test 1
            }
        """.trimIndent())
        val output = StringWriter()
        val writer = PrintWriter(output, true)
        val result = ProjectCli.run(arrayOf("test", "--dsb-jar", DatapackSandbox263.jar.toString(), "--offline"), writer, writer, root)
        assertEquals(0, result, output.toString())
        val discovery = JSON.parseObject(Files.readString(project.output.resolve("tests/mcfpp/discovery.json")))
            .getJSONArray("tests")
        assertEquals(4, discovery.size)
        val second = (0 until discovery.size).map(discovery::getJSONObject).single { it.getString("id") == "worldtest:second" }
        assertEquals("waiting", second.getString("disabled"))
        assertEquals(fixtures.resolve("scene.json").toString(), second.getJSONArray("worldFixtures").getJSONObject(1).getString("fixture"))
        assertTrue(output.toString().contains("3 passed, 0 failed, 1 skipped"), output.toString())
    }

    @Test
    fun runtimeDefaultsProduceSemanticErrorsEvenWhenTheFunctionIsNeverCalled() = CompilationSession.runIsolated {
        val diagnostics = LogProcessor.beginDiagnosticCapture().use { capture ->
            MCFPPStringTest.readFromString("""
                var runtime = 7
                func invalid(value: int = runtime + 1) {}
            """.trimIndent(), arrayOf("-ignoreStdLib"))
            capture.seal().diagnostics
        }
        assertTrue(diagnostics.any { "'runtime' is not a compile-time constant" in it.message }, diagnostics.toString())
    }
}
