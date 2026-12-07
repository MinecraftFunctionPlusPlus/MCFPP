package top.mcfpp.test.entity

import org.junit.jupiter.api.io.TempDir
import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.io.DatapackCreator
import top.mcfpp.io.FunctionInventory
import top.mcfpp.test.util.MCFPPStringTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EntityPoolTest {
    @Test fun shortIdAndTypedTargetCanPassThroughSynchronousHelper(@TempDir root: Path) = compile(root, """
        import mcfpp.minecraft.entity:*
        const displays = entityPool<ItemDisplay, State>("name with spaces")
        data State { var radius: float = 1.0f }
        func update(entry: PoolEntry<ItemDisplay, State>) {
            var state = entry.state
            entry.withTarget { target -> target.dat().path<float>("shadow_radius").set(state.radius) }
        }
        @Tick
        func tick() {
            displays.forEach { entry -> update(entry) }
        }
    """.trimIndent(), "26.3") { functions ->
        assertTrue(functions.flatten().any { "on origin run function" in it })
        assertTrue(functions.flatten().any { "shadow_radius" in it })
        val inventory = FunctionInventory.all()
        val callback = inventory.first { it.identifier.startsWith("context_body_") && it.normalParams.isNotEmpty() }
        assertEquals(callback.identifier, callback.namespaceID.identifier.substringAfterLast('/'))
        val update = inventory.first { it.identifier.startsWith("update-call-") }
        assertTrue(Regex("update/update-call-_[0-9]+").matches(update.namespaceID.identifier), update.namespaceID.toString())
    }

    @Test fun initializedPoolSnapshotFieldsSurviveAnOpaqueCallBeforeCapture(@TempDir root: Path) = compile(root, """
        import mcfpp.minecraft.entity:*
        const displays = entityPool<ItemDisplay, State>("display tasks")
        data State { var path: string }
        func observe() {
            /tag @s add observed
        }
        func update(entry: PoolEntry<ItemDisplay, State>) {
            var state = entry.state
            observe()
            entry.withTarget { target -> target.dat().path<float>(state.path).set(1.0f) }
        }
        @Tick
        func tick() {
            displays.forEach { entry -> update(entry) }
        }
    """.trimIndent(), "26.3") { functions ->
        assertTrue(functions.flatten().any { "on origin run function" in it })
        assertTrue(functions.flatten().any { it.startsWith("\$data modify entity @s \$(") && "set value 1.0f" in it })
        assertFalse(functions.flatten().any { ".pathTail set from" in it })
    }

    @Test fun ignoredRegistrationDoesNotSerializeAHandle(@TempDir root: Path) = compile(root, """
        import mcfpp.minecraft.entity:*
        const guards = entityPool<Zombie, GuardState>("test:guards")
        data GuardState { var cooldown: int = 0 }
        @Run
        func register() {
            @s.withEntityCtx { ctx -> guards.add(ctx, { cooldown: 0 }) }
        }
    """.trimIndent(), "26.3") { functions ->
        val commands = functions.flatten()
        assertTrue(commands.any { "summon minecraft:item" in it && "Item:{id:\"minecraft:barrier\",count:1}" in it })
        assertFalse(commands.any { "ep_generation" in it || ".handle" in it })
    }

    @Test fun fixedIntegerPathsUseScoresAndNormalStdlibEntryPoints(@TempDir root: Path) {
        for (version in listOf("26.2", "26.3")) compile(root.resolve(version), """
            import mcfpp.lang:*
            import mcfpp.minecraft.entity:*
            const guards = entityPool<Zombie, GuardState>("test:guards")
            data Combat {
                var cooldown: int = 0
                var delay: int?
                var mode: string = "awake"
            }
            data GuardState {
                var combat: Combat = {}
                var route: list<int> = [1, 2]
            }
            func mark() {
                /say zero
            }
            func tickCounters() {
                guards.forEach { entry ->
                    entry.state.combat.cooldown += 1
                    if (entry.state.combat.cooldown == 0) { mark() }
                }
            }
            func admitCurrent() {
                const pool = guards
                @s.withEntityCtx { ctx ->
                    pool.add(ctx, { combat: { cooldown: 0, mode: "awake" }, route: [1, 2] })
                }
            }
            @Run
            func main() {
                guards.init({ id: "minecraft:overworld" }, 0 100 0)
                var guard = entityByUUID<Zombie>("0-0-0-0-1")
                var registration = guards.add(guard, { combat: { cooldown: 0, mode: "awake" }, route: [1, 2] })
                var handle = registration.handle ?: return
                guards.withEntry(handle) { entry ->
                    entry.state.combat.delay = 0
                    if (entry.state.combat.delay != null) {
                        entry.state.combat.cooldown = entry.state.combat.delay ?: 1
                    }
                    entry.state.combat.delay = null
                    entry.state.combat.mode = "alert"
                    entry.withTarget { target ->
                        target.addTag("pool.test")
                    }
                    var observed = entry.queryTarget { target ->
                        return 5
                    }
                    entry.state.combat.cooldown = observed.value ?: 0
                }
                admitCurrent()
                tickCounters()
                guards.remove(handle)
            }
        """.trimIndent(), version) { functions ->
            val counter = functions.firstOrNull { body -> body.any { "scoreboard players add @s ep" in it } }
                ?: error("Expected a direct update of a slot score")
            assertTrue(counter.any { "score @s ep" in it }, counter.toString())
            assertFalse(counter.any { "data get" in it || "data modify" in it }, counter.toString())
            val commands = functions.flatten()
            val staged = UUID.nameUUIDFromBytes("mcfpp:entity_pool:test:guards:staged".toByteArray())
            val active = UUID.nameUUIDFromBytes("mcfpp:entity_pool:test:guards:active".toByteArray())
            assertTrue(functions.any { body ->
                body.zipWithNext().any { (publish, visit) ->
                    publish.startsWith("execute as $staged on passengers run function ") &&
                        visit.startsWith("execute as $active on passengers run function ")
                }
            }, "Publish staged slots immediately before traversing active slots")
            assertTrue(commands.any { "on origin run function" in it })
            assertTrue(commands.any { "data.mcfpp_pool_state.combat.mode" in it })
            assertTrue(commands.any { ".handle.slot set from entity @s UUID" in it })
            assertFalse(commands.any { "ep_generation" in it || "ep_busy" in it || "ep_epoch" in it ||
                "time query gametime" in it || "mcfpp:entity_pools" in it || "mcfpp.ep.active]" in it })
        }
    }

    @Test fun entryCannotEscapeThroughReturn(@TempDir root: Path) = compile(root, """
        import mcfpp.lang:*
        import mcfpp.minecraft.entity:*
        const guards = entityPool<Zombie, GuardState>("test:guards")
        data GuardState { var age: int = 0 }
        func escape() {
            guards.forEach { entry ->
                entry.queryTarget { target -> return target }
            }
        }
    """.trimIndent(), "26.3", fails = true)

    @Test fun exactPoolImportsExposeOnlyTheSelectedNames(@TempDir root: Path) {
        val imports = """
            import mcfpp.minecraft.entity:EntityPool
            import mcfpp.minecraft.entity:entityPool
        """.trimIndent()
        val program = """
            const guards = entityPool<Zombie, GuardState>("test:guards")
            data GuardState { var age: int = 0 }
            func accept(pool: EntityPool<Zombie, GuardState>) {}
        """.trimIndent()
        compile(root.resolve("imported"), "$imports\n$program", "26.3")
        compile(root.resolve("missing"), program, "26.3", fails = true)
    }

    @Test fun keywordNamespacesWorkInReadOnlyTypeArguments(@TempDir root: Path) = compile(root, """
        namespace test.pool
        import mcfpp.minecraft.entity:entityPool
        const guards = entityPool<mcfpp.minecraft.entity:Zombie, test.pool:GuardState>("test:guards")
        data GuardState { var age: int = 0 }
    """.trimIndent(), "26.3")

    @Test fun narrowedStateReadsExistingLocations(@TempDir root: Path) = compile(root, """
        import mcfpp.minecraft.entity:*
        const guards = entityPool<Zombie, GuardState>("test:guards")
        data GuardState {
            var cooldown: int
            var speed: any?
        }
        data AlertState: GuardState {
            var speed: float
        }
        @Tick
        func tick() {
            guards.forEach { entry ->
                var speed = (entry.state as AlertState).speed
                if (entry.state.cooldown > 0) { entry.state.cooldown -= 1 }
                entry.withTarget { target -> target.dat().path<float>("Health").set(speed) }
            }
        }
    """.trimIndent(), "26.3") { functions ->
        val commands = functions.flatten()
        assertTrue(commands.any { "set from entity @s data.mcfpp_pool_state.speed" in it })
        assertTrue(commands.any { "scoreboard players remove @s ep" in it })
        assertFalse(commands.any { it.endsWith("set from entity @s data.mcfpp_pool_state") })
    }

    private fun compile(
        output: Path, source: String, version: String, fails: Boolean = false,
        verify: (List<List<String>>) -> Unit = {},
    ) {
        val config = Project.config
        val ignored = CompileSettings.ignoreStdLib
        val debug = CompileSettings.isDebug
        try {
            Project.config = ProjectConfig()
            CompileSettings.ignoreStdLib = false
            MCFPPStringTest.readFromString(source, version = version)
            if (fails) {
                assertTrue(Project.errorCount > 0)
                return
            }
            assertEquals(0, Project.errorCount)
            DatapackCreator.createDatapack(output.toString())
            val data = output.resolve(Project.config.name).resolve("data")
            val functions = Files.walk(data).use { paths ->
                paths.filter { it.toString().endsWith(".mcfunction") }.map {
                    Files.readAllLines(it).map(String::trim).filter { line -> line.isNotBlank() && !line.startsWith("#") }
                }.toList()
            }
            verify(functions)
        } finally {
            Project.config = config
            CompileSettings.ignoreStdLib = ignored
            CompileSettings.isDebug = debug
        }
    }
}
