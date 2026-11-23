package top.mcfpp.test

import top.mcfpp.Project
import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONWriter
import top.mcfpp.analysis.*
import top.mcfpp.core.lang.MCInt
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.optimization.mir.*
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
        fun calls(function: Function) = function.typedIR!!.blocks.flatMap { it.instructions }.filterIsInstance<Instruction.Call>()
        val traversals = functions.filter { it.identifier.startsWith("collection_") && !it.identifier.startsWith("collection_callback_") }
        assertTrue(traversals.all { it.typedIR!!.blocks.any { block -> block.terminator is Terminator.PresenceBranch } })
        val doubled = functions.single { it.identifier == "doubled" }
        assertTrue(traversals.any { helper -> calls(helper).any { it.declaration == doubled.declarationId } })
        val callbacks = functions.filter { it.identifier.startsWith("collection_callback_") }
        val captured = callbacks.single { it.normalParams.any { parameter -> parameter.identifier.startsWith("mcfpp-capture-") } }
        assertTrue(traversals.any { helper -> calls(helper).any { it.declaration == captured.declarationId && it.arguments.size == 2 } })
        assertTrue(traversals.filter { it.identifier.startsWith("collection_fold_") }.any { helper ->
            calls(helper).any { call ->
                callbacks.singleOrNull { it.declarationId == call.declaration }?.typedIR?.blocks
                    ?.count { it.terminator is Terminator.Return } == 2
            }
        }, "An early return in the fold callback is represented in the CFG")

        val predicate = callbacks.single { callback -> callback.mirBody.orEmpty().any {
            (it.op as? MirInstruction.ScoreOp)?.op == "%="
        } }
        val filter = traversals.single { helper -> calls(helper).any { it.declaration == predicate.declarationId } }
        val optimized = filter.optimizedIR!!.blocks.flatMap { it.instructions }
        assertTrue(optimized.none { it is Instruction.Call && it.declaration == predicate.declarationId })
        assertTrue(optimized.any { it is Instruction.Binary && it.operation == "%" })
        assertTrue(optimized.any { it is Instruction.ListMember && it.operation == ListOperation.APPEND })
        assertTrue(optimized.any { it is Instruction.ListMember && it.operation == ListOperation.REMOVE_AT })
        assertTrue(predicate.optimizedScalar)
        val parameter = predicate.scope.getVar("it") as MCInt
        val predicateOps = predicate.mirBody!!.map { it.op }
        val remainder = predicateOps.filterIsInstance<MirInstruction.ScoreOp>().single { it.op == "%=" }
        assertEquals(MirLocation.Score(parameter.name, parameter.sbObject.toString()), remainder.target)
        assertFalse(predicateOps.any { it is MirInstruction.Frame || it is MirInstruction.DataModify })

        val namespace = functions.associate { it.namespaceID.toString() to it.mirBody.orEmpty() }
        val analysis = MirAnalysis(namespace)
        val pending = ArrayDeque(listOf(filter.namespaceID.toString()))
        val visited = hashSetOf<String>()
        val loopOps = buildList {
            while (pending.isNotEmpty()) {
                val id = pending.removeFirst()
                if (!visited.add(id)) continue
                val body = namespace.getValue(id)
                addAll(body.map { it.op })
                val targets = analysis.instructionEffects.getValue(id).flatMap { it.calledTargets }
                pending.addAll(targets.filter { it in namespace })
            }
        }
        val loads = loopOps.filterIsInstance<MirInstruction.Execute>().mapNotNull { execute ->
            (execute.body as? MirInstruction.DataGet)?.target?.takeIf {
                execute.clauses.singleOrNull() is ExecuteClause.StoreScore
            }
        }
        val appends = loopOps.flatMap { listOf(it, (it as? MirInstruction.Execute)?.body) }
            .filterIsInstance<MirInstruction.DataModify>().filter { it.mode == DataModifyMode.APPEND }
        val input = appends.mapNotNull { (it.source as? DataSource.From)?.location }.single { it in loads }
        assertTrue(loopOps.any { it == MirInstruction.DataRemove(input) })
        assertFalse(loopOps.filterIsInstance<MirInstruction.DataModify>().any {
            it.mode == DataModifyMode.SET && it.source == DataSource.From(input)
        })
        assertFalse(loopOps.any { it is MirInstruction.Frame })
        val onEach = traversals.single { it.identifier.startsWith("collection_onEach_") }.typedIR!!
        val source = onEach.parameters.first()
        assertTrue(onEach.blocks.any { block ->
            val returned = (block.terminator as? Terminator.Return)?.value as? ValueRef.Result
            block.instructions.any { it is Instruction.Read && it.result == returned?.instruction && it.place.root == source }
        }, "onEach returns its source while consuming a private traversal copy")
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
