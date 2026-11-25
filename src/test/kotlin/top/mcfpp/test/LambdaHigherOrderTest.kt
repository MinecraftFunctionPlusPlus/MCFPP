package top.mcfpp.test

import top.mcfpp.Project
import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONWriter
import top.mcfpp.analysis.*
import top.mcfpp.core.lang.MCInt
import top.mcfpp.model.function.Function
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
        exportCollections()
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions.values.flatten()
        val consume = functions.single { it.identifier == "consume" }
        for (ir in listOf(assertNotNull(consume.typedIR), assertNotNull(consume.optimizedIR))) {
            val instructions = ir.blocks.flatMap { it.instructions }
            assertTrue(instructions.any { it is Instruction.ListMember && it.operation == ListOperation.APPEND })
            assertTrue(ir.blocks.any { it.terminator is Terminator.PresenceBranch })
            assertTrue(instructions.any {
                it is Instruction.ListMember && it.operation == ListOperation.REMOVE_AT && it.knownIndex == 0
            })
            assertFalse(instructions.any { it is Instruction.CaptureIndex })
            assertTrue(instructions.any { it is Instruction.Binary && it.operation == "%" })
            assertTrue(instructions.any { it is Instruction.Binary && it.operation == "*" })
            assertEquals(1, ir.blocks.count { it.terminator is Terminator.Return }, "Callback return stays inside the traversal")
        }
        assertTrue(functions.none { Regex("^(list|collection)_(map|filter|fold)_").containsMatchIn(it.identifier) })
        val onEach = functions.single { it.identifier.startsWith("collection_onEach_") }.typedIR!!
        val source = onEach.parameters.first()
        assertTrue(onEach.blocks.any { block ->
            val returned = (block.terminator as? Terminator.Return)?.value as? ValueRef.Result
            block.instructions.any { it is Instruction.Read && it.result == returned?.instruction && it.place.root == source }
        }, "onEach returns its source while consuming a private traversal copy")
    }

    @Test
    fun immutableTraversalsAndRuntimeCallbacksUseTheDeclaredMembers() {
        MCFPPStringTest.readFromString("""
            func apply(values: ImmutableList<int>, transform: (int) -> int,
                       predicate: (int) -> bool, operation: (int, int) -> int): int {
                return values.map(transform).filter(predicate).fold(0, operation)
            }
            func main() {
                var values: ImmutableList<int> = [1, 2, 3] as ImmutableList<int>
                var transform: (int) -> int = { value -> value * 2 }
                var predicate: (int) -> bool = { value -> value > 2 }
                var operation: (int, int) -> int = { sum, value -> sum + value }
                external dynamicResult = apply(values, transform, predicate, operation)
                external staticResult = values.map { it * 2 }.filter { it > 2 }.fold(0) { sum, value -> sum + value }
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions.values.flatten()
        val main = functions.single { it.identifier == "main" }
        val bodies = functions.associate { it.namespaceID.toString() to it.commands.analyzeAll() } +
            Project.macroFunction.map { (name, body) -> "mcfpp:dynamic/$name" to body.lines() }
        val runtime = top.mcfpp.test.util.ScoreCommandExecutor(main.commands.analyzeAll(), bodies)
        assertEquals(10, runtime.read(main.scope.getVar("dynamicResult") as MCInt))
        assertEquals(10, runtime.read(main.scope.getVar("staticResult") as MCInt))
    }

    private fun exportCollections() {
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
        val main = functions.single { it.identifier == "main" }
        // The score executor renders literal chat only. The command checks above cover live chat.
        fun executable(function: Function) = function.commands.analyzeAll().filterNot {
            it.startsWith("tellraw ") && "\"type\":\"score\"" in it
        }
        val bodies = functions.associate { it.namespaceID.toString() to executable(it) } +
            Project.macroFunction.map { (name, body) -> "mcfpp:dynamic/$name" to body.lines() }
        val runtime = top.mcfpp.test.util.ScoreCommandExecutor(executable(main), bodies,
            initialScores = mapOf("visits mcfpp_default" to 0))
        assertEquals(1, runtime.values["visits mcfpp_default"], "The effectful filter callback runs once")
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
