package top.mcfpp.test

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.analysis.NumberProvider
import top.mcfpp.cli.ProjectCli
import top.mcfpp.command.FloatProviders
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.optimization.OptimizationConfig
import top.mcfpp.optimization.PassIds
import top.mcfpp.optimization.mir.*
import top.mcfpp.test.util.DatapackSandbox263
import top.mcfpp.test.util.MCFPPStringTest
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*
import kotlin.test.Test

class NumberProviderConditionalTest {
    private val example = Path.of("../MCFPP-Example/07-display-animation").toAbsolutePath().normalize()
    private val sandbox = DatapackSandbox263.jar

    @Test fun example07BounceAndDisplayRunInSandbox(@TempDir root: Path) {
        copyExample(example, root)
        val pack = compileProject(root, "animation")
        val files = Files.walk(pack).use { paths -> paths.filter { it.extension == "mcfunction" }.toList() }
        val bounce = pack.resolve("data/showcase.animation/function/bounce_float.mcfunction")
        val code = commands(bounce)
        val dispatcher = code.single { "minecraft:number_dispatcher" in it }
        assertTrue(".return set compute default float " in dispatcher, dispatcher)
        assertEquals(listOf(dispatcher), code)
        val functions = bounce.parent
        val callback = commands(functions.resolve("scheduled_callback_19.mcfunction"))
        val scheduledTick = commands(functions.resolve("__scheduleru2ftick.mcfunction"))
        val keep = callback.single { "if data storage showcase.animation:scheduler active[0].state{keep:1b}" in it }
        assertTrue(scheduledTick.any { "active set from storage showcase.animation:scheduler queued" in it })
        val write = callback.single { "transformation.translation[1] set compute default float" in it }
        assertTrue("minecraft:number_dispatcher" in write && "minecraft:sub" in write && "4.0" in write, write)
        assertFalse(callback.any { "function showcase.animation:bounce_float" in it || "display_write_temp_" in it || ".return\"}" in it })
        val main = commands(functions.resolve("main.mcfunction"))
        assertTrue(main.any { it == "kill @e[tag=showcase_animation]" })
        assertTrue(main.any { "transformation.translation[1] set value 4.0f" in it }, main.toString())
        assertFalse(files.any { it.fileName.toString().startsWith("display_write_temp_") })
        assertFalse(files.any { it.fileName.toString() in setOf("sys.stack_tick.mcfunction", "sys.stack_recovery.mcfunction") })
        println("Example 07 O2: ${files.size} functions, ${files.sumOf { commands(it).size }} commands")
        println("scheduled_callback_19.mcfunction\n${callback.joinToString("\n")}")
        println("__scheduleru2ftick.mcfunction\n${scheduledTick.joinToString("\n")}\n$keep")

        val samples = listOf(0f, 0.2f, 0.5f, 0.8f, 0.95f, 1f)
        val frame = """storage mcfpp:frames "showcase.animation:bounce_float""""
        val invocation = buildList {
            for ((index, t) in samples.withIndex()) {
                add("data modify $frame set value {t:${t}f}")
                add("function showcase.animation:bounce_float")
                add("data modify storage fixture:conditional r$index set from $frame.return")
            }
            add("function showcase.animation:main")
        }
        val expected = samples.map { t ->
            val (shift, bias) = when {
                t < 1 / 2.75f -> 0f to 0f
                t < 2 / 2.75f -> 1.5f / 2.75f to 0.75f
                t < 2.5f / 2.75f -> 2.25f / 2.75f to 0.9375f
                else -> 2.625f / 2.75f to 0.984375f
            }
            val x = t - shift
            (7.5625f * x) * x + bias
        }
        val exactTags = expected.mapIndexed { index, value -> "r$index:${value}f" } + "display:0.0f"
        val verify = listOf(
            "data modify storage fixture:conditional display set from entity @e[tag=showcase_animation,limit=1] transformation.translation[1]",
            "scoreboard objectives add provider_check dummy",
            "execute store success score #exact provider_check if data storage fixture:conditional ${exactTags.joinToString(",", "{", "}")}",
        )
        val manifest = root.resolve("example07.dps.json").apply {
            writeText(JSON.toJSONString(mapOf(
                "version" to "26.3", "packs" to listOf(pack.toString()),
                "world" to mapOf("players" to listOf(mapOf("name" to "Preview", "position" to listOf(0, 64, 0)))),
                "steps" to listOf(mapOf("load" to true), mapOf("commands" to invocation),
                    mapOf("ticks" to 50), mapOf("commands" to verify)),
                "assertions" to listOf(mapOf("score" to mapOf("target" to "#exact", "objective" to "provider_check", "equals" to 1))),
            )))
        }
        val report = root.resolve("report.json")
        DatapackSandbox263.run(root, "check", manifest.toString(), "--strict", "--validate-schema", "--report-file", report.toString())
        val result = JSON.parseArray(report.readText()).getJSONObject(0)
        assertTrue(result.getBooleanValue("passed"), result.toString())
        assertEquals(0, result.getInteger("diagnosticCount"), result.toString())
        println("Sandbox 26.3 after 50 ticks: ${samples.zip(expected)} and display y=0.0, 0 diagnostics")
        verifySourceTests(root, "2 passed, 0 failed, 0 skipped")
    }

    @Test fun example09RecordsAndTailBlocksRunInSandbox(@TempDir root: Path) {
        copyExample(example.resolveSibling("09-tests-debugger"), root)
        val pack = compileProject(root, "debugger")
        val files = Files.walk(pack).use { paths -> paths.filter { it.extension == "mcfunction" }.toList() }
        val functions = pack.resolve("data/showcase.debugger/function")
        val main = commands(functions.resolve("main.mcfunction"))
        val tail = commands(functions.resolve("ir_block_4.mcfunction"))
        assertFalse(main.any { "\$ir" in it || it.startsWith("return ") }, main.toString())
        assertTrue(main.any { "payload" in it && "[2,9]" in it }, main.toString())
        assertTrue(tail.any { """"nbt":"stack_frame[0].payload.values[1]"""" in it && """"plain":true""" in it }, tail.toString())
        assertFalse(tail.any { "run data get" in it || it.startsWith("return ") }, tail.toString())
        println("Example 09 O2: ${files.size} functions, ${files.sumOf { commands(it).size }} commands")
        println("main.mcfunction\n${main.joinToString("\n")}\nir_block_4.mcfunction\n${tail.joinToString("\n")}")

        val manifest = root.resolve("example09.dps.json").apply {
            writeText(JSON.toJSONString(mapOf(
                "version" to "26.3", "packs" to listOf(pack.toString()),
                "steps" to listOf(mapOf("load" to true), mapOf("function" to "showcase.debugger:main")),
            )))
        }
        val report = root.resolve("report.json")
        DatapackSandbox263.run(root, "check", manifest.toString(), "--strict", "--validate-schema", "--report-file", report.toString())
        val result = JSON.parseArray(report.readText()).getJSONObject(0)
        assertTrue(result.getBooleanValue("passed"), result.toString())
        assertEquals(0, result.getInteger("diagnosticCount"), result.toString())
        val chat = result.getJSONArray("outputs").filterIsInstance<JSONObject>()
            .filter { it.getString("command") == "tellraw" }.map { it.getString("text") }
        assertEquals(listOf("4", "6", "9"), chat)
        println("Example 09 Sandbox 26.3: chat ${chat.joinToString(" / ")}, 0 diagnostics")
        verifySourceTests(root, "2 passed, 0 failed, 1 skipped")
    }

    private fun copyExample(source: Path, root: Path) {
        assumeTrue(source.isDirectory() && sandbox.isRegularFile(), "The example and the bundled Datapack Sandbox are required")
        for (name in listOf("mcfpp.toml", "mcfpp-packages.json")) source.resolve(name).copyTo(root.resolve(name))
        Files.walk(source.resolve("src")).use { paths ->
            paths.filter { it.isRegularFile() }.forEach { file ->
                val target = root.resolve(source.relativize(file))
                target.parent.createDirectories()
                file.copyTo(target)
            }
        }
    }

    private fun verifySourceTests(root: Path, summary: String) {
        val output = StringWriter()
        val log = PrintWriter(output, true)
        assertEquals(0, ProjectCli.run(arrayOf("test", "--offline", "--dsb-jar=$sandbox"), log, log, root), output.toString())
        assertTrue(summary in output.toString(), output.toString())
        println(output.toString())
    }

    @Test fun returnsDiamondsAndCompoundPredicatesRunInSandbox(@TempDir root: Path) {
        assumeTrue(sandbox.isRegularFile(), "The bundled Datapack Sandbox is required")
        val definitions = """
            func guarded(x:float):float {
                if (x != 0.0) { return 1.0 / x } else { return 0.0 }
            }
            func diamond(x:float):float {
                var y:float = 0.0
                if (x < 0.0) { var positive = -x; y = positive; } else { y = x + 1.0; }
                return y * 2.0
            }
            func compound(x:float, y:float):float {
                if (!(x < y) && (x == y || x > y)) { return x; } else { return y; }
            }
            func choose(x:int):int {
                if (x < 0) { return -x }
                else if (x <= 4) { return x + 2 }
                else { return x }
            }
            func guarded_int(x:int):int {
                if (x != 0) { return 7 / x; } else { return 0; }
            }
        """.trimIndent()
        val cases = listOf(
            "guarded(a)" to 0f, "guarded(b)" to 0.5f, "diamond(c)" to 6f, "diamond(b)" to 6f,
            "compound(c, b)" to 2f, "compound(b, b)" to 2f, "compound(b, c)" to 2f,
            "choose(i)" to 3, "choose(j)" to 6, "choose(k)" to 10,
            "choose(m)" to Int.MIN_VALUE,
            "guarded_int(z)" to 0, "guarded_int(i)" to -3,
        )
        val main = buildString {
            appendLine("func main(){")
            appendLine("external a=0.0; external b=2.0; external c=-3.0;")
            appendLine("external i=-3; external j=4; external k=10; external m=-2147483648; external z=0;")
            for ((index, case) in cases.withIndex()) {
                appendLine("var r$index = ${case.first};")
                if (case.second is Float)
                    appendLine("/data modify storage fixture:conditional r$index set from storage mcfpp:system stack_frame[0].r$index")
                else appendLine("/data modify storage fixture:conditional r$index set value ${'$'}{r$index}")
            }
            appendLine("}")
        }
        root.resolve("mcfpp.toml").writeText("""
            schema = 1
            name = "conditional"
            version = "26.3"
            namespace = "fixture"
            sourcePath = "src/main/mcfpp"
            targetPath = "build"
        """.trimIndent())
        val source = root.resolve("src/main/mcfpp/main.mcfpp")
        source.parent.createDirectories()
        source.writeText("$definitions\n$main")
        val pack = compileProject(root, "conditional", "--disable-pass=${PassIds.INLINE}")
        val functions = pack.resolve("data/fixture/function")
        fun body(name: String) = commands(functions.resolve("$name.mcfunction")).joinToString("\n")
        for (name in listOf("guarded_float", "diamond_float", "compound_float_float", "guarded_int_int"))
            assertTrue("minecraft:conditional" in body(name), body(name))
        for (name in listOf("all_of", "any_of", "inverted"))
            assertTrue("minecraft:$name" in body("compound_float_float"))
        assertTrue("minecraft:number_dispatcher" in body("choose_int"), body("choose_int"))
        val snapshot = DatapackSandbox263.snapshot(root, pack, listOf("function fixture:main"), load = true)
        val state = snapshot.getJSONObject("storage").getJSONObject("fixture:conditional")
        for ((index, case) in cases.withIndex()) {
            val field = "r$index"
            when (val expected = case.second) {
                is Float -> assertEquals(expected.toRawBits(), state.getFloat(field).toRawBits(), case.first)
                is Int -> assertEquals(expected, state.getInteger(field), case.first)
            }
        }
    }

    @Test fun nestedProviderReadsAreVisibleToMirAnalysis() {
        fun nbt(path: String) = FloatProviders.storageProvider("fixture:state", path)
        fun score(name: String) = FloatProviders.scoreProvider(name, "fixture")
        val predicate = """{type:"minecraft:all_of",terms:[
            {type:"minecraft:any_of",terms:[{type:"minecraft:inverted",term:
                {type:"minecraft:float_value_check",value:${nbt("subject")},test:{min:${nbt("low")},max:${nbt("high")}}}
            }]},
            {type:"minecraft:int_value_check",value:${score("#subject")},test:{min:${score("#low")},max:${score("#high")}}}
        ]}""".replace("\n", "")
        val conditional = """{type:"minecraft:conditional",condition:$predicate,on_true:${nbt("positive")},on_false:${nbt("negative")}}"""
        val dispatch = """{type:"minecraft:number_dispatcher",cases:[{condition:$predicate,value:$conditional}],default:${nbt("fallback")}}"""
        val node = MirJsonInspectors.parse(dispatch)
        val refs = MirJsonInspectors.references(node)
        assertFalse(refs.unresolved)
        assertTrue(MirJsonInspectors.isContextFreeProvider(node))
        assertEquals(9, refs.storage.size)
        assertEquals(6, refs.scores.size)
        assertEquals(setOf("subject", "low", "high", "positive", "negative", "fallback"),
            refs.storage.map { it.path.renderOperand() }.toSet())
        assertEquals(setOf("#subject", "#low", "#high"), refs.scores.map { it.player }.toSet())
        val command = MirCodec.parse("data modify storage fixture:state result set compute default float $dispatch")
        val reads = MirAnalysis(emptyMap()).effects(command.op)
        assertEquals(refs.storage.toSet(), reads.nbtReads)
        assertEquals(refs.scores.toSet(), reads.scoreReads)
    }

    @Test fun effectsAndExpressionBudgetsKeepTheOriginalBranches() {
        val squares = (1..28).joinToString("\n") { "y = y * y;" }
        val bodies = mapOf(
            "message" to "if (x < 0.0) { print(x); return -x; } else { return x; }",
            "globalWrite" to "if (x < 0.0) { globalValue = x; return -x; } else { return x; }",
            "callOther" to "if (x < 0.0) { return other(x); } else { return x; }",
            "tooLarge" to "if (x < 0.0) { var y = x; $squares return y; } else { return x; }",
        )
        val source = "var globalValue:float = 0.0; func other(x:float):float { return x * x }\n" +
            bodies.entries.joinToString("\n") { (name, body) -> "func $name(x:float):float { $body }" }
        compileString(source, disabled = setOf(PassIds.INLINE)) {
            for (name in bodies.keys) assertFalse(hasProvider(name), name)
        }
    }

    @Test fun targetDebugAndPassGates() {
        val source = "func piece(x:float):float { if (x < 0.0) { return -x; } else { return x; } }"
        compileString(source) { assertTrue(hasProvider("piece")) }
        compileString(source, version = "26.2") { assertFalse(hasProvider("piece")) }
        compileString(source, debug = true) { assertFalse(hasProvider("piece")) }
        for (id in listOf(PassIds.COPIES, PassIds.PROVIDERS))
            compileString(source, disabled = setOf(id)) { assertFalse(hasProvider("piece")) }
    }

    private fun hasProvider(name: String): Boolean {
        val function = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue(name).single()
        return function.optimizedIR?.blocks.orEmpty().any { block -> block.instructions.any { it is NumberProvider } }
    }

    private fun compileString(source: String, version: String = "26.3", debug: Boolean = false,
                              disabled: Set<String> = emptySet(), check: () -> Unit) = CompilationSession.runIsolated {
        Project.config = ProjectConfig(debugInfo = debug, optimization = OptimizationConfig(2, disabled))
        MCFPPStringTest.readFromString(source, version = version)
        assertEquals(0, Project.errorCount)
        check()
    }

    private fun compileProject(root: Path, name: String, vararg flags: String): Path = CompilationSession.runIsolated {
        val output = StringWriter()
        val log = PrintWriter(output, true)
        assertEquals(0, ProjectCli.run(arrayOf("--offline", "build", "-O2", *flags), log, log, root), output.toString())
        root.resolve("build/$name")
    }

    private fun commands(file: Path) = file.readLines().filter { it.isNotBlank() && !it.trimStart().startsWith('#') }

}
