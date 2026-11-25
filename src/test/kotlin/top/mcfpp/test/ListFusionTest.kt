package top.mcfpp.test

import org.junit.jupiter.api.Test
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.analysis.*
import top.mcfpp.annotations.MNIMacro
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.core.lang.MCInt
import top.mcfpp.io.FunctionInventory
import top.mcfpp.io.IrTextDump
import top.mcfpp.mni.api.*
import top.mcfpp.model.function.Function
import top.mcfpp.optimization.IRVerifier
import top.mcfpp.optimization.OptimizationConfig
import top.mcfpp.optimization.PassIds
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.ScoreCommandExecutor
import kotlin.test.*

class ListFusionTest {
    @Test fun mapThenFilterEvaluatesEachTransformOnce() = compile("""
        func main() {
            external xs: list<int> = [1, 2, 3];
            var result = xs.map {
                /say transform
                it * 2
            }.filter { it > 2 };
            external length = result.size();
            external elements = result[0] * 10 + result[1];
        }
    """) {
        shape(loops = 1, lists = 1, appends = 1)
        assertEquals(List(3) { "transform" }, results("length" to 2, "elements" to 46).messages)
    }

    @Test fun filterMapFoldUsesOneLoopWithACapturedConstantAndANamedList() = compile("""
        func main() {
            external xs: list<int> = [3, 4, 6];
            var multiplier = 5;
            var rewards = xs.filter { it % 2 == 0 }.map { it * multiplier };
            external result = rewards.fold(0) { total, value -> total + value };
        }
    """) {
        val ir = shape(loops = 1, lists = 0, appends = 0)
        assertTrue(ir.blocks.flatMap { it.instructions }.filterIsInstance<Instruction.Binary>().any {
            it.operation == "*" && it.right == ValueRef.Constant(PrimitiveTypes.int, CompilerValue.Integral(5))
        })
        assertTrue(ir.declarations.values.none { it.name == "rewards" })
        results("result" to 50)
    }

    @Test fun mapFoldCrossesAnOrdinaryLocal() = compile(mapFold) {
        val ir = shape(loops = 1, lists = 0, appends = 0)
        assertTrue(ir.declarations.values.none { it.name == "transformed" })
        results("result" to 15)
    }

    @Test fun handWrittenLoopsCrossAnOrdinaryLocalAndHoistTheAccumulator() = compile("""
        func main() {
            external xs: list<int> = [1, 4, 7];
            var tmp: list<int> = [];
            for (x : xs) { tmp.add(x + 1); }
            var sum = 5;
            for (y : tmp) { sum += y; }
            external result = sum;
        }
    """) {
        shape(loops = 1, lists = 0, appends = 0)
        results("result" to 20)
    }

    @Test fun multipleAppendsResumeTheProducerAfterABranchedConsumer() = compile("""
        func main() {
            external xs: list<int> = [1, 3];
            var pairs: list<int> = [];
            for (x : xs) {
                pairs.add(x);
                pairs.add(x + 1);
            }
            external result = pairs.filter { it % 2 == 0 }.fold(0) { total, value -> total * 10 + value };
        }
    """) {
        shape(loops = 1, lists = 0, appends = 0)
        results("result" to 24)
    }

    @Test fun aThirdPartyMacroCanConsumeAProducer() = compile("""
        func digits(input: list<int>): int = ${ListFusionMacro::class.java.name}.digits
        func main() {
            external xs: list<int> = [1, 3];
            var mapped = xs.map { it + 1 };
            external result = digits(mapped);
        }
    """) {
        shape(loops = 1, lists = 0, appends = 0)
        results("result" to 24)
    }

    @Test fun aConsumerThatReadsTheProducersCounterWaitsForAllWrites() = compile("""
        func main() {
            external xs: list<int> = [1, 2];
            var c = 0;
            var mapped: list<int> = [];
            for (x : xs) { c += 1; mapped.add(x); }
            var retained: list<int> = [];
            for (y : mapped) { if (c == 2) { retained.add(y); } }
            external length = retained.size();
            external elements = retained[0] * 10 + retained[1];
        }
    """) {
        shape(loops = 2, lists = 2, appends = 2)
        results("length" to 2, "elements" to 12)
    }

    @Test fun twoRuntimeEffectsKeepTheirOutputOrder() = compile("""
        func main() {
            external xs: list<int> = [1, 2];
            var result = xs.map {
                /say map
                it * 2
            }.filter {
                /say filter
                it > 0
            };
            external length = result.size();
        }
    """) {
        shape(loops = 2, lists = 2, appends = 2)
        assertEquals(listOf("map", "map", "filter", "filter"), results("length" to 2).messages)
    }

    @Test fun aSecondUseKeepsTheIntermediateList() = compile("""
        func main() {
            external xs: list<int> = [1, 2, 3];
            var m = xs.map { it * 2 };
            var s = m.fold(0) { a, b -> a + b };
            external result = m.size() + s;
        }
    """) {
        shape(loops = 2, lists = 1, appends = 1)
        results("result" to 15)
    }

    @Test fun aFoldSeedThatReadsTheProducersWritesStaysAfterProduction() = compile("""
        func main() {
            external xs: list<int> = [1, 2];
            var c = 0;
            var m: list<int> = [];
            for (x : xs) { c += 1; m.add(x); }
            external result = m.fold(c) { a, b -> a + b };
        }
    """) {
        shape(loops = 2, lists = 1, appends = 1)
        results("result" to 5)
    }

    @Test fun immutableListStagesFuse() = compile("""
        func main() {
            external xs: ImmutableList<int> = [1, 2, 3] as ImmutableList<int>;
            external result = xs.filter { it > 1 }.map { it * 3 }.fold(0) { a, b -> a + b };
        }
    """) {
        shape(loops = 1, lists = 0, appends = 0)
        results("result" to 15)
    }

    @Test fun listFusionCanBeDisabled() = compile(mapFold, OptimizationConfig(disabledPasses = setOf(PassIds.LIST_FUSION))) {
        shape(loops = 2, lists = 1, appends = 1)
        results("result" to 15)
    }

    private fun compile(source: String, config: OptimizationConfig = OptimizationConfig(), verify: Function.() -> Unit) {
        CompilationSession.runIsolated {
            Project.config = ProjectConfig(optimization = config)
            MCFPPStringTest.readFromString(source.trimIndent(), version = "26.3")
            assertEquals(0, Project.errorCount)
            FunctionInventory.all().single { it.namespaceID.toString() == "default.test:main" }.verify()
        }
    }

    private fun Function.shape(loops: Int, lists: Int, appends: Int): TypedIR {
        val ir = assertNotNull(optimizedIR)
        IRVerifier.verify(ir)
        val dump = IrTextDump.render(ir)
        val instructions = ir.blocks.flatMap { it.instructions }
        assertEquals(loops, ir.blocks.count { it.terminator is Terminator.PresenceBranch }, dump)
        assertEquals(appends, instructions.count { it is Instruction.ListMember && it.operation == ListOperation.APPEND }, dump)
        val constructed = instructions.count {
            when (it) {
                is Instruction.Construct -> it.sequence && it.parts.isEmpty()
                is Instruction.Write -> {
                    val value = (it.value as? ValueRef.Constant)?.value
                    val sequence = ((value as? CompilerValue.Typed)?.payload ?: value) as? CompilerValue.Sequence
                    sequence?.elements?.isEmpty() == true
                }
                else -> false
            }
        }
        assertEquals(lists, constructed, dump)
        return ir
    }

    private fun Function.execute(): ScoreCommandExecutor {
        val bodies = FunctionInventory.all().associate { it.namespaceID.toString() to it.commands.analyzeAll() } +
            Project.macroFunction.mapKeys { "mcfpp:dynamic/${it.key}" }.mapValues { it.value.lines() }
        return ScoreCommandExecutor(commands.analyzeAll(), bodies).also {
            assertEquals(0, it.stackDepth)
            assertTrue(it.failedScoreOperations.isEmpty(), it.failedScoreOperations.toString())
        }
    }

    private fun Function.results(vararg expected: Pair<String, Int>): ScoreCommandExecutor {
        val runtime = execute()
        for ((name, value) in expected) assertEquals(value, runtime.read(scope.getVar(name) as MCInt), name)
        return runtime
    }

    private val mapFold = """
        func main() {
            external xs: list<int> = [1, 2, 3];
            var transformed = xs.map { it * 2 + 1 };
            external result = transformed.fold(0) { a, b -> a + b };
        }
    """
}

object ListFusionMacro {
    @JvmStatic
    @MNIMacro(normalParams = ["list<int>"], returnType = "int")
    fun digits(context: MacroContext, source: Value<Any>): Expr<IntT> {
        val int = context.types().intType()
        return context.quote().expression(int) { code ->
            val output = code.local("output", int, code.intLiteral(0))
            code.forEachList(source.expr(), int) { loop, entry ->
                loop.assign(output, loop.add(loop.mul(output.load(), loop.intLiteral(10)), entry))
            }
            code.yield(output.load())
        }
    }
}
