package top.mcfpp.test.entity

import com.alibaba.fastjson2.JSONObject
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.CompilerBehaviorConfig
import top.mcfpp.UuidOriginMode
import top.mcfpp.io.DatapackCreator
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.ScoreCommandExecutor
import top.mcfpp.test.util.ContextCommandExecutor
import top.mcfpp.test.util.ContextEntity
import top.mcfpp.test.util.ContextPosition
import top.mcfpp.test.util.ContextRotation
import top.mcfpp.test.util.DatapackSandbox263
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.primitive.FloatTag
import top.mcfpp.nbt.tags.primitive.IntTag
import top.mcfpp.nbt.tags.primitive.StringTag

class DisplaySchedulerTest {
    private val identityTransform = "{translation:[0f,0f,0f],scale:[1f,1f,1f],left_rotation:[0f,0f,0f,1f],right_rotation:[0f,0f,0f,1f]}"
    private val displayDefaults get() = mapOf("transformation" to Tag.toNBT(identityTransform))

    @Test fun schedulerFramesStayWhenTheCallbackCanObserveThem() = fixture("""
        func main() {
            tick { frame ->
                /execute if data storage mcfpp:system stack_frame[1] run scoreboard players set seen fixture 1
                return false
            }
        }
    """.trimIndent(), "26.3") { functions ->
        val tick = functions.getValue("default:__scheduleru2ftick")
        assertEquals("data modify storage mcfpp:system stack_frame prepend value {}", tick.first())
        assertEquals("data remove storage mcfpp:system stack_frame[0]", tick.last())
        assertTrue(functions.values.flatten().any { it ==
            "execute if data storage mcfpp:system stack_frame[1] run scoreboard players set seen fixture 1" })
    }

    @Test fun integerScalarWritesPreserveFractionsNegativeValuesAndSingleEvaluation() {
        for (version in listOf("1.21.8", "26.3")) fixture("""
            func next():int {
                /scoreboard players add calls fixture 1
                return -25
            }
            func update(frame: int) {
                const display = entityByUUID<ItemDisplay>("0-0-0-0-1")
                display.transform.y = (50 - frame) / 50.0
                display.transform.scale.x = frame * 0.5
                display.transform.scale.y = frame
                display.transform.z = next() / 4.0
            }
            func main() {
                /scoreboard objectives add fixture dummy
                /scoreboard players set calls fixture 0
                update(25)
            }
        """.trimIndent(), version) { functions ->
            val machine = ContextCommandExecutor(listOf("function default:load", "function default.test:main"), functions,
                entities = listOf(ContextEntity("display", "minecraft:item_display", position = ContextPosition(0.0, 0.0, 0.0),
                    rotation = ContextRotation(0.0, 0.0), uuid = java.util.UUID.fromString("0-0-0-0-1"), nbt = displayDefaults)),
                macros = functions.filterValues { body -> body.any { it.startsWith('$') } }.mapValues { it.value.joinToString("\n") })
            assertEquals(FloatTag(0.5f), machine.readEntity("display", "transformation.translation[1]"))
            assertEquals(FloatTag(-6.25f), machine.readEntity("display", "transformation.translation[2]"))
            assertEquals(FloatTag(12.5f), machine.readEntity("display", "transformation.scale[0]"))
            assertEquals(FloatTag(25f), machine.readEntity("display", "transformation.scale[1]"))
            assertEquals(1, machine.values["calls fixture"])
        }
    }

    @Test fun nestedRegistrationsWaitUntilTheNextTickAndInvalidRuntimeDelaysAreSkipped() = fixture("""
        func register(delay: int) {
            loop(delay) { frame ->
                /scoreboard players add repeated fixture 1
                return frame < 1
            }
            schedule(delay) {
                /scoreboard players add delayed fixture 1
            }
        }
        func main() {
            /scoreboard players set repeated fixture 0
            /scoreboard players set delayed fixture 0
            /scoreboard players set nested fixture 0
            register(2)
            register(0)
            register(-1)
            tick { frame ->
                schedule(1) {
                    /scoreboard players add nested fixture 1
                }
                return false
            }
        }
    """.trimIndent(), "26.3") { functions ->
        val idleTick = functions.getValue("default:__tick").single()
        assertTrue(idleTick.startsWith("execute if data storage default:scheduler queued[0] run function "))
        val batch = functions.getValue("default:__scheduleru2fbatch")
        assertEquals(1, batch.count { it == "data remove storage default:scheduler active[0]" })
        assertTrue(functions.values.flatten().any { it.startsWith("data modify storage default:scheduler active[0].state.remaining set compute") })
        assertFalse(batch.any { it.startsWith("data modify storage default:scheduler current set from") })
        val idle = ContextCommandExecutor(listOf("function default:__tick"), functions)
        assertEquals(listOf("function default:__tick", idleTick), idle.executed)

        val commands = listOf("scoreboard objectives add fixture dummy", "function default.test:main",
            "function default:__tick", "scoreboard players operation nested_first fixture = nested fixture",
            "function default:__tick", "function default:__tick",
            "scoreboard players operation before_second fixture = repeated fixture",
            "function default:__tick", "function default:__tick")
        val machine = ScoreCommandExecutor(commands, functions, commandBudget = 50_000)
        assertEquals(1, machine.values["before_second fixture"])
        assertEquals(2, machine.values["repeated fixture"])
        assertEquals(2, machine.values["delayed fixture"])
        assertEquals(0, machine.values["nested_first fixture"])
        assertEquals(1, machine.values["nested fixture"])
        assertEquals(3, machine.messages.count { it == "Invalid scheduler delay or interval" })
    }

    @Test fun dynamicUUIDsRoundTripSignedWordsAndResolveDirectTargets() = fixture("""
        func update(input: string) {
            var id = UUID(input)
            var payload: nbt = {UUID: id}
            /data modify storage fixture:uuid parsed append from storage mcfpp:system stack_frame[0].payload.UUID
            var display = entityByUUID<ItemDisplay>(id)
            display.transform.y = 2.0
        }
        func updateTextRef(input: string) {
            var display = entityByUUID<ItemDisplay>(input)
            display.transform.x = 3.0
        }
        func main() {
            /data modify storage fixture:uuid parsed set value []
            update("0-0-0-0-1")
            update("ffffffff-ffff-ffff-ffff-ffffffffffff")
            update("12345678-abcd-ef01-2345-6789abcdef01")
            update("0-0-0-0-9")
            updateTextRef("0-0-0-0-1")
        }
    """.trimIndent(), "26.3", UuidOriginMode.GLOBAL_CHECKED) { functions ->
        val ids = listOf("0-0-0-0-1", "ffffffff-ffff-ffff-ffff-ffffffffffff", "12345678-abcd-ef01-2345-6789abcdef01")
        assertTrue(functions.values.flatten().any { it.contains(" on origin run ") })
        assertTrue(functions.keys.none { ":uuid_text_" in it })
        assertEquals(1, functions.values.flatten().count { "summon minecraft:item " in it })
        assertTrue(functions.filterKeys { ":uuid_recover_" in it }.values.flatten().any {
            it.startsWith("return run function mcfpp:dynamic/") && " with storage mcfpp:system stack_frame[" in it
        })
        val displays = ids.mapIndexed { index, id -> ContextEntity("display$index", "minecraft:item_display",
            position = ContextPosition(0.0, 0.0, 0.0), rotation = ContextRotation(0.0, 0.0),
            dimension = if (index == 1) "minecraft:the_nether" else "minecraft:overworld", uuid = java.util.UUID.fromString(id),
            nbt = displayDefaults) }
        val macros = functions.filterValues { body -> body.any { it.startsWith('$') } }.mapValues { it.value.joinToString("\n") }
        for (carrierChunkReady in listOf(true, false)) {
            val machine = ContextCommandExecutor(listOf("function default:load", "function default.test:main"), functions,
                entities = displays, macros = macros, commandBudget = 100_000,
                chunkLoaded = { dimension, x, z -> carrierChunkReady || dimension != "minecraft:overworld" || x != 0 || z != 0 })
            assertEquals(if (carrierChunkReady) 1 else 0, machine.executed.count { it.startsWith("summon minecraft:item ") })
            for (index in ids.indices) {
                assertEquals(top.mcfpp.util.MCUUID(java.util.UUID.fromString(ids[index])).uuidNBT,
                    machine.readStorage("fixture:uuid", "parsed[$index]"))
                assertEquals(FloatTag(2f), machine.readEntity("display$index", "transformation.translation[1]"))
            }
            assertEquals(FloatTag(3f), machine.readEntity("display0", "transformation.translation[0]"))
        }
    }

    @Test fun ephemeralAccessCleansUpAfterLiveAndMissingOrigins() = fixture("""
        entity Marker: BlockDisplay {
            entity var count: int = 1
            entity func visit() {
                /tag @s add visited
            }
        }
        func update(display: EntityRef<Marker>) {
            display.visit()
            var count = display.count
            /data modify storage fixture:state counts append value ${'$'}{count}
        }
        func main() {
            /data modify storage fixture:state counts set value []
            update(entityByUUID<Marker>("00000000-0000-0000-0000-000000000001"))
            update(entityByUUID<Marker>(UUID("00000000-0000-0000-0000-000000000002")))
        }
    """.trimIndent(), "26.3", UuidOriginMode.EPHEMERAL) { functions ->
        val machine = ContextCommandExecutor(listOf("function default:load", "function default.test:main"), functions,
            entities = listOf(ContextEntity("display", "minecraft:block_display", position = ContextPosition(0.0, 0.0, 0.0),
                rotation = ContextRotation(0.0, 0.0), uuid = java.util.UUID(0, 1),
                nbt = mapOf("data" to top.mcfpp.nbt.tags.Tag.toNBT("""{mcfpp:{"default.test:Marker":{count:7}}}""")))),
            macros = functions.filterValues { body -> body.any { it.startsWith('$') } }.mapValues { it.value.joinToString("\n") })
        assertEquals(setOf("visited"), machine.entities.single().tags)
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(7), machine.readStorage("fixture:state", "counts[0]"))
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(0), machine.readStorage("fixture:state", "counts[1]"))
        assertEquals(listOf("display"), machine.entities.map { it.name })
        assertEquals(4, machine.executed.count { it == "kill @s" })
        assertTrue(functions.values.flatten().none { "forceload" in it || "unless data" in it && "[3]" in it })
    }

    @Test fun legacyFloatValuesWriteVanillaFloatTags() = fixture("""
        func update(input: float) {
            entityByUUID<ItemDisplay>("0-0-0-0-1").transform.y = input
        }
        func main() { update(-2.25) }
    """.trimIndent(), "1.21.8") { functions ->
        val machine = ContextCommandExecutor(listOf("function default.test:main"), functions,
            entities = listOf(ContextEntity("display", "minecraft:item_display", position = ContextPosition(0.0, 0.0, 0.0),
                rotation = ContextRotation(0.0, 0.0), uuid = java.util.UUID.fromString("0-0-0-0-1"), nbt = displayDefaults)),
            macros = functions.filterValues { body -> body.any { it.startsWith('$') } }.mapValues { it.value.joinToString("\n") },
            commandBudget = 100_000)
        assertEquals(FloatTag(-2.25f), machine.readEntity("display", "transformation.translation[1]"))
    }

    @Test fun delayedEntityReferencesOwnDynamicUUIDOperandsAfterTheCreatorReturns() = fixture("""
        func start(input: string) {
            var display = entityByUUID<ItemDisplay>(input)
            tick { frame ->
                display.transform.y = frame * 1.0
                return frame < 1
            }
        }
        func main() {
            start("0-0-0-0-1")
            start("0-0-0-0-2")
        }
    """.trimIndent(), "26.3") { functions ->
        val machine = ContextCommandExecutor(listOf("function default:load", "function default.test:main") +
            List(3) { "function default:__tick" }, functions,
            entities = (1..2).map { id -> ContextEntity("display$id", "minecraft:item_display", position = ContextPosition(0.0, 0.0, 0.0),
                rotation = ContextRotation(0.0, 0.0), uuid = java.util.UUID.fromString("0-0-0-0-$id"), nbt = displayDefaults) },
            macros = functions.filterValues { body -> body.any { it.startsWith('$') } }.mapValues { it.value.joinToString("\n") },
            commandBudget = 100_000)
        for (id in 1..2) assertEquals(FloatTag(1f), machine.readEntity("display$id", "transformation.translation[1]"))
    }

    @Test fun completeBounceSummonsTheDisplayUpdatesEachFrameAndStopsAtZero(@TempDir root: Path) {
        val source = Files.readString(Path.of("examples/display-animation/src/main.mcfpp"))
        for (version in listOf("1.21.8", "26.3")) fixture(source, version, output = root.resolve(version)) { functions ->
            val output = root.resolve(version)
            if (version == "26.3") assertTrue(functions.getValue("default:__scheduleru2ftick").none {
                "mcfpp:system stack_frame" in it
            })
            val commands = mutableListOf("function default:load", "function default.test:main")
            val displaySelector = if (version == "26.3") "@e[type=minecraft:item_display,limit=1]" else "0-0-0-0-1"
            // The legacy test interpreter does not populate the display's built-in NBT on summon.
            if (version != "26.3") commands += "data modify entity $displaySelector transformation set value $identityTransform"
            repeat(51) { frame ->
                commands += "function default:__tick"
                commands += "data modify storage fixture:animation height_$frame set from entity $displaySelector transformation.translation[1]"
            }
            commands += "function default:__tick"
            val heights = if (version == "26.3") {
                assumeTrue(Files.isRegularFile(DatapackSandbox263.jar), "The bundled Datapack Sandbox is required for 26.3")
                val pack = Files.walk(output).use { paths ->
                    paths.filter { it.fileName.toString() == "pack.mcmeta" }.findFirst().orElseThrow().parent
                }
                val snapshot = DatapackSandbox263.snapshot(output, pack, commands,
                    extra = arrayOf("--max-snapshot-bytes=16000000"))
                val display = snapshot.getJSONArray("entities").filterIsInstance<JSONObject>()
                    .single { it.getString("type") == "minecraft:item_display" }
                assertEquals(0f, display.getJSONObject("nbt").getJSONObject("transformation").getJSONArray("translation").getFloatValue(1))
                val storages = snapshot.getJSONObject("storage")
                assertEquals(0, storages.getJSONObject("default:scheduler").getJSONArray("queued").size)
                val samples = storages.getJSONObject("fixture:animation")
                (0..50).map { assertNotNull(samples.getFloat("height_$it")) }
            } else {
                val machine = ContextCommandExecutor(commands, functions,
                    macros = functions.filterValues { body -> body.any { it.startsWith('$') } }.mapValues { it.value.joinToString("\n") },
                    commandBudget = 20_000 * 53)
                val displays = machine.entities.filter { it.type == "minecraft:item_display" }
                assertEquals(1, displays.size)
                assertEquals(FloatTag(0f), machine.readEntity(displays.single().name, "transformation.translation[1]"))
                assertEquals(0, (machine.readStorage("default:scheduler", "queued") as top.mcfpp.nbt.tags.collection.ListTag).size)
                (0..50).map { (machine.readStorage("fixture:animation", "height_$it") as FloatTag).value }
            }
            for (frame in 0..50) {
                var t = frame / 50f
                val n = 7.5625f
                val d = 2.75f
                val bounced = when {
                    t < 1f / d -> n * t * t
                    t < 2f / d -> { t -= 1.5f / d; n * t * t + 0.75f }
                    t < 2.5f / d -> { t -= 2.25f / d; n * t * t + 0.9375f }
                    else -> { t -= 2.625f / d; n * t * t + 0.984375f }
                }
                assertEquals((1f - bounced) * 4f, heights[frame], 0.00001f, "frame $frame")
            }
        }
    }

    @Test fun runtimeTypeChecksAndDisplayPropertiesOperateOnTheRealTargets() = fixture("""
        import mcfpp.minecraft.entity:*
        import mcfpp.minecraft.item:*
        import mcfpp.minecraft.other:*
        func main() {
            const display = entityByUUID<ItemDisplay>("0-0-0-0-1")
            display.transform.y = 2.25
            var scale = DisplayVector3()
            scale.x = 1.0
            scale.y = 2.0
            scale.z = 3.0
            display.transform.scale = scale
            display.transform.scale.x = 3.0
            var rotation = DisplayQuaternion()
            rotation.z = 1.0
            rotation.w = 0.0
            display.transform.leftRotation = rotation
            display.billboard = DisplayBillboard.center
            display.billboard.tryRead { mode ->
                nbtStorageRef<string>("fixture:display", "billboardName").set(mode.identifier)
            }
            display.itemDisplayMode = ItemDisplayMode.gui
            var brightness = DisplayBrightness()
            brightness.block = 7
            brightness.sky = 15
            display.brightness = brightness
            var shownItem: ItemStackData = {id: "minecraft:diamond", count: 1, components: {}}
            display.item = shownItem
            if (display.exists() && display.checkType<ItemDisplay>() && display.checkType<DisplayEntity>()) {
                /say correct-type
            }
            const wrong = entityByUUID<Zombie>("0-0-0-0-1")
            if (!wrong.checkType<Zombie>()) {
                /say checked-runtime-type
            }
            if (!entityByUUID("0-0-0-0-9").checkType<ItemDisplay>()) {
                /say missing-type
            }
            display.transform.y.tryRead { value ->
                /data modify storage fixture:display y set from storage mcfpp:system stack_frame[0].value
            }
            display.viewRange.tryRead { value ->
                /data modify storage fixture:display view set from storage mcfpp:system stack_frame[0].value
            }
            const label = entityByUUID<TextDisplay>("0-0-0-0-2")
            label.text = "hello"
            label.textOpacity = 200
            label.background = 0
            label.alignment = TextAlignment.left
            label.shadow = true
            const block = entityByUUID<BlockDisplay>("0-0-0-0-3")
            var state: BlockState = {Name: "minecraft:oak_log", Properties: {axis: "x"} as nbt}
            block.blockState = state
        }
    """.trimIndent(), "26.3") { functions ->
        fun entity(id: Int, type: String, nbt: Map<String, Tag<*>> = emptyMap()) = ContextEntity("display$id", type,
            position = ContextPosition(0.0, 0.0, 0.0), rotation = ContextRotation(0.0, 0.0),
            uuid = java.util.UUID.fromString("0-0-0-0-$id"), nbt = nbt)
        val transformation = Tag.toNBT("{translation:[1f,4f,3f],scale:[2f,2f,2f],left_rotation:[0f,0f,0f,1f],right_rotation:[0f,0f,0f,1f]}")
        assertFalse(functions.values.flatten().any { "unless data entity @s transformation" in it })
        val viewReads = functions.values.flatMap { body -> body.zipWithNext().filter { "set from entity @s view_range" in it.second } }
        assertTrue(viewReads.isNotEmpty())
        for ((seed, read) in viewReads) assertEquals(read.substringBefore(" set from") + " set value 1.0f", seed)
        val machine = ContextCommandExecutor(listOf("function default:load", "function default.test:main"), functions, entities = listOf(
            entity(1, "minecraft:item_display", mapOf("transformation" to transformation)), entity(2, "minecraft:text_display"),
            entity(3, "minecraft:block_display")), macros = Project.macroFunction.toMap())
        assertEquals(listOf("correct-type", "checked-runtime-type", "missing-type"), machine.messages)
        assertEquals(FloatTag(1f), machine.readEntity("display1", "transformation.translation[0]"))
        assertEquals(FloatTag(2.25f), machine.readEntity("display1", "transformation.translation[1]"))
        assertEquals(FloatTag(3f), machine.readEntity("display1", "transformation.scale[0]"))
        assertEquals(FloatTag(2f), machine.readEntity("display1", "transformation.scale[1]"))
        assertEquals(FloatTag(3f), machine.readEntity("display1", "transformation.scale[2]"))
        assertEquals(FloatTag(1f), machine.readEntity("display1", "transformation.left_rotation[2]"))
        assertEquals(FloatTag(0f), machine.readEntity("display1", "transformation.left_rotation[3]"))
        assertEquals(StringTag("center"), machine.readEntity("display1", "billboard"))
        assertEquals(StringTag("center"), machine.readStorage("fixture:display", "billboardName"))
        assertEquals(StringTag("gui"), machine.readEntity("display1", "item_display"))
        assertEquals(IntTag(15), machine.readEntity("display1", "brightness.sky"))
        assertEquals(StringTag("minecraft:diamond"), machine.readEntity("display1", "item.id"))
        assertEquals(FloatTag(2.25f), machine.readStorage("fixture:display", "y"))
        assertEquals(FloatTag(1f), machine.readStorage("fixture:display", "view"))
        assertEquals(StringTag("hello"), machine.readEntity("display2", "text"))
        assertEquals(StringTag("left"), machine.readEntity("display2", "alignment"))
        assertEquals((-56).toByte(), machine.readEntity("display2", "text_opacity").value)
        assertEquals(StringTag("minecraft:oak_log"), machine.readEntity("display3", "block_state.Name"))
        assertEquals(StringTag("x"), machine.readEntity("display3", "block_state.Properties.axis"))
    }

    @Test fun exampleCompilesWithBothFloatBackends() {
        val source = Files.readString(Path.of("examples/display-animation/src/main.mcfpp"))
        for (version in listOf("1.21.8", "26.3")) fixture(source, version) { functions ->
            assertTrue(functions.values.flatten().any { it.contains("transformation.translation[1]") })
            assertTrue(functions.values.flatten().any { it.contains("type=minecraft:item_display") })
            top.mcfpp.io.LibBinWriter.write(Files.createTempDirectory("mcfpp-display-example-library-").toString())
        }
    }

    @Test fun independentTasksKeepTheirCapturedValuesAndRunAtTheSpecifiedTicks() = fixture("""
        func register(value: int) {
            tick { frame ->
                /scoreboard players add tick-calls fixture 1
                /scoreboard players add captures fixture ${'$'}{value}
                return frame < 2
            }
        }
        func main() {
            /scoreboard players set tick-calls fixture 0
            /scoreboard players set loop-calls fixture 0
            /scoreboard players set captures fixture 0
            /scoreboard players set delayed fixture 0
            register(2)
            register(7)
            loop(2) { frame ->
                /scoreboard players add loop-calls fixture 1
                return frame < 1
            }
            schedule(0) {
                /scoreboard players add delayed fixture 1
            }
            schedule(3) {
                /scoreboard players add delayed fixture 10
            }
        }
    """.trimIndent(), "26.3") { functions ->
        val commands = mutableListOf("scoreboard objectives add fixture dummy", "function default.test:main")
        fun observe(step: Int) {
            commands += "scoreboard players operation ticks_$step fixture = tick-calls fixture"
            commands += "scoreboard players operation loops_$step fixture = loop-calls fixture"
            commands += "scoreboard players operation delays_$step fixture = delayed fixture"
        }
        observe(0)
        repeat(4) { commands += "function default:__tick"; observe(it + 1) }
        val machine = ScoreCommandExecutor(commands, functions, commandBudget = 50_000)
        assertEquals(6, machine.values["tick-calls fixture"])
        assertEquals(2, machine.values["loop-calls fixture"])
        assertEquals(27, machine.values["captures fixture"])
        assertEquals(11, machine.values["delayed fixture"])
        assertEquals(listOf(0, 2, 4, 6, 6), (0..4).map { machine.values["ticks_$it fixture"] })
        assertEquals(listOf(0, 0, 1, 1, 2), (0..4).map { machine.values["loops_$it fixture"] })
        assertEquals(listOf(1, 1, 1, 11, 11), (0..4).map { machine.values["delays_$it fixture"] })
        assertEquals(0, machine.stackDepth)
    }

    @Test fun repeatingTasksRetainTheSelectedCallbackAndItsEnvironment() = fixture("""
        func choose(first: bool, limit: int): (int) -> bool {
            if (first) {
                return { frame ->
                    /scoreboard players add first fixture 1
                    return frame < limit
                }
            }
            return { frame ->
                /scoreboard players add second fixture 1
                return frame < limit
            }
        }
        func main() {
            import var first: bool
            /scoreboard objectives add fixture dummy
            /data modify storage mcfpp:system stack_frame[0].first set value 1b
            tick(choose(first, 1))
            /data modify storage mcfpp:system stack_frame[0].first set value 0b
            tick(choose(first, 2))
        }
    """.trimIndent(), "26.3") { functions ->
        val machine = ContextCommandExecutor(
            listOf("function default:load", "function default.test:main") + List(4) { "function default:__tick" },
            functions, commandBudget = 50_000,
        )
        assertEquals(2, machine.values["first fixture"])
        assertEquals(3, machine.values["second fixture"])
    }

    @Test fun tickDelayOnlyAffectsTheFirstFrame() {
        for (version in listOf("1.21.8", "26.3")) fixture("""
            func register(delay: int, weight: int) {
                tick(delay) { frame ->
                    /scoreboard players add dynamic fixture ${'$'}{weight}
                    return frame < 1
                }
            }
            func main() {
                tick(0) {
                    /scoreboard players add zero fixture 1
                    return false
                }
                tick(3, { frame ->
                    /scoreboard players add literal fixture 1
                    return frame < 1
                })
                register(2, 1)
                register(0, 10)
                register(-1, 100)
            }
        """.trimIndent(), version) { functions ->
            val counters = listOf("zero", "literal", "dynamic")
            val commands = mutableListOf("scoreboard objectives add fixture dummy", "function default:load")
            commands += counters.map { "scoreboard players set $it fixture 0" }
            commands += "function default.test:main"
            for (step in 0..5) {
                if (step > 0) commands += "function default:__tick"
                commands += counters.map { "scoreboard players operation ${it}_$step fixture = $it fixture" }
            }
            val machine = ScoreCommandExecutor(commands, functions, commandBudget = 50_000)
            assertEquals(listOf(0, 1, 1, 1, 1, 1), (0..5).map { machine.values["zero_$it fixture"] }, version)
            assertEquals(listOf(0, 0, 0, 1, 2, 2), (0..5).map { machine.values["literal_$it fixture"] }, version)
            assertEquals(listOf(0, 10, 21, 22, 22, 22), (0..5).map { machine.values["dynamic_$it fixture"] }, version)
            assertEquals(1, machine.messages.count { it == "Invalid scheduler delay or interval" }, version)
        }
    }

    private fun fixture(
        source: String, version: String, uuidOrigin: UuidOriginMode = UuidOriginMode.GLOBAL,
        output: Path = Files.createTempDirectory("mcfpp-display-scheduler-"),
        action: (Map<String, List<String>>) -> Unit,
    ) {
        val previous = Project.config
        val ignored = CompileSettings.ignoreStdLib
        val debug = CompileSettings.isDebug
        Files.createDirectories(output)
        try {
            Project.config = ProjectConfig(behavior = CompilerBehaviorConfig(uuidOrigin))
            CompileSettings.ignoreStdLib = false
            MCFPPStringTest.readFromString(source, version = version)
            assertEquals(0, Project.errorCount, "Source must compile for $version")
            DatapackCreator.createDatapack(output.toString())
            val functions = linkedMapOf<String, List<String>>()
            Files.walk(output).use { paths -> paths.filter { Files.isRegularFile(it) && it.toString().endsWith(".mcfunction") }.forEach { file ->
                val names = output.relativize(file).map { it.toString() }
                val data = names.indexOf("data")
                if (data >= 0 && names.getOrNull(data + 2) == "function")
                    functions["${names[data + 1]}:${names.drop(data + 3).joinToString("/").removeSuffix(".mcfunction")}"] =
                        Files.readAllLines(file).filter { it.isNotBlank() && !it.trimStart().startsWith('#') }
            } }
            action(functions)
        } finally {
            Project.config = previous
            CompileSettings.ignoreStdLib = ignored
            CompileSettings.isDebug = debug
        }
    }
}
