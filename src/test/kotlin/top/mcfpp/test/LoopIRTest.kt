package top.mcfpp.test

import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.analysis.Terminator
import top.mcfpp.core.lang.MCInt
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.ScoreCommandExecutor
import kotlin.test.*
import kotlin.test.Test

class LoopIRTest {
    private fun compile(source: String, version: String = "26.3"): Function {
        MCFPPStringTest.readFromString(source.trimIndent(), version = version)
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        functions.values.flatten().filter { it.ast != null }.forEach { assertNotNull(it.typedIR, "IR missing for ${it.identifier}") }
        return functions.getValue("main").single()
    }
    private fun execute(main: Function) = ScoreCommandExecutor(main.commands.analyzeAll(),
        GlobalScope.localNamespaces.values.flatMap { it.scope.functions.values.flatten() }
            .associate { it.namespaceID.toString() to it.commands.analyzeAll() } +
            Project.macroFunction.mapKeys { "mcfpp:dynamic/${it.key}" }.mapValues { listOf(it.value) }).also {
        assertEquals(0, it.stackDepth)
        assertTrue(it.branchGuards.isEmpty())
    }
    private fun modes(action: () -> Unit) {
        val original = CompileSettings.foldIRConstants
        try { for (enabled in listOf(true, false)) { CompileSettings.foldIRConstants = enabled; action() } }
        finally { CompileSettings.foldIRConstants = original }
    }

    @Test fun doWhileTestsAfterTheBodyAndContinueRunsTheCondition() = modes {
        for (version in listOf("26.3", "1.20.2", "1.20.1")) {
            val main = compile("""
                func main(){
                    var count = 0
                    var sum = 0
                    do { count += 1; sum += 10; if(count == 2){ continue; }; sum += 1; } while(count < 3)
                    var value: any = true
                    do { value = 2; } while(false)
                    external result = sum*100 + count*10 + value
                }
            """, version)
            assertEquals(3232, execute(main).read(main.scope.getVar("result") as MCInt))
        }
    }

    @Test fun nestedRangeLoopsHaveIndependentScopesBreakAndContinueTargets() = modes {
        val main = compile("""
            func main(){
                var sum = 0
                for(index : 1 .. 3){
                    if(index == 2){ continue; }
                    for(index : 1 .. 4){
                        if(index == 3){ break; }
                        sum += index
                    }
                    sum += index*10
                }
                external result = sum
            }
        """, "1.20.1")
        assertEquals(46, execute(main).read(main.scope.getVar("result") as MCInt))
    }

    @Test fun integerBoundariesDoNotRoundOrOverflowAndUnknownEmptyRangesSkip() = modes {
        val main = compile("""
            func count(first: int, last: int): int {
                var result = 0
                for(value : first .. last){ result += 1; }
                return result
            }
            func main(){
                var sum = 0
                for(value : 2147483646 .. 2147483647){ sum += 1; }
                var minimum = 0
                minimum -= 2147483647
                minimum -= 1
                var next = minimum + 1
                for(value : minimum .. next){ sum += 1; }
                external result = sum*100 + count(5,4)*10 + count(2147483647,2147483647)
            }
        """, "1.20.2")
        assertEquals(401, execute(main).read(main.scope.getVar("result") as MCInt))
    }

    @Test fun returnAndRecursiveCallsPreserveLoopFrames() = modes {
        val main = compile("""
            func recurse(value: int): int {
                if(value == 0){ return 0; }
                for(index : value .. value){ return index + recurse(value-1); }
                return 99
            }
            func first(): int { do { return 7; } while(true); }
            func main(){ external depth = 4; external result = recurse(depth)*10 + first(); }
        """)
        assertEquals(107, execute(main).read(main.scope.getVar("result") as MCInt))
    }

    @Test fun rangeBodySharesTheIndexScoreWhileOverwrittenOperandsKeepTheirSnapshot() {
        val main = compile("""
            func sumTo(limit: int): int {
                var total = 0
                for (value : 1 .. limit) { total += value }
                return total
            }
            func preserve(value: int, next: int): int {
                var saved = value
                var first = saved + 1
                value = next
                return first + saved + value
            }
            func main() {
                external sum = sumTo(5)
                external preserved = preserve(7, 3)
            }
        """)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions.values.flatten()
        val body = functions.map { it.commands.analyzeAll() }.single { commands ->
            commands.any { " += sumTo.value_index." in it }
        }
        assertTrue(body.any { it.startsWith("execute if score sumTo.value_index.") }, body.toString())
        val machine = execute(main)
        assertEquals(15, machine.read(main.scope.getVar("sum") as MCInt))
        assertEquals(18, machine.read(main.scope.getVar("preserved") as MCInt))
    }

    @Test fun savesOnlyLoopSignalsThatCanReachTheCaller() {
        MCFPPStringTest.readFromString("""
            func skipSecond(values: list<int>): int {
                var sum = 0
                for (value : values) {
                    if (value == 2) { continue; }
                    sum += value
                }
                return sum
            }
            func stopWithCommand(values: list<int>): int {
                var sum = 0
                for (value : values) {
                    /execute if score run mcfpp_default matches 1 run return 0
                    sum += value
                }
                return sum
            }
            func returnSecond(values: list<int>): int {
                for (value : values) {
                    if (value == 2) { return value + 10; }
                }
                return 99
            }
            func main() {
                external normal = skipSecond([1, 2, 3, 4])
                /scoreboard players set run mcfpp_default 1
                external stopped = stopWithCommand([1, 2, 3, 4])
                external early = returnSecond([1, 2, 3, 4])
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val helpers = GlobalScope.localNamespaces.getValue("default.test").scope.functions.values.flatten()
        val stop = assertNotNull(helpers.single { it.identifier == "stopWithCommand" }.typedIR)
        val condition = stop.blocks.map { it.terminator }.filterIsInstance<Terminator.ScoreBranch>().single()
        assertEquals("if score run mcfpp_default matches 1", condition.clause)
        for (name in listOf("skipSecond", "returnSecond"))
            assertNotNull(helpers.single { it.identifier == name }.typedIR)
        val commands = helpers.flatMap { it.commands.analyzeAll() }
        assertTrue(commands.any { it.startsWith("execute if score run mcfpp_default matches 1 run return run function") })
        assertTrue(commands.none { "matches 0 run return 0" in it || "matches 2 run return 2" in it })
        val main = helpers.single { it.identifier == "main" }
        val machine = execute(main)
        assertEquals(8, machine.read(main.scope.getVar("normal") as MCInt))
        assertEquals(0, machine.read(main.scope.getVar("stopped") as MCInt))
        assertEquals(12, machine.read(main.scope.getVar("early") as MCInt))
    }

    @Test fun straightLineIterationsRunInTheLoopHeader() {
        MCFPPStringTest.readFromString("""
            func total(values: list<int>): int {
                var sum = 0
                for (value : values) { sum += value }
                return sum
            }
            func main() { external result = total([1, 2, 3]) }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions.values.flatten()
        val total = functions.single { it.identifier == "total" }
        val headerFunction = functions.single { function ->
            function.parent.singleOrNull() === total && function.commands.analyzeAll().any {
                it.startsWith("execute unless data") && "[0] run return run function " in it
            }
        }
        val header = headerFunction.commands.analyzeAll()
        assertTrue(header.any { it.startsWith("data remove storage") && it.endsWith("[0]") }, header.toString())
        assertTrue(header.any { " += " in it }, header.toString())
        assertTrue(header.last() == "return run function ${headerFunction.namespaceID}", header.toString())
        val main = functions.single { it.identifier == "main" }
        assertEquals(6, execute(main).read(main.scope.getVar("result") as MCInt))
    }

    @Test fun loopBackedgesAndInvalidRangeBoundsAreChecked() {
        for (source in listOf(
            "func main(){ var value: any = 1; var count = 0; do { var bad = value + 1; value = true; count += 1; } while(count < 2); }",
            "func main(){ for(value : 3 .. 1){ }; }",
            "func main(){ for(value : 1 ..){ }; }",
            "func main(){ for(value : true .. 3){ }; }",
            "func bad(first: any){ for(value : first .. 3){ }; }\nfunc main(){ bad(1); }",
            "func main(){ for(value : 1 .. 2){ }; external outside = value; }")) {
            MCFPPStringTest.readFromString(source, version = "26.3")
            assertTrue(Project.errorCount > 0, source)
        }
    }
}
