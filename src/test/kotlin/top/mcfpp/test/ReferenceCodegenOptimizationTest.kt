package top.mcfpp.test

import top.mcfpp.Project
import top.mcfpp.io.FunctionInventory
import top.mcfpp.test.util.MCFPPStringTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReferenceCodegenOptimizationTest {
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
