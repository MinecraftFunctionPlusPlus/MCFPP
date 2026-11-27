package top.mcfpp.test

import top.mcfpp.Project
import top.mcfpp.io.FunctionInventory
import top.mcfpp.optimization.mir.*
import top.mcfpp.test.util.MCFPPStringTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReferenceCodegenOptimizationTest {
    private val presence = "data storage example:refs missing"
    private val materialize = "execute store success score temp_1 mcfpp_boolean if $presence"

    @Test fun templatePropertiesReadDirectlyFromTheEntityRefSlot() {
        MCFPPStringTest.readFromString("""
            import mcfpp.minecraft.entity:*
            entity Marker: BlockDisplay { entity var count: int = 20 }
            func report(target: EntityRef<Marker>) {
                var count = target.count
                /data modify storage fixture:result count set value ${'$'}{count}
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = FunctionInventory.all()
        assertFalse(functions.any { it.identifier.startsWith("reference_access_") })
        val access = functions.filter { it.identifier.startsWith("uuid_access_") }.joinToString("\n") { it.cmdStr }
        assertTrue("Thrower set from storage mcfpp:system stack_frame[0].target" in access, access)
        assertTrue("stack_frame[0].count int 1 run data get entity @s" in access, access)
    }

    @Test fun foldsStoredConditionsAcrossCommentsAndKeepsRemainingClauses() {
        val tests = listOf("if" to "1", "if" to "0", "unless" to "1")
        for ((kind, match) in tests) {
            val body = LinkedMirProgram.parseBody("""
                $materialize
                # An authored comment
                execute $kind score temp_1 mcfpp_boolean matches $match if score #other obj matches 5 run say present
            """.trimIndent()).body
            val analysis = MirAnalysis(mapOf("example:main" to body))
            val folded = MirCopyPropagationScores.forwardScoreCopies(body, analysis, emptyMap()).map(MirCodec::render)
            val guard = if (kind == "if" && match == "1") "if" else "unless"
            assertEquals(listOf("# An authored comment",
                "execute $guard $presence if score #other obj matches 5 run say present"), folded)
        }
    }

    @Test fun removesBooleanRoundTripAndOnlyRetestsUnchangedStorage() {
        for (mutates in listOf(false, true)) {
            val callback = if (mutates) "data remove storage example:refs missing" else "say present"
            val main = """
                $materialize
                execute if score temp_1 mcfpp_boolean matches 1 run function example:callback
                execute store result storage mcfpp:system stack_frame[0].present byte 1 run scoreboard players get temp_1 mcfpp_boolean
                # Between the store and load
                execute store result score temp_2 mcfpp_boolean run data get storage mcfpp:system stack_frame[0].present 1
                execute unless score temp_2 mcfpp_boolean matches 1 run return run function example:missing
            """.trimIndent()
            val program = LinkedMirProgram.fromBodies(mapOf(
                "example:main" to LinkedMirProgram.parseBody(main).body,
                "example:callback" to LinkedMirProgram.parseBody("function example:change").body,
                "example:change" to LinkedMirProgram.parseBody(callback).body,
                "example:missing" to emptyList(),
            ))
            MirCopyPropagationScores.forwardLinkedConditions(program, "example:main", emptySet(), program.analysis.temporaryStorageUsage())
            val commands = program.bodies.getValue("example:main").map(MirCodec::render)
            assertFalse(commands.any { "temp_2" in it || "stack_frame" in it }, commands.toString())
            assertEquals(if (mutates) listOf(
                materialize,
                "execute if score temp_1 mcfpp_boolean matches 1 run function example:callback",
                "# Between the store and load",
                "execute unless score temp_1 mcfpp_boolean matches 1 run return run function example:missing",
            ) else listOf(
                "execute if $presence run function example:callback",
                "# Between the store and load",
                "execute unless $presence run return run function example:missing",
            ), commands)
        }
    }

    @Test fun unwrapsOnlyPrivateFramelessGuardedCallsWithUnobservedResults() {
        val guard = "if score #points points matches -2147483648..2147483647"
        val call = "function example:reference_read_entry"
        val action = "scoreboard players add #points points 1"
        val program = LinkedMirProgram.fromBodies(mapOf(
            "example:main" to LinkedMirProgram.parseBody("execute $guard run $call").body,
            "example:reference_read_entry" to LinkedMirProgram.parseBody("function example:body").body,
            "example:body" to LinkedMirProgram.parseBody(action).body,
        ))
        val helpers = setOf("example:reference_read_entry", "example:body")
        MirReferenceCalls.simplifyGuardedCalls(program, setOf("example:main"), helpers)
        assertEquals("execute $guard run $action", MirCodec.render(program.bodies.getValue("example:main").single()))
        val observed = "execute store result score #points output $guard run $call"
        program.replace("example:main", LinkedMirProgram.parseBody(observed).body)
        MirReferenceCalls.simplifyGuardedCalls(program, setOf("example:main"), helpers)
        assertEquals(observed, MirCodec.render(program.bodies.getValue("example:main").single()))
    }

    @Test fun staticStorageRefTryReadAndSetAvoidMacrosDeadLocalsAndCopyChains() {
        MCFPPStringTest.readFromString("""
            func doubled(value: int): int { return value * 2 }
            func rewardTotal(values: list<int>): int {
                var multiplier = 5
                var rewards = values.filter { it % 2 == 0 }.map { it * multiplier }
                return rewards.fold(0) { total, value -> total + value }
            }
            func main() {
                var transform: (int) -> int = doubled
                var add: (int, int) -> int = { left, right -> left + right }
                var values = [1, 2]
                var total = rewardTotal(values)
                print(add(2, 3))
                print(transform(4))
                print(total)
                const label = "  MCFPP  ".trim().lowercase()
                print(label)

                var qwq = nbtStorageRef<list<int>>("showcase:inputs", "values")
                qwq.tryRead { input ->
                    external liveValues: list<int> = input
                    print(liveValues.size())
                }
                qwq.set([0, 0, 0])
                qwq.tryRead { input ->
                    print(input)
                }
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = FunctionInventory.all().associateBy { it.identifier }
        val mainCommands = functions.getValue("main").commands.map { it.toString() }
        val mainText = mainCommands.joinToString("\n")
        assertFalse("stack_frame[0].transform" in mainText, mainText)
        assertFalse("stack_frame[0].add" in mainText, mainText)
        assertFalse("stack_frame[0].values" in mainText, mainText)
        assertFalse("stack_frame[0].total" in mainText, mainText)
        assertFalse("stack_frame[0].label" in mainText, mainText)
        assertFalse("stack_frame[0].qwq" in mainText, mainText)
        assertFalse("reference_access" in mainText, mainText)
        assertFalse("mcfpp:dynamic/" in mainText, mainText)
        assertFalse("mcfpp_boolean" in mainText, mainText)
        assertEquals(2, mainCommands.count {
            it.startsWith("execute if data storage showcase:inputs values run function ")
        }, mainText)
        assertTrue("data modify storage showcase:inputs values set value [0,0,0]" in mainCommands, mainText)

        val body = functions.values.first { it.identifier.startsWith("reference_read_body_") && "liveValues" in it.cmdStr }
        val allBodyCommands = (listOf(body) + functions.values.filter {
            it.identifier.startsWith("ir_block_") && body in it.parent
        })
            .flatMap { it.commands.map { cmd -> cmd.toString() } }
        assertTrue(allBodyCommands.none { ".\$ir.read_" in it }, allBodyCommands.joinToString("\n"))
        assertTrue(allBodyCommands.none { ".\$ir.native_arg_" in it }, allBodyCommands.joinToString("\n"))
    }
}
