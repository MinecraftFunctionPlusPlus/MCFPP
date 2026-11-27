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

    @Test fun fourBoundedIntegerOperationsFuseWithScoreboardFloorSemantics(@TempDir root: Path) {
        val source = """
            func two(x:int):int { return (x % 11) + 3 }
            func three(x:int):int { return ((x % 11) + 3) * 2 }
            func four(x:int):int { return -(((x % -11) - 2) / 3) }
            func unsafe(x:int):int { return (((x + 1) * 2) - 2) / 3 }
            func zero(x:int, divisor:int):int { return (((x % 11) - 2) / divisor) + 1 }
            func minDiv(x:int):int { return (((x / -1) % 11) - 2) + 1 }
            func minNegate(x:int):int { return (((-x) % 11) - 2) + 1 }
            func main() {
                external input = 19;
                external high = 2147483647;
                var a = two(input);
                var b = three(input);
                var c = four(input);
                var d = four(-input);
                var e = unsafe(high);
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
        for (name in listOf("two", "three", "unsafe")) assertScoreboard(body(pack, "${name}_int"))
        // These functions are retained in the in-memory compiler inventory even without callers.
        CompilationSession.runIsolated {
            Project.config = ProjectConfig(optimization = config())
            MCFPPStringTest.readFromString(source.trimIndent(), version = "26.3")
            assertEquals(0, Project.errorCount)
            val functions = top.mcfpp.model.scope.GlobalScope.localNamespaces.getValue("default.test").scope.functions
            for (name in listOf("zero", "minDiv", "minNegate"))
                assertScoreboard(functions.getValue(name).single().commands.analyzeAll())
        }
        fun values(dir: Path, datapack: Path) = DatapackSandbox263.snapshot(dir, datapack,
            listOf("function default.test:main"), load = true).getJSONObject("storage")
            .getJSONObject("fixture:bench").getJSONArray("result").toList()
        val actual = values(output, pack)
        assertEquals(listOf(11, 22, 2, 4, -1), actual)
        assertEquals(values(reference, baseline), actual)
        println(four)
    }

    @Test fun storageReadModifyWriteFusesOnlyWhenIntAndArithmeticAreProven(@TempDir root: Path) {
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
        for (commands in listOf(overflow, nonInt, missingScore, add)) assertEquals(commands, optimize(commands))
        val pack = fixturePack(root, mapOf("optimized" to optimized, "original" to input, "overflow" to overflow))
        fun stored(function: String) = DatapackSandbox263.snapshot(root, pack,
            listOf("scoreboard objectives add $check dummy", "function fixture:$function"))
            .getJSONObject("storage").getJSONObject("fixture:bench")
        val result = stored("optimized")
        assertEquals(stored("original"), result)
        assertEquals(10, result.getJSONObject("record").getInteger("count"))
        assertEquals(36, result.getInteger("other"))
        assertEquals(Int.MIN_VALUE, stored("overflow").getJSONObject("record").getInteger("count"))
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
