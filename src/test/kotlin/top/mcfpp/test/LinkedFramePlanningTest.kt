package top.mcfpp.test

import com.alibaba.fastjson2.JSON
import top.mcfpp.model.function.Function
import top.mcfpp.optimization.*
import top.mcfpp.optimization.mir.*
import top.mcfpp.command.FloatProviders
import top.mcfpp.test.util.ScoreCommandExecutor
import top.mcfpp.nbt.tags.primitive.IntTag
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LinkedFramePlanningTest {
    @Test fun foldsSeededIrRecordsAndKeepsSubfieldsWhenTheirParentIsRead() {
        val frame = "storage mcfpp:system stack_frame"
        val ir = "$frame[0].\$ir"
        val writes = listOf("data modify $frame prepend value {\"\$ir\":{}}",
            "data modify $ir.dead set value [2,9]", "data modify $ir.record set value {values:[2,9]}",
            "data modify $frame[0].payload set from $ir.record")
        fun rewrite(tail: List<String>): List<String> {
            val id = "demo:entry"
            val program = LinkedMirProgram.fromBodies(mapOf(id to (writes + tail).map(MirCodec::parse)))
            program.replace(id, MirRecordFolding.fold(program.bodies.getValue(id), program.analysis))
            MirRecordFolding.removeDeadIrFields(program, program.ids)
            return program.bodies.getValue(id).map(MirCodec::render)
        }
        val payload = "data modify $frame[0].payload set value {\"values\":[2,9]}"
        assertEquals(listOf("data modify $frame prepend value {}", payload), rewrite(emptyList()))
        val observe = "data get $ir"
        assertEquals(writes.dropLast(1) + payload + observe, rewrite(listOf(observe)))
    }

    @Test fun tailReturnsStripThroughPlainCallsAndKeepObservedResults() {
        val functions = mapOf(
            "demo:main" to "return run function demo:block",
            "demo:block" to "execute if score guard example matches 1 run return 3\nsay still reached\nreturn run function demo:leaf",
            "demo:leaf" to "say leaf\nreturn 0",
            "demo:condition" to "return 1",
            "demo:stored" to "return 7",
            "demo:tagged" to "return 5",
            "demo:scheduled" to "return 8",
            "demo:observer" to "execute if function demo:condition run say yes\n" +
                "execute store result score kept example run function demo:stored\nschedule function demo:scheduled 1t",
        )
        val resources = functions.mapKeys { LinkedMirProgram.functionPath(it.key) }.mapValues { it.value.encodeToByteArray() } +
            ("demo/tags/function/check.json" to """{"values":["demo:tagged"]}""".encodeToByteArray())
        val program = LinkedMirProgram.fromBytes(resources)
        MirUnusedReturns(program).strip(program.ids)
        fun body(id: String) = program.bodies.getValue("demo:$id").map(MirCodec::render)
        assertEquals(listOf("function demo:block"), body("main"))
        assertEquals(listOf("execute if score guard example matches 1 run return 3", "say still reached", "function demo:leaf"), body("block"))
        assertEquals(listOf("say leaf"), body("leaf"))
        assertEquals(listOf("return 1"), body("condition"))
        assertEquals(listOf("return 7"), body("stored"))
        assertEquals(listOf("return 5"), body("tagged"))
        assertEquals(listOf("return 8"), body("scheduled"))
    }

    @Test fun inlinesPrivateMacroRelaysAndSmallSharedContinuations() {
        val frame = "storage mcfpp:system stack_frame[0]"
        val fixture = mapOf(
            "demo:entry" to listOf("function demo:relay", "function demo:join", "function demo:join"),
            "demo:relay" to listOf("return run function demo:macro with $frame.callable"),
            "demo:join" to listOf("execute on origin run function demo:write with $frame",
                "scoreboard players add @s frame 1"),
            "demo:write" to listOf("\$data modify entity @s \$(path) set from $frame.result"),
            "demo:macro" to listOf("\$say \$(entryKey)"),
        )
        val program = LinkedMirProgram.fromBodies(fixture.mapValues { (_, commands) -> commands.map(MirCodec::parse) })
        val entry = "demo:entry"
        val helpers = program.ids - entry
        val returns = MirUnusedReturns(program, setOf(entry))
        returns.strip(helpers)
        MirReferenceCalls.inlineStraightLineCalls(program, program.ids, helpers, returns)
        assertEquals(listOf("function demo:macro with $frame.callable") + fixture.getValue("demo:join") +
            fixture.getValue("demo:join"), program.bodies.getValue(entry).map(MirCodec::render))
    }

    @Test fun forwardsEachInlinedProviderReturnAcrossRepeatedStaticFrames() {
        val frame = "storage mcfpp:frames scalar"
        val caller = "storage mcfpp:system stack_frame[0]"
        val operand = FloatProviders.storageProvider("mcfpp:frames", "scalar.arg")
        val owner = "demo:main"
        val code = listOf(
            "data modify $frame set value {}",
            "data modify $frame.arg set from $caller.input[0]",
            """data modify $frame.return set compute default float {type:"minecraft:sin",input:$operand}""",
            "data modify $caller.first set from $frame.return",
            "data modify $frame set value {}",
            "data modify $frame.arg set from $caller.input[1]",
            """data modify $frame.return set compute default float {type:"minecraft:sin",input:$operand}""",
            "data modify $caller.output set value []",
            "data modify $caller.output append from $caller.first",
            "data modify $caller.output append from $frame.return",
        )
        fun rewrite(commands: List<String>): List<String> {
            val program = LinkedMirProgram.fromBodies(mapOf(owner to commands.map(MirCodec::parse)))
            MirStaticReturns.run(program, program.ids, mapOf("demo:scalar" to "scalar"))
            return program.bodies.getValue(owner).map(MirCodec::render)
        }
        val optimized = rewrite(code)
        assertEquals(4, optimized.size)
        assertTrue(optimized.first().contains(".first set compute default float"))
        assertTrue(optimized.first().contains("stack_frame[0].input[0]"))
        assertTrue(optimized.last().contains(".output append compute default float"))
        assertTrue(optimized.last().contains("stack_frame[0].input[1]"))
        val observed = code + "data get $frame.return"
        assertEquals(listOf(optimized.first()) + observed.drop(4), rewrite(observed))
        val interleaved = code.toMutableList().apply { add(2, "scoreboard players set #unrelated foo 1") }
        assertEquals(listOf(interleaved[2]) + optimized, rewrite(interleaved))
        val changed = code.toMutableList().apply { add(3, "data modify $caller.input[0] set value 0f") }
        assertEquals(changed.take(5) + optimized.drop(1), rewrite(changed))
    }

    @Test fun forwardsSeveralProviderReadsOfAnInitializedVector() {
        val frame = "storage mcfpp:system stack_frame[0]"
        val copy = "data modify $frame.temp_27 set from $frame.input"
        val seed = "data modify $frame.input set value [2f,3f]"
        fun use(index: Int): String {
            val provider = FloatProviders.storageProvider("mcfpp:system", "stack_frame[0].temp_27[$index]")
            return """data modify $frame.result$index set compute default float {type:"minecraft:sin",input:$provider}"""
        }
        val commands = listOf(seed, copy, use(0), use(1))
        fun rewrite(input: List<String>) = MirCopyPropagation.run(input.map(MirCodec::parse)).map(MirCodec::render)
        assertEquals(listOf(seed, use(0).replace("temp_27", "input"), use(1).replace("temp_27", "input")), rewrite(commands))
        val note = "scoreboard players set #unrelated foo 1"
        val sibling = "data modify $frame.input[0] set value 4f"
        assertEquals(listOf(seed, note, use(0).replace("temp_27", "input"), sibling, use(1).replace("temp_27", "input")),
            rewrite(listOf(seed, note, copy, use(0), sibling, use(1))))
        val changed = listOf(seed, copy, use(0), "data modify $frame.input[1] set value 4f", use(1))
        assertEquals(changed, rewrite(changed))
    }

    @Test fun macroCompoundObservesTheDeclaredTopLevelKeys() {
        val frame = "storage mcfpp:system stack_frame[0]"
        val macros = mapOf(
            "demo:plain" to listOf("\$say \$(target) \$(other)"),
            "demo:invalid" to listOf("\$say \$(target.path)"),
        ).mapValues { (_, commands) -> commands.map(MirCodec::parse) }
        val analysis = top.mcfpp.optimization.mir.MirAnalysis(macros)
        fun reads(name: String) = analysis.storageReads(MirCodec.parse("function demo:$name with $frame").op).map { it.render() }.toSet()
        assertEquals(setOf("$frame.target", "$frame.other"), reads("plain"))
        assertEquals(setOf(frame), reads("invalid"))
        assertEquals(setOf(frame), reads("unavailable"))
    }

    @Test fun forwardsAConditionalReturnOnlyWhenTheCallerTemporaryIsFresh() {
        val stack = "storage mcfpp:system stack_frame"
        val peek = "data modify $stack[1].temp_1 set from $stack[0].return"
        val pop = "data remove $stack[0]"
        val exit = "data modify $stack[0].result set from $stack[0].temp_1"
        val callee = "execute if score condition sample matches 1 run data modify $stack[0].return set value 3f"
        val id = "demo:entry"
        fun transfer(initial: String, writes: List<String> = listOf(callee)): List<String> {
            val body = listOf("data modify $stack prepend value $initial", "data modify $stack prepend value {}",
                "function demo:callee", peek, pop, exit, pop)
            val program = LinkedMirProgram.fromBodies(mapOf(id to body, "demo:callee" to writes)
                .mapValues { (_, commands) -> commands.map(MirCodec::parse) })
            MirFrameReturnCopies.run(program, program.ids, setOf("demo:callee"), emptySet())
            return program.bodies.getValue(id).map(MirCodec::render)
        }
        assertEquals(listOf("data modify $stack[1].result set from $stack[0].return", pop, pop),
            transfer("{}").takeLast(3))
        assertEquals(listOf(peek, pop, exit, pop), transfer("{temp_1:8f}").takeLast(4))
        assertEquals(listOf(peek, pop, exit, pop),
            transfer("{}", listOf("data modify $stack prepend value {}", callee)).takeLast(4))
    }

    @Test fun unusedIrSeedIsIndependentOfScratchInAnotherFrame() {
        val stack = "storage mcfpp:system stack_frame"
        val seed = "data modify $stack prepend value {\"\$ir\":{}}"
        val plain = "data modify $stack prepend value {}"
        val pop = "data remove $stack[0]"
        val probe = "data get $stack[1].\"\$ir\""
        val id = "demo:entry"
        val commands = listOf(seed, seed, probe, pop, pop)
        val program = LinkedMirProgram.fromBodies(mapOf(id to commands.map(MirCodec::parse)))
        MirRecordFolding.removeUnusedIrSeeds(program, program.ids)
        assertEquals(listOf(seed, plain, probe, pop, pop), program.bodies.getValue(id).map(MirCodec::render))
    }

    @Test fun listElementFactsJoinAcrossPrivateCallers() {
        val slot = "storage mcfpp:system stack_frame[0].payload"
        val push = "data modify storage mcfpp:system stack_frame prepend value {}"
        fun forwards(other: String): Boolean {
            val program = LinkedMirProgram.fromBodies(mapOf(
                "demo:main" to listOf(push, "data modify $slot set value {values:[2,9]}", "function demo:pass"),
                "demo:other" to listOf(push, "data modify $slot set value {values:$other}", "function demo:pass"),
                "demo:pass" to listOf("return run function demo:show"),
                "demo:show" to listOf("execute store result score temp_1 mcfpp_default run data get $slot.values[1] 1",
                    """tellraw @a {"type":"score","score":{"name":"temp_1","objective":"mcfpp_default"}}"""),
            ).mapValues { (_, body) -> body.map(MirCodec::parse) })
            val id = "demo:show"
            val facts = MirStorageFacts.forEntries(program, setOf("demo:pass", id), emptySet(), listOf(id)).getValue(id)
            MirCopyPropagationScores.forwardIntDisplays(program, id, facts, emptySet())
            return program.bodies.getValue(id).singleOrNull()?.let { "\"plain\":true" in MirCodec.render(it) } == true
        }
        assertTrue(forwards("[5,8]"))
        assertFalse(forwards("[5]"))
        assertFalse(forwards("[5f,8f]"))
    }

    @Test fun stripsOnlyTheOuterFrameAroundNestedMacroCalls() {
        val push = "data modify storage mcfpp:system stack_frame prepend value {}"
        val pop = "data remove storage mcfpp:system stack_frame[0]"
        val dispatch = "function demo:callee"
        val inner = listOf(push, dispatch, pop)
        val outer = listOf(push) + inner + pop
        val macro = "\$data get storage mcfpp:system stack_frame[0].value \$(scale)"
        fun plan(callee: List<String>, main: List<String> = outer): List<String> {
            val program = LinkedMirProgram.fromBodies(mapOf("demo:main" to main, "demo:callee" to callee)
                .mapValues { (_, commands) -> commands.map(MirCodec::parse) })
            MirFramePlanning.link(program, program.ids, emptyList(), OptimizationConfig())
            return program.bodies.getValue("demo:main").map(MirCodec::render)
        }
        assertEquals(inner, plan(listOf(macro, "function external:opaque")))
        assertEquals(outer, plan(listOf(macro.replace("[0]", "[1]"))))
        assertEquals(outer, plan(listOf(macro, "data get storage mcfpp:system stack_frame")))
        val callsAtDepthZero = listOf(push, "function external:opaque") + inner + pop
        assertEquals(callsAtDepthZero, plan(listOf(macro), callsAtDepthZero))
    }

    @Test fun forwardsSummonCaptureOnlyThroughOneUnconditionalHelper() {
        val root = "storage mcfpp:system stack_frame[0]"
        val seed = "data modify $root.temp_1 set value [I;]"
        val dispatch = "execute summon minecraft:block_display run function demo:capture"
        val copy = "data modify $root.result set from $root.temp_1"
        val capture = "data modify $root.temp_1 set from entity @s UUID"
        fun optimize(caller: List<String>, helper: List<String>, other: List<String> = emptyList()): List<List<String>> {
            val program = LinkedMirProgram.fromBodies(mapOf("demo:main" to caller, "demo:capture" to helper,
                "demo:other" to other).mapValues { (_, commands) -> commands.map(MirCodec::parse) })
            MirSummonResults.forward(program, program.ids, setOf("demo:capture"))
            return listOf("demo:main", "demo:capture").map { id -> program.bodies.getValue(id).map(MirCodec::render) }
        }
        val caller = listOf(seed, dispatch, copy)
        assertEquals(listOf(listOf(dispatch), listOf(capture.replace(".temp_1", ".result"))),
            optimize(caller, listOf(capture)))
        val conditional = caller.map { it.replace("execute summon", "execute if entity @s summon") }
        assertEquals(conditional, optimize(conditional, listOf(capture)).first())
        assertEquals(caller, optimize(caller, listOf("data get $root.result", capture)).first())
        assertEquals(caller, optimize(caller, listOf(capture), listOf("function demo:capture")).first())
    }

    @Test fun removesTheArgumentFrameOnlyWhenTheCalleeDoesNotNeedIt() {
        val push = "data modify storage mcfpp:system stack_frame prepend value {}"
        val pop = "data remove storage mcfpp:system stack_frame[0]"
        val owner = listOf("say start", push, "function demo:callee", pop)
        fun plan(callee: List<String>): List<String> {
            val program = LinkedMirProgram.fromBodies(mapOf("demo:main" to owner, "demo:callee" to callee)
                .mapValues { (_, commands) -> commands.map(MirCodec::parse) })
            MirFramePlanning.link(program, program.ids, emptyList(), OptimizationConfig())
            return program.bodies.getValue("demo:main").map(MirCodec::render)
        }
        assertEquals(listOf("say start", "function demo:callee"), plan(listOf("kill @e[tag=old]")))
        assertEquals(owner, plan(listOf("data get storage mcfpp:system stack_frame[0].arg")))
        assertEquals(owner, plan(listOf("function demo:external")))
        assertEquals(owner, plan(listOf(pop)))
    }

    @Test fun forwardsScoreThroughAFrameTransportInATailBlock() {
        val slot = "storage mcfpp:system stack_frame[0].temp_2"
        val save = "execute store result $slot int 1 run scoreboard players get temp_1 out"
        val load = "execute store result score temp_3 out run data get $slot 1"
        val text = """tellraw @a {"type":"score","score":{"name":"temp_3","objective":"out"}}"""
        val block = listOf("scoreboard players operation temp_1 out = acc out", save, load, text, "return 1")
        fun optimize(observer: String) = LinkedMirProgram.fromBodies(mapOf(
            "demo:main" to listOf("data modify storage mcfpp:system stack_frame prepend value {}",
                "scoreboard players set acc out 3", "function demo:block", "data remove storage mcfpp:system stack_frame[0]"),
            "demo:block" to block, "demo:observer" to listOf(observer),
        ).mapValues { (_, body) -> body.map(MirCodec::parse) }).let { program ->
            MirFrameElision.collapseScoreTransports(program, setOf("demo:block"))
            MirCopyPropagationScores.forwardTemporaryCopies(program.bodies.getValue("demo:block"), program.analysis)
                .map(MirCodec::render)
        }
        assertEquals(listOf(text.replace("temp_3", "acc"), "return 1"),
            optimize("execute if data storage mcfpp:system stack_frame[0] run say present"))
        assertContains(optimize("data get storage mcfpp:system stack_frame[0]"), load)
        assertContains(optimize("data get $slot"), load)
        assertContains(optimize("data merge storage mcfpp:system {}"), load)
        assertContains(optimize("execute if data storage mcfpp:system {stack_frame:[{temp_2:3}]}.other run say match"), load)
    }

    @Test fun usesIntegerProvidersForPrivateListTransportsInBothFrameKinds() {
        val ir = "\$ir"
        val push = "data modify storage mcfpp:system stack_frame prepend value {}"
        for ((root, seed) in listOf(
            "storage mcfpp:system stack_frame[0]" to push,
            """storage mcfpp:frames "demo:run"""" to """data modify storage mcfpp:frames "demo:run" set value {}""",
        )) {
            val slot = "$root.$ir.list_value_0"
            val save = "execute store result $slot int 1 run scoreboard players get temp_1 out"
            val before = listOf(seed, "data modify $root.$ir set value {}",
                "data modify $root.items set value [4]", "scoreboard players set temp_1 out 7", save,
                "data modify $root.items prepend from $slot")
            fun optimize(observer: String? = null): List<String> {
                val bodies = mapOf("demo:main" to before,
                    "demo:observer" to listOfNotNull(observer)).mapValues { (_, body) -> body.map(MirCodec::parse) }
                val program = LinkedMirProgram.fromBodies(bodies)
                MirCopyPropagationStorage.forwardListScores(program, setOf("demo:main"))
                return program.bodies.getValue("demo:main").map(MirCodec::render)
            }
            val after = optimize()
            assertEquals(before.dropLast(2) + ("data modify $root.items prepend compute default integer " +
                FloatProviders.scoreProvider("temp_1", "out")), after)
            val address = MirCodec.parse(after.last()).op as MirInstruction.DataModify
            val target = address.target.nbtAddress()!!
            val storage = (target.target as MirLocation.NbtTarget.Storage).storage
            for (commands in listOf(before, after)) {
                val executor = ScoreCommandExecutor(commands)
                assertEquals(IntTag(7), executor.readNbt(storage, target.path.renderOperand() + "[0]"))
                assertEquals(IntTag(4), executor.readNbt(storage, target.path.renderOperand() + "[1]"))
            }
            assertEquals(before, optimize("data get $slot"))
            assertEquals(before, optimize("data get $root.$ir"))
        }
    }

    @Test fun inlinesAOneCommandReaderAndUsesPresenceAfterAnOpaqueCall() {
        val owner = "demo:main"
        val entry = "demo:entry"
        val callback = "demo:reader"
        val test = "execute if data storage demo:inputs values run "
        val set = "data modify storage demo:inputs values set value [0,0,0]"
        val body = """tellraw @a {"type":"nbt","nbt":"stack_frame[0].input","storage":"mcfpp:system","plain":true}"""
        val direct = """tellraw @a {"type":"nbt","nbt":"values","storage":"demo:inputs","plain":true}"""
        fun optimize(prefix: List<String>, helpers: Set<String> = setOf(entry, callback)): List<String> {
            val program = LinkedMirProgram.fromBodies(mapOf(owner to (prefix + "${test}function $entry"),
                entry to listOf("data modify storage mcfpp:system stack_frame prepend value {}",
                    "data modify storage mcfpp:system stack_frame[0].input set from storage demo:inputs values",
                    "function $callback", "data remove storage mcfpp:system stack_frame[0]"),
                callback to listOf(body)).mapValues { (_, code) -> code.map(MirCodec::parse) })
            MirFramePlanning.link(program, program.ids, emptyList(), OptimizationConfig(), helpers)
            return program.bodies.getValue(owner).map(MirCodec::render)
        }
        val prefix = listOf("data remove storage demo:inputs values", "function ext:unknown", set)
        assertEquals(prefix + direct, optimize(prefix))
        assertEquals(listOf(test + direct), optimize(emptyList()))
        assertEquals(prefix + "function $entry", optimize(prefix, setOf(entry)))
    }
    private fun planFrames(resources: Map<String, ByteArray>, writable: Set<String>,
                           functions: List<Function>, config: OptimizationConfig): Map<String, ByteArray> {
        val program = LinkedMirProgram.fromBytes(resources)
        MirFramePlanning.link(program, writable.mapNotNull(LinkedMirProgram::functionId).toSet(), functions, config)
        return writable.mapNotNull { path ->
            val after = program.resource(path)!!.encode()
            if (after.contentEquals(resources.getValue(path))) null else path to after
        }.toMap()
    }

    @Test fun compactsPlainTextAtDisplayAndRetainsStyledOrLiveComponents() {
        val styled = """tellraw @a [{text:"sum="},{text:"15",color:"green"}]"""
        val live = """tellraw @a {text:"sum=",extra:[{score:{name:"sum",objective:"out"}}]}"""
        val legacy = """tellraw @a [{text:"§a15"},{text:" more"}]"""
        val commands = listOf(
            """tellraw @a [{"extra":[{text:"sum=",type:"text"},{text:"15"}],text:"",type:"text"}]""",
            """execute if score check out matches 1 run title @a actionbar {text:"left",extra:[{text:" right"}]}""",
            styled, live, legacy,
        )
        assertEquals(listOf("tellraw @a \"sum=15\"", "execute if score check out matches 1 run title @a actionbar \"left right\"",
            styled, live, legacy), MirDeadStoreAndLoad.compact(commands.map(MirCodec::parse)).map(MirCodec::render))
    }

    @Test fun guardsAnIndependentReadAndPreparesLiteralArgumentsWithoutACallerFrame() {
        val (main, entry) = plan()
        assertContains(main, "execute if data storage in:values number run function demo:entry")
        assertContains(main, """data modify storage mcfpp:frames "demo:half" set value {value:7.5f}""")
        assertFalse("stack_frame" in main)
        assertFalse("temp_2" in main)
        assertContains(entry, "data modify storage mcfpp:system stack_frame[0].value set from storage in:values number")
    }

    @Test fun retainsAnObservedBooleanAndProtectsFramesReadByACallback() {
        val (main, _) = plan(afterRead = "execute if score temp_2 mcfpp_boolean matches 0 run say absent")
        assertContains(main, "execute store success score temp_2 mcfpp_boolean if data storage in:values number")
        assertContains(main, "execute if score temp_2 mcfpp_boolean matches 0 run say absent")
        assertFalse("stack_frame" in main)

        val (observed, entry) = plan(callbackCommand = "data get storage mcfpp:system stack_frame[1]")
        assertContains(observed, "run data modify storage mcfpp:system stack_frame[0].temp_1 set from")
        assertTrue("stack_frame prepend" in observed && "stack_frame[1].temp_1" in entry)
    }

    @Test fun constructsRuntimeRecordsAtTheirDestinations() {
        val main = planRecord()
        assertContains(main, """stack_frame[0].output set value {"label":"run","nested":{}}""")
        assertContains(main, "stack_frame[0].output.nested.value set from storage mcfpp:system stack_frame[0].input")
        assertContains(main, "stack_frame[0].wrapper.value set from storage mcfpp:system stack_frame[0].output")
        assertFalse("function demo:factory" in main || "temp_1" in main || "temp_2" in main)
    }

    @Test fun preservesOverlappingInputsAndObservedTemporaryRecords() {
        val overlap = planRecord(input = "output.nested.value")
        assertContains(overlap, "stack_frame[0].output set from storage mcfpp:system stack_frame[0].temp_1")
        val observed = planRecord(after = "data get storage mcfpp:system stack_frame[0]")
        assertContains(observed, "stack_frame[0].output set from storage mcfpp:system stack_frame[0].temp_1")
        assertContains(planRecord(writableFactory = false), "function demo:factory")
    }

    @Test fun preservesTheLiteralFallbackOfAnOptionalRead() {
        val main = "demo/function/main.mcfunction"
        val resources = mapOf(
            main to """
                data modify storage mcfpp:system stack_frame prepend value {}
                data modify storage mcfpp:system stack_frame[0].input set from storage demo:arguments input
                data modify storage mcfpp:system stack_frame prepend value {}
                data modify storage mcfpp:system stack_frame[0].record set from storage mcfpp:system stack_frame[1].input
                function demo:read_or_default
                data modify storage mcfpp:system stack_frame[1].output set from storage mcfpp:system stack_frame[0].return
                data remove storage mcfpp:system stack_frame[0]
                data get storage mcfpp:system stack_frame[0].output
                data remove storage mcfpp:system stack_frame[0]
            """.trimIndent(),
            "demo/function/read_or_default.mcfunction" to """
                data modify storage mcfpp:system stack_frame[0].return set value 7
                data modify storage mcfpp:system stack_frame[0].return set from storage mcfpp:system stack_frame[0].record.amount
                return 1
            """.trimIndent(),
        ).mapValues { it.value.encodeToByteArray() }
        val replacement = planFrames(resources, resources.keys, emptyList(), OptimizationConfig())
            .getValue(main).decodeToString()
        assertContains(replacement, "stack_frame[0].output set value 7\n" +
            "data modify storage mcfpp:system stack_frame[0].output set from storage mcfpp:system stack_frame[0].input.amount")
        assertFalse("function demo:read_or_default" in replacement)
    }

    @Test fun forwardsAnInlinedOptionalReadToTheRuntimeSum() {
        val config = OptimizationConfig(disabledPasses = setOf(PassIds.CONSTANTS))
        val commands = """
            data modify storage mcfpp:system stack_frame prepend value {coordinates:{x:5,y:8}}
            execute store result score temp_1 out run data get storage mcfpp:system stack_frame[0].coordinates.x 1
            execute store result score temp_2 out run data get storage mcfpp:system stack_frame[0].coordinates.y 1
            scoreboard players operation temp_1 out += temp_2 out
            data modify storage mcfpp:system stack_frame[0].reward set value {}
            execute store result storage mcfpp:system stack_frame[0].reward.amount int 1 run scoreboard players get temp_1 out
            data modify storage mcfpp:system stack_frame prepend value {}
            data modify storage mcfpp:system stack_frame[0].record set from storage mcfpp:system stack_frame[1].reward
            function demo:optional
            data modify storage mcfpp:system stack_frame[1].temp_3 set from storage mcfpp:system stack_frame[0].return
            data remove storage mcfpp:system stack_frame[0]
            execute store result score temp_4 out run data get storage mcfpp:system stack_frame[0].temp_3 1
            tellraw @a {"type":"score","score":{"name":"temp_4","objective":"out"}}
        """.trimIndent()
        val optional = """
            data modify storage mcfpp:system stack_frame[0].return set value 7
            data modify storage mcfpp:system stack_frame[0].return set from storage mcfpp:system stack_frame[0].record.amount
            return 1
        """.trimIndent()
        val pop = "data remove storage mcfpp:system stack_frame[0]"
        val output = linked("$commands\n$pop", config, mapOf("optional" to optional))
        val sum = output.filterIsInstance<MirInstruction.ScoreOp>().single { it.op == "+=" }
        val print = output.filterIsInstance<MirInstruction.Tellraw>().single()
        val score = JSON.parseObject(print.payload).getJSONObject("score")
        assertEquals(sum.target, MirLocation.Score(score.getString("name"), score.getString("objective")))
        assertFalse(output.map(MirCodec::render).any { ".reward" in it || "set value 7" in it }, output.toString())
        assertEquals(2, output.filterIsInstance<MirInstruction.Execute>().count {
            val store = it.clauses.singleOrNull() as? ExecuteClause.StoreScore
            val load = it.body as? MirInstruction.DataGet
            store?.kind == StoreKind.RESULT && !store.score.isSelectorOrWildcard &&
                load?.target?.nbtAddress()?.target is MirLocation.NbtTarget.Storage
        })

        val observed = linked("$commands\ndata get storage mcfpp:system stack_frame[0].reward.amount\n$pop", config,
            mapOf("optional" to optional))
        assertTrue(observed.map(MirCodec::render).any { it.startsWith("execute store result storage") && ".reward.amount" in it })
        assertEquals(print, observed.filterIsInstance<MirInstruction.Tellraw>().single())

        val noControl = config.copy(disabledPasses = config.disabledPasses + PassIds.CONTROL)
        val retained = linked("$commands\n$pop", noControl, mapOf("optional" to optional))
        val writes = retained.filterIsInstance<MirInstruction.DataModify>().filter { it.mode == DataModifyMode.SET }
        val seed = writes.single { it.source == DataSource.Value("7") }
        assertTrue(writes.any {
            it.target == seed.target && (it.source as? DataSource.From)?.location?.render()?.endsWith(".reward.amount") == true
        })
    }

    @Test fun joinsPresenceAcrossReturnsAndRespectsFailedCopiesAndUnknownWrites() {
        val frame = "storage mcfpp:system stack_frame[0]"
        val source = """
            data modify storage mcfpp:system stack_frame prepend value {item:{amount:0},missing:{}}
            data modify $frame.item.amount set from $frame.missing.amount
            execute if data $frame.item.amount run say present
            execute unless data $frame.item.amount run say wrong
            function demo:rewrite
            execute if data $frame.item.amount run say joined
            execute if score flag out matches 1 run data remove $frame.item.amount
            execute unless data $frame.item.amount run say maybe-missing
            data modify $frame.item set value {amount:0}
            function demo:unknown
            execute if data $frame.item.amount run say after-call
            data remove $frame.item.amount
            execute unless data $frame.item.amount run say deleted
            data remove $frame
        """.trimIndent()
        val rewrite = """
            execute if score flag out matches 0 run return 0
            data modify $frame.item set value {amount:1}
        """.trimIndent()
        val output = linked(source, helpers = mapOf("rewrite" to rewrite)).map(MirCodec::render)
        assertContains(output, "say present")
        assertFalse(output.any { "say wrong" in it })
        assertContains(output, "say joined")
        assertContains(output, "execute unless data $frame.item.amount run say maybe-missing")
        assertContains(output, "execute if data $frame.item.amount run say after-call")
        assertContains(output, "say deleted")
    }

    @Test fun failedDataConditionPreservesItsPrecedingStore() {
        val frame = "storage mcfpp:system stack_frame[0]"
        val store = "execute store success score s obj if data $frame.missing run say unreachable"
        val storeNbt = "execute store result $frame.stored int 1 if data $frame.missing run say unreachable"
        val source = """
            data modify storage mcfpp:system stack_frame prepend value {stored:{previous:1}}
            scoreboard players set s obj 1
            $store
            execute if score s obj matches 1 run say wrong
            execute if score s obj matches 0 run say cleared
            $storeNbt
            execute if data $frame.stored.previous run say previous
            data remove $frame
        """.trimIndent().lines().map(MirCodec::parse)
        val output = MirStorageFacts(emptyMap(), "demo:main").simplify(source).map(MirCodec::render)
        assertContains(output, store)
        assertContains(output, storeNbt)
        assertContains(output, "say cleared")
        assertFalse(output.any { "say wrong" in it })
        assertFalse("say previous" in output)
    }

    private fun linked(main: String, config: OptimizationConfig = OptimizationConfig(),
                       helpers: Map<String, String> = emptyMap()): List<MirInstruction> {
        val path = "demo/function/main.mcfunction"
        val resources = (helpers.mapKeys { "demo/function/${it.key}.mcfunction" } + (path to main))
            .mapValues { it.value.encodeToByteArray() }
        val output = resources + planFrames(resources, resources.keys, emptyList(), config)
        return output.getValue(path).decodeToString().lineSequence().filter(String::isNotBlank).map { MirCodec.parse(it).op }.toList()
    }

    @Test fun inlinesRuntimeScoreComputationWithoutConstantPropagation() {
        val main = "demo/function/main.mcfunction"
        val resources = mapOf(
            main to """
                data modify storage mcfpp:system stack_frame prepend value {}
                data modify storage mcfpp:system stack_frame prepend value {}
                data modify storage mcfpp:system stack_frame[0].this set from storage mcfpp:system stack_frame[1].input
                function demo:sum
                data modify storage mcfpp:system stack_frame[1].temp_1 set from storage mcfpp:system stack_frame[0].return
                data remove storage mcfpp:system stack_frame[0]
                data modify storage mcfpp:system stack_frame[0].temp_2 set value {}
                data modify storage mcfpp:system stack_frame[0].temp_2.value set from storage mcfpp:system stack_frame[0].temp_1
                data modify storage mcfpp:system stack_frame[0].sum set from storage mcfpp:system stack_frame[0].temp_2
                data get storage mcfpp:system stack_frame[0].sum.value
                data remove storage mcfpp:system stack_frame[0]
            """.trimIndent(),
            "demo/function/sum.mcfunction" to """
                execute store result score left out run data get storage mcfpp:system stack_frame[0].this.left 1
                execute store result score right out run data get storage mcfpp:system stack_frame[0].this.right 1
                scoreboard players operation left out += right out
                execute store result storage mcfpp:system stack_frame[0].return int 1 run scoreboard players get left out
                return 1
            """.trimIndent(),
        ).mapValues { it.value.encodeToByteArray() }
        val config = OptimizationConfig(disabledPasses = setOf(PassIds.CONSTANTS))
        val output = planFrames(resources, resources.keys, emptyList(), config).getValue(main).decodeToString()
        assertContains(output, "run data get storage mcfpp:system stack_frame[0].input.left 1")
        assertContains(output, "run data get storage mcfpp:system stack_frame[0].input.right 1")
        assertContains(output, "execute store result storage mcfpp:system stack_frame[0].sum.value int 1 run scoreboard players get left out")
        assertFalse("function demo:sum" in output || "temp_1" in output || "temp_2" in output)
        val noInline = config.copy(disabledPasses = config.disabledPasses + PassIds.INLINE)
        val retained = resources + planFrames(resources, resources.keys, emptyList(), noInline)
        assertContains(retained.getValue(main).decodeToString(), "function demo:sum")
    }

    private fun planRecord(input: String = "input", after: String = "say done", writableFactory: Boolean = true): String {
        val main = "demo/function/main.mcfunction"
        val factory = "demo/function/factory.mcfunction"
        val resources = mapOf(
            main to """
                data modify storage mcfpp:system stack_frame prepend value {output:{nested:{}}}
                data modify storage mcfpp:system stack_frame[0].input set from storage demo:arguments input
                data modify storage mcfpp:system stack_frame[0].output.nested.value set from storage demo:arguments alternate
                data modify storage mcfpp:system stack_frame prepend value {label:"run"}
                data modify storage mcfpp:system stack_frame[0].source set from storage mcfpp:system stack_frame[1].$input
                function demo:factory
                data modify storage mcfpp:system stack_frame[1].temp_1 set from storage mcfpp:system stack_frame[0].return
                data remove storage mcfpp:system stack_frame[0]
                data modify storage mcfpp:system stack_frame[0].output set from storage mcfpp:system stack_frame[0].temp_1
                data modify storage mcfpp:system stack_frame[0].temp_2 set value {}
                data modify storage mcfpp:system stack_frame[0].temp_2.value set from storage mcfpp:system stack_frame[0].output
                data modify storage mcfpp:system stack_frame[0].wrapper set from storage mcfpp:system stack_frame[0].temp_2
                $after
                data remove storage mcfpp:system stack_frame[0]
            """.trimIndent(),
            factory to """
                data modify storage mcfpp:system stack_frame[0].record set value {nested:{}}
                data modify storage mcfpp:system stack_frame[0].record.label set from storage mcfpp:system stack_frame[0].label
                data modify storage mcfpp:system stack_frame[0].record.nested.value set from storage mcfpp:system stack_frame[0].source
                data modify storage mcfpp:system stack_frame[0].return set from storage mcfpp:system stack_frame[0].record
                return 1
            """.trimIndent(),
        ).mapValues { it.value.encodeToByteArray() }
        val writable = if (writableFactory) resources.keys else setOf(main)
        val output = resources + planFrames(resources, writable, emptyList(), OptimizationConfig())
        return output.getValue(main).decodeToString()
    }

    private fun plan(afterRead: String = "say done", callbackCommand: String = "data get storage mcfpp:system stack_frame[0].value"): Pair<String, String> {
        val main = "demo/function/main.mcfunction"
        val entry = "demo/function/entry.mcfunction"
        val callback = Function("entry", "demo", null).apply {
            nbtReadCallback = NbtReadCallback("demo:callback", "value", "temp_1", MirLocation.Nbt(MirLocation.NbtTarget.Storage("in:values"), NbtPathParser.parse("number")!!))
        }
        val resources = mapOf(
            main to """
                data modify storage mcfpp:system stack_frame prepend value {unused:"a"}
                scoreboard objectives add out dummy
                data remove storage mcfpp:system stack_frame[0].temp_1
                scoreboard players set temp_2 mcfpp_boolean 0
                execute store success score temp_2 mcfpp_boolean run data modify storage mcfpp:system stack_frame[0].temp_1 set from storage in:values number
                execute if score temp_2 mcfpp_boolean matches 0 run data remove storage mcfpp:system stack_frame[0].temp_1
                execute if score temp_2 mcfpp_boolean matches 1 run function demo:entry
                $afterRead
                data modify storage mcfpp:system stack_frame[0].number set value 7.5f
                data modify storage mcfpp:frames "demo:half" set value {}
                data modify storage mcfpp:frames "demo:half".value set from storage mcfpp:system stack_frame[0].number
                function demo:half
                tellraw @a {nbt:'"demo:half".return',storage:"mcfpp:frames",plain:true}
                data remove storage mcfpp:system stack_frame[0]
            """.trimIndent(),
            entry to """
                data modify storage mcfpp:system stack_frame prepend value {local:1}
                data modify storage mcfpp:system stack_frame[0].value set from storage mcfpp:system stack_frame[1].temp_1
                function demo:callback
                data remove storage mcfpp:system stack_frame[0]
            """.trimIndent(),
            "demo/function/callback.mcfunction" to callbackCommand,
            "demo/function/half.mcfunction" to """
                scoreboard players operation one out *= two out
                data modify storage mcfpp:frames "demo:half".values append compute default integer {type:"minecraft:score",target:{type:"minecraft:fixed",name:"one"},score:"out"}
                data modify storage mcfpp:frames "demo:half".return set from storage mcfpp:frames "demo:half".value
            """.trimIndent(),
        ).mapValues { it.value.encodeToByteArray() }
        val output = resources + planFrames(resources, setOf(main, entry), listOf(callback), OptimizationConfig())
        return output.getValue(main).decodeToString() to output.getValue(entry).decodeToString()
    }
}
