package top.mcfpp.test.entity

import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.command.Commands
import top.mcfpp.io.DatapackCreator
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.nbt.tags.primitive.IntTag
import top.mcfpp.nbt.tags.primitive.ShortTag
import top.mcfpp.test.util.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

/** Production free tp declarations, real datapack export and the existing command interpreter. */
class EntityContextTeleportTest {
    private val originalPosition = ContextPosition(3.0, 64.0, -4.0)
    private val originalRotation = ContextRotation(15.0, -5.0)
    private val carrierPosition = ContextPosition(40.0, 70.0, 20.0)

    private val example = Path.of("examples/entity-context/src/main.mcfpp")
    private val exampleNamespace = "example.entitycontext"

    @Test
    fun literalTeleportOperandsAndResultUseTypedIr() = compile(source = """
        namespace example.entitycontext
        import mcfpp.minecraft.std:*
        func main() {
            var moved = tp(@a, 1 2 3)
            if (moved.result == 2 && moved.success) {
                /say moved
            }
        }
    """.trimIndent()) { main, functions ->
        assertNotNull(main.typedIR)
        val entities = listOf("Alice", "Bob").map { name ->
            ContextEntity(name, "minecraft:player", position = originalPosition, rotation = originalRotation)
        }
        val machine = execute(main, functions, entities, "Alice")
        assertEquals(listOf("Alice", "Bob"), machine.teleports.map { it.target })
        assertEquals(List(2) { ContextPosition(1.0, 2.0, 3.0) }, machine.teleports.map { it.to })
        assertEquals(listOf("moved"), machine.messages)
        assertCleanFrame(machine)
    }

    @Test
    fun implicitPositionBorrowAndProjectedTeleportResultUseTypedIr() = compile(source = """
        namespace example.entitycontext
        import mcfpp.minecraft.std:*
        context(origin: PosContext)
        func revisit() {
            if (tp(@s, origin.pos).success) {
                /say revisited
            }
        }
        func main() {
            @s.withPosCtx { origin -> revisit(); }
            /say after
        }
    """.trimIndent()) { main, functions ->
        assertEquals(true, main.backendValid)
        val declarations = GlobalScope.localNamespaces.getValue(exampleNamespace).scope.functions.values.flatten()
        val revisit = declarations.single { it.identifier.startsWith("revisit-call-") }
        assertEquals(true, revisit.backendValid)
        val teleport = assertNotNull(revisit.typedIR).blocks.flatMap { it.instructions }
            .filterIsInstance<top.mcfpp.analysis.Instruction.Call>().single()
        assertEquals(setOf(1), teleport.borrowedArguments.keys)
        assertNotNull(teleport.result)
        val machine = execute(main, functions, tree(), "carrier")
        assertEquals(listOf("carrier"), machine.teleports.map { it.target })
        assertEquals(listOf(carrierPosition), machine.teleports.map { it.to })
        assertEquals(listOf("revisited", "after"), machine.messages)
        assertCleanFrame(machine)
    }

    @Test
    fun originalExampleExportsAndTeleportsOnlyDirectPassengers() = compile(
        artifact = Path.of("build/entity-context/final-example")) { main, functions ->
        val initial = tree()
        val machine = execute(main, functions, initial, "carrier")
        assertEquals(listOf("first", "second"), machine.teleports.map { it.target })
        assertEquals(List(2) { carrierPosition }, machine.teleports.map { it.to })
        for (name in listOf("carrier", "grandchild", "unrelated")) {
            assertEquals(initial.single { it.name == name }.position, machine.entities.single { it.name == name }.position, name)
        }
        assertEquals(listOf("after"), machine.messages)
        val continuation = machine.blockTests.single()
        assertEquals("carrier", continuation.executor)
        assertEquals(originalPosition, continuation.position)
        assertEquals(originalRotation, continuation.rotation)
        assertCleanFrame(machine)
        val emitted = functions.values.flatten()
        assertTrue(main.commands.any { it.analyze() == "execute at @s on passengers run tp @s ~ ~ ~" })
        assertTrue(machine.executedFunctionLines.none { "mcfpp:context frames" in it })
        assertTrue(emitted.any { it.contains("store result storage ") && it.contains("store success storage ") })

        val inspect = GlobalScope.localNamespaces.getValue(exampleNamespace).scope.functions.getValue("inspect").single()
        assertEquals(true, inspect.backendValid)
        val inspectionBody = top.mcfpp.io.FunctionInventory.all().single { function ->
            function.contextGenerated && function.typedIR?.blocks?.flatMap { it.instructions }
                ?.filterIsInstance<top.mcfpp.analysis.EntityAddress>()?.map { it.field } == listOf("Air", null)
        }
        assertEquals(true, inspectionBody.backendValid)
        val found = execute(inspect, functions, tree(), "carrier")
        assertEquals(listOf("air-present", "air-read", "score-zero"), found.messages)
        assertEquals("carrier", found.blockTests.single().executor)
        assertEquals(originalPosition, found.blockTests.single().position)
        assertEquals(originalRotation, found.blockTests.single().rotation)
        assertCleanFrame(found)
        val missing = execute(inspect, functions, tree(), "first")
        assertEquals(listOf("air-missing", "score-missing"), missing.messages)
        assertTrue(missing.blockTests.isEmpty(), "A missing field must skip its read callback")
        assertCleanFrame(missing)
    }

    @Test
    fun emptyRelationOrMissingExecutorSkipsTeleportAndPreservesContinuation() = compile { main, functions ->
        for (root in listOf("empty", null)) {
            val machine = execute(main, functions, tree(), root)
            assertTrue(machine.teleports.isEmpty())
            assertEquals(listOf("after"), machine.messages)
            assertEquals(root, machine.blockTests.single().executor)
            assertEquals(originalPosition, machine.blockTests.single().position)
            assertCleanFrame(machine)
        }
    }

    @Test
    fun ordinaryTargetsAndCoordinatesRetainFreshCommandResults() = compile(entry = "commandResults") { main, functions ->
        assertEquals(true, main.backendValid)
        assertEquals(2, assertNotNull(main.typedIR).blocks.flatMap { it.instructions }
            .filterIsInstance<top.mcfpp.analysis.Instruction.Call>().size)
        val entities = listOf(
            ContextEntity("carrier", position = carrierPosition, rotation = ContextRotation(0.0, 0.0)),
            ContextEntity("Alice", "minecraft:player", position = ContextPosition(9.0, 65.0, 0.0), rotation = ContextRotation(0.0, 0.0)),
            ContextEntity("Bob", "minecraft:player", position = ContextPosition(11.0, 65.0, 0.0), rotation = ContextRotation(0.0, 0.0))
        )
        val machine = execute(main, functions, entities, "carrier")
        assertEquals(listOf("Alice", "Bob"), machine.teleports.map { it.target })
        assertEquals(List(2) { ContextPosition(1.0, 2.0, 3.0) }, machine.teleports.map { it.to })
        assertEquals(listOf("moved-result", "moved-success", "missed-result", "missed-failure"), machine.messages)
        assertTrue(functions.values.flatten().none { it.startsWith("execute unless data storage mcfpp:context operations run") })
        assertEquals(1, Project.projectLoad.commands.count { it.analyze() == "data modify storage mcfpp:context operations set value []" })
        assertCleanFrame(machine)
    }

    @Test
    fun contextRequirementsUseAncestorPositionsForTeleportAndSummonFromTheBundledLibrary() = compile(entry = "contexts") { main, functions ->
        assertEquals(true, main.backendValid)
        val restore = GlobalScope.localNamespaces.getValue(exampleNamespace).scope.functions.values.flatten()
            .single { it.identifier.startsWith("restoreBorrowed-call-") }
        assertEquals(true, restore.backendValid)
        val teleport = assertNotNull(restore.typedIR).blocks.flatMap { it.instructions }
            .filterIsInstance<top.mcfpp.analysis.Instruction.Call>().single()
        assertEquals(setOf(0, 1), teleport.borrowedArguments.keys)
        val initial = tree() + ContextEntity("Nether", "minecraft:player", position = ContextPosition(-10.0, 90.0, 8.0),
            rotation = ContextRotation(135.0, 20.0), dimension = "minecraft:the_nether")
        val machine = execute(main, functions, initial, "carrier")
        val other = machine.entities.single { it.name == "Nether" }
        assertEquals(carrierPosition, other.position)
        assertEquals("minecraft:overworld", other.dimension)
        val spawned = machine.entities.filter { entity -> initial.none { it.name == entity.name } }
        assertEquals(listOf(carrierPosition, carrierPosition + ContextPosition(1.0, 0.0, 0.0)), spawned.map { it.position })
        assertTrue(spawned.all { it.type == "minecraft:pig" && it.dimension == "minecraft:overworld" })
        assertTrue(machine.entities.none { "mcfpp_context_anchor" in it.tags })
        assertCleanFrame(machine)
    }

    private fun tree() = listOf(
        ContextEntity("carrier", position = carrierPosition, rotation = ContextRotation(90.0, 0.0),
            relations = mapOf("passengers" to listOf("first", "second")), nbt = mapOf("Air" to ShortTag(300))),
        ContextEntity("first", position = ContextPosition(41.0, 72.0, 20.0), rotation = ContextRotation(0.0, 0.0),
            relations = mapOf("passengers" to listOf("grandchild"))),
        ContextEntity("second", position = ContextPosition(39.0, 72.0, 20.0), rotation = ContextRotation(0.0, 0.0)),
        ContextEntity("grandchild", position = ContextPosition(41.0, 74.0, 20.0), rotation = ContextRotation(0.0, 0.0)),
        ContextEntity("unrelated", position = ContextPosition(100.0, 64.0, 100.0), rotation = ContextRotation(0.0, 0.0)),
        ContextEntity("empty", position = ContextPosition(0.0, 65.0, 0.0), rotation = ContextRotation(0.0, 0.0))
    )

    private fun execute(main: Function, functions: Map<String, List<String>>, entities: List<ContextEntity>, root: String?): ContextCommandExecutor =
        ContextCommandExecutor(listOf(Commands.stackIn().analyze(),
            "data modify storage mcfpp:system stack_frame[0].sentinel set value 73", "function ${main.namespaceID}"),
            functions, entities, root?.let { name -> entities.single { it.name == name } }, originalPosition, originalRotation,
            world = { _, _, _ -> ContextBlock("minecraft:stone") }, macros = Project.macroFunction.toMap(),
            initialScores = mapOf("carrier points" to 0))

    private fun assertCleanFrame(machine: ContextCommandExecutor) {
        assertEquals(73, assertIs<IntTag>(machine.readStorage("mcfpp:system", "stack_frame[0].sentinel")).value)
        assertEquals(1, machine.stackDepth)
    }

    private fun compile(entry: String = "main", artifact: Path? = null, source: String? = null,
                        action: (Function, Map<String, List<String>>) -> Unit) {
        val config = Project.config
        val ignored = CompileSettings.ignoreStdLib
        val debug = CompileSettings.isDebug
        val temporary = Files.createTempDirectory("mcfpp-free-teleport-")
        try {
            Project.config = ProjectConfig().apply { includes = arrayListOf() }
            CompileSettings.ignoreStdLib = false
            val program = source ?: Files.readString(example)
            MCFPPStringTest.readFromString(program, version = "26.3")
            assertEquals(0, Project.errorCount, "The shipped example must compile with the actual bundled standard library")
            val main = GlobalScope.localNamespaces.getValue(exampleNamespace).scope.functions.getValue(entry).single()
            val output = artifact ?: temporary.resolve("datapack")
            Files.createDirectories(output)
            if (artifact != null) Files.writeString(output.resolve("source.mcfpp"), program)
            DatapackCreator.createDatapack(output.toString())
            val functions = linkedMapOf<String, List<String>>()
            Files.walk(output).use { paths ->
                paths.filter { Files.isRegularFile(it) && it.toString().endsWith(".mcfunction") }.forEach { file ->
                    val relative = output.relativize(file)
                    val data = (0 until relative.nameCount).firstOrNull { relative.getName(it).toString() == "data" }
                    if (data != null && relative.nameCount >= data + 4 && relative.getName(data + 2).toString() == "function") {
                        val name = relative.subpath(data + 3, relative.nameCount).joinToString("/") { it.toString() }.removeSuffix(".mcfunction")
                        functions["${relative.getName(data + 1)}:$name"] = Files.readAllLines(file)
                    }
                }
            }
            action(main, functions)
        } finally {
            Project.config = config
            CompileSettings.ignoreStdLib = ignored
            CompileSettings.isDebug = debug
            temporary.toFile().deleteRecursively()
        }
    }
}
