package top.mcfpp.test

import top.mcfpp.Project
import top.mcfpp.analysis.Instruction
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.io.FunctionInventory
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.reference.exportedReferenceMacros
import top.mcfpp.test.util.ContextCommandExecutor
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.ScoreCommandExecutor
import top.mcfpp.test.util.executePublishedFunctions
import top.mcfpp.test.util.exportDatapackFunctions
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PrimitiveIRTest {
    @Test fun synchronousReferenceCallbackReadsAnOwnedScalarCapture() {
        MCFPPStringTest.readFromString("""
            import mcfpp.lang:*
            func probe(address: NBTRef<int>, addend: int): bool {
                var bonus = addend + 1
                return address.tryRead { value ->
                    var total = value + bonus
                    /scoreboard players set #captured reference ${'$'}{total}
                }
            }
            func main() {
                /scoreboard objectives add reference dummy
                /data modify storage fixture:reference value set value 8
                var address = nbtStorageRef<int>("fixture:reference", "value")
                if (probe(address, 4)) {
                    /scoreboard players set #present reference 1
                }
                /data remove storage fixture:reference value
                if (!probe(address, 100)) {
                    /scoreboard players set #absent reference 1
                }
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        val ir = assertNotNull(functions.getValue("probe").single().typedIR)
        assertEquals(1, ir.blocks.flatMap { it.instructions }
            .filterIsInstance<Instruction.ReferenceRead>().single().captures.size)
        val main = functions.getValue("main").single()
        assertNotNull(main.typedIR)
        val output = Files.createTempDirectory("mcfpp-typed-reference-read-")
        try {
            val commands = exportDatapackFunctions(output)
            val machine = ContextCommandExecutor(listOf(Commands.stackIn().analyze(), "function ${main.namespaceID}"),
                commands, macros = exportedReferenceMacros(commands))
            assertEquals(13, machine.score("#captured", "reference"))
            assertEquals(1, machine.score("#present", "reference"))
            assertEquals(1, machine.score("#absent", "reference"))
        } finally {
            output.toFile().deleteRecursively()
        }
    }

    @Test fun synchronousReferenceReadUsesATypedCallbackAndReturnsPresence() {
        MCFPPStringTest.readFromString("""
            import mcfpp.lang:*
            func read(address: NBTRef<int>): bool {
                return address.tryRead { value ->
                    if (value == 8) {
                        /say value-once
                    }
                }
            }
            func main() {
                var address = nbtStorageRef<int>("fixture:reference", "value")
                external found = read(address)
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        assertNotNull(functions.getValue("main").single().typedIR)
        assertNotNull(functions.getValue("read").single().typedIR)
        assertTrue(functions.filterKeys { it.startsWith("reference_read_body") }.values.flatten()
            .any { it.typedIR != null })
    }

    @Test fun nbtReferenceWritesUseTheOwnedPayloadAcrossCalls() {
        MCFPPStringTest.readFromString("""
            import mcfpp.lang:*
            func setValues(address: NBTRef<int>, score: ScoreRef) {
                address.set(8)
                score.set(9)
            }
            func main() {
                var score: ScoreRef = scoreRef("#stored", "reference")
                var address: NBTRef<int> = nbtStorageRef<int>("fixture:reference", "value")
                setValues(address, score)
                address.set(10)
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        assertNotNull(functions.getValue("main").single().typedIR)
        assertNotNull(functions.getValue("setValues").single().typedIR)
    }

    @Test fun literalEntityQueriesUseTypedRuntimeResults() {
        MCFPPStringTest.readFromString("""
            func main() {
                external count = @a.count()
                external present = @a.exists()
                external tagged = @a.hasTag("fixture")
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
        assertNotNull(main.typedIR)
        val commands = main.commands.analyzeAll()
        assertTrue(commands.any { it.startsWith("execute as @a run scoreboard players add") }, commands.toString())
        assertTrue(commands.any { it.startsWith("execute if entity @a run scoreboard players set") }, commands.toString())
        assertTrue(commands.any { it.startsWith("execute as @a if entity @s[tag=fixture] run scoreboard players set") }, commands.toString())
    }

    @Test fun closedCommandOperandsUseTheirMinecraftSpelling() {
        MCFPPStringTest.readFromString("""
            func main() {
                /execute as ${'$'}{@a} positioned ${'$'}{~ ~1 ~} run say closed
                /scoreboard objectives add result dummy
                /scoreboard players set sample result ${'$'}{7}
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
        assertNotNull(main.typedIR)
        val commands = main.commands.analyzeAll()
        assertTrue(commands.any { it.startsWith("execute as @a positioned ") && it.endsWith(" run say closed") }, commands.toString())
        assertTrue(commands.any { it == "scoreboard players set sample result 7" }, commands.toString())
    }

    @Test fun typedScoreboardObjectivesPreserveTheNativeCommands() {
        MCFPPStringTest.readFromString("""
            import mcfpp.minecraft:*
            func main() {
                const objective = "fixture_points"
                external outcome = Scoreboard.addObjective(objective)
                Scoreboard.setDisplay("sidebar", objective)
                Scoreboard.clearDisplay("sidebar")
                Scoreboard.removeObjective(objective)
                /data modify storage fixture:score result set from storage mcfpp:system stack_frame[0].outcome
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
        assertNotNull(main.typedIR)
        val commands = main.commands.analyzeAll()
        for (command in listOf("add fixture_points dummy", "setdisplay sidebar fixture_points",
            "setdisplay sidebar", "remove fixture_points"))
            assertTrue(commands.any { it.endsWith("scoreboard objectives $command") }, commands.toString())
    }

    @Test fun nbtReferenceTypeArgumentsUseTheTypedCallAbi() {
        MCFPPStringTest.readFromString("""
            import mcfpp.lang:*
            func make(storage: string): NBTRef<int> { return nbtStorageRef<int>(storage, "amount") }
            func forward(descriptor: NBTRef<int>): NBTRef<int> { return descriptor }
            func main() {
                external storageName = "fixture:warehouse"
                external descriptor: NBTRef<int> = forward(make(storageName))
                /data modify storage fixture:ref value set from storage mcfpp:system stack_frame[0].descriptor
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        for (name in listOf("main", "make", "forward")) assertNotNull(functions.getValue(name).single().typedIR)
        val machine = executePublishedFunctions(functions.getValue("main").single())
        assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("nbt_storage"), machine.readNbt("fixture:ref", "value.kind"))
        assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("fixture:warehouse"), machine.readNbt("fixture:ref", "value.storage"))
        assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("amount"), machine.readNbt("fixture:ref", "value.path"))
    }

    @Test fun typedStaticFieldAccessObservesInitializationAndLaterWrites() {
        MCFPPStringTest.readFromString("""
            object data Shared { var value: int = 7 }
            func read(): int { return Shared.value }
            func change() { Shared.value = 9; Shared.value += 2 }
            func main() { external observed = read() }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        val main = functions.getValue("main").single()
        val read = functions.getValue("read").single()
        assertTrue(assertNotNull(read.typedIR).blocks.flatMap { it.instructions }.any { it is Instruction.StaticRead })
        val change = functions.getValue("change").single()
        assertEquals(2, assertNotNull(change.typedIR).blocks.flatMap { it.instructions }.count { it is Instruction.StaticWrite })
        assertNotNull(main.typedIR)
        val commands = FunctionInventory.all().associate { it.namespaceID.toString() to it.commands.analyzeAll() }
        val result = main.scope.getVar("observed") as MCInt
        val first = ScoreCommandExecutor(listOf("function default:load", "function default.test:main"), commands)
        assertEquals(7, first.read(result))
        val changed = ScoreCommandExecutor(listOf("function default:load", "function default.test:change",
            "function default.test:main"), commands)
        assertEquals(11, changed.read(result))
    }

    @Test fun scoreReferenceDescriptorsUseTypedParametersAndReturns() {
        val optimization = Project.config.optimization
        try {
            Project.config.optimization = optimization.copy(disabledPasses = optimization.disabledPasses +
                top.mcfpp.optimization.PassIds.INLINE)
            MCFPPStringTest.readFromString("""
            import mcfpp.lang:*
            func make(holder: string): ScoreRef { return scoreRef(holder, "points") }
            func forward(descriptor: ScoreRef): ScoreRef { return descriptor }
            func main() {
                external holder = "player"
                external value = forward(make(holder))
                /scoreboard objectives add points dummy
                value.set(37)
                /data modify storage fixture:ref value set from storage mcfpp:system stack_frame[0].value
            }
            """.trimIndent(), version = "26.3")
        } finally {
            Project.config.optimization = optimization
        }
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        val main = functions.getValue("main").single()
        for (name in listOf("make", "forward", "main")) assertNotNull(functions.getValue(name).single().typedIR)
        val commands = main.commands.analyzeAll()
        assertTrue(commands.any { it == "function default.test:make_string" })
        assertTrue(commands.any { it == "function default.test:forward__score_ref" })
        val machine = executePublishedFunctions(main)
        assertEquals(37, machine.values["player points"])
        assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("score_holder"), machine.readNbt("fixture:ref", "value.kind"))
        assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("player"), machine.readNbt("fixture:ref", "value.holder"))
        assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("points"), machine.readNbt("fixture:ref", "value.objective"))
    }

    @Test fun nestedNominalRecordsAndListsUseTypedParametersAndReturns() {
        MCFPPStringTest.readFromString("""
            data Row { var number: int }
            data Envelope {
                var row: Row
                var entries: list<Row>
            }
            func forward(input: Envelope): Envelope { return input }
            func read(input: Envelope): int {
                return input.row.number + input.entries[0].number
            }
            func main() {
                external seed = 9
                var input: Envelope = {row: {number: seed}, entries: [{number: 6}]}
                var copy = forward(input)
                external observed = read(copy)
                /data modify storage fixture:records result set from storage mcfpp:system stack_frame[0].copy
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        val main = functions.getValue("main").single()
        for (name in listOf("forward", "main", "read")) assertNotNull(functions.getValue(name).single().typedIR)
        val machine = execute(main)
        assertEquals(15, machine.read(main.scope.getVar("observed") as MCInt))
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(9), machine.readNbt("fixture:records", "result.row.number"))
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(6), machine.readNbt("fixture:records", "result.entries[0].number"))
    }

    @Test fun templateLiteralsUseTheDeclaredTypeForLocalsAndFunctionReturns() {
        MCFPPStringTest.readFromString("""
            data Payload {
                var label: string
                var values: list<int>?
            }
            func make(label: string): Payload { return {label} }
            func main() {
                var seed: Payload = {label: "seed", values: [2, 9]}
                var result = make(seed.label)
                /data modify storage fixture:templates result set from storage mcfpp:system stack_frame[0].result
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val scope = GlobalScope.localNamespaces.getValue("default.test").scope
        val templateType = scope.template.getValue("Payload").getType().typeId
        val main = scope.functions.getValue("main").single()
        for (function in listOf(main, scope.functions.getValue("make").single())) {
            val record = assertNotNull(function.typedIR).blocks.flatMap { it.instructions }
                .filterIsInstance<Instruction.Construct>().single { it.type == templateType }
            assertTrue(record.parts.isNotEmpty())
        }
        val machine = execute(main)
        val record = machine.readNbt("fixture:templates", "result") as top.mcfpp.nbt.tags.CompoundTag
        assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("seed"), record["label"])
        assertEquals(null, record["values"])
    }

    @Test fun stringDefaultsAndNativeCallsShareTheTypedCallingConvention() {
        MCFPPStringTest.readFromString("""
            func report(message: string = "ready"): string {
                print(message)
                return message
            }
            func main() {
                var result = report()
                /data modify storage fixture:strings result set from storage mcfpp:system stack_frame[0].result
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        val report = functions.getValue("report").single()
        assertTrue(assertNotNull(report.typedIR).blocks.any { block -> block.instructions.any { it is Instruction.Call } })
        assertTrue(report.commands.analyzeAll().any { it.startsWith("tellraw @a ") })
        val main = functions.getValue("main").single()
        assertNotNull(main.typedIR)
        val machine = execute(main)
        assertEquals(listOf("ready"), machine.messages)
        assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("ready"), machine.readNbt("fixture:strings", "result"))
    }

    @Test fun callingATemplateFactoryUsesTheTypedCallAndReturnSlots() {
        MCFPPStringTest.readFromString("""
            data Counter {
                var count: int
                new(count: int) { return { count } }
            }
            func readCounter(counter: Counter): int { return counter.count }
            func main() {
                external count = 9
                var counter = Counter(count)
                var next = Counter.new(count + 1)
                external observed = readCounter(counter)
                external nextObserved = readCounter(next)
                /data modify storage fixture:factories counter set from storage mcfpp:system stack_frame[0].counter
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val scope = GlobalScope.localNamespaces.getValue("default.test").scope
        val main = scope.functions.getValue("main").single()
        val target = scope.template.getValue("Counter").scope.functions.getValue("new").single()
        val readCounter = scope.functions.getValue("readCounter").single()
        assertNotNull(readCounter.typedIR)
        val calls = assertNotNull(main.typedIR).blocks.flatMap { it.instructions }.filterIsInstance<Instruction.Call>()
        assertEquals(listOf(target.declarationId, target.declarationId, readCounter.declarationId, readCounter.declarationId),
            calls.map { it.declaration })
        val machine = execute(main)
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(9), machine.readNbt("fixture:factories", "counter.count"))
        assertEquals(9, machine.read(main.scope.getVar("observed") as MCInt))
        assertEquals(10, machine.read(main.scope.getVar("nextObserved") as MCInt))
    }

    @Test fun aFreshRecordTemplateViewPreservesItsPayloadAndLexicalScopes() {
        MCFPPStringTest.readFromString("""
            data Payload { var values: list<int>; }
            func main() {
                var payload = {values: [2, 9]} as Payload
                external depth = 99
                external inner = 0
                if (depth == 99) {
                    var depth = 7
                    inner = depth
                }
                external outer = depth
                /data modify storage fixture:views payload set from storage mcfpp:system stack_frame[0].payload
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
        assertTrue(assertNotNull(main.typedIR).blocks.any { block -> block.instructions.any { it is Instruction.View } })
        val machine = execute(main)
        assertEquals(7, machine.read(main.scope.getVar("inner") as MCInt))
        assertEquals(99, machine.read(main.scope.getVar("outer") as MCInt))
        val values = machine.readNbt("fixture:views", "payload.values") as? top.mcfpp.nbt.tags.collection.ListTag
        assertEquals(listOf(2, 9), assertNotNull(values).map { (it as top.mcfpp.nbt.tags.primitive.IntTag).value })
    }

    @Test fun templateFactoryConveysTheEnumValueAndOmitsOptionalFields() {
        MCFPPStringTest.readFromString("""
            enum Mode { idle = 3, active = 7 }
            data Setting {
                var index: int?
                var mode: Mode
                new(mode: Mode) { return {mode} }
            }
            func echo(choice: Mode): Mode { return choice }
            func selected(): Mode { return Mode.active }
            func main() {
                external mode: Mode = Mode.active
                var retained = echo(mode)
                var value = Setting(retained)
                var selectedValue = selected()
                external ordinal = retained.value
                external knownOrdinal = Mode.active.value
                var label = retained.identifier
                var payload = retained.data
                /data modify storage fixture:settings result set from storage mcfpp:system stack_frame[0].value
                /data modify storage fixture:settings selectedMode set from storage mcfpp:system stack_frame[0].selectedValue
                /data modify storage fixture:settings label set from storage mcfpp:system stack_frame[0].label
                /data modify storage fixture:settings payload set from storage mcfpp:system stack_frame[0].payload
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val scope = GlobalScope.localNamespaces.getValue("default.test").scope
        val setting = scope.template.getValue("Setting")
        val factory = setting.scope.functions.getValue("new").single()
        val record = assertNotNull(factory.typedIR).blocks.flatMap { it.instructions }
            .filterIsInstance<Instruction.Construct>().single()
        assertEquals(setting.getType().typeId, record.type)
        val main = scope.functions.getValue("main").single()
        val projections = assertNotNull(main.typedIR).blocks.flatMap { it.instructions }
            .filterIsInstance<Instruction.EnumProjection>()
        assertEquals(4, projections.size)
        assertNotNull(scope.functions.getValue("echo").single().typedIR)
        assertNotNull(scope.functions.getValue("selected").single().typedIR)
        val machine = ScoreCommandExecutor(main.commands.analyzeAll(),
            FunctionInventory.all().associate { it.namespaceID.toString() to it.commands.analyzeAll() })
        val result = machine.readNbt("fixture:settings", "result") as? top.mcfpp.nbt.tags.CompoundTag
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(7), assertNotNull(result)["mode"])
        assertEquals(null, result["index"])
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(7), machine.readNbt("fixture:settings", "selectedMode"))
        assertEquals(1, machine.read(main.scope.getVar("ordinal") as MCInt))
        assertEquals(1, machine.read(main.scope.getVar("knownOrdinal") as MCInt))
        assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("active"), machine.readNbt("fixture:settings", "label"))
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(7), machine.readNbt("fixture:settings", "payload"))
        assertEquals(0, machine.stackDepth)
    }

    @Test fun templateMethodsReadAndUpdateTheirIncomingReceiverThroughTypedStorage() {
        MCFPPStringTest.readFromString("""
            data Gauge {
                var reading: int
                new() { return { reading: 7 } }
                func readAdjusted(offset: int): int { return this.reading + offset }
                func advance(amount: int) { this.reading += amount }
                func advanceAndRead(amount: int): int {
                    this.advance(amount)
                    return this.readAdjusted(amount)
                }
            }
            func readGauge(gauge: Gauge, offset: int): int { return gauge.readAdjusted(offset) }
            func main() {
                var gauge = Gauge()
                external offset: int = 2
                var result = readGauge(gauge, offset)
                gauge.advance(offset)
                var changed = readGauge(gauge, offset)
                var nested = gauge.advanceAndRead(offset)
                var observed = readGauge(gauge, offset)
            }
        """.trimIndent())
        assertEquals(0, Project.errorCount)
        val scope = GlobalScope.localNamespaces.getValue("default.test").scope
        val members = scope.template.getValue("Gauge").scope.functions
        val readAdjusted = members.getValue("readAdjusted").single()
        assertNotNull(readAdjusted.typedIR)
        val readGauge = assertNotNull(scope.functions.getValue("readGauge").single().typedIR)
        val call = readGauge.blocks.flatMap { it.instructions }.filterIsInstance<Instruction.Call>().single()
        assertEquals(readAdjusted.declarationId, call.declaration)
        assertNotNull(call.receiver)
        val advance = members.getValue("advance").single()
        assertTrue(assertNotNull(advance.typedIR).blocks.any { block ->
            block.instructions.any { it is Instruction.Write && it.place.path.isNotEmpty() }
        })
        val main = scope.functions.getValue("main").single()
        val update = assertNotNull(main.typedIR).blocks.flatMap { it.instructions }
            .filterIsInstance<Instruction.Call>().single { it.declaration == advance.declarationId }
        val receiver = assertNotNull(update.receiverDestination)
        val effect = update.effect as top.mcfpp.analysis.Effect.Writes
        assertEquals(setOf(receiver.field("reading")), effect.places)
        val composite = assertNotNull(members.getValue("advanceAndRead").single().typedIR)
        val nestedCalls = composite.blocks.flatMap { it.instructions }.filterIsInstance<Instruction.Call>()
        assertEquals(listOf(advance.declarationId, readAdjusted.declarationId), nestedCalls.map { it.declaration })
        assertTrue(assertNotNull(nestedCalls.first().receiverDestination).root in composite.externalRoots)
        val machine = ScoreCommandExecutor(main.commands.analyzeAll(),
            FunctionInventory.all().associate { it.namespaceID.toString() to it.commands.analyzeAll() })
        assertEquals(9, machine.read(main.scope.getVar("result") as MCInt))
        assertEquals(11, machine.read(main.scope.getVar("changed") as MCInt))
        assertEquals(13, machine.read(main.scope.getVar("nested") as MCInt))
        assertEquals(13, machine.read(main.scope.getVar("observed") as MCInt))
        assertEquals(0, machine.stackDepth)
    }

    @Test fun foreachTraversesACopyAndContinuesOrBreaksWithoutChangingIterationOrder() {
        for (version in listOf("1.20.1", "26.3")) {
            MCFPPStringTest.readFromString("""
                func main() {
                    external items: list<int> = [1, 2, 3, 4];
                    external sum = 0;
                    for (item: items) {
                        if (item == 2) continue;
                        if (item == 4) break;
                        if (item == 1) { items[2] = 99; }
                        sum += item;
                    }
                    external changed = items[2];
                }
            """.trimIndent(), version = version)
            assertEquals(0, Project.errorCount, version)
            val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
            val ir = assertNotNull(main.typedIR)
            assertTrue(ir.blocks.any { it.terminator is top.mcfpp.analysis.Terminator.PresenceBranch })
            val machine = executePublishedFunctions(main)
            assertEquals(4, machine.read(main.scope.getVar("sum") as MCInt), version)
            assertEquals(99, machine.read(main.scope.getVar("changed") as MCInt), version)
            assertEquals(0, machine.stackDepth)
        }
    }

    @Test fun indexedReceiverFieldsReadAndWriteThroughTheSameCapturedIndex() {
        MCFPPStringTest.readFromString("""
            data Gauge {
                var samples: list<int>;
                new() { return { samples: [4, 7] }; }
                func reading(index: int): int { return this.samples[index]; }
                func advance(index: int, amount: int) { this.samples[index] += amount; }
            }
            func main() {
                var gauge = Gauge();
                external index = 1;
                external before = gauge.reading(index);
                gauge.advance(index, 5);
                external after = gauge.reading(index);
                external first = gauge.reading(0);
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val scope = GlobalScope.localNamespaces.getValue("default.test").scope
        val members = scope.template.getValue("Gauge").scope.functions
        val reading = assertNotNull(members.getValue("reading").single().typedIR)
        val advance = assertNotNull(members.getValue("advance").single().typedIR)
        assertTrue(reading.blocks.flatMap { it.instructions }.filterIsInstance<Instruction.Read>()
            .any { it.place.root in reading.externalRoots && it.place.path.size == 2 })
        assertTrue(advance.blocks.flatMap { it.instructions }.filterIsInstance<Instruction.Write>()
            .any { it.place.root in advance.externalRoots && it.place.path.size == 2 })
        val main = scope.functions.getValue("main").single()
        val machine = executePublishedFunctions(main)
        assertEquals(7, machine.read(main.scope.getVar("before") as MCInt))
        assertEquals(12, machine.read(main.scope.getVar("after") as MCInt))
        assertEquals(4, machine.read(main.scope.getVar("first") as MCInt))
        assertEquals(0, machine.stackDepth)
    }

    @Test fun staticObjectRoutinesUseTypedCallsAndLexicalAccess() {
        MCFPPStringTest.readFromString("""
            object data Arithmetic {
                private func step(value: int): int { return value + 2; }
                func advance(value: int): int { return Arithmetic.step(value); }
            }
            func main() {
                external input = 10;
                external result = Arithmetic.advance(input);
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val scope = GlobalScope.localNamespaces.getValue("default.test").scope
        val methods = assertNotNull(scope.getObject("Arithmetic")).scope.functions
        for (name in listOf("step", "advance"))
            assertNotNull(methods.getValue(name).single().typedIR)
        val main = scope.functions.getValue("main").single()
        assertNotNull(main.typedIR)
        val machine = executePublishedFunctions(main)
        assertEquals(12, machine.read(main.scope.getVar("result") as MCInt))
        assertEquals(0, machine.stackDepth)
    }

    @Test fun customAccessorsReadAndWriteTheCallersBackingField() {
        MCFPPStringTest.readFromString("""
            data Gauge {
                var reading: int {
                    get { return field + 1; }
                    set { field = value + 2; }
                }
            }
            func main() {
                var gauge: Gauge = {reading: 7}
                external before = gauge.reading
                external next = 10
                gauge.reading = next
                external after = gauge.reading
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val scope = GlobalScope.localNamespaces.getValue("default.test").scope
        val members = scope.template.getValue("Gauge").scope.functions
        val getter = assertNotNull(members.getValue("get-reading").single().typedIR)
        val setter = assertNotNull(members.getValue("set-reading").single().typedIR)
        assertTrue(getter.blocks.flatMap { it.instructions }.filterIsInstance<Instruction.Read>()
            .any { it.place.root in getter.externalRoots && it.place.path.isNotEmpty() })
        assertTrue(setter.blocks.flatMap { it.instructions }.filterIsInstance<Instruction.Write>()
            .any { it.place.root in setter.externalRoots && it.place.path.isNotEmpty() })
        val main = scope.functions.getValue("main").single()
        val machine = ScoreCommandExecutor(main.commands.analyzeAll(),
            FunctionInventory.all().associate { it.namespaceID.toString() to it.commands.analyzeAll() })
        assertEquals(8, machine.read(main.scope.getVar("before") as MCInt))
        assertEquals(13, machine.read(main.scope.getVar("after") as MCInt))
        assertEquals(0, machine.stackDepth)
    }

    @Test fun aRawNestedFunctionCallPreservesTheLegacyCallersBranchGuard() {
        MCFPPStringTest.readFromString("""
            func helper(){
                external flag = true
                if(flag){
                    /say nested
                } else {
                    /say wrong helper
                }
            }
            func main(){
                external flag = true
                if(flag){
                    /function default.test:helper
                } else {
                    /say wrong caller
                }
                /say after
            }
        """.trimIndent(), version = "1.20")
        assertEquals(0, Project.errorCount)
        val main = GlobalScope.localNamespaces["default.test"]!!.scope.functions.getValue("main").single()
        assertNotNull(main.typedIR)
        val machine = execute(main)
        assertEquals(listOf("nested", "after"), machine.messages)
    }
    @Test fun runtimeParametersLoopsAndScalarReturnsUseTheSameFlowPathAcrossBackends() {
        val previous = top.mcfpp.CompileSettings.foldIRConstants
        try {
            for (version in listOf("26.3", "1.20.2", "1.20")) for (enabled in listOf(true, false)) {
                top.mcfpp.CompileSettings.foldIRConstants = enabled
                MCFPPStringTest.readFromString("""
                    func accumulate(value: int): int {
                        var result = 0
                        while(value > 0){
                            result += value
                            value -= 1
                        }
                        return result
                    }
                    func decision(flag: bool): bool {
                        if(flag){ return true; } else { return false; }
                    }
                    func main(){
                        var sum = accumulate(4)
                        var chosen = decision(true) != decision(false)
                    }
                """.trimIndent(), version = version)
                assertEquals(0, Project.errorCount)
                val functions = GlobalScope.localNamespaces["default.test"]!!.scope.functions
                for (name in listOf("accumulate", "decision")) {
                    val function = functions.getValue(name).single()
                    assertNotNull(function.typedIR)
                    assertTrue(function.compiledFunctions.isEmpty())
                    assertNotNull(function.scope.getVar(function.normalParams.single().identifier)!!.symbol)
                }
                val main = functions.getValue("main").single()
                val machine = execute(main)
                assertEquals(10, machine.read(main.scope.getVar("sum") as MCInt))
                assertEquals(1, machine.read(main.scope.getVar("chosen") as ScoreBool))
            }
        } finally { top.mcfpp.CompileSettings.foldIRConstants = previous }
    }
    @Test fun enablingAndDisablingFoldingPreservesResultsAndEffectOrder() {
        val previous = top.mcfpp.CompileSettings.foldIRConstants
        try {
            for (enabled in listOf(true, false)) {
                top.mcfpp.CompileSettings.foldIRConstants = enabled
                val function = compile("""
                    var value = 2147483647 + 1
                    external result = value + 2
                    /say first
                    result += 1
                    /say second
                """.trimIndent())
                val machine = execute(function)
                assertEquals(Int.MIN_VALUE + 3, machine.read(function.scope.getVar("result") as MCInt))
                assertEquals(listOf("first", "second"), machine.messages)
            }
        } finally { top.mcfpp.CompileSettings.foldIRConstants = previous }
    }

    @Test fun divisionAndRemainderByNonzeroIntegerLiteralsUseScoreOperations() {
        val function = compile("""
            external dividend = -7
            var quotient = dividend / 3
            var remainder = dividend % 3
        """.trimIndent())
        val commands = function.commands.analyzeAll()
        assertTrue(commands.any { " /= " in it })
        assertTrue(commands.any { " %= " in it })
        val machine = execute(function)
        assertEquals(-3, machine.read(function.scope.getVar("quotient") as MCInt))
        assertEquals(2, machine.read(function.scope.getVar("remainder") as MCInt))
    }

    private fun compile(body: String, version: String = "26.3"): Function {
        MCFPPStringTest.readFromString("func arithmetic(){\n$body\n}", version = version)
        assertEquals(0, Project.errorCount)
        return GlobalScope.localNamespaces["default.test"]!!.scope.functions["arithmetic"]!!.first().also {
            assertNotNull(it.typedIR)
        }
    }

    @Test fun constantsStayUnmaterializedUntilAnExplicitRuntimeDeclarationNeedsThem() {
        val function = compile("""
            var value = 40 + 2
            var bigger = value > 10
            var inverted = !bigger
            var combined = bigger && !inverted
            external result = combined
        """.trimIndent())
        assertEquals(CompilerValue.Typed(top.mcfpp.type.MCFPPBaseType.Int.typeId, CompilerValue.Integral(42)),
            StorageAccess.snapshot(assertNotNull(function.scope.getVar("value"))))
        assertEquals(CompilerValue.Typed(top.mcfpp.type.MCFPPBaseType.Bool.typeId, CompilerValue.Bool(true)),
            StorageAccess.snapshot(assertNotNull(function.scope.getVar("combined"))))
        val commands = function.commands.analyzeAll().filter { it.startsWith("scoreboard ") || it.startsWith("execute ") }
        val result = function.scope.getVar("result") as ScoreBool
        assertEquals(listOf("scoreboard players set ${result.name} ${result.boolObject} 1"), commands)
    }


    private fun execute(function: Function): ScoreCommandExecutor = ScoreCommandExecutor(function.commands.analyzeAll(),
        GlobalScope.localNamespaces.values.flatMap { it.scope.functions.values.flatten() }
            .associate { it.namespaceID.toString() to it.commands.analyzeAll() }).also {
        assertEquals(0, it.stackDepth, "Every reachable return must release the entrance stack frame")
        assertTrue(it.branchGuards.isEmpty(), "Every recursive legacy branch must release its guard")
    }

    @Test fun equalBranchConstantsFoldAndUnrelatedConstantsStayUnmaterialized() {
        val function = compile("""
            var unrelated = 99
            var value = 0
            external condition = true
            if (condition) { value = 5; } else { value = 5; }
            external result = value + 2
        """.trimIndent())
        val machine = execute(function)
        assertEquals(7, machine.read(function.scope.getVar("result") as MCInt))
        assertEquals(CompilerValue.Typed(top.mcfpp.type.MCFPPBaseType.Int.typeId, CompilerValue.Integral(99)),
            StorageAccess.snapshot(assertNotNull(function.scope.getVar("unrelated"))))
        val commands = GlobalScope.localNamespaces.values.flatMap { it.scope.functions.values.flatten() }.flatMap { it.commands.analyzeAll() }
        assertTrue(commands.none { it.contains("${function.prefix}unrelated") })
        assertTrue(commands.none { it.contains(" += ") }, "The value after the join should fold")
    }

    @Test fun differingBranchesAndNestedElseIfExecuteTheSelectedPath() {
        for (condition in listOf(true, false)) {
            val function = compile("""
                var value = 0
                external condition = $condition
                if (condition) { value = 5; } else if (!condition) { value = 8; } else { value = 9; }
                external result = value + 2
            """.trimIndent())
            assertEquals(if (condition) 7 else 10, execute(function).read(function.scope.getVar("result") as MCInt))
        }
    }

    @Test fun loopsUseFixedPointFactsAndBreakContinueFollowTheirEdges() {
        val function = compile("""
            var i = 0
            var total = 0
            while (i < 6) {
                i += 1
                if (i == 2) { continue; }
                if (i == 5) { break; }
                total += i
            }
            external result = total
        """.trimIndent())
        val machine = execute(function)
        assertEquals(8, machine.read(function.scope.getVar("result") as MCInt))
        assertEquals(5, machine.read(function.scope.getVar("i") as MCInt))
    }

    @Test fun earlyReturnExcludesUnreachableWritesAndBalancesTheStack() {
        val function = compile("""
            external result = 3
            external condition = true
            if (condition) { result = 7; return; }
            result = 9
        """.trimIndent())
        assertEquals(7, execute(function).read(function.scope.getVar("result") as MCInt))
    }

    @Test fun rawCommandsObservePendingWritesAndInvalidateKnownValues() {
        val function = compile("""
            var value = 3
            /scoreboard players set default.test_func_arithmetic_value mcfpp_default 9
            external result = value + 1
        """.trimIndent())
        assertEquals(10, execute(function).read(function.scope.getVar("result") as MCInt))
    }

    @Test fun rawCommandInterpolationCapturesRuntimeExpressionsInOrder() {
        MCFPPStringTest.readFromString("""
            func report(input: int, label: string) {
                /say ${'$'}{label}: ${'$'}{input + 1}/${'$'}{input}
            }
            func main() { report(7, "sample"); }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        val report = functions.getValue("report").single()
        val raw = assertNotNull(report.typedIR).blocks.flatMap { it.instructions }
            .filterIsInstance<Instruction.RawCommand>().single()
        assertEquals(3, raw.arguments.size)
        val main = functions.getValue("main").single()
        val commands = FunctionInventory.all().associate { it.namespaceID.toString() to it.commands.analyzeAll() } +
            Project.macroFunction.mapKeys { "mcfpp:dynamic/${it.key}" }.mapValues { listOf(it.value) }
        val machine = ScoreCommandExecutor(main.commands.analyzeAll(), commands)
        assertEquals(listOf("sample: 8/7"), machine.messages)
        assertEquals(0, machine.stackDepth)

        val literal = compile("/say ${'$'}{1}", version = "1.20.1")
        assertEquals(listOf("1"), execute(literal).messages)
    }

    @Test fun legacyTargetsExecuteLoopsAndEarlyReturnsWithoutUnsupportedReturnCommands() {
        val function = compile("""
            var i = 0
            while (i < 4) { i += 1; }
            external result = i
            if (i == 4) { result = 7; return; }
            result = 9
        """.trimIndent(), version = "1.20")
        assertEquals(7, execute(function).read(function.scope.getVar("result") as MCInt))
        val commands = GlobalScope.localNamespaces.values.flatMap { it.scope.functions.values.flatten() }.flatMap { it.commands.analyzeAll() }
        assertTrue(commands.none { it.startsWith("return ") || it.contains("run return ") })
    }

    @Test fun writesAndBooleanResultsPreserveOperandsAndUseOneDeclarationIdentity() {
        val function = compile("""
            external a = 7
            external b = -3
            var sum = a + b
            a *= 2
            var equal = sum == 4
            external conjunction = equal && false
            var disjunction = conjunction || equal
        """.trimIndent())
        val machine = execute(function)
        assertEquals(14, machine.read(function.scope.getVar("a") as MCInt))
        assertEquals(4, machine.read(function.scope.getVar("sum") as MCInt))
        assertEquals(1, machine.read(function.scope.getVar("equal") as ScoreBool))
        assertEquals(0, machine.read(function.scope.getVar("conjunction") as ScoreBool))
        assertEquals(1, machine.read(function.scope.getVar("disjunction") as ScoreBool))
        val symbol = function.scope.getVar("a")!!.symbol!!
        val reads = function.typedIR!!.blocks.single().instructions.filterIsInstance<Instruction.Read>()
        assertTrue(reads.count { it.place.root == symbol.id } >= 2)
    }

    @Test fun integerOverflowFoldsWithTheSameSigned32BitResult() {
        val function = compile("var value = 2147483647 + 1; external result = value;")
        assertEquals(CompilerValue.Typed(top.mcfpp.type.MCFPPBaseType.Int.typeId, CompilerValue.Integral(Int.MIN_VALUE.toLong())),
            StorageAccess.snapshot(assertNotNull(function.scope.getVar("value"))))
        assertEquals(Int.MIN_VALUE, ScoreCommandExecutor(function.commands.analyzeAll()).read(function.scope.getVar("result") as MCInt))
    }
}
