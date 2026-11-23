package top.mcfpp.test

import com.alibaba.fastjson2.JSON
import top.mcfpp.model.function.Function
import top.mcfpp.optimization.*
import top.mcfpp.optimization.mir.*
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LinkedFramePlanningTest {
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
            styled, live, legacy), MinecraftCleanup.run(commands.map(MinecraftLowering::lower)).map(MinecraftInstruction::render))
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
        val sum = output.filterIsInstance<MinecraftInstruction.ScoreOperation>().single { it.operation == "+=" }
        val print = output.single { it.render().startsWith("tellraw ") }
        val score = JSON.parseObject(MinecraftLowering.tokens(print.render()).last()).getJSONObject("score")
        assertEquals(sum.target, MinecraftLocation.Score(score.getString("name"), score.getString("objective")))
        assertFalse(output.any { ".reward" in it.render() || "set value 7" in it.render() }, output.toString())
        assertEquals(2, output.filterIsInstance<MinecraftInstruction.Execute>().count { it.loadsStorageScore() })

        val observed = linked("$commands\ndata get storage mcfpp:system stack_frame[0].reward.amount\n$pop", config,
            mapOf("optional" to optional))
        assertTrue(observed.any { it.render().startsWith("execute store result storage") && ".reward.amount" in it.render() })
        assertEquals(print, observed.single { it.render().startsWith("tellraw ") })

        val noControl = config.copy(disabledPasses = config.disabledPasses + PassIds.CONTROL)
        val retained = linked("$commands\n$pop", noControl, mapOf("optional" to optional))
        val seed = retained.filterIsInstance<MinecraftInstruction.Data>().single { it.suffix == listOf("set", "value", "7") }
        assertTrue(retained.filterIsInstance<MinecraftInstruction.Data>().any {
            it.target == seed.target && it.suffix.lastOrNull()?.endsWith(".reward.amount") == true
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
        val output = linked(source, helpers = mapOf("rewrite" to rewrite)).map(MinecraftInstruction::render)
        assertContains(output, "say present")
        assertFalse(output.any { "say wrong" in it })
        assertContains(output, "say joined")
        assertContains(output, "execute unless data $frame.item.amount run say maybe-missing")
        assertContains(output, "execute if data $frame.item.amount run say after-call")
        assertContains(output, "say deleted")
    }

    private fun linked(main: String, config: OptimizationConfig = OptimizationConfig(),
                       helpers: Map<String, String> = emptyMap()): List<MinecraftInstruction> {
        val path = "demo/function/main.mcfunction"
        val resources = (helpers.mapKeys { "demo/function/${it.key}.mcfunction" } + (path to main))
            .mapValues { it.value.encodeToByteArray() }
        val output = resources + planFrames(resources, resources.keys, emptyList(), config)
        return output.getValue(path).decodeToString().lineSequence().filter(String::isNotBlank).map(MinecraftLowering::lower).toList()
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
                data modify storage mcfpp:system stack_frame prepend value {input:7,output:{nested:{value:8}}}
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
