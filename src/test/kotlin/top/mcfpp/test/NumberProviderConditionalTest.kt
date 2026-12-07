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
        val callbackFile = files.single { file ->
            file.startsWith(functions.resolve("main")) && file.nameWithoutExtension.startsWith("scheduled_callback_") &&
                commands(file).any { "if data storage showcase.animation:scheduler active[0].state{keep:1b}" in it }
        }
        val callback = commands(callbackFile)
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
        println("${callbackFile.fileName}\n${callback.joinToString("\n")}")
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
            "choose(m)" to 11,
            "guarded_int(z)" to 0, "guarded_int(i)" to -3,
        )
        val main = buildString {
            appendLine("@Run")
            appendLine("func main(){")
            appendLine("external a=0.0; external b=2.0; external c=-3.0;")
            appendLine("external i=-3; external j=4; external k=10; external m=-11; external z=0;")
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

    @Test fun scalarMathCallsFuseInLazyBranches(@TempDir root: Path) {
        assumeTrue(sandbox.isRegularFile(), "The bundled Datapack Sandbox is required")
        root.resolve("mcfpp.toml").writeText("""
            schema = 1
            name = "conditional"
            version = "26.3"
            namespace = "fixture"
        """.trimIndent())
        val source = root.resolve("src/main/mcfpp/main.mcfpp")
        source.parent.createDirectories()
        source.writeText("""
            import mcfpp.math:*
            const PI: float = 3.141592653589793

            func circular(p:float):float {
                if (p < 0.5) {
                    var t = 2.0 * p
                    return 0.5 * (1.0 - sqrt(1.0 - t * t))
                }
                var t = 2.0 * (1.0 - p)
                return 0.5 * (1.0 + sqrt(1.0 - t * t))
            }
            func exponential(p:float):float {
                if (p == 0.0 || p == 1.0) { return p }
                if (p < 0.5) { return 0.5 * pow(2.0, 20.0 * p - 10.0) }
                return 1.0 - (0.5 * pow(2.0, 10.0 - (20.0 * p)))
            }
            func elastic(p:float):float {
                if (p == 0.0 || p == 1.0) { return p }
                var phase = (20.0 * p - 11.125) * (2.0 * PI / 4.5)
                if (p < 0.5) { return -0.5 * pow(2.0, 20.0 * p - 10.0) * sin(phase) }
                return 1.0 + 0.5 * pow(2.0, 10.0 - (20.0 * p)) * sin(phase)
            }
            func mixed(x:float, n:int):float {
                if (x < 0.0) { return floor(abs(pow(x, n))) }
                return max(min(x, 3.0), hypot(3.0, 4.0))
            }
            func guardedDiv(x:int):int {
                if (x != 0) { return min(floorDiv(7, x), 10) }
                return 0
            }
            func sine(p:float):float {
                var phase = p * PI * 0.5
                return 1.0 - cos(phase)
            }
            @Run
            func main() {
                external lo = 0.25
                external hi = 0.75
                external zero = 0.0
                external one = 1.0
                external negative = -2.0
                external three = 3
                external z = 0
                var a = circular(lo)
                var b = circular(hi)
                var c = exponential(lo)
                var d = exponential(hi)
                var e = elastic(lo)
                var f = elastic(hi)
                var g = elastic(zero) + elastic(one)
                var h = mixed(negative, three)
                var i = mixed(hi, three)
                var j = guardedDiv(z)
                var k = guardedDiv(three)
                var wave = sine(lo)
                /data modify storage fixture:math a set from storage mcfpp:system stack_frame[0].a
                /data modify storage fixture:math b set from storage mcfpp:system stack_frame[0].b
                /data modify storage fixture:math c set from storage mcfpp:system stack_frame[0].c
                /data modify storage fixture:math d set from storage mcfpp:system stack_frame[0].d
                /data modify storage fixture:math e set from storage mcfpp:system stack_frame[0].e
                /data modify storage fixture:math f set from storage mcfpp:system stack_frame[0].f
                /data modify storage fixture:math g set from storage mcfpp:system stack_frame[0].g
                /data modify storage fixture:math h set from storage mcfpp:system stack_frame[0].h
                /data modify storage fixture:math i set from storage mcfpp:system stack_frame[0].i
                /data modify storage fixture:math j set value ${'$'}{j}
                /data modify storage fixture:math k set value ${'$'}{k}
                /data modify storage fixture:math wave set from storage mcfpp:system stack_frame[0].wave
            }
        """.trimIndent())
        val pack = compileProject(root, "conditional", "--disable-pass=${PassIds.INLINE}")
        val functions = pack.resolve("data/fixture/function")
        for ((name, operators) in mapOf(
                "circular_float" to listOf("conditional", "sqrt"),
                "exponential_float" to listOf("number_dispatcher", "pow"),
                "elastic_float" to listOf("number_dispatcher", "pow", "sin"),
                "mixed_float_int" to listOf("conditional", "floor", "abs", "pow", "from_int", "min", "max", "length"),
                "guarded_div_int" to listOf("conditional", "floor_div", "min"),
                "sine_float" to listOf("cos", "mul", "sub"))) {
            val body = commands(functions.resolve("$name.mcfunction"))
            val compute = body.single { "compute default" in it }
            for (operator in operators) assertContains(compute, "minecraft:$operator", message = name)
            assertTrue(body.none { " run function " in it || " run return " in it || it.startsWith("function ") },
                body.toString())
        }
        val snapshot = DatapackSandbox263.snapshot(root, pack, listOf("function fixture:main"), load = true)
        val state = snapshot.getJSONObject("storage").getJSONObject("fixture:math")
        for ((field, expected) in mapOf("a" to 0.0669873f, "b" to 0.9330127f, "c" to 0.015625f, "d" to 0.984375f,
                "e" to 0.01196944f, "f" to 0.98803055f, "g" to 1f, "h" to 8f, "i" to 5f)) {
            assertEquals(expected, state.getFloat(field), 0.00001f, field)
        }
        assertEquals(0, state.getInteger("j"))
        assertEquals(2, state.getInteger("k"))
        assertEquals(0.07612047f, state.getFloat("wave"), 0.00001f)
    }

    @Test fun invalidMathConstantsInBranchesStillReportErrors() = CompilationSession.runIsolated {
        for (call in listOf("sqrt(-1.0)", "pow(0.0, 0.0)", "nroot(x, 1)")) {
            Project.config = ProjectConfig()
            MCFPPStringTest.readFromString("""
                import mcfpp.math:*
                func invalid(x:float):float {
                    if (x < 0.0) { return $call }
                    return x
                }
            """.trimIndent(), version = "26.3")
            assertTrue(Project.errorCount > 0, call)
        }
    }

    @Test fun scalarSourceFunctionsCanContributeProviderExpressions() {
        compileString("""
            import mcfpp.math:*
            func interpolated(p:float):float { return lerp(2.0, 3.0, p) }
            func wrappers(p:float):float {
                if (p < 0.5) { return clamp(p, 0.0, 1.0) }
                return interpolated(p)
            }
            func recursive(x:float):float {
                if (x > 1.0) { return recursive(x - 1.0) }
                return x
            }
        """.trimIndent()) {
            assertTrue(hasProvider("wrappers"))
            assertFalse(hasProvider("recursive"))
        }
    }

    @Test fun commonCalleeSharesTheSelectedArgumentAndResult(@TempDir root: Path) {
        assumeTrue(sandbox.isRegularFile(), "The bundled Datapack Sandbox is required")
        root.resolve("mcfpp.toml").writeText("""
            schema = 1
            name = "conditional"
            version = "26.3"
            namespace = "fixture"
        """.trimIndent())
        val source = root.resolve("src/main/mcfpp/main.mcfpp")
        source.parent.createDirectories()
        source.writeText("""
            func bounce(p:float):float {
                if (p < 1.0 / 2.75) { return 7.5625 * p * p }
                if (p < 2.0 / 2.75) {
                    var t = p - 1.5 / 2.75
                    return 7.5625 * t * t + 0.75
                }
                if (p < 2.5 / 2.75) {
                    var t = p - 2.25 / 2.75
                    return 7.5625 * t * t + 0.9375
                }
                var t = p - 2.625 / 2.75
                return 7.5625 * t * t + 0.984375
            }
            func guardedBounce(p:float):float {
                if (p < 0.5) { return 0.5 * (1.0 - bounce((1.0 - (2.0 * p)) / (1.0 - p))) }
                return 0.5 * (1.0 + bounce((2.0 * p - 1.0) / p))
            }
            @Run
            func main() {
                external zero = 0.0
                external low = 0.25
                external high = 0.75
                external one = 1.0
                var a = guardedBounce(zero)
                var b = guardedBounce(low)
                var c = guardedBounce(high)
                var d = guardedBounce(one)
                /data modify storage fixture:reuse a set from storage mcfpp:system stack_frame[0].a
                /data modify storage fixture:reuse b set from storage mcfpp:system stack_frame[0].b
                /data modify storage fixture:reuse c set from storage mcfpp:system stack_frame[0].c
                /data modify storage fixture:reuse d set from storage mcfpp:system stack_frame[0].d
            }
        """.trimIndent())
        val pack = compileProject(root, "conditional")
        val body = commands(pack.resolve("data/fixture/function/guarded_bounce_float.mcfunction"))
        val computes = body.filter { "set compute default float" in it }
        assertEquals(3, computes.size, body.toString())
        assertContains(computes[0], "minecraft:conditional")
        assertContains(computes[0], "minecraft:div")
        assertContains(computes[1], "minecraft:number_dispatcher")
        assertContains(computes[2], "minecraft:conditional")
        assertTrue(body.none { " set from storage " in it }, body.toString())
        assertTrue(body.none { " run function " in it || " run return " in it || it.startsWith("function ") }, body.toString())
        val snapshot = DatapackSandbox263.snapshot(root, pack, listOf("function fixture:main"), load = true)
        val state = snapshot.getJSONObject("storage").getJSONObject("fixture:reuse")
        for ((field, expected) in mapOf("a" to 0f, "b" to 0.06944445f, "c" to 0.9305556f, "d" to 1f))
            assertEquals(expected, state.getFloat(field), 0.000001f, field)
    }

    @Test fun wideDispatcherStillFusesWithIndependentCases() {
        val branches = (1..20).joinToString("\n") { "if (x < $it.0) { return x * $it.0 + 1.0 }" }
        compileString("func wide(x:float):float { $branches\n return x }") {
            val function = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("wide").single()
            val provider = function.optimizedIR!!.blocks.single().instructions.filterIsInstance<NumberProvider>().single()
            assertTrue(provider.expression.size > 96)
        }
    }

    @Test fun vectorBranchesFuseAcrossReturnsHelpersAndJoins(@TempDir root: Path) = compileString("""
        func divideVector(input: fvec2, length: float): fvec2 { return input / length }
        func direct(input: fvec2): fvec2 {
            var length = input.length()
            if (length == 0.0) { return fvec2(1.0, 0.0) }
            return input / length
        }
        func extracted(input: fvec2): fvec2 {
            var length = input.length()
            if (length == 0.0) { return fvec2(1.0, 0.0) }
            return divideVector(input, length)
        }
        func joined(input: fvec2): fvec2 {
            var length = input.length()
            var result = fvec2(0.0, 0.0)
            if (length == 0.0) { result = fvec2(1.0, 0.0) }
            else { result = fvec2(input[0] / length, input[1] / length) }
            return result
        }
        @Run
        func main() {
            external zero = fvec2(0.0, 0.0)
            external nonzero = fvec2(3.0, 4.0)
            var a = direct(zero)
            var b = extracted(nonzero)
            var c = joined(nonzero)
            /data modify storage fixture:vector a set from storage mcfpp:system stack_frame[0].a
            /data modify storage fixture:vector b set from storage mcfpp:system stack_frame[0].b
            /data modify storage fixture:vector c set from storage mcfpp:system stack_frame[0].c
        }
    """.trimIndent()) {
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        for (name in listOf("direct", "extracted", "joined")) {
            val ir = assertNotNull(functions.getValue(name).single().optimizedIR, name)
            val code = ir.blocks.flatMap { it.instructions }
            assertEquals(2, code.filterIsInstance<NumberProvider>().count {
                (it.expression as? top.mcfpp.analysis.ProviderNode.Operation)?.name == "conditional"
            }, "$name: $code")
            assertEquals(1, code.filterIsInstance<top.mcfpp.analysis.VectorOperation>().count { it.operator == "length" }, name)
        }
        top.mcfpp.io.DatapackCreator.createDatapack(root.toString())
        val storage = DatapackSandbox263.snapshot(root, root.resolve(Project.config.name), listOf("function default.test:main"),
            load = true).getJSONObject("storage").getJSONObject("fixture:vector")
        assertEquals(listOf(1f, 0f), storage.getJSONArray("a").map { (it as Number).toFloat() })
        for (field in listOf("b", "c"))
            assertEquals(listOf(0.6f, 0.8f), storage.getJSONArray(field).map { (it as Number).toFloat() }, field)
    }

    @Test fun effectsAndRepeatedExpansionKeepTheOriginalBranches() {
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
