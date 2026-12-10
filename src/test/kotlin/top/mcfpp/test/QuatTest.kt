package top.mcfpp.test

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.analysis.NumberProvider
import top.mcfpp.analysis.ProviderNode
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.io.DatapackCreator
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.optimization.OptimizationConfig
import top.mcfpp.test.util.DatapackSandbox263
import top.mcfpp.test.util.MCFPPStringTest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isRegularFile
import kotlin.io.path.readLines
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class QuatTest {
    @Test
    fun quatCompilesThroughTypedIrAndRunsInSandbox(@TempDir root: Path) = CompilationSession.runIsolated {
        assumeTrue(DatapackSandbox263.jar.isRegularFile(), "Datapack Sandbox 26.3 is required")
        Project.config = ProjectConfig(optimization = OptimizationConfig(2))
        val source = """
            import mcfpp.math:*

            func makeUnit(): Quat {
                var q: Quat = [0, 0, 0, 1]
                return q
            }

            @Run
            func main() {
                external a: Quat = [0, 3, 0, 4]
                external zero: Quat = [0, 0, 0, 0]
                external b: Quat = [0, 1, 0, 0]
                external neg: Quat = [0, 0, -1, 0]
                external half = 0.5f
                external close: Quat = [0.001, 0, 0, 1]

                var dotVal = a.dot(b)
                var normA = a.normalized()
                var normZero = zero.normalized()
                var unit = makeUnit()
                var slerped = unit.slerp(b, half)
                var negSlerp = unit.slerp(neg, half)
                var prep = unit.prepareSlerp(close)
                var near = prep.at(half)
                var vecLen = (a as fvec4).length()

                /data modify storage fixture:quat dot set from storage mcfpp:system stack_frame[0].dotVal
                /data modify storage fixture:quat normA set from storage mcfpp:system stack_frame[0].normA
                /data modify storage fixture:quat normZero set from storage mcfpp:system stack_frame[0].normZero
                /data modify storage fixture:quat unit set from storage mcfpp:system stack_frame[0].unit
                /data modify storage fixture:quat slerped set from storage mcfpp:system stack_frame[0].slerped
                /data modify storage fixture:quat negSlerp set from storage mcfpp:system stack_frame[0].negSlerp
                /data modify storage fixture:quat near set from storage mcfpp:system stack_frame[0].near
                /data modify storage fixture:quat vecLen set from storage mcfpp:system stack_frame[0].vecLen
            }
        """.trimIndent()
        MCFPPStringTest.readFromString(source, version = "26.3")
        assertEquals(0, Project.errorCount)

        val mathScope = GlobalScope.libNamespaces.getValue("mcfpp.math").scope
        val quatTemplate = assertNotNull(mathScope.getTemplate("Quat"))
        val interpTemplate = assertNotNull(mathScope.getTemplate("QuatInterpolation"))
        for (fn in listOf(
            quatTemplate.scope.getFunctionCandidates("dot").single(),
            quatTemplate.scope.getFunctionCandidates("normalized").single(),
            quatTemplate.scope.getFunctionCandidates("slerp").single(),
            quatTemplate.scope.getFunctionCandidates("prepareSlerp").single(),
            interpTemplate.scope.getFunctionCandidates("at").single(),
            GlobalScope.localNamespaces.getValue("default.test").scope.getFunctionCandidates("makeUnit").single(),
            GlobalScope.localNamespaces.getValue("default.test").scope.getFunctionCandidates("main").single(),
        )) {
            assertNotNull(fn.typedIR, "${fn.namespaceID} must compile through TypedIR")
        }

        val normalizedFn = quatTemplate.scope.getFunctionCandidates("normalized").single()
        val optimized = assertNotNull(normalizedFn.optimizedIR)
        val providers = optimized.blocks.flatMap { it.instructions }.filterIsInstance<NumberProvider>()
        assertEquals(4, providers.count { it.expression is ProviderNode.Conditional }, providers.toString())

        DatapackCreator.createDatapack(root.toString())
        val pack = Files.walk(root).use { paths ->
            paths.filter { it.fileName.toString() == "pack.mcmeta" }.findFirst().orElseThrow().parent
        }
        val normalizedFile = Files.walk(pack.resolve("data/mcfpp.math/function")).use { paths ->
            paths.filter { it.fileName.toString().startsWith("normalized") && it.fileName.toString().endsWith(".mcfunction") }
                .findFirst().orElseThrow()
        }
        val normalizedLines = normalizedFile.readLines().filter { it.isNotBlank() && !it.trimStart().startsWith('#') }
        assertEquals(4, normalizedLines.count { "minecraft:conditional" in it }, normalizedLines.joinToString("\n"))
        assertTrue(normalizedLines.none { " run function " in it || " run return " in it }, normalizedLines.joinToString("\n"))

        val storage = DatapackSandbox263.snapshot(
            root, pack, listOf("function default.test:main"), load = true, extra = arrayOf("--max-snapshot-bytes=45000000"),
        ).getJSONObject("storage").getJSONObject("fixture:quat")

        assertEquals(3f, storage.getFloatValue("dot"), 1e-5f)
        assertEquals(5f, storage.getFloatValue("vecLen"), 1e-5f)
        assertFloatList(listOf(0f, 0.6f, 0f, 0.8f), storage.getJSONArray("normA"))
        assertFloatList(listOf(0f, 0f, 0f, 1f), storage.getJSONArray("normZero"))
        assertFloatList(listOf(0f, 0f, 0f, 1f), storage.getJSONArray("unit"))

        // slerp((0,0,0,1), (0,1,0,0), 0.5) -> halfway 90 deg rotation: (0, sqrt(0.5), 0, sqrt(0.5))
        val invSqrt2 = 0.70710677f
        assertFloatList(listOf(0f, invSqrt2, 0f, invSqrt2), storage.getJSONArray("slerped"))
        // dot([0,0,0,1], [0,0,-1,0]) == 0, slerp to (0,0,-1,0) at 0.5 -> (0, 0, -invSqrt2, invSqrt2)
        assertFloatList(listOf(0f, 0f, -invSqrt2, invSqrt2), storage.getJSONArray("negSlerp"))
        // linear branch for close quaternion
        val near = storage.getJSONArray("near").map { (it as Number).toFloat() }
        assertTrue(near[0] > 0f && near[3] > 0.999f, near.toString())
        val nearNorm = kotlin.math.sqrt(near.sumOf { (it * it).toDouble() }).toFloat()
        assertEquals(1f, nearNorm, 1e-4f)
    }

    private fun assertFloatList(expected: List<Float>, actual: com.alibaba.fastjson2.JSONArray) {
        val values = actual.map { (it as Number).toFloat() }
        assertEquals(expected.size, values.size, values.toString())
        expected.zip(values).forEachIndexed { index, (e, a) ->
            assertEquals(e, a, 1e-4f, "index $index: expected $expected, got $values")
        }
    }
}
