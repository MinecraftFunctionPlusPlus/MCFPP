package top.mcfpp.test.entity

import org.junit.jupiter.api.io.TempDir
import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.io.DatapackCreator
import top.mcfpp.optimization.OptimizationConfig
import top.mcfpp.test.util.ContextCommandExecutor
import top.mcfpp.test.util.ContextEntity
import top.mcfpp.test.util.ContextPosition
import top.mcfpp.test.util.ContextRotation
import top.mcfpp.test.util.MCFPPStringTest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class PassengerPoolTest {
    @Test fun firstMatchAndEmptyResultWorkAtBothOptimizationLevels(@TempDir root: Path) {
        val source = """
            import mcfpp.lang:*
            func main() {
                @s.withEntityCtx { carrier ->
                    var found = carrier.tryFirstPassenger({ seat -> !seat.executor.hasTag("occupied") }) { seat ->
                        seat.executor.addTag("chosen")
                        return
                    }
                    if (found) {
                        /say found
                    }
                    var missing = carrier.tryFirstPassenger({ seat -> seat.executor.hasTag("never") }, { seat ->
                        seat.executor.addTag("wrong")
                    })
                    if (!missing) {
                        /say missing
                    }
                }
                /say after
            }
        """.trimIndent()
        for (level in listOf(0, 2)) compile(root.resolve("$level"), source, level) { functions ->
            val machine = execute(functions)
            assertEquals(listOf("found", "missing", "after"), machine.messages)
            assertEquals(listOf("second"), machine.entities.filter { "chosen" in it.tags }.map { it.name })
            assertTrue(machine.entities.none { "wrong" in it.tags })
            assertEquals(1, machine.stackDepth)
            if (level == 0) assertEquals(0, (machine.readStorage("mcfpp:context", "first_matches") as
                top.mcfpp.nbt.tags.collection.ListTag).size)
            if (level == 2) assertTrue(functions.values.flatten().any {
                it.contains("on passengers unless entity @s[tag=occupied] run return run function ")
            })
        }
    }

    @Test fun predicatesWithEffectsStopAfterTheFirstMatch(@TempDir root: Path) = compile(root, """
        import mcfpp.lang:*
        func main() {
            @s.withEntityCtx { carrier ->
                carrier.tryFirstPassenger({ seat ->
                    seat.executor.addTag("checked")
                    return !seat.executor.hasTag("occupied")
                }) { seat ->
                    seat.executor.addTag("chosen")
                }
            }
        }
    """.trimIndent()) { functions ->
        val machine = execute(functions)
        assertEquals(listOf("first", "second"), machine.entities.filter { "checked" in it.tags }.map { it.name })
        assertEquals(listOf("second"), machine.entities.filter { "chosen" in it.tags }.map { it.name })
        assertEquals(1, machine.stackDepth)
    }

    @Test fun guardUsesTheOriginalBranchAndCallsNeedNoFrames(@TempDir root: Path) = compile(root, """
        import mcfpp.lang:*
        func updateSlot() { @s.addTag("updated") }
        func main() {
            entityByUUID("0-0-0-0-1").withEntityCtx { carrier ->
                carrier.onPassengers { seat ->
                    if (seat.executor.hasTag("occupied")) {
                        updateSlot()
                    }
                }
            }
        }
    """.trimIndent()) { functions ->
        val dispatch = functions.getValue("default.test:main")
        assertEquals(1, dispatch.size, dispatch.toString())
        assertTrue(dispatch.single().startsWith("execute as 0-0-0-0-1 on passengers run function "), dispatch.toString())
        val guarded = functions.getValue(dispatch.single().substringAfter("run function "))
        assertTrue(guarded.single().startsWith("execute if entity @s[tag=occupied] run "), guarded.toString())
        val machine = execute(functions)
        assertEquals(listOf("first"), machine.entities.filter { "updated" in it.tags }.map { it.name })
    }

    @Test fun nbtAddressOperationsWorkForDirectAndRuntimeReferences(@TempDir root: Path) = compile(root, """
        import mcfpp.lang:*
        func migrate(dest: NBTRef<int>, entries: list<NBTRef<int>>, index: int) {
            var source = entries[index]
            dest.copyFrom(source)
            source.remove()
        }
        func main() {
            const input = nbtStorageRef<int>("test:pool", "input")
            const output = nbtStorageRef<int>("test:pool", "output")
            input.set(7)
            output.copyFrom(input)
            input.remove()
            output.copyFrom(input)
            var refs: list<NBTRef<int>> = [input, output]
            migrate(nbtStorageRef<int>("test:pool", "migrated"), refs, 1)
        }
    """.trimIndent()) { functions ->
        val commands = functions.values.flatten()
        assertTrue("data modify storage test:pool output set from storage test:pool input" in commands)
        assertTrue("data remove storage test:pool input" in commands)
        val machine = execute(functions)
        assertEquals(7, machine.readStorage("test:pool", "migrated").value)
        for (removed in listOf("input", "output")) {
            assertFailsWith<IllegalStateException> { machine.readStorage("test:pool", removed) }
        }
    }

    private fun execute(functions: Map<String, List<String>>): ContextCommandExecutor {
        val position = ContextPosition(0.0, 70.0, 0.0)
        val rotation = ContextRotation(0.0, 0.0)
        val entities = listOf(
            ContextEntity("carrier", position = position, rotation = rotation, uuid = java.util.UUID(0, 1),
                relations = mapOf("passengers" to listOf("first", "second", "third"))),
            ContextEntity("first", position = position, rotation = rotation, tags = setOf("occupied")),
            ContextEntity("second", position = position, rotation = rotation),
            ContextEntity("third", position = position, rotation = rotation),
        )
        return ContextCommandExecutor(listOf("data modify storage mcfpp:system stack_frame prepend value {}",
            "function default.test:main"), functions, entities, entities.first(), position, rotation,
            macros = functions.filterValues { body -> body.any { it.startsWith('$') } }.mapValues { it.value.joinToString("\n") })
    }

    private fun compile(output: Path, source: String, level: Int = 2, verify: (Map<String, List<String>>) -> Unit) {
        val config = Project.config
        val ignored = CompileSettings.ignoreStdLib
        val debug = CompileSettings.isDebug
        try {
            Project.config = ProjectConfig(optimization = OptimizationConfig(level = level))
            CompileSettings.ignoreStdLib = false
            MCFPPStringTest.readFromString(source, version = "26.3")
            assertEquals(0, Project.errorCount)
            DatapackCreator.createDatapack(output.toString())
            val data = output.resolve(Project.config.name).resolve("data")
            val functions = linkedMapOf<String, List<String>>()
            Files.walk(data).use { paths -> paths.filter { it.toString().endsWith(".mcfunction") }.forEach { file ->
                val relative = data.relativize(file)
                val name = relative.subpath(2, relative.nameCount).joinToString("/").removeSuffix(".mcfunction")
                functions["${relative.getName(0)}:$name"] = Files.readAllLines(file)
                    .map(String::trim).filter { it.isNotBlank() && !it.startsWith('#') }
            } }
            verify(functions)
        } finally {
            Project.config = config
            CompileSettings.ignoreStdLib = ignored
            CompileSettings.isDebug = debug
        }
    }
}
