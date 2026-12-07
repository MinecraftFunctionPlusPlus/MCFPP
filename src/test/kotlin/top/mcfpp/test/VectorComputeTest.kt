package top.mcfpp.test

import com.alibaba.fastjson2.JSON
import org.junit.jupiter.api.io.TempDir
import top.mcfpp.Project
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.core.lang.MCFloat
import top.mcfpp.io.DatapackCreator
import top.mcfpp.io.LibBinReader
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.DatapackSandbox263
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPListType
import top.mcfpp.type.MCFPPVectorType
import top.mcfpp.util.LogProcessor
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class VectorComputeTest {
    @Test
    fun vectorsRunFromSourceAndImportedLibrary(@TempDir root: Path) = CompilationSession.runIsolated {
        val library = root.resolve("vectors.mclib")
        val main = """
            @Run
            func main() {
                var original = vec3(1, -5, 3)
                var moved = move(original, -1, 2)
                var selected = component(moved, -1)
                var floatValue = resize(fvec3(3, 4.25, 0.0), 2.0)
                var same = floatValue == fvec3(3, 4, -0.0)
                var different = moved != ivec3(-4, 2, -5)
                var distance = floatDistance(floatValue)
                var intDistance = intDistance(ivec3(3, 4, 0))
                var backing: list<float> = [1.0, 2.0, 3.0]
                var view = backing as fvec3
                view[1] = 4.5
                var scaledView = 2 * view
                /data modify storage fixture:vector result set value {}
                /data modify storage fixture:vector result.original set from storage mcfpp:system stack_frame[0].original
                /data modify storage fixture:vector result.moved set from storage mcfpp:system stack_frame[0].moved
                /data modify storage fixture:vector result.selected set from storage mcfpp:system stack_frame[0].selected
                /data modify storage fixture:vector result.floatValue set from storage mcfpp:system stack_frame[0].floatValue
                /data modify storage fixture:vector result.same set from storage mcfpp:system stack_frame[0].same
                /data modify storage fixture:vector result.different set from storage mcfpp:system stack_frame[0].different
                /data modify storage fixture:vector result.distance set from storage mcfpp:system stack_frame[0].distance
                /data modify storage fixture:vector result.intDistance set from storage mcfpp:system stack_frame[0].intDistance
                /data modify storage fixture:vector result.backing set from storage mcfpp:system stack_frame[0].backing
                /data modify storage fixture:vector result.scaledView set from storage mcfpp:system stack_frame[0].scaledView
            }
        """.trimIndent()
        val declarations = """
            namespace fixture.vectors;
            func move(v: ivec3, i: int, scale: int): ivec3 {
                v[i] = 8
                v = v + ivec3(4, 2, 1)
                return -(scale * v) / 3
            }
            func component(v: vec3, i: int): int { return v[i] }
            func resize(v: fvec3, scale: float): fvec3 {
                return ((v - fvec3(0, 0.25, 0)) * scale) / scale
            }
            func floatDistance(v: fvec3): float { return v.length() }
            func intDistance(v: ivec3): float { return v.length() }
        """.trimIndent()

        assertTrue(DatapackSandbox263.jar.isRegularFile(), "Datapack Sandbox 26.3 is required at ${DatapackSandbox263.jar}")
        for (fresh in listOf(false, true)) {
            Project.config.includes = if (fresh) arrayListOf(library.toString()) else arrayListOf()
            val source = if (fresh) "import fixture.vectors:*;\n$main" else "$declarations\n$main"
            compile(source, "26.3", library.takeUnless { fresh })
            val scope = (if (fresh) GlobalScope.libNamespaces else GlobalScope.localNamespaces).getValue("fixture.vectors").scope
            for (name in listOf("move", "component", "resize", "floatDistance", "intDistance"))
                assertNotNull(scope.functions.getValue(name).single().typedIR, "$name, fresh=$fresh")
            val output = root.resolve(if (fresh) "import" else "source").createDirectory()
            DatapackCreator.createDatapack(output.toString())
            val pack = output.resolve(Project.config.name)
            val commands = Files.walk(pack).use { paths ->
                paths.filter { it.fileName.toString().endsWith(".mcfunction") }.toList().joinToString("\n") { it.readText() }
            }
            assertTrue("set compute default integer" in commands)
            assertTrue("set compute default float" in commands)
            assertTrue("minecraft:floor_div" in commands)
            assertTrue("minecraft:length" in commands && "minecraft:from_int" in commands)
            assertFalse("3vec_float" in commands)
            val entry = if (fresh) "default.test:main" else "fixture.vectors:main"
            val snapshot = DatapackSandbox263.snapshot(output, pack, listOf(
                "function $entry",
                "scoreboard objectives add vector_check dummy",
                "execute store success score #tags vector_check if data storage fixture:vector result{original:[1,-5,3],floatValue:[3.0f,4.0f,0.0f]}",
            ), load = true)
            assertEquals(1, snapshot.getJSONObject("scores").getJSONObject("vector_check").getIntValue("#tags"))
            val result = snapshot.getJSONObject("storage").getJSONObject("fixture:vector").getJSONObject("result")
            for ((field, expected) in mapOf(
                "original" to listOf(1, -5, 3), "moved" to listOf(-4, 2, -6),
                "floatValue" to listOf(3f, 4f, 0f), "backing" to listOf(1f, 2f, 3f),
                "scaledView" to listOf(2f, 9f, 6f)
            )) {
                val actual = result.getJSONArray(field)
                assertEquals(expected.map { it.toDouble() }, actual.map { (it as Number).toDouble() }, "$field, fresh=$fresh")
            }
            assertEquals(-6, result.getIntValue("selected"))
            assertTrue(result.getBooleanValue("same"))
            assertTrue(result.getBooleanValue("different"))
            assertEquals(5f, result.getFloatValue("distance"))
            assertEquals(5f, result.getFloatValue("intDistance"))
        }
        val list = StorageAccess.listLiteral(MCFPPListType(MCFPPBaseType.Float), listOf(MCFloat(1f), MCFloat(2f)))
        val view = StorageAccess.view(list, MCFPPVectorType(2, floating = true))
        assertSame(StorageAccess.ensure(list).data, StorageAccess.ensure(view).data)
        assertEquals(StorageAccess.ensure(list).place, StorageAccess.ensure(view).place)
    }

    @Test
    fun integerProviderFailureLeavesTheInitializedComponent(@TempDir root: Path) = CompilationSession.runIsolated {
        compile("""
            @Run
            func main() {
                var value = ivec2(2147483647, 5) + ivec2(1, 1)
                /data modify storage fixture:vector checked set from storage mcfpp:system stack_frame[0].value
            }
        """.trimIndent(), "26.3")
        DatapackCreator.createDatapack(root.toString())
        val pack = root.resolve(Project.config.name)
        val entry = pack.resolve("data/default.test/function/main.mcfunction")
        val report = root.resolve("report.json")
        val snapshot = root.resolve("snapshot.json")
        // Execute the emitted lines directly so the sandbox can continue after the expected error.
        DatapackSandbox263.run(root, "run", "--strict", "--allow-command-failure", "--version", "26.3",
            "--pack", pack.toString(), "--load", "--command-file", entry.toString(),
            "--report-file", report.toString(), "--snapshot-file", snapshot.toString())
        val diagnostics = JSON.parseObject(report.readText()).getJSONArray("diagnostics")
        assertEquals(1, diagnostics.size, diagnostics.toString())
        assertEquals("Integer calculation overflow", diagnostics.getJSONObject(0).getString("message"))
        val result = JSON.parseObject(snapshot.readText()).getJSONObject("storage")
            .getJSONObject("fixture:vector").getJSONArray("checked")
        assertEquals(listOf(0, 6), result.toList())
    }

    @Test
    fun legacyVectorPackageAndSyntaxRemainAvailableOn26_2() = CompilationSession.runIsolated {
        compile("""
            func main() {
                var values: list<int> = [1, 2, 3]
                var vector = values as vec3
                vector[0] = 5
            }
        """.trimIndent(), "26.2")
        val loader = Project::class.java.classLoader
        assertTrue(LibBinReader.builtin(loader, "26.2").resources.keys.any { "/math.3vec_float/" in it })
        assertFalse(LibBinReader.builtin(loader, "26.3").resources.keys.any { "/math.3vec_float/" in it })
    }

    @Test
    fun vectorConstructorsAndOperatorsCheckShapeAndTarget() = CompilationSession.runIsolated {
        val cases = listOf(
            Triple("26.3", "ivec3(1, 2)", "requires 3 components"),
            Triple("26.3", "ivec2(1, 2) + ivec3(1, 2, 3)", "Unsupported vector operation"),
            Triple("26.2", "fvec2(1, 2)", "require Minecraft 26.3"),
        )
        for ((version, expression, expected) in cases) {
            LogProcessor.beginDiagnosticCapture().use { capture ->
                MCFPPStringTest.readFromString("func main() { var value = $expression; }", version = version)
                val diagnostics = capture.seal().diagnostics.joinToString("\n") { it.message }
                assertTrue(Project.errorCount > 0, diagnostics)
                assertTrue(expected in diagnostics, diagnostics)
            }
        }
    }

    private fun compile(source: String, version: String, library: Path? = null) {
        LogProcessor.beginDiagnosticCapture().use { capture ->
            MCFPPStringTest.readFromString(source, targetPath = library?.toString(), version = version)
            val diagnostics = capture.seal().diagnostics.joinToString("\n") { it.message }
            assertEquals(0, Project.errorCount, diagnostics)
        }
    }
}
