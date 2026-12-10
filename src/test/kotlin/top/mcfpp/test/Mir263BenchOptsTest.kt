package top.mcfpp.test

import org.junit.jupiter.api.io.TempDir
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.io.DatapackCreator
import top.mcfpp.optimization.OptimizationConfig
import top.mcfpp.optimization.PassIds
import top.mcfpp.optimization.mir.*
import top.mcfpp.test.util.DatapackSandbox263
import top.mcfpp.test.util.MCFPPStringTest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*
import kotlin.test.Test

class Mir263BenchOptsTest {
    private val state = "storage fixture:bench"
    private val check = "mcfpp_default"

    @Test fun staticPredicateUsesTheCallerFieldWithoutCopyingTheRecord(@TempDir root: Path) {
        val entry = "fixture:entry"
        val predicate = "fixture:predicate"
        val frame = "mcfpp:frames filter"
        val bodies = mapOf(
            entry to listOf(
                "data modify storage $frame set value {}",
                "data modify storage $frame.input set from $state record",
                "function $predicate",
                "execute store result score matched $check run data get storage $frame.return 1",
            ),
            predicate to listOf(
                """execute store success score temp_1 mcfpp_boolean if data storage $frame.input{kind:"vec2"}""",
                "execute store result storage $frame.return byte 1 run scoreboard players get temp_1 mcfpp_boolean",
                "return 1",
            ),
        )
        val program = LinkedMirProgram.fromBodies(bodies.mapValues { (_, body) -> body.map { MirCodec.parse(it) } })
        MirStaticPredicates.run(program, program.ids, mapOf(predicate to "filter"))
        val code = program.bodies.getValue(entry).map(MirCodec::render)
        assertEquals(listOf("""execute store success score matched $check if data $state record{"kind":"vec2"}"""), code)
        val pack = fixturePack(root, mapOf("entry" to code))
        for ((input, expected) in listOf("""{kind:"vec2",x:1}""" to 1, """{kind:"vec3"}""" to 0)) {
            val scores = DatapackSandbox263.snapshot(root, pack, listOf(
                "scoreboard objectives add $check dummy",
                "data modify $state record set value $input",
                "function $entry",
            )).getJSONObject("scores").getJSONObject(check)
            assertEquals(expected, scores.getInteger("matched"))
        }
    }

    @Test fun discardsEmptyCallsWhoseResultIsUnused() {
        val entry = "fixture:entry"
        val empty = "fixture:empty"
        val bodies = mapOf(entry to listOf("function $empty", "say done"), empty to listOf("# empty"))
        val program = LinkedMirProgram.fromBodies(bodies.mapValues { (_, body) -> body.map { MirCodec.parse(it) } })
        val returns = MirUnusedReturns(program, setOf(entry))
        MirReferenceCalls.inlineStraightLineCalls(program, program.ids, setOf(empty), returns)
        assertEquals(listOf("say done"), program.bodies.getValue(entry).map(MirCodec::render))
    }

    @Test fun contextualScoreProviderReadsTheCurrentExecutor(@TempDir root: Path) {
        val copy = MirCodec.parse("scoreboard players operation temp_1 $check = @s example",
            setOf(top.mcfpp.command.CommandTag.EXECUTOR_SCORE_SNAPSHOT))
        val provider = top.mcfpp.command.FloatProviders.scoreProvider("temp_1", check)
        val compute = MirCodec.parse("data modify $state result set compute default float {type:\"minecraft:from_int\",input:$provider}")
        val input = listOf(copy, compute)
        val analysis = MirAnalysis(mapOf("fixture:read" to input))
        val commands = MirCopyPropagationScores.forwardScoreCopies(input, analysis, emptyMap()).map(MirCodec::render)
        assertContains(commands.single(), """target:"this"""")
        val pack = fixturePack(root, mapOf("read" to commands))
        val storage = DatapackSandbox263.snapshot(root, pack, listOf(
            "scoreboard objectives add example dummy",
            "summon minecraft:marker 0 80 0 {Tags:[\"subject\"]}",
            "scoreboard players set @e[tag=subject] example 13",
            "execute as @e[tag=subject] run function fixture:read",
        )).getJSONObject("storage").getJSONObject("fixture:bench")
        assertEquals(13f, storage.getFloatValue("result"))
    }

    @Test fun foldsFloatAndIntVectorReturnsInTypedIrAndRunsInSandbox(@TempDir root: Path) {
        val pack = compile(root, """
            func normalize2(input: fvec2): fvec2 {
                var length = input.length()
                if (length == 0.0) { return [0, 1] }
                return input / length
            }
            func selectInt(x: int, a: ivec2, b: ivec2): ivec2 {
                if (x < 0) { return a / 2 }
                return b * 2
            }
            @Run
            func main() {
                external zero = fvec2(0.0, 0.0)
                external nonzero = fvec2(3.0, 4.0)
                external neg = -1
                external pos = 1
                external left = ivec2(-9, 6)
                external right = ivec2(5, -3)
                var z = normalize2(zero)
                var n = normalize2(nonzero)
                var i0 = selectInt(neg, left, right)
                var i1 = selectInt(pos, left, right)
                /data modify storage fixture:bench z set from storage mcfpp:system stack_frame[0].z
                /data modify storage fixture:bench n set from storage mcfpp:system stack_frame[0].n
                /data modify storage fixture:bench i0 set from storage mcfpp:system stack_frame[0].i0
                /data modify storage fixture:bench i1 set from storage mcfpp:system stack_frame[0].i1
            }
        """)
        val normalized = body(pack, "normalize2_fvec2")
        assertEquals(2, normalized.count { "minecraft:conditional" in it }, normalized.joinToString("\n"))
        assertTrue(normalized.none { " run function " in it || " run return " in it }, normalized.joinToString("\n"))
        val selected = body(pack, "select_int_int_ivec2_ivec2")
        assertEquals(2, selected.count { "minecraft:conditional" in it }, selected.joinToString("\n"))
        assertTrue(selected.none { " run function " in it || " run return " in it }, selected.joinToString("\n"))
        val storage = DatapackSandbox263.snapshot(root, pack, listOf("function default.test:main"), load = true)
            .getJSONObject("storage").getJSONObject("fixture:bench")
        assertEquals(listOf(0f, 1f), storage.getJSONArray("z").map { (it as Number).toFloat() })
        assertEquals(listOf(0.6f, 0.8f), storage.getJSONArray("n").map { (it as Number).toFloat() })
        assertEquals(listOf(-5, 3), storage.getJSONArray("i0").map { (it as Number).toInt() })
        assertEquals(listOf(10, -6), storage.getJSONArray("i1").map { (it as Number).toInt() })
    }

    @Test fun forwardsProjectedStaticParameterWithMissingInputFallback(@TempDir root: Path) {
        val entry = "fixture:copy"
        val callee = "fixture:read"
        val frame = "storage mcfpp:frames reader"
        val functions = mapOf(
            entry to listOf(
                "data modify $frame set value {}",
                "data modify $frame.arg set from $state input",
                "function $callee",
                "data modify $state result set from $frame.return",
            ),
            callee to listOf(
                """data modify $frame.return set compute default float {type:"minecraft:storage",storage:"mcfpp:frames",path:"reader.arg[1]",fallback:9.0}""",
                "return 1",
            ),
        )
        val program = LinkedMirProgram.fromBodies(functions.mapValues { (_, body) -> body.map(MirCodec::parse) })
        MirStaticReturns.run(program, program.ids, mapOf(callee to "reader"))
        val optimized = program.bodies.getValue(entry).map(MirCodec::render)
        val line = optimized.single()
        assertContains(line, """storage:"fixture:bench",path:"input[1]",fallback:9.0""")
        val pack = fixturePack(root, mapOf("copy" to optimized))
        val state = DatapackSandbox263.snapshot(root, pack, listOf(
            "data modify $state input set value [5f,7f]",
            "function $entry",
            "data modify $state found set from $state result",
            "data modify $state input set value [5f]",
            "function $entry",
        )).getJSONObject("storage").getJSONObject("fixture:bench")
        assertEquals(7f, state.getFloatValue("found"))
        assertEquals(9f, state.getFloatValue("result"))
    }

    @Test fun exactStorageIntegerTestsRoundTripAndRunInSandbox(@TempDir root: Path) {
        fun branch(path: String, result: String, term: String = "1", kind: String = "if") = listOf(
            "execute store result score temp_1 $check run data get $state $path 1",
            "execute $kind score temp_1 $check matches $term run scoreboard players set $result $check 1",
        )
        val cases = linkedMapOf(
            "root" to (listOf("data modify $state count set value 1") + branch("count", "root")),
            "nested" to (listOf("data modify $state record set value {detail:{count:-5}}") +
                branch("record.detail.count", "nested", "-5")),
            "unless" to (listOf("data modify $state record set value {count:2}") +
                branch("record.count", "unless", kind = "unless")),
            "indexed" to (listOf("data modify $state active set value [{count:1}]") + branch("active[0].count", "indexed")),
            "named" to (listOf("data modify $state active set value [{state:{count:1}},{state:{count:2}}]") +
                branch("active[0].state.count", "named")),
            "multi" to (listOf("data modify $state active set value [{count:2},{count:1}]") + branch("active[0].count", "multi")),
            "byte" to (listOf("data modify $state count set value 1b") + branch("count", "byte")),
            "absent" to branch("missing", "absent", kind = "unless"),
            "range" to (listOf("data modify $state count set value 1") + branch("count", "range", "1..5")),
            "shared" to (listOf("data modify $state count set value 1") + branch("count", "shared") +
                "scoreboard players operation observed $check = temp_1 $check"),
        )
        val rewritten = cases.mapValues { (_, body) -> optimize(body) }
        val paths = mapOf("root" to """{"count":1}""", "nested" to """record.detail{"count":-5}""",
            "unless" to """record{"count":1}""", "indexed" to """active[{"count":1}]""",
            "named" to """active[0].state{"count":1}""")
        for ((key, path) in paths) {
            val line = rewritten.getValue(key).last()
            assertTrue("${if (key == "unless") "unless" else "if"} data $state $path" in line, line)
            val parsed = assertIs<MirInstruction.Execute>(MirCodec.parse(line).op)
            val test = assertIs<ExecuteClause.IfData>(parsed.clauses.single())
            assertEquals(path, test.path.renderOperand())
            assertEquals(parsed, MirCodec.parse(MirCodec.render(MirStatement(parsed))).op)
        }
        for (key in cases.keys - paths.keys) assertEquals(cases[key], rewritten[key], key)
        val pack = fixturePack(root, rewritten - "absent")
        val snapshot = DatapackSandbox263.snapshot(root, pack,
            listOf("scoreboard objectives add $check dummy") + (rewritten.keys - "absent").map { "function fixture:$it" })
        val scores = snapshot.getJSONObject("scores").getJSONObject(check)
        for (key in rewritten.keys - setOf("multi", "absent")) assertEquals(1, scores.getInteger(key), key)
        assertFalse(scores.containsKey("multi"))
    }

    @Test fun fourIntegerOperationsFuseWithScoreboardFloorSemantics(@TempDir root: Path) {
        val source = """
            func two(x:int):int { return (x % 11) + 3 }
            func three(x:int):int { return ((x % 11) + 3) * 2 }
            func four(x:int):int { return -(((x % -11) - 2) / 3) }
            func unbounded(x:int):int { return (((x + 1) * 2) - 2) / 3 }
            func zero(x:int, divisor:int):int { return (((x % 11) - 2) / divisor) + 1 }
            func minDiv(x:int):int { return (((x / -1) % 11) - 2) * 2 }
            func minNegate(x:int):int { return (((-x) % 11) - 2) * 2 }
            @Run
            func main() {
                external input = 19;
                var a = two(input);
                var b = three(input);
                var c = four(input);
                var d = four(-input);
                var e = unbounded(input);
                /data modify $state result set value [${'$'}{a},${'$'}{b},${'$'}{c},${'$'}{d},${'$'}{e}]
            }
        """
        val output = root.resolve("optimized").createDirectories()
        val pack = compile(output, source)
        val reference = root.resolve("scoreboard").createDirectories()
        val baseline = compile(reference, source, setOf(PassIds.PROVIDERS))
        val four = body(pack, "four_int").single { " run compute default integer " in it }
        assertTrue(four.startsWith("execute store result score "), four)
        assertTrue("minecraft:floor_div" in four && "minecraft:floor_mod" in four, four)
        for (name in listOf("two", "three")) assertScoreboard(body(pack, "${name}_int"))
        assertContains(body(pack, "unbounded_int").single { "compute default integer" in it }, "minecraft:floor_div")
        // These functions are retained in the in-memory compiler inventory even without callers.
        CompilationSession.runIsolated {
            Project.config = ProjectConfig(optimization = config())
            MCFPPStringTest.readFromString(source.trimIndent(), version = "26.3")
            assertEquals(0, Project.errorCount)
            val functions = top.mcfpp.model.scope.GlobalScope.localNamespaces.getValue("default.test").scope.functions
            assertScoreboard(functions.getValue("zero").single().commands.analyzeAll())
            for (name in listOf("minDiv", "minNegate")) assertContains(
                functions.getValue(name).single().commands.analyzeAll().single { "compute default integer" in it }, "minecraft:floor_mod")
        }
        fun values(dir: Path, datapack: Path) = DatapackSandbox263.snapshot(dir, datapack,
            listOf("function default.test:main"), load = true).getJSONObject("storage")
            .getJSONObject("fixture:bench").getJSONArray("result").toList()
        val actual = values(output, pack)
        assertEquals(listOf(11, 22, 2, 4, 12), actual)
        assertEquals(values(reference, baseline), actual)
        println(four)
    }

    @Test fun storageReadModifyWriteFusesWithPresentIntegerInputs(@TempDir root: Path) {
        fun chain(temp: String, path: String, updates: List<String>, destination: String = path) = listOf(
            "execute store result score $temp $check run data get $state $path 1",
            *updates.toTypedArray(),
            "execute store result $state $destination int 1 run scoreboard players get $temp $check",
        )
        val add = chain("temp_1", "record.count", listOf("scoreboard players add temp_1 $check 1"))
        val subtract = chain("temp_2", "record.count", listOf("scoreboard players remove temp_2 $check 1"))
        val multiply = chain("temp_3", "record.count", listOf("scoreboard players add temp_3 $check 2",
            "scoreboard players operation temp_3 $check *= factor $check"), "other")
        val input = listOf("data modify $state record set value {count:10}", "scoreboard players set factor $check 3") +
            add + subtract + multiply
        val optimized = optimize(input)
        val computes = optimized.filter { "set compute default integer" in it }
        assertEquals(3, computes.size, optimized.toString())
        assertTrue(computes[0].endsWith(",1]}"), computes[0])
        assertTrue(computes[1].endsWith(",-1]}"), computes[1])
        assertTrue("minecraft:mul" in computes.last() && "minecraft:score" in computes.last(), computes.last())
        val overflow = listOf("data modify $state record set value {count:2147483647}") + add
        val nonInt = listOf("data modify $state record set value {count:10b}") + add
        val missingScore = listOf("data modify $state record set value {count:10}") + multiply
        for (commands in listOf(nonInt, missingScore, add)) assertEquals(commands, optimize(commands))
        assertEquals(listOf(overflow.first(), computes.first()), optimize(overflow))
        val pack = fixturePack(root, mapOf("optimized" to optimized, "original" to input))
        fun stored(function: String) = DatapackSandbox263.snapshot(root, pack,
            listOf("scoreboard objectives add $check dummy", "function fixture:$function"))
            .getJSONObject("storage").getJSONObject("fixture:bench")
        val result = stored("optimized")
        assertEquals(stored("original"), result)
        assertEquals(10, result.getJSONObject("record").getInteger("count"))
        assertEquals(36, result.getInteger("other"))
        println(computes.joinToString("\n"))
    }

    @Test fun sourceStorageCounterUsesNativeReadModifyWrite(@TempDir root: Path) {
        val pack = compile(root, """
            data Counter { var count: int }
            func increment() {
                external s: Counter = {count: 7};
                s.count += 1;
                /data modify $state added set from storage mcfpp:system stack_frame[0].s.count
            }
            func decrement() {
                external s: Counter = {count: 7};
                s.count -= 1;
                /data modify $state removed set from storage mcfpp:system stack_frame[0].s.count
            }
            func equalsOne() {
                external s: Counter = {count: 1};
                if (s.count == 1) {
                    /scoreboard players set equal mcfpp_default 1
                }
            }
            func differsFromOne() {
                external s: Counter = {count: 2};
                if (s.count != 1) {
                    /scoreboard players set different mcfpp_default 1
                }
            }
            @Run
            func main() {
                increment();
                decrement();
                equalsOne();
                differsFromOne();
            }
        """)
        for (name in listOf("increment", "decrement")) {
            val command = body(pack, name).singleOrNull { ".s.count set compute default integer" in it }
            assertNotNull(command, body(pack, name).joinToString("\n"))
            println(command)
        }
        for ((name, kind) in listOf("equals_one" to "if", "differs_from_one" to "unless")) {
            val commands = body(pack, name)
            assertTrue(commands.any { """execute $kind data storage mcfpp:system stack_frame[0].s{"count":1}""" in it },
                commands.joinToString("\n"))
        }
        val snapshot = DatapackSandbox263.snapshot(root, pack, listOf("function default.test:main"), load = true)
        val storage = snapshot.getJSONObject("storage").getJSONObject("fixture:bench")
        val scores = snapshot.getJSONObject("scores").getJSONObject(check)
        assertEquals(8, storage.getInteger("added"))
        assertEquals(6, storage.getInteger("removed"))
        assertEquals(1, scores.getInteger("equal"))
        assertEquals(1, scores.getInteger("different"))
    }

    @Test fun schedulerMatchesTheHeadWithExactNbtTypes(@TempDir root: Path) {
        val pack = compile(root, """
            @Run
            func main() {
                loop(2) { frame ->
                    /scoreboard players add repeats mcfpp_default 1
                    return frame < 1
                }
                schedule(1) {
                    /scoreboard players add once mcfpp_default 1
                }
            }
        """)
        val code = Files.walk(pack.resolve("data")).use { paths ->
            paths.filter { it.extension == "mcfunction" }.toList().flatMap { it.readLines() }
        }
        for (match in listOf("state{code:0}", "state{code:1}", "state{remaining:1}", "state{keep:1b}"))
            assertTrue(code.any { "if data storage default:scheduler active[0].$match" in it }, code.joinToString("\n"))
        assertFalse(code.any { "int_value_check" in it && listOf(".code", ".remaining", ".keep").any(it::contains) })
        val commands = listOf("function default.test:main") + List(5) { "function default:__tick" }
        val scores = DatapackSandbox263.snapshot(root, pack, commands, load = true)
            .getJSONObject("scores").getJSONObject(check)
        assertEquals(2, scores.getInteger("repeats"))
        assertEquals(1, scores.getInteger("once"))
    }

    private fun optimize(commands: List<String>): List<String> = CompilationSession.runIsolated {
        Project.config = ProjectConfig(version = "26.3")
        val id = "fixture:case"
        val program = LinkedMirProgram.fromBodies(mapOf(id to commands.map { MirCodec.parse(it) }))
        program.optimize(setOf(id), setOf(id), emptyList(), null, config())
        program.bodies.getValue(id).map(MirCodec::render)
    }

    private fun fixturePack(root: Path, bodies: Map<String, List<String>>): Path {
        val pack = root.resolve("pack").createDirectories()
        pack.resolve("pack.mcmeta").writeText("""{"pack":{"description":"Batch B","min_format":[121,0],"max_format":[121,0]}}""")
        val folder = pack.resolve("data/fixture/function").createDirectories()
        for ((name, commands) in bodies) folder.resolve("$name.mcfunction").writeText(commands.joinToString("\n"))
        return pack
    }

    private fun config(disabled: Set<String> = emptySet()) =
        OptimizationConfig(2, disabled + PassIds.INLINE)

    private fun compile(root: Path, source: String, disabled: Set<String> = emptySet()): Path =
        CompilationSession.runIsolated {
            Project.config = ProjectConfig(optimization = config(disabled))
            MCFPPStringTest.readFromString(source.trimIndent(), version = "26.3")
            assertEquals(0, Project.errorCount)
            DatapackCreator.createDatapack(root.toString())
            Files.walk(root).use { paths -> paths.filter { it.name == "pack.mcmeta" }.findFirst().orElseThrow().parent }
        }

    private fun body(pack: Path, name: String) = pack.resolve("data/default.test/function/$name.mcfunction").readLines()

    private fun assertScoreboard(commands: List<String>) {
        assertTrue(commands.any { "scoreboard players " in it }, commands.joinToString("\n"))
        assertFalse(commands.any { "compute default integer" in it }, commands.joinToString("\n"))
    }
}
