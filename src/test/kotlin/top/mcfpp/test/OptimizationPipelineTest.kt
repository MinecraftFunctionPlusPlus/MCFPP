package top.mcfpp.test

import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.CompileSettings
import top.mcfpp.analysis.Instruction
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.io.FunctionInventory
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.optimization.*
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.ScoreCommandExecutor
import kotlin.test.*
import kotlin.test.Test

class OptimizationPipelineTest {
    @Test fun invalidForwardTargetsDoNotGenerateMacroBodiesInTheirCallers() {
        val previous = Project.config
        try {
            for (level in 0..2) {
                Project.config = ProjectConfig(optimization = OptimizationConfig(level))
                MCFPPStringTest.readFromString("""
                    func main(){ edit(0); }
                    func edit(index: int){ var values = [2]; values.insert(index,3); }
                """.trimIndent(), version = "1.20.1")
                assertTrue(Project.errorCount > 0)
                assertTrue(Project.macroFunction.isEmpty())
            }
        } finally { Project.config = previous }
    }

    @Test fun dumpNamesPassesFunctionsAndTheSelectedCallingConvention() {
        val previous = Project.config
        val output = java.nio.file.Files.createTempDirectory("mcfpp-optimization-dump-")
        try {
            Project.config = ProjectConfig(irOutputPath = output)
            MCFPPStringTest.readFromString("func increment(value:int):int{return value+1;}\nfunc main(){external result=increment(4);}", version = "26.3")
            assertEquals(0, Project.errorCount)
            val dump = java.nio.file.Files.readString(output.resolve("02-optimized.ir"))
            assertTrue(dump.contains("pass automatic-inlining"))
            assertTrue(dump.contains("default.test:increment_int"))
            assertTrue(dump.contains("calling-convention score-registers"))
            assertTrue(dump.contains("estimated="))
        } finally {
            Project.config = previous
            java.nio.file.Files.deleteIfExists(output.resolve("02-optimized.ir"))
            java.nio.file.Files.deleteIfExists(output)
        }
    }

    private fun compile(source: String, level: Int, disabled: Set<String> = emptySet()): Pair<Function, ScoreCommandExecutor> {
        Project.config = ProjectConfig(optimization = OptimizationConfig(level, disabled))
        CompileSettings.foldIRConstants = true
        MCFPPStringTest.readFromString(source.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
        val machine = ScoreCommandExecutor(main.commands.analyzeAll(), FunctionInventory.all().associate {
            it.namespaceID.toString() to it.commands.analyzeAll()
        })
        assertEquals(0, machine.stackDepth)
        return main to machine
    }

    @Test fun scalarCallsBecomeStacklessAndInlineAcrossLevels() {
        val previous = Project.config
        try {
            val counts = mutableListOf<Int>()
            for (level in 0..2) {
                val (main, machine) = compile("""
                    func increment(value: int): int { return value + 1; }
                    func wrapper(value: int): int { return increment(value); }
                    func main(){ external result = wrapper(4); }
                """, level)
                assertEquals(5, machine.read(main.scope.getVar("result") as MCInt))
                counts.add(machine.executedCommands)
                println("optimization scalar O$level: executed=${machine.executedCommands}, stack=${machine.stackOperations}, generated=${main.commands.size}")
                if (level > 0) assertEquals(0, machine.stackOperations)
                if (level == 2) {
                    assertFalse(main.commands.any { it.toString().contains("function default.test:wrapper") })
                    assertEquals(1, machine.executedCommands, "An inlined constant call chain should only publish its result")
                }
            }
            assertTrue(counts[1] < counts[0], "$counts")
            assertTrue(counts[2] < counts[1], "$counts")
        } finally { Project.config = previous }
    }

    @Test fun recursiveCallsAndEarlierResultsRemainIndependent() {
        val previous = Project.config
        try {
            for (level in 0..2) {
                val (main, machine) = compile("""
                    func sum(value: int): int {
                        if(value <= 0){ return 0; }
                        return value + sum(value - 1)
                    }
                    func add(a: int, b: int): int { return a + b; }
                    func main(){
                        external first = 3; external second = 4;
                        external result = add(sum(first), sum(second));
                    }
                """, level)
                assertEquals(16, machine.read(main.scope.getVar("result") as MCInt))
                val sum = FunctionInventory.all().single { it.identifier == "sum" }
                assertEquals(level > 0, sum.optimizedScalar)
                if (level > 0) {
                    val source = (sum.scope.getVar("value") as MCInt).name
                    val result = OptimizationPipeline.scoreName(sum, "${'$'}return")
                    val commands = FunctionInventory.all().flatMap { it.commands.analyzeAll() }
                    assertContains(commands, "scoreboard players operation $result mcfpp_default += $source mcfpp_default")
                    assertContains(commands, "scoreboard players remove $source mcfpp_default 1")
                }
            }
        } finally { Project.config = previous }
    }

    @Test fun recursiveSubtractionKeepsTheOperandsInSourceOrder() {
        val previous = Project.config
        try {
            val (main, machine) = compile("""
                func difference(value: int): int {
                    if (value <= 0) { return 5; }
                    return value - difference(value - 1);
                }
                func main() { external depth = 4; external result = difference(depth); }
            """, 2)
            assertEquals(7, machine.read(main.scope.getVar("result") as MCInt))
        } finally { Project.config = previous }
    }

    @Test fun immediateScalarArgumentsReadRegistersBeforeAnyParameterChanges() {
        val previous = Project.config
        try {
            val (main, machine) = compile("""
                func previousDepth(depth: int, previous: int): int {
                    if (depth <= 0) { return previous; }
                    return previousDepth(depth - 1, depth);
                }
                func passRight(first: int, second: int): int {
                    if (first <= 0) { return second; }
                    return passRight(0, first + 7);
                }
                func main() {
                    external depth = 3;
                    external previous = previousDepth(depth, 42);
                    external shifted = passRight(depth, 42);
                }
            """, 2)
            assertEquals(1, machine.read(main.scope.getVar("previous") as MCInt))
            assertEquals(10, machine.read(main.scope.getVar("shifted") as MCInt))
        } finally { Project.config = previous }
    }

    @Test fun mutualScalarRecursionPreservesLiveParametersAndResults() {
        val previous = Project.config
        try {
            val (main, machine) = compile("""
                func left(depth: int, first: int, second: int): int {
                    if (depth <= 0) { return first * 100 + second; }
                    var before = first * 10 + second;
                    return before + right(depth - 1, second, first) + first;
                }
                func right(depth: int, first: int, second: int): int {
                    if (depth <= 0) { return first * 100 + second; }
                    var before = first * 10 + second;
                    return before + left(depth - 1, second, first) + second;
                }
                func main() { external depth = 4; external result = left(depth, 2, 7); }
            """, 2)
            assertEquals(413, machine.read(main.scope.getVar("result") as MCInt))
            val recursive = FunctionInventory.all().filter { it.identifier in setOf("left", "right") }
            assertEquals(2, recursive.count { it.optimizedScalar })
            assertTrue(machine.stackOperations > 0)
        } finally { Project.config = previous }
    }

    @Test fun scalarRecursionWithoutLiveRegistersNeedsNoSpillFrame() {
        val previous = Project.config
        try {
            val (main, machine) = compile("""
                func swap(depth: int, first: int, second: int): int {
                    if (depth <= 0) { return first * 100 + second; }
                    return swap(depth - 1, second, first);
                }
                func main() { external depth = 3; external result = swap(depth, 2, 7); }
            """, 2)
            assertEquals(702, machine.read(main.scope.getVar("result") as MCInt))
            assertEquals(0, machine.stackOperations)
        } finally { Project.config = previous }
    }

    @Test fun disablingInliningKeepsTheCallAndOtherOptimizations() {
        val previous = Project.config
        try {
            val (main, machine) = compile("""
                func add(a: int, b: int): int { return a + b; }
                func main(){ external result = add(3, 4); }
            """, 2, setOf(PassIds.INLINE))
            assertEquals(7, machine.read(main.scope.getVar("result") as MCInt))
            assertEquals(0, machine.stackOperations)
            assertTrue(main.commands.any { it.toString().contains("function default.test:add") })
        } finally { Project.config = previous }
    }

    @Test fun closedScalarCallsFoldLoopsAndRecursionWithRuntimeArithmetic() {
        val previous = Project.config
        try {
            val (main, machine) = compile("""
                func total(limit: int): int {
                    var sum = 0;
                    for (value : 1 .. limit) { sum += value; }
                    return sum;
                }
                func factorial(value: int): int {
                    if (value <= 1) { return 1; }
                    return value * factorial(value - 1);
                }
                func quotient(a: int, b: int): int { return a / b; }
                func report(value: int): int {
                    /say observed
                    return value;
                }
                func main() {
                    external result = report(total(5) + factorial(5) + quotient(-7, 3));
                }
            """, 2)
            assertEquals(132, machine.read(main.scope.getVar("result") as MCInt))
            assertEquals(listOf("observed"), machine.messages)
            assertFalse(main.commands.any { ":total_int" in it.toString() || ":factorial_int" in it.toString() })
        } finally { Project.config = previous }
    }

    @Test fun knownCallsFallBackForLongRunningOrOverriddenBodies() {
        val previous = Project.config
        try {
            for ((input, overrides) in listOf(1000000 to emptyList(), 5 to listOf("default.test/function/count_int.mcfunction"))) {
                Project.config = ProjectConfig(optimization = OptimizationConfig(2), resourceOverrides = overrides)
                MCFPPStringTest.readFromString("""
                    func count(limit: int): int {
                        if (limit < 0) { return count(0); }
                        var value = 0;
                        while (value < limit) { value += 1; }
                        return value;
                    }
                    func main() { external result = count($input); }
                """.trimIndent(), version = "26.3")
                assertEquals(0, Project.errorCount)
                val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
                assertTrue(main.commands.any { "function default.test:count_int" in it.toString() }, main.commands.toString())
            }
        } finally { Project.config = previous }
    }

    @Test fun constantEvaluationKeepsFloatCallsWithNonFiniteIntermediates() {
        val previous = Project.config
        try {
            Project.config = ProjectConfig(optimization = OptimizationConfig(2))
            MCFPPStringTest.readFromString("""
                func calculate(value: float): float {
                    if (value < 0.0) { return calculate(1.0); }
                    return (value / 0.0) + 1.0;
                }
                func main() { external result = calculate(1.0); }
            """.trimIndent(), version = "26.3")
            assertEquals(0, Project.errorCount)
            val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
            assertTrue(main.commands.any { "function default.test:calculate_float" in it.toString() }, main.commands.toString())
        } finally { Project.config = previous }
    }

    @Test fun commandCostsIncludeNbtKindsAndMacroFunctionSurcharge() {
        val estimator = MinecraftCostEstimator(CommandCostModel())
        assertEquals(1.0, estimator.cost(MinecraftLowering.lower("scoreboard players set x values 2")))
        assertEquals(10.0, estimator.cost(MinecraftLowering.lower("data get storage test:values x")))
        assertEquals(60.0, estimator.cost(MinecraftLowering.lower("data get entity @e[limit=1] Health")))
        assertEquals(150.0, estimator.cost(MinecraftLowering.lower("data get entity @p Health")))
        assertEquals(1.0, estimator.cost(MinecraftLowering.lower("execute if entity @p run say hello")))
        assertEquals(150.0, estimator.cost(MinecraftLowering.lower("execute store result entity @p Health float 1 run scoreboard players get health values")))
        val ordinary = MinecraftLowering.lower("say hello")
        val macro = MinecraftLowering.lower("\$say \$(message)")
        assertEquals(estimator.cost(macro) + 2.0, estimator.cost(listOf(ordinary, macro)))
        val typed = top.mcfpp.analysis.TypedIR(0, listOf(top.mcfpp.analysis.BasicBlock(0,
            listOf(top.mcfpp.analysis.Instruction.RawCommand("say hello"),
                top.mcfpp.analysis.Instruction.RawCommand("\$say \$(message)")),
            top.mcfpp.analysis.Terminator.Return(null))))
        val inlineEstimator = TypedMinecraftCost(emptyMap())
        assertEquals(estimator.cost(listOf(ordinary, macro)), inlineEstimator.cost(typed, estimator.model))
        assertEquals(7.0, inlineEstimator.cost(typed, CommandCostModel(macroFunctionCommand = 7.0)) -
            inlineEstimator.cost(typed, CommandCostModel(macroFunctionCommand = 0.0)), 0.000001)
        assertFailsWith<IllegalArgumentException> { OptimizationConfig(level = 3) }
        assertFailsWith<IllegalArgumentException> { OptimizationConfig(disabledPasses = setOf("typo")) }
        assertEquals(emptyList(), MinecraftFramePlanning.run(listOf(MinecraftInstruction.Frame(true), MinecraftInstruction.Frame(false))))
        val observesFrame = listOf(MinecraftInstruction.Frame(true), MinecraftLowering.lower("data get storage mcfpp:system stack_frame[0].x"), MinecraftInstruction.Frame(false))
        assertEquals(observesFrame, MinecraftFramePlanning.run(observesFrame))
    }

    @Test fun literalOutputDiscardsUnreadFrameButNbtTextKeepsIt() {
        val literal = """tellraw @a [{text:"2.5",color:"gold"},{text:"f",color:"red"}]"""
        val dynamic = """tellraw @a {text:"",extra:[{nbt:"stack_frame[0].value",storage:"mcfpp:system"}]}"""
        fun frame(command: String) = listOf(
            "data modify storage mcfpp:system stack_frame prepend value {}",
            "data modify storage mcfpp:system stack_frame[0].value set value 2.5f",
            command,
            "data remove storage mcfpp:system stack_frame[0]",
        ).map(MinecraftLowering::lower)

        assertEquals(listOf(MinecraftLowering.lower(literal)), MinecraftFramePlanning.run(frame(literal), true))
        assertEquals(frame(literal), MinecraftFramePlanning.run(frame(literal)))
        assertEquals(frame(dynamic), MinecraftFramePlanning.run(frame(dynamic), true))
    }

    @Test fun frameDiscardsStoredTextOnlyWhenEveryReadCanBeRewritten() {
        val label = """[{type:"text",text:"ready",color:"gold",bold:1b,hover_event:{action:"show_text",value:"hint"}}]"""
        val output = """tellraw @a {"type":"nbt","storage":"mcfpp:system","nbt":"stack_frame[0].label","interpret":true}"""
        val condition = "execute if score #points example matches 25 run say ready"
        fun plan(value: String, read: String = output): List<MinecraftInstruction> = listOf(
            "data modify storage mcfpp:system stack_frame prepend value {}",
            "data modify storage mcfpp:system stack_frame[0].label set value $value",
            read,
            condition,
            "data remove storage mcfpp:system stack_frame[0]",
        ).map(MinecraftLowering::lower)

        val content = plan(label)
        assertEquals(
            listOf("tellraw @a $label", condition).map(MinecraftLowering::lower),
            MinecraftFramePlanning.run(content, removeLocalWrites = true, inlineStoredText = true),
        )
        assertEquals(content, MinecraftFramePlanning.run(content, removeLocalWrites = true))
        val observesStorage = plan(label, "execute if data storage mcfpp:system {stack_frame:[]} run say empty")
        assertEquals(observesStorage, MinecraftFramePlanning.run(observesStorage, true, true))
        val nested = plan("""[{text:"",extra:[{type:"nbt",nbt:"stack_frame[0].label",storage:"mcfpp:system"}]}]""")
        assertEquals(nested, MinecraftFramePlanning.run(nested, true, true))
    }

    @Test fun foldsKnownTemplateReadsAndKeepsGettersAndMutationsAtRuntime() {
        MCFPPStringTest.readFromString("""
            data Sample {
                var amount: int
                var watched: int {
                    get {
                        /scoreboard players add visits mcfpp_default 1
                        return field + 1;
                    };
                    set { field = value; }
                }
                func scaled(scale: int): int { return this.amount * scale; }
                func readWatched(): int { return this.watched; }
                func increment(): int { this.amount += 1; return this.amount; }
            }
            func reward(input: Sample): int { return input.scaled(2); }
            func main() {
                var item: Sample = {amount:15,watched:7};
                print(reward(item));
                print(item.scaled(3));
                print(item.readWatched());
                print(item.increment());
                print(item.scaled(4));
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
        val commands = main.commands.analyzeAll()
        assertContains(commands, "tellraw @a \"30\"")
        assertContains(commands, "tellraw @a \"45\"")
        assertFalse(commands.any { it.startsWith("function default.test:reward_") }, commands.toString())
        assertTrue(commands.any { it.startsWith("function default.test:sample/read_watched") }, commands.toString())
        assertTrue(commands.any { it.startsWith("function default.test:sample/increment") }, commands.toString())
        assertTrue(commands.any { it.startsWith("function default.test:sample/scaled") }, commands.toString())
    }

    @Test fun foldsClosedFactoriesAndOptionalFieldsWhileKeepingEffectfulFactories() {
        MCFPPStringTest.readFromString("""
            data Named { var name: string }
            data Sample: Named {
                var amount: int?
                new(name: string, amount: int) { return {name, amount}; }
                new(name: string) {
                    /scoreboard players add visits mcfpp_default 1
                    return {name};
                }
            }
            func label(input: {name: string}): string { return input.name; }
            func amountOrDefault(input: Sample): int { return input.amount ?: 7; }
            func main() {
                var item = Sample.new("kept", 0);
                var missing: Sample = {name:"missing"};
                print(label(item));
                print(amountOrDefault(item));
                print(amountOrDefault(missing));
                external runtimeValue = amountOrDefault(Sample.new("runtime"));
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        val optionalRead = requireNotNull(functions.getValue("amountOrDefault").single().typedIR)
        assertTrue(optionalRead.blocks.any { block -> block.instructions.any { it is Instruction.Elvis } })
        val main = functions.getValue("main").single()
        val commands = main.commands.analyzeAll()
        for (text in listOf("kept", "0", "7"))
            assertContains(commands, "tellraw @a \"$text\"")
        assertFalse(commands.any { it.startsWith("function default.test:label_") }, commands.toString())
        assertFalse(commands.any { it == "function default.test:sample/new_string_int" }, commands.toString())
        assertTrue(commands.any { it == "function default.test:sample/new_string" }, commands.toString())
        val machine = ScoreCommandExecutor(commands, FunctionInventory.all().associate {
            it.namespaceID.toString() to it.commands.analyzeAll()
        }, initialScores = mapOf("visits mcfpp_default" to 0))
        assertEquals(7, machine.read(main.scope.getVar("runtimeValue") as MCInt))
        assertEquals(1, machine.values["visits mcfpp_default"])
    }

    @Test fun unrelatedScoreboardWritesKeepKnownInterpolationValues() {
        MCFPPStringTest.readFromString("""
            func main() {
                var points = 25;
                /scoreboard objectives add showcase dummy
                /scoreboard players set #points showcase ${'$'}{points}
                /scoreboard players set #again showcase ${'$'}{points}
                print(points);
            }
            func updated() {
                var points = 25;
                /scoreboard objectives add showcase dummy
                /data modify storage mcfpp:system stack_frame[0].points set value 26
                /scoreboard players set #points showcase ${'$'}{points}
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        assertEquals(listOf("scoreboard objectives add showcase dummy", "scoreboard players set #points showcase 25",
            "scoreboard players set #again showcase 25", "tellraw @a \"25\""),
            functions.getValue("main").single().commands.analyzeAll().filterNot { it.startsWith('#') })
        val updated = functions.getValue("updated").single()
        assertNotNull(functions.getValue("main").single().typedIR)
        assertNotNull(updated.typedIR)
        assertTrue(updated.commands.analyzeAll().any { "function mcfpp:dynamic/" in it })
        assertEquals(26, top.mcfpp.test.util.executePublishedFunctions(updated).values["#points showcase"])
    }

    @Test fun disablingConstantPropagationKeepsInliningAndRuntimeArithmetic() {
        val previous = Project.config
        try {
            val (main, machine) = compile("""
                func add(a: int, b: int): int { return a + b; }
                func main(){ external result = add(3, 4); }
            """, 2, setOf(PassIds.CONSTANTS))
            assertEquals(7, machine.read(main.scope.getVar("result") as MCInt))
            assertFalse(main.commands.any { it.toString().contains("function default.test:add") })
            assertTrue(main.optimizedIR!!.blocks.any { block ->
                block.instructions.any { it is top.mcfpp.analysis.Instruction.Binary }
            })
            assertTrue(machine.executedCommands > 1)
        } finally { Project.config = previous }
    }

    @Test fun repeatedExpressionsAndWritesPreserveSnapshotsAndEffectOrder() {
        val previous = Project.config
        try {
            for (level in 0..2) {
                val (main, machine) = compile("""
                    func main(){
                    external input = 3
                    var first = (input + 2) * (input + 2)
                    input = 7
                    var second = input + 0
                    /say first
                    external result = first + second
                    /say second
                    }
                """, level)
                assertEquals(32, machine.read(main.scope.getVar("result") as MCInt))
                assertEquals(listOf("first", "second"), machine.messages)
                if (level > 0) assertTrue(main.optimizedIR!!.blocks.sumOf { block ->
                    block.instructions.count { it is top.mcfpp.analysis.Instruction.Binary && it.operation == "+" }
                } < main.typedIR!!.blocks.sumOf { block ->
                    block.instructions.count { it is top.mcfpp.analysis.Instruction.Binary && it.operation == "+" }
                })
            }
        } finally { Project.config = previous }
    }

    @Test fun multipleReturnsAndLoopCallsPreserveEarlierExpressionValues() {
        val previous = Project.config
        try {
            for (level in 0..2) {
                val (main, machine) = compile("""
                    func choose(value: int): int {
                        if(value > 2){ return value + 2; }
                        return value + 1
                    }
                    func main(){
                        external input = 2
                        var total = 0
                        var i = 0
                        while(i < 4){ total += choose(i); i += 1; }
                        external result = input + choose(input) + total
                    }
                """, level)
                assertEquals(16, machine.read(main.scope.getVar("result") as MCInt))
            }
        } finally { Project.config = previous }
    }

    @Test fun nbtParametersAndReturnsUseIndependentValuesAcrossCalls() {
        val previous = Project.config
        try {
            for (level in 0..2) {
                val (main, machine) = compile("""
                    func identity(value: any): any { return value; }
                    func main(){
                        var original: any = 3
                        var first = identity(original)
                        original = 8
                        var second = identity(original)
                        external result = (first as int) + (second as int)
                    }
                """, level)
                assertEquals(11, machine.read(main.scope.getVar("result") as MCInt))
                if (level > 0) assertEquals(0, machine.stackOperations)
                if (level == 2) assertFalse(main.commands.any { it.toString().contains("function default.test:identity") })
            }
        } finally { Project.config = previous }
    }

    @Test fun inlineFunctionsWithKnownEffectsRunTheirBodiesAndArgumentsOnceInOrder() {
        val previous = Project.config
        try {
            for (level in 0..2) {
                val (main, machine) = compile("""
                    func first(value: int): int {
                        /say first
                        return value + 1;
                    }
                    func second(value: int): int {
                        /say second
                        return value + 2;
                    }
                    func main(){ external result = first(3) + second(4); }
                """, level)
                assertEquals(10, machine.read(main.scope.getVar("result") as MCInt))
                assertEquals(listOf("first", "second"), machine.messages)
                if (level == 2) assertFalse(main.commands.any { it.toString().contains("function default.test:first") })
            }
        } finally { Project.config = previous }
    }

    @Test fun overloadedFunctionsHaveIndependentRegisters() {
        val previous = Project.config
        try {
            for (level in 0..2) {
                val (main, machine) = compile("""
                    func calc(flag: bool): int { external result = 8; return result; }
                    func calc(value: int): int {
                        external result = value + 1
                        var more = calc(true)
                        return result + more
                    }
                    func main(){ external result = calc(2); }
                """, level)
                assertEquals(11, machine.read(main.scope.getVar("result") as MCInt))
                if (level > 0) assertEquals(0, machine.stackOperations)
            }
        } finally { Project.config = previous }
    }

    @Test fun constantInlineBranchesKeepOnlyTheSelectedEffectsAndFinalValue() {
        val previous = Project.config
        try {
            for (level in 0..2) {
                val (main, machine) = compile("""
                    func choose(value: int): int {
                        if(value > 3){
                            /say high
                            return (value + 2) * 2
                        }
                        /say low
                        return value + 1
                    }
                    func main(){ external result = choose(4) + choose(1); }
                """, level)
                assertEquals(14, machine.read(main.scope.getVar("result") as MCInt))
                assertEquals(listOf("high", "low"), machine.messages)
                if (level == 2) assertEquals(3, machine.executedCommands)
            }
        } finally { Project.config = previous }
    }

    @Test fun runtimeInlineArgumentsKeepRuntimeReadsAndCombineIntegerOffsets() {
        val previous = Project.config
        try {
            for (level in 0..2) {
                val (main, machine) = compile("""
                    func adjust(value: int): int { var copy = value; return ((copy + 2) + 3) * 1 + 0; }
                    func main(){ external input = 4; external result = adjust(input); }
                """, level)
                assertEquals(9, machine.read(main.scope.getVar("result") as MCInt))
                if (level == 2) {
                    assertEquals(3, machine.executedCommands)
                    assertTrue(main.commands.any { it.toString().startsWith("scoreboard players add ") && it.toString().endsWith(" 5") })
                }
            }
        } finally { Project.config = previous }
    }

    @Test fun coalescedDestinationsDoNotOverwriteEarlierOperandsOrComparisons() {
        val previous = Project.config
        try {
            for (level in 0..2) {
                val (main, machine) = compile("""
                    func main(){
                        external x = 3
                        external y = 7
                        y = x + y
                        x = y - x
                        external flag = true
                        flag = flag == false
                        external result = x * 100 + y * 10
                        if(flag){ result += 1; }
                    }
                """, level)
                assertEquals(800, machine.read(main.scope.getVar("result") as MCInt))
                assertEquals(7, machine.read(main.scope.getVar("x") as MCInt))
                assertEquals(10, machine.read(main.scope.getVar("y") as MCInt))
            }
        } finally { Project.config = previous }
    }

    @Test fun comparisonsUsedOnlyForBranchingBecomeDirectScoreConditions() {
        val previous = Project.config
        try {
            val (main, machine) = compile("""
                func main() {
                    external 一 = 2
                    external upperBound = 4
                    external result = 0
                    if (一 <= upperBound) { result += 1; }
                    if (upperBound <= 一) { result += 10; }
                    if (一 != upperBound) { result += 2; }
                    external saved = 一 == upperBound
                    if (saved) { result += 100; }
                }
            """, 1)
            val lower = (main.scope.getVar("一") as MCInt).name
            val upper = (main.scope.getVar("upperBound") as MCInt).name
            assertTrue(lower.startsWith("main.一."))
            assertTrue(upper.startsWith("main.upperBound."))
            val commands = FunctionInventory.all().flatMap { it.commands.analyzeAll() }
            assertTrue(commands.any { it.startsWith("execute if score $lower mcfpp_default <= $upper mcfpp_default run return run function ") })
            assertTrue(commands.any { it.startsWith("execute unless score $lower mcfpp_default = $upper mcfpp_default run return run function ") })
            val saved = main.scope.getVar("saved") as ScoreBool
            assertEquals(0, machine.read(saved))
            assertEquals(3, machine.read(main.scope.getVar("result") as MCInt))
        } finally { Project.config = previous }
    }

    @Test fun inPlaceIntegerOffsetsNeedOnlyOneArithmeticCommand() {
        val previous = Project.config
        try {
            for (level in 0..2) {
                val (main, machine) = compile("""
                    func main(){ external result = 4; result = ((result + 2) + 3) * 1 + 0; }
                """, level)
                assertEquals(9, machine.read(main.scope.getVar("result") as MCInt))
                if (level > 0) assertEquals(2, machine.executedCommands)
            }
        } finally { Project.config = previous }
    }

    @Test fun integerConditionsUseScoreRangesForLiteralsOnEitherSide() {
        val previous = Project.config
        try {
            val (main, machine) = compile("""
                func main() {
                    external value = 4
                    external result = 0
                    if (value < 5) { result += 1; }
                    if (3 < value) { result += 2; }
                    if (4 != value) { result += 10; }
                    if (value <= 2147483647) { result += 4; }
                    if (value > 2147483647) { result += 10; }
                }
            """, 1)
            val holder = (main.scope.getVar("value") as MCInt).name
            val commands = FunctionInventory.all().flatMap { it.commands.analyzeAll() }
            for (match in listOf("if|..4", "if|4..", "unless|4", "if|..2147483647")) {
                val (test, range) = match.split('|')
                assertTrue(commands.any { it.startsWith("execute $test score $holder mcfpp_default matches $range run ") })
            }
            assertEquals(7, machine.read(main.scope.getVar("result") as MCInt))
        } finally { Project.config = previous }
    }

    @Test fun absorbingArithmeticRetainsArgumentEffectsAndEarlierValueSnapshots() {
        val previous = Project.config
        try {
            for (level in 0..2) {
                val (main, machine) = compile("""
                    func effect(value: int): int {
                        /say evaluated
                        return value + 2
                    }
                    func main(){
                        external input = 4
                        var captured = input + 2
                        input = 9
                        external result = effect(3) * 0 + captured * 1 + (input - input)
                    }
                """, level)
                assertEquals(6, machine.read(main.scope.getVar("result") as MCInt))
                assertEquals(listOf("evaluated"), machine.messages)
            }
        } finally { Project.config = previous }
    }
}
