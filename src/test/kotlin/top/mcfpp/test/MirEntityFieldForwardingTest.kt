package top.mcfpp.test

import org.junit.jupiter.api.io.TempDir
import top.mcfpp.Project
import top.mcfpp.optimization.mir.LinkedMirProgram
import top.mcfpp.optimization.mir.MirCodec
import top.mcfpp.optimization.mir.MirEntityFieldForwarding
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.exportDatapackFunctions
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MirEntityFieldForwardingTest {
    private val entry = "fixture:entry"
    private val consume = "fixture:consume"
    private val carrier = "00000000-0000-0000-0000-000000000001"
    private val secondCarrier = "00000000-0000-0000-0000-000000000002"
    private val select = "execute as $carrier on origin run"
    private val frame = "storage mcfpp:system stack_frame"
    private val binding = "data modify entity $carrier Thrower set from $frame[0].first"
    private val count = """data.mcfpp."fixture:Marker".count"""
    private val field = "entity @s $count"
    private val score = "temp_1 fixture"
    private val call = "$select function $consume"
    private val destination = "storage fixture:results remaining"
    private val default = "data modify $destination set value 0"
    private val load = "$select execute store result $destination int 1 run data get $field 1"
    private val setField = "execute store result $field int 1 run scoreboard players get $score"
    private val producer = listOf(
        "execute store result score $score run data get $field 1",
        "scoreboard players remove $score 1",
        setField,
    )

    @Test fun reusesTheSameEntityAcrossDifferentFieldReadsAndKeepsReassignment(@TempDir directory: Path) {
        val commands = compile(directory, """
            entity Marker: BlockDisplay {
                entity var a: int = 20
                entity var b: int = 30
            }
            func readBoth(first: EntityRef<Marker>) {
                var a = first.a
                var b = first.b
                print(a)
                print(b)
            }
            func readAfterReassignment(initial: EntityRef<Marker>, second: EntityRef<Marker>) {
                var first = initial
                var a = first.a
                first = second
                var b = first.b
                print(a)
                print(b)
            }
        """)
        val same = commands.entries.single { ":read_both" in it.key }.value
        val reassigned = commands.entries.single { ":read_after_reassignment" in it.key }.value
        assertEquals(1, same.count { " Thrower set from " in it }, same.joinToString("\n"))
        assertEquals(2, same.count { "on origin" in it && "run data get entity @s" in it })
        assertEquals(2, reassigned.count { " Thrower set from " in it }, reassigned.joinToString("\n"))
    }

    @Test fun forwardsAnEntityMemberAssignmentIntoItsReturn(@TempDir directory: Path) {
        val commands = compile(directory, """
            entity Marker: BlockDisplay {
                entity var count: int = 20
                entity func replace(v: int): int {
                    this.count = v
                    return this.count
                }
            }
            func invoke(first: EntityRef<Marker>, v: int): int { return first.replace(v) }
        """).entries.single { ":marker/replace" in it.key }.value
        assertTrue(commands.any { "store result entity @s " in it && ".count int 1 run scoreboard players get" in it },
            commands.joinToString("\n"))
        assertFalse(commands.any { "run data get entity @s " in it && ".count 1" in it }, commands.joinToString("\n"))
    }

    @Test fun eliminatesDuplicateThrowerAcrossTransitiveUnrelatedWrites() {
        val body = listOf(binding, "$select function fixture:middle", binding)
        val helpers = mapOf("fixture:middle" to listOf("function $consume"))
        assertEquals(body.dropLast(1), rewrite(body, helpers = helpers))
        for (barrier in listOf(
            "data modify $frame[0].first set from $frame[0].second",
            "data modify storage mcfpp:system stack_frame[0] set value {}",
            "data remove $frame[0]",
            "data modify $frame prepend value {}",
            "data merge entity @s {Thrower:[I;1,2,3,4]}",
            "kill @e",
            "summon minecraft:item",
            "execute summon minecraft:item run say new",
            "data merge storage fixture:unknown {}",
            "function fixture:missing",
            "function fixture:\$(dynamic)",
        )) {
            assertEquals(body, rewrite(body, listOf(barrier), helpers), barrier)
        }
        assertEquals(listOf(binding, "return 0", binding), rewrite(listOf(binding, "return 0", binding)))
        val otherFrame = binding.replace("[0]", "[1]")
        val pop = listOf(otherFrame, "function $consume", otherFrame)
        assertEquals(pop, rewrite(pop, listOf("data remove $frame[0]")))
    }

    @Test fun usesTheCalleeScoreAndPreservesAnObservedStorageDefault() {
        val pure = "say between"
        val direct = "execute store result $destination int 1 run scoreboard players get $score"
        assertEquals(listOf(binding, "scoreboard players set $score 0", call, pure, direct),
            rewrite(listOf(binding, call, default, binding, pure, load)))
        val observation = "data get $destination"
        val overwrite = "data modify $destination set value 23"
        for (command in listOf(observation, overwrite)) {
            val script = listOf(binding, call, default, command, load)
            assertEquals(script, rewrite(script), command)
        }
        assertEquals(listOf(call, load), rewrite(listOf(call, load)))
    }

    @Test fun keepsAnOriginReadAcrossEntityChangesAndScoreInterference() {
        for (barrier in listOf(
            "execute as $secondCarrier run data modify $field set value 30",
            "data modify entity $carrier Thrower set from $frame[0].second",
            "kill @e",
            "scoreboard players get $score",
            "scoreboard players set $score 30",
            "function fixture:missing",
        )) {
            val script = listOf(binding, call, default, barrier, load)
            assertEquals(script, rewrite(script), barrier)
        }
        val changedCarrier = load.replace(carrier, secondCarrier)
        assertEquals(listOf(call, default, changedCarrier), rewrite(listOf(call, default, changedCarrier)))
    }

    @Test fun requiresADefinitePrivateScoreAndUnconditionalFinalEntityStore() {
        val script = listOf(call, default, load)
        for (callee in listOf(
            listOf("scoreboard players add $score 1", setField),
            listOf("scoreboard players operation $score = #undefined fixture", setField),
            listOf("execute if entity @s run scoreboard players set $score 4", setField),
            listOf("scoreboard players set $score 4", "execute at @s run $setField"),
            producer + "scoreboard players set $score 9",
            producer + "data modify $field set value 9",
            producer + "data modify $destination set value 9",
            producer + "data modify entity @s Thrower set from $frame[0].second",
            producer + "return 1",
        )) assertEquals(script, rewrite(script, callee), callee.joinToString("\n"))
        for (observer in listOf("scoreboard players get $score", "scoreboard players get @s fixture")) {
            assertEquals(script, rewrite(script, helpers = mapOf("fixture:observer" to listOf(observer))))
        }
    }

    @Test fun forwardsToAnAlreadyZeroScoreAndKeepsAnUnprovenFallback() {
        val target = "remaining fixture"
        val scoreLoad = "$select execute store result score $target run data get $field 1"
        val zero = "scoreboard players set $target 0"
        assertEquals(listOf(zero, "scoreboard players set $score 0", call, "scoreboard players operation $target = $score"),
            rewrite(listOf(zero, call, scoreLoad)))
        val unknown = listOf(call, scoreLoad)
        assertEquals(unknown, rewrite(unknown))
        val nonzero = listOf("scoreboard players set $target 42", call, scoreLoad)
        assertEquals(nonzero, rewrite(nonzero))
    }

    @Test fun forwardsRepeatedReadsUntilTheExecutorFieldOrScoreCanChange() {
        val read = "execute store result score $score run data get $field 1"
        val copy = "execute store result score copied fixture run data get $field 1"
        val store = "execute store result $destination int 1 run data get $field 1"
        assertEquals(listOf(read, "scoreboard players operation copied fixture = $score",
            "execute store result $destination int 1 run scoreboard players get copied fixture"),
            rewrite(listOf(read, copy, store)))
        for (barrier in listOf(
            "execute as $carrier run say hello",
            "function fixture:empty",
            "kill @e",
            "data modify $field set value 9",
            "scoreboard players set $score 9",
            "scoreboard players set * fixture 10",
            "execute store result score $score run data get $field 2",
        )) {
            val script = listOf(read, barrier, copy)
            assertEquals(script, rewrite(script, helpers = mapOf("fixture:empty" to emptyList())), barrier)
        }
        val scaled = copy.replaceAfterLast(' ', "2")
        assertEquals(listOf(read, scaled), rewrite(listOf(read, scaled)))
    }

    @Test fun nativeEntityCommandsInvalidateRepeatedNbtReads() {
        val read = "execute store result score $score run data get entity @s XpLevel 1"
        val copy = "execute store result score copied fixture run data get entity @s XpLevel 1"
        assertEquals(listOf(read, "scoreboard players operation copied fixture = $score"), rewrite(listOf(read, copy)))
        val changed = listOf(read, "experience set @s 10 levels", copy)
        assertEquals(changed, rewrite(changed))
    }

    private fun rewrite(
        lines: List<String>, callee: List<String> = producer, helpers: Map<String, List<String>> = emptyMap(),
    ): List<String> {
        val bodies = mapOf(entry to lines, consume to callee) + helpers
        val program = LinkedMirProgram.fromBodies(bodies.mapValues { (_, body) -> body.map(MirCodec::parse) })
        MirEntityFieldForwarding.run(program, setOf(entry), emptySet())
        return program.bodies.getValue(entry).map(MirCodec::render)
    }

    private fun compile(directory: Path, source: String): Map<String, List<String>> {
        MCFPPStringTest.readFromString("import mcfpp.minecraft.entity:*\n" + source.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        return exportDatapackFunctions(directory)
    }
}
