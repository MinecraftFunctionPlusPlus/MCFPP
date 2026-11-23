package top.mcfpp.test

import top.mcfpp.Project
import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONWriter
import top.mcfpp.core.lang.MCInt
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.MCFPPStringTest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlin.test.Test

class LambdaHigherOrderTest {
    @Test
    fun runtimeListsMapFilterFoldAndForeachExportForExecution() {
        MCFPPStringTest.readFromString(Files.readString(Path.of("examples/lambda/collections/main.mcfpp")), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions.values.flatten()
        val commands = functions.flatMap { it.commands.analyzeAll() }
        assertTrue(commands.any { it.contains("function default.test:lambda_") }, "Callbacks must execute actual function code")
        assertTrue(functions.any { it.identifier.startsWith("while") || it.identifier.startsWith("loop") }, "A runtime list must use existing traversal")
        val directElementRead = Regex("""execute store result score \S+ \S+ run data get storage mcfpp:system stack_frame\[0]\.source\[0] 1""")
        val loopCommands = functions.filter { it.identifier.startsWith("loop_header_") }.flatMap { it.commands.analyzeAll() }
        assertTrue(loopCommands.any(directElementRead::matches), "A scalar callback can read the guarded list element directly")
        assertTrue(loopCommands.any {
            it.startsWith("execute if score ") && " run data modify storage mcfpp:system stack_frame[0].output append from " in it
        }, "A terminal filter branch can append directly from the loop header")
        val remainder = Regex("""scoreboard players operation (\S+ \S+) %= \S+ \S+""")
        val predicate = functions.single { it.identifier.startsWith("lambda_") && it.commands.analyzeAll().any(remainder::matches) }
        assertTrue(commands.none { ".callback set value" in it && predicate.namespaceID.toString() in it },
            "A generated collection helper binds a fixed callback without a payload in its frame")
        assertTrue(commands.any { ".callback set from storage" in it }, "Callbacks with runtime captures still pass their environment")
        val predicateCommands = predicate.commands.analyzeAll()
        val score = predicateCommands.firstNotNullOf { remainder.matchEntire(it)?.groupValues?.get(1) }
        assertTrue(predicate.optimizedScalar, "The integer predicate uses the scalar calling convention")
        val parameter = predicate.scope.getVar("it") as MCInt
        assertEquals("${parameter.name} ${parameter.sbObject}", score, "The last use of the argument can evaluate the remainder in place")
        assertTrue(predicateCommands.any { it.startsWith("execute store success score ${predicate.identifier}.return.") &&
            it.endsWith("if score $score matches 0") }, "The filter stores the comparison on the return score directly")
        assertTrue(predicateCommands.none { "stack_frame" in it }, "The predicate receives and returns scores")
        val predicateCall = functions.single { it.identifier.startsWith("loop_header_") &&
            "function ${predicate.namespaceID}" in it.commands.analyzeAll() }
        val predicateLoop = predicateCall.commands.analyzeAll()
        assertTrue(predicateLoop.none { it == "data modify storage mcfpp:system stack_frame prepend value {}" },
            "The filter calls the predicate without allocating a stack frame")
        assertTrue(predicateLoop.any { it.startsWith("execute if score ${predicate.identifier}.return.") &&
            " mcfpp_boolean matches 1 run " in it }, "The loop tests the predicate's return score directly")
        val input = predicateLoop.single(directElementRead::matches).substringAfter(" run data get ").removeSuffix(" 1")
        assertTrue(predicateLoop.any { it.endsWith(" append from $input") }, "The predicate and append read the same guarded element")
        assertTrue(predicateLoop.none { " set from $input" in it }, "The filter no longer copies the element into an NBT slot")
        assertTrue(predicateLoop.any { it == "data remove $input" }, "The filter consumes its own input list")
        assertTrue(functions.filter { it.identifier.startsWith("list_onEach_") }.any { helper ->
            helper.commands.analyzeAll().any { it.startsWith("data modify storage mcfpp:system stack_frame[0].temp_") &&
                it.endsWith(" set from storage mcfpp:system stack_frame[0].source") }
        }, "onEach retains a traversal copy so it can return its source")
        LambdaCallTest().export("collections", linkedMapOf(
            "mappedFirst" to 11, "mappedLast" to 14, "selectedFirst" to 2, "selectedLast" to 4,
            "selectedSize" to 2, "folded" to 15, "skipped" to 13, "referencedLast" to 8,
            "flagLast" to 1, "result" to 40, "sourceCalls" to 1, "visits" to 4, "sum" to 8, "emptyFold" to 17
        ))
        val manifestFile = Path.of("build/lambda/sync-collections/collections.dps.json")
        val manifest = JSON.parseObject(Files.readString(manifestFile))
        for ((name, values) in mapOf("mapped" to listOf(11, 12, 13, 14), "indexed" to listOf(1, 12, 23, 34), "selected" to listOf(2, 4),
                "original" to listOf(1, 2, 3, 4), "inspected" to listOf(1, 2, 3, 4), "emptyMapped" to emptyList()))
            manifest.getJSONArray("assertions").add(mapOf("storage" to mapOf("id" to "lambda:results", "path" to name, "equals" to values)))
        Files.writeString(manifestFile, JSON.toJSONString(manifest, JSONWriter.Feature.PrettyFormat))
        // Runtime indexing uses real compiler-generated macros, exported by the production
        // DatapackCreator too; the older scalar-only lambda fixture does not need these.
        Project.macroFunction.forEach { (name, command) ->
            val file = Path.of("build/lambda/sync-collections/pack/data/mcfpp/function/dynamic/$name.mcfunction")
            Files.createDirectories(file.parent)
            Files.writeString(file, command)
        }
    }

    @Test
    fun foldsClosedCollectionCallsInlinesRuntimeTraversalsAndRetainsEffectfulCalls() {
        MCFPPStringTest.readFromString("""
            func rewards(values: list<int>): int {
                var multiplier = 5;
                var selected = values.filter { it % 2 == 0 }.map { it * multiplier };
                return selected.fold(0) { total, value -> total + value };
            }
            func touch(values: list<int>): int {
                var selected = values.filter {
                    /scoreboard players add visits mcfpp_default 1
                    it > 0
                };
                return selected.sum();
            }
            func summed(values: list<int>): int { return values.sum(); }
            func main() {
                external dynamicValues: list<int> = [2, 3];
                print(rewards([1, 2, 4]));
                print(rewards(dynamicValues));
                print(touch([2]));
                print(summed([2, -5]));
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions.values.flatten()
        val commands = functions.filter { it.identifier == "main" || it.identifier.startsWith("ir_block_") }
            .flatMap { it.commands.analyzeAll() }
        assertTrue("tellraw @a \"30\"" in commands, commands.toString())
        assertTrue(commands.none { it.startsWith("function default.test:rewards_") }, commands.toString())
        assertTrue(commands.any { it.startsWith("tellraw @a") && "score" in it }, commands.toString())
        assertTrue(commands.any { it.startsWith("function default.test:touch_") }, commands.toString())
        assertTrue("tellraw @a \"-3\"" in commands, commands.toString())
    }

    @Test
    fun retainsTheOriginalArgumentWhenAReachableBranchReadsIt() {
        MCFPPStringTest.readFromString("""
            func main() {
                var predicate: (int) -> bool = { value ->
                    if (value % 2 == 0) { return value > 2; }
                    return false;
                };
                var result = predicate(4);
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val predicate = GlobalScope.localNamespaces.getValue("default.test").scope.functions.values.flatten()
            .single { it.identifier.startsWith("lambda_") }
        assertTrue(predicate.optimizedScalar)
        val parameter = predicate.scope.getVar("value") as MCInt
        val remainder = predicate.commands.analyzeAll().single { " %= " in it }
        assertFalse(remainder.startsWith("scoreboard players operation ${parameter.name} ${parameter.sbObject} %="),
            "The true branch still reads the incoming value")
    }

    @Test
    fun incompatibleCallbacksHaveSourceDiagnostics() {
        val cases = listOf(
            "values.filter { it + 1 }" to "not assignable to 'bool'",
            "values.fold(0) { accumulator, element -> \"wrong\" }" to "not assignable to 'int'",
            "values.map { var discarded = it; }" to "map callback must produce a value"
        )
        for ((expression, expected) in cases) {
            MCFPPStringTest.readFromString("func main() { var values: list<int> = [1]; var result = $expression; }", version = "26.3")
            assertTrue(Project.errorCount > 0, expression)
            val diagnostics = GlobalScope.localNamespaces.values.flatMap { it.scope.functions.values.flatten() }
                .flatMap { it.commands.analyzeAll() }.joinToString("\n")
            assertTrue(diagnostics.contains(expected), "$expression\n$diagnostics")
        }
    }
}
