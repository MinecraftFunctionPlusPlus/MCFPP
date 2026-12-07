package top.mcfpp.test

import com.alibaba.fastjson2.JSON
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.Project
import top.mcfpp.backend.RuntimeDemand
import top.mcfpp.cli.ProjectCli
import top.mcfpp.io.DatapackLinker
import top.mcfpp.project.ProjectTemplates
import top.mcfpp.model.function.FunctionTag
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NoStackFunction
import top.mcfpp.command.Command
import top.mcfpp.optimization.mir.*
import top.mcfpp.command.CommandTag
import top.mcfpp.analysis.Instruction
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.optimization.OptimizationPipeline
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.ContextCommandExecutor
import top.mcfpp.test.util.ScoreCommandExecutor
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DatapackExperienceTest {
    @Test fun lifecycleTagsValidateTheFunctionSignatureWhenApplied() {
        MCFPPStringTest.readFromString("""
            @Load
            func valid() {}
            @Tick
            func withValue(value: int) {}
            @Load
            func withType<T>() {}
        """.trimIndent(), version = "26.3")
        assertEquals(2, Project.errorCount)
    }

    @Test fun runtimeDemandMatchesWholeObjectiveNames() {
        val demand = RuntimeDemand(listOf("alpha #beta_G.x-y", "", "x+suffix only"))
        for (name in listOf("alpha", "beta_G.x-y", "x+suffix", "only")) assertTrue(demand.mentionsObjective(name), name)
        for (name in listOf("", "beta_G", "G.x", "+suffix", "x+suff")) assertFalse(demand.mentionsObjective(name), name)
    }

    @Test fun runtimeStringConcatenationKeepsItsSeededOperands(@TempDir root: Path) {
        val sandbox = top.mcfpp.test.util.DatapackSandbox263
        assumeTrue(sandbox.jar.isRegularFile(), "The bundled Datapack Sandbox is required")
        CompilationSession.runIsolated {
            MCFPPStringTest.readFromString("""
                func join(left: string, right: string) {
                    var result = left.contact(right)
                    /data modify storage fixture:strings result set from storage mcfpp:system stack_frame[0].result
                }
                func main() { join("left", "right") }
            """.trimIndent(), version = "26.3")
            assertEquals(0, Project.errorCount)
            top.mcfpp.io.DatapackCreator.createDatapack(root.toString())
            val pack = Files.walk(root).use { paths -> paths.filter { it.name == "pack.mcmeta" }.findFirst().orElseThrow().parent }
            val code = Files.walk(pack).use { paths ->
                paths.filter { it.extension == "mcfunction" }.toList().flatMap { it.readLines() }
            }
            assertTrue(code.any { "srcL set from" in it } && code.any { "srcR set from" in it })
            assertFalse(code.any { "unless data" in it && ("srcL" in it || "srcR" in it) })
            val result = sandbox.snapshot(root, pack, listOf("function default.test:main"), load = true)
            assertEquals("leftright", result.getJSONObject("storage").getJSONObject("fixture:strings").getString("result"))
        }
    }

    @Test fun onlyUnusedTailResultsAreStripped() {
        val prefix = "fixture:"
        val cases = mapOf(
            "entry" to """
                function fixture:middle
                execute store result score result fixture run function fixture:observed
                execute if function fixture:condition run say true
                execute store success score success fixture run function fixture:relay
                schedule function fixture:scheduled 1t
            """.trimIndent(),
            "leaf" to "execute if entity @s run return 8\nreturn run say tail",
            "middle" to "return run function fixture:leaf",
            "observed" to "return 3",
            "condition" to "return 4",
            "relay" to "return run function fixture:relayed",
            "relayed" to "return 5",
            "scheduled" to "return 6",
            "tagged" to "return 7",
            "resource" to "return 9",
        )
        val resources = cases.mapKeys { (id, _) -> LinkedMirProgram.functionPath(prefix + id) }
            .mapValues { (_, body) -> LinkedMirProgram.parseBody(body) }
        val program = LinkedMirProgram.fromResources(resources + ("fixture/tags/function/run.json" to
            LinkedMirProgram.decode("fixture/tags/function/run.json", """{"values":["fixture:tagged"]}""".encodeToByteArray())) +
            ("fixture/dialog/run.json" to LinkedMirProgram.decode(
                "fixture/dialog/run.json", """{"command":"/function fixture:resource"}""".encodeToByteArray())))
        MirUnusedReturns(program).strip(program.ids - "fixture:entry")
        fun body(id: String) = program.bodies.getValue(prefix + id).map(MirCodec::render)
        assertEquals(listOf("function fixture:leaf"), body("middle"))
        assertEquals(listOf("execute if entity @s run return 8", "say tail"), body("leaf"))
        for (id in cases.keys - setOf("entry", "middle", "leaf"))
            assertEquals(listOf(cases.getValue(id)), body(id))
    }

    @Test fun directNbtDisplayRequiresPresentIntAndAnUnusedScore() {
        val score = """tellraw @a {"type":"score","score":{"name":"temp_1","objective":"mcfpp_default"}}"""
        val load = "execute store result score temp_1 mcfpp_default run data get storage fixture:state value 1"
        fun rewrite(vararg commands: String): List<String> {
            val id = "fixture:entry"
            val program = LinkedMirProgram.fromBodies(mapOf(id to (commands.toList() + load + score).map { MirCodec.parse(it) }))
            MirCopyPropagationScores.forwardIntDisplays(program, id, MirStorageFacts(program.bodies, id), emptySet())
            return program.bodies.getValue(id).map(MirCodec::render)
        }
        for (producer in listOf(
            arrayOf("data modify storage fixture:state value set value 19"),
            arrayOf("data modify storage fixture:state source set value 19",
                "data modify storage fixture:state value set from storage fixture:state source"),
            arrayOf("execute store success storage fixture:state value int 1 run execute if entity @s"),
        )) {
            assertEquals(producer.size + 1, rewrite(*producer).size)
            assertTrue("\"plain\":true" in rewrite(*producer).last())
        }
        for (producer in listOf(
            emptyArray(),
            arrayOf("data modify storage fixture:state value set value 19.5f"),
            arrayOf("data modify entity @s value set value 19",
                "data modify storage fixture:state value set from entity @s value"),
            arrayOf("execute if entity @s run data modify storage fixture:state value set value 19"),
            arrayOf("data modify storage fixture:state value set value 19", "data remove storage fixture:state value"),
            arrayOf("data modify storage fixture:state value set value 19", "scoreboard players get temp_1 mcfpp_default"),
        )) assertEquals(listOf(load, score), rewrite(*producer).takeLast(2))
    }

    @Test fun example06O2FoldsEntityTemplatesAndRunsInSandbox263(@TempDir root: Path) =
        example06(root, ephemeral = false)

    @Test fun example06O2RunsWithEphemeralCarriersInSandbox263(@TempDir root: Path) =
        example06(root, ephemeral = true)

    private fun example06(root: Path, ephemeral: Boolean) = CompilationSession.runIsolated {
        val example = Path.of("src/test/resources/examples/entities-context").toAbsolutePath().normalize()
        val sandbox = Path.of("../mcfpp-language-support/intellij-plugin/src/main/resources/dps/datapack-sandbox-cli.jar")
            .toAbsolutePath().normalize()
        assertTrue(example.isDirectory(), "The current entity context fixture is required")
        assumeTrue(sandbox.isRegularFile(), "The bundled Datapack Sandbox is required")
        for (name in listOf("mcfpp.toml", "mcfpp-packages.json")) example.resolve(name).copyTo(root.resolve(name))
        Files.walk(example.resolve("src")).use { paths ->
            paths.filter { it.isRegularFile() }.forEach { source ->
                val copy = root.resolve(example.relativize(source))
                copy.parent.createDirectories()
                source.copyTo(copy)
            }
        }
        val output = StringWriter()
        val log = PrintWriter(output, true)
        val mode = if (ephemeral) "ephemeral" else "global"
        val args = arrayOf("--offline", "build", "--optimization-level=2") +
            if (ephemeral) arrayOf("--uuid-origin=ephemeral") else emptyArray()
        assertEquals(0, ProjectCli.run(args, log, log, root), output.toString())
        val pack = root.resolve("build/entities")
        val packFunctions = Files.walk(pack).use { paths ->
            paths.filter { it.extension == "mcfunction" }.toList()
        }
        val commandCount = packFunctions.sumOf { function ->
            function.readLines().count { it.isNotBlank() && !it.trimStart().startsWith('#') }
        }
        println("Example 06 O2 ($mode): ${packFunctions.size} functions, $commandCount commands")
        val functions = pack.resolve("data/showcase.entities/function")
        fun commands(name: String): List<String> = functions.resolve("$name.mcfunction").readLines()
            .filter { it.isNotBlank() && !it.trimStart().startsWith('#') }
        val main = commands("main")
        val spawn = commands("spawn_from_template")
        val defaults = commands("stone_marker_data_nbt")
        val constructor = commands("stone_marker/_init_stonemarker_0_nbt")
        val summons = spawn.filter { it.startsWith("execute summon ") }.map { it.substringAfter("run function showcase.entities:") }
        val reportName = "consume_and_report__entity_refu3c_stone_markeru3e__entity_refu3c_stone_markeru3e"
        for (name in listOf("spawn_from_template", "stone_marker/consume", reportName) + summons)
            println("$name.mcfunction\n" + commands(name).joinToString("\n"))

        val frame = "storage mcfpp:system stack_frame"
        val current = "$frame[0]"
        assertEquals(listOf("data modify $frame prepend value {}", "function showcase.entities:spawn_from_template",
            "data remove $current"), main)
        assertTrue(spawn.none { "$current.template" in it || "set value [I;]" in it }, spawn.toString())
        assertEquals("kill @e[tag=showcase_marker]", spawn.first())
        assertFalse(spawn.drop(1).any { "showcase_marker" in it || "$current.temp_" in it }, spawn.toString())
        val nominalTag = "mcfpp.entity.showcase.entities+3a+StoneMarker"
        assertEquals(listOf("stone", "granite"), summons.map { helper ->
            val payload = commands(helper).first()
            assertTrue(payload.startsWith("data merge entity @s ") && """"count":20""" in payload, payload)
            assertTrue(""""Tags":["showcase_marker","$nominalTag"]""" in payload, payload)
            assertTrue(""""type":"showcase.entities:StoneMarker"""" in payload, payload)
            payload.substringAfter("minecraft:").substringBefore('"')
        })
        assertEquals(2, summons.size)
        val targets = listOf("first", "second")
        for ((helper, field) in summons.zip(targets)) {
            assertEquals(listOf(commands(helper).first(), "data modify $current.$field set from entity @s UUID"),
                commands(helper))
            assertTrue(spawn.none { "data modify $current.$field set from $current." in it }, spawn.toString())
        }
        val firstSummon = ContextCommandExecutor(
            listOf("data modify $frame prepend value {}", spawn.first { it.startsWith("execute summon ") }),
            mapOf("showcase.entities:${summons.first()}" to commands(summons.first())),
        )
        assertEquals(setOf("showcase_marker", nominalTag), firstSummon.entities.single().tags)
        assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("showcase.entities:StoneMarker"),
            firstSummon.readEntity(firstSummon.entities.single().name, "data.mcfpp.type"))
        assertEquals(listOf(
            """data modify $current.return set value {"Tags":["showcase_marker"],"block_state":"minecraft:stone"}""",
            "data modify $current.return merge from $current.incoming", "return 1",
        ), defaults)
        val constructorCopy = assertNotNull(constructor.singleOrNull { "this.initialNBT set from" in it }, constructor.toString())
        val constructorSource = constructorCopy.substringAfter("set from ")
        assertTrue(constructor.any { it.startsWith("data modify $constructorSource merge from ") }, constructor.toString())
        assertEquals(5, constructor.size, constructor.toString())
        val consume = commands("stone_marker/consume")
        assertTrue(consume.any { "run data get entity @s data.mcfpp." in it }, consume.toString())
        assertTrue(consume.any { it.startsWith("execute store result entity @s data.mcfpp.") }, consume.toString())
        assertFalse(consume.any { "stack_frame" in it || "uuid_access" in it }, consume.toString())
        val reportFunction = commands(reportName)
        assertFalse(reportFunction.any { "stack_frame prepend" in it || "$current.this" in it ||
            it.startsWith("data modify storage ") && "set from $current.first" in it ||
            ".target.operand" in it }, reportFunction.toString())
        assertFalse(packFunctions.any { it.name.startsWith("reference_access_") })
        val allCommands = packFunctions.flatMap { it.readLines() }.filterNot { it.startsWith('#') }
        assertFalse(packFunctions.any { it.name.startsWith("uuid_recover_") })
        assertFalse(allCommands.any { "unless data" in it && ("first[3]" in it || "second[3]" in it) })
        assertFalse(allCommands.any { it.startsWith('$') && "entity \$(" in it }, allCommands.toString())
        assertEquals(!ephemeral, allCommands.any { "forceload add 0 0" in it })
        assertEquals(!ephemeral, packFunctions.any { it.name == "__uuid_originu2fensure.mcfunction" })
        assertEquals(ephemeral, allCommands.any { "execute summon minecraft:item run" in it })
        assertEquals(ephemeral, allCommands.any { it == "kill @s" })
        if (!ephemeral) assertFalse(packFunctions.any { it.name.startsWith("uuid_access_") })
        if (!ephemeral) {
            val remaining = reportFunction.single { "store result $current.remaining int 1" in it }
            val score = remaining.substringAfter("run scoreboard players get ", "")
            assertTrue(score.startsWith("temp_"), remaining)
            assertEquals(1, reportFunction.count { " Thrower set from $current.first" in it }, reportFunction.toString())
            val consumeCall = reportFunction.indexOfFirst { "on origin run function showcase.entities:stone_marker/consume" in it }
            assertTrue(consumeCall > 0, reportFunction.toString())
            assertEquals("scoreboard players set $score 0", reportFunction[consumeCall - 1])
            assertFalse(reportFunction.any { "data modify $current.remaining set value 0" in it }, reportFunction.toString())
        }
        for (field in listOf("remaining", "untouched")) {
            if (ephemeral || field == "untouched")
                assertTrue(allCommands.any { "store result $current.$field int 1 run data get entity @s" in it })
            assertFalse(reportFunction.any { "data modify $current.$field set from $current.temp_" in it })
            assertTrue(reportFunction.any { it.startsWith("tellraw @a ") && "\"nbt\":\"stack_frame[0].$field\"" in it &&
                "\"plain\":true" in it }, reportFunction.toString())
            assertFalse(reportFunction.any { "run data get $current.$field " in it }, reportFunction.toString())
        }

        val manifest = root.resolve("example06.dps.json")
        val report = root.resolve("example06-report.json")
        val sandboxLog = root.resolve("example06.log")
        val markerData = """data.mcfpp."showcase.entities:StoneMarker""""
        val deadEntitySteps = buildList {
            add("data modify storage showcase:entities alive set from storage showcase:entities result")
            add("data modify $frame prepend value {}")
            for ((field, count) in listOf("first" to 19, "second" to 20)) {
                add("execute as @e[tag=showcase_marker] if data entity @s $markerData{count:$count} " +
                    "run data modify $current.$field set from entity @s UUID")
            }
            add("execute store success score #captured example06 if data $current.first")
            add("execute as @e[tag=showcase_marker] if data entity @s $markerData{count:19} run kill @s")
            add("execute store result score #survivors example06 if entity @e[tag=showcase_marker]")
            add("function showcase.entities:$reportName")
            if (!ephemeral) {
                val carrier = reportFunction.first { " Thrower set from $current.first" in it }.split(' ')[3]
                add("data modify entity $carrier Thrower set from $current.first")
                add("scoreboard players set #skipped example06 42")
                add("execute as $carrier on origin run execute store result score #skipped example06 " +
                    "run data get entity @s $markerData.count 1")
            }
            add("data remove $current")
        }
        manifest.writeText(JSON.toJSONString(mapOf(
            "version" to "26.3", "packs" to listOf(pack.toString()),
            "steps" to listOf(mapOf("load" to true), mapOf("function" to "showcase.entities:main"),
                mapOf("commands" to listOf("scoreboard objectives add example06 dummy",
                    "execute store result score #visited example06 if entity @e[tag=showcase_marker,tag=showcase_visited]",
                    "execute store result score #typed example06 if entity @e[type=minecraft:block_display,tag=$nominalTag]",
                    "execute store result score #items example06 if entity @e[type=minecraft:item]")),
                mapOf("commands" to deadEntitySteps)),
            "assertions" to listOfNotNull(
                mapOf("storage" to mapOf("id" to "showcase:entities", "path" to "alive.remaining", "equals" to 19)),
                mapOf("storage" to mapOf("id" to "showcase:entities", "path" to "alive.untouched", "equals" to 20)),
                mapOf("storage" to mapOf("id" to "showcase:entities", "path" to "result.remaining", "equals" to 0)),
                mapOf("storage" to mapOf("id" to "showcase:entities", "path" to "result.untouched", "equals" to 20)),
                mapOf("score" to mapOf("target" to "#visited", "objective" to "example06", "equals" to 2)),
                mapOf("score" to mapOf("target" to "#typed", "objective" to "example06", "equals" to 2)),
                mapOf("score" to mapOf("target" to "#items", "objective" to "example06", "equals" to if (ephemeral) 0 else 1)),
                mapOf("score" to mapOf("target" to "#captured", "objective" to "example06", "equals" to 1)),
                mapOf("score" to mapOf("target" to "#survivors", "objective" to "example06", "equals" to 1)),
                if (ephemeral) null else mapOf("score" to mapOf("target" to "#skipped", "objective" to "example06", "equals" to 42)),
            ),
        )))
        val java = Path.of(System.getProperty("java.home"), "bin",
            if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        val process = ProcessBuilder(java.toString(), "--enable-native-access=ALL-UNNAMED", "-jar", sandbox.toString(),
            "check", manifest.toString(), "--strict", "--validate-schema", "--report-file", report.toString())
            .directory(root.toFile()).redirectErrorStream(true).redirectOutput(sandboxLog.toFile()).start()
        try {
            assertTrue(process.waitFor(120, TimeUnit.SECONDS), "Example 06 sandbox run timed out in $mode mode")
            assertEquals(0, process.exitValue(), sandboxLog.readText())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
        val result = JSON.parseArray(report.readText()).getJSONObject(0)
        org.junit.jupiter.api.Assertions.assertTrue(result.getBooleanValue("passed")) { result.toString() }
        org.junit.jupiter.api.Assertions.assertEquals(0, result.getIntValue("diagnosticCount")) { result.toString() }
        val events = result.getJSONArray("outputs")
        val chat = events.indices.map(events::getJSONObject).filter { it.getString("command") == "tellraw" }
        assertEquals(listOf("19", "20", "0", "20"), chat.map { it.getString("text") })
        println("Example 06 Datapack Sandbox 26.3 ($mode): chat 19/20 alive and 0/20 after killing first, " +
            "two showcase_visited entities, ${if (ephemeral) 0 else 1} item entities, 0 diagnostics")
    }

    @Test fun linkerKeepsPrivateHelpersReachedByCallsTagsAndOverrides() {
        MCFPPStringTest.readFromString("func entry() {}", version = "26.3")
        assertEquals(0, Project.errorCount)
        val namespace = GlobalScope.localNamespaces.getValue("default.test")
        val entry = namespace.scope.functions.getValue("entry").single()
        fun helper(name: String, derived: Boolean): Function {
            val function = if (derived) Function(name, namespace.identifier, null).apply { isDerivedImplementation = true }
                else NoStackFunction(name, entry)
            namespace.scope.addFunction(function, false)
            function.commands.add(Command("say $name"))
            return function
        }
        val dead = helper("dead_block", false)
        val deadDerived = helper("dead_derived", true)
        val called = helper("called_block", false)
        val tagged = helper("tagged_block", true)
        val overridden = helper("overridden_block", true)
        val functions = listOf(entry, dead, deadDerived, called, tagged, overridden)
        fun path(function: Function) = LinkedMirProgram.functionPath(function.namespaceID.toString())
        val resources = functions.associate { path(it) to LinkedMirProgram.parseBody(
            if (it === entry) "execute store result score observed fixture run function ${called.namespaceID}"
            else "say ${it.identifier}"
        ) } + ("default.test/tags/function/test.json" to LinkedMirProgram.Resource.Json(
            com.alibaba.fastjson2.JSON.parseObject("""{"values":["${tagged.namespaceID}"]}""")))
        val data = Files.createTempDirectory("mcfpp-private-functions-")
        val previous = Project.config.resourceOverrides
        try {
            Project.config.resourceOverrides = listOf(path(overridden))
            DatapackLinker.link(data, resources)
            for (function in listOf(entry, called, tagged, overridden)) assertTrue(Files.exists(data.resolve(path(function))))
            for (function in listOf(dead, deadDerived)) assertFalse(Files.exists(data.resolve(path(function))))
        } finally {
            Project.config.resourceOverrides = previous
        }
    }

    @Test fun coalescesAFilterLoopAndKeepsAnArmWithAnObservableCondition() {
        val source = "storage demo:loop items[0]"
        val check = "execute if data $source run return run function demo:body"
        val branch = "execute if score current out matches 2 run return run function demo:append"
        val load = "execute store result score current out run data get $source 1"
        val append = "data modify storage demo:loop result append from $source"
        val advance = "data remove $source"
        val start = listOf("data modify storage demo:loop items set value [1,2,3,2]", "function demo:header")
        val bodies = mapOf("demo:header" to listOf(check, "return run function demo:exit"),
            "demo:exit" to listOf("return 0"),
            "demo:body" to listOf(load, branch, "return run function demo:next"),
            "demo:append" to listOf(append, "return run function demo:next"),
            "demo:next" to listOf(advance, "return run function demo:header"))
        fun coalesce(input: Map<String, List<String>>): Map<String, List<String>> {
            val program = LinkedMirProgram.fromBodies(input.mapValues { (_, lines) -> lines.map(MirCodec::parse) })
            MirLoopReturns.coalesce(program, program.ids, program.ids - setOf("demo:header", "demo:exit"))
            return program.bodies.mapValues { (_, lines) -> lines.map(MirCodec::render) }
        }
        val output = coalesce(bodies)
        assertEquals(setOf("demo:header", "demo:exit"), output.keys)
        assertEquals(listOf(check.replace("if data", "unless data").replace("demo:body", "demo:exit"), load,
            branch.substringBefore("return run") + append, advance, "return run function demo:header"),
            output.getValue("demo:header"))
        val before = ScoreCommandExecutor(start, bodies)
        val after = ScoreCommandExecutor(start, output)
        assertEquals(before.readNbt("demo:loop", "result"), after.readNbt("demo:loop", "result"))
        val stored = bodies + ("demo:body" to bodies.getValue("demo:body")
            .map { it.replace("execute if score", "execute store success score flag out if score") })
        assertTrue("demo:append" in coalesce(stored))
        val writesCondition = bodies + ("demo:append" to listOf("scoreboard players set current out 3", "return run function demo:next"))
        assertTrue("demo:append" in coalesce(writesCondition))
    }

    private fun rewrite(resources: Map<String, ByteArray>, pass: (LinkedMirProgram) -> Unit): Map<String, ByteArray> {
        val program = LinkedMirProgram.fromBytes(resources)
        pass(program)
        return resources.mapNotNull { (path, before) ->
            val bytes = program.resource(path)?.encode() ?: return@mapNotNull null
            if (bytes.contentEquals(before)) null else path to bytes
        }.toMap()
    }

    @Test fun linkingMergesLifecycleTagsAndHonorsAnExplicitReplacement() {
        val path = "minecraft/tags/function/load.json"
        val library = mapOf(path to "{\"values\":[\"lib:initialize\"]}".toByteArray())
        val generated = mapOf(path to "{\"values\":[\"demo:load\"]}".toByteArray())
        val combined = com.alibaba.fastjson2.JSON.parseObject(DatapackLinker.merge(library, generated).getValue(path))
        assertEquals(listOf("lib:initialize", "demo:load"), combined.getJSONArray("values").toList())
        val replacement = mapOf(path to "{\"replace\":true,\"values\":[\"demo:load\"]}".toByteArray())
        val replaced = com.alibaba.fastjson2.JSON.parseObject(DatapackLinker.merge(library, replacement).getValue(path))
        assertEquals(listOf("demo:load"), replaced.getJSONArray("values").toList())
    }

    @Test fun linksFunctionTagsResourcesAndDynamicFamiliesWithoutUnusedLibraryFiles() {
        val resources = mapOf(
            "demo/function/main.mcfunction" to "function #lib:actions\nloot give @s loot lib:reward\n",
            "lib/tags/function/actions.json" to "{\"values\":[\"lib:entry\"]}",
            "lib/function/entry.mcfunction" to "schedule function lib:next 1t\nfunction lib:dispatch/\$(name)\n",
            "lib/function/next.mcfunction" to "say next\n",
            "lib/function/dispatch/a.mcfunction" to "say a\n",
            "lib/function/dispatch/b.mcfunction" to "say b\n",
            "lib/loot_table/reward.json" to "{\"pools\":[]}",
            "lib/function/unused.mcfunction" to "say unused\n"
        ).mapValues { it.value.toByteArray() }
        val plan = DatapackLinker.resolve(resources, mapOf("demo/function/main.mcfunction" to "project function"))
        assertEquals(setOf("lib/function/unused.mcfunction"), plan.omitted)
        assertTrue(plan.retained.getValue("lib/function/dispatch/a.mcfunction").contains("dynamic"))
    }

    @Test fun followsVanillaDefaultNamespaceInCallsAndTagEntries() {
        val lifecycle = "minecraft/tags/function/load.json"
        val entry = "minecraft/function/initialize.mcfunction"
        val helper = "minecraft/function/helper.mcfunction"
        val unused = "minecraft/function/unused.mcfunction"
        val resources = mapOf(lifecycle to """{"values":[{"id":"initialize","required":false}]}""",
            entry to "execute if data storage demo:test ready run function helper",
            helper to "say hello", unused to "say unused").mapValues { it.value.encodeToByteArray() }
        val plan = DatapackLinker.resolve(resources, mapOf(lifecycle to "lifecycle tag"))
        assertEquals(setOf(lifecycle, entry, helper), plan.retained.keys)
        assertEquals(setOf(unused), plan.omitted)
    }

    @Test fun sharedScoreLiteralsRequireAnActiveLoadAndUnmodifiedTemporaryScores() {
        val tag = "minecraft/tags/function/load.json"
        val load = "demo/function/load.mcfunction"
        val definitions = (1..3).associate { "demo/function/arithmetic_$it.mcfunction" to "scoreboard players set temp_$it mcfpp_default 2" }
        val resources = (mapOf(tag to """{"values":["demo:load"]}""", load to "say started\n") +
            definitions.mapValues { (path, definition) ->
                val index = path.substringAfterLast('_').substringBefore('.')
                "$definition\nscoreboard players operation value mcfpp_default %= temp_$index mcfpp_default\n"
            }).mapValues { it.value.toByteArray() }
        fun replacements(input: Map<String, ByteArray>) = rewrite(input) { program ->
            for ((path, definition) in definitions) {
                val id = LinkedMirProgram.functionId(path)!!
                program.replace(id, program.bodies.getValue(id).map { statement ->
                    if (MirCodec.render(statement) == definition) statement.copy(tags = setOf(CommandTag.SCORE_LITERAL_ASSIGNMENT))
                    else statement
                })
            }
            MirScoreLiteralPooling.run(program, program.ids, "demo:load")
        }

        val pooled = replacements(resources)
        assertEquals("scoreboard objectives add mcfpp_const dummy\nscoreboard players set #2 mcfpp_const 2\nsay started\n",
            pooled.getValue(load).decodeToString())
        for (path in definitions.keys) assertEquals("scoreboard players operation value mcfpp_default %= #2 mcfpp_const\n",
            pooled.getValue(path).decodeToString())
        assertTrue(replacements(resources - tag).isEmpty())
        val observer = "demo/function/observer.mcfunction"
        assertTrue(replacements(resources + (observer to "scoreboard players get temp_1 mcfpp_default".toByteArray())).isEmpty())
        assertTrue(replacements(resources + (observer to "scoreboard players reset *".toByteArray())).isEmpty())
        assertTrue(replacements(resources + (observer to "scoreboard players reset #2".toByteArray())).isEmpty())
    }

    @Test fun inlinesTheCollectionPredicateAndRetainsExplicitCommandReferences() {
        MCFPPStringTest.readFromString("""
            func even(value: int): bool { return value % 2 == 0; }
            func select(values: list<int>): list<int> { return values.filter(even); }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions.values.flatten()
        val callback = functions.single { it.identifier == "even" }
        val selection = functions.single { it.identifier == "select" }
        val traversal = selection.typedIR!!.blocks.flatMap { it.instructions }
        assertTrue(traversal.any { it is Instruction.Binary && it.operation == "%" })
        assertFalse(traversal.any { it is Instruction.Call && it.declaration == callback.declarationId })
        val bodies = functions.filter { it.mirBody != null }.associate { it.namespaceID.toString() to it.mirBody!! }
        val select = selection.namespaceID.toString()
        val target = callback.namespaceID.toString()
        val analysis = MirAnalysis(bodies)
        assertEquals(0, analysis.functionReferenceCounts.getOrDefault(target, 0))
        assertTrue(bodies.filterKeys { it != target }.values.flatten().map { it.op }.any { it is MirInstruction.Execute &&
            it.clauses.any { clause -> clause is ExecuteClause.IfScoreMatches && clause.range == "0" } })
        assertTrue(bodies.filterKeys { it != target }.values.flatten().any {
            (it.op as? MirInstruction.ScoreOp)?.op == "%="
        })

        val entry = LinkedMirProgram.functionPath(select)
        val referenced = LinkedMirProgram.functionPath(target)
        val observer = "default.test/function/observer.mcfunction"
        val resources = bodies.mapKeys { LinkedMirProgram.functionPath(it.key) }
            .mapValues { LinkedMirProgram.Resource.FunctionBody(it.value, true) }
        for (command in listOf("function $target", "\$function ${target.substringBefore(':')}:even\$(suffix)",
            "execute store result score out scores run function $target", "scoreboard players get observer scores")) {
            val program = LinkedMirProgram.fromResources(resources + (observer to LinkedMirProgram.parseBody(command)))
            val plan = program.resolve(mapOf(entry to "entry", observer to "observer"))
            assertEquals(command != "scoreboard players get observer scores", referenced in plan.retained)
            assertEquals(command, (program.resource(observer) as LinkedMirProgram.Resource.FunctionBody).render())
        }
    }

    @Test fun keepsAnIntegerFoldInScoreStorageAndReturnsTheInitialValueWhenEmpty() {
        MCFPPStringTest.readFromString("""
            func total(values: list<int>, initial: int): int {
                return values.fold(initial) { accumulator, element -> accumulator + element };
            }
            func main() {
                external empty: list<int> = [];
                external entries: list<int> = [2, 3];
                var a = total(empty, 7);
                var b = total(entries, 7);
                /data modify storage demo:results empty set from storage mcfpp:system stack_frame[0].a
                /data modify storage demo:results populated set from storage mcfpp:system stack_frame[0].b
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions.values.flatten()
        val total = functions.single { it.identifier == "total" }
        val ir = total.optimizedIR!!
        val localScores = ir.declarations.values.filter { it.compilerTemporary }.associateBy {
            OptimizationPipeline.scoreName(total, it.name, it)
        }
        val bodies = functions.filter { it.mirBody != null }.associate { it.namespaceID.toString() to it.mirBody!! }
        val additions = bodies.mapValues { (_, body) -> body.mapNotNull { it.op as? MirInstruction.ScoreOp }
            .filter { it.op == "+=" && it.target.player in localScores } }.filterValues { it.isNotEmpty() }
        assertTrue(additions.isNotEmpty(), bodies.values.flatten().joinToString("\n", transform = MirCodec::render))
        val accumulatorNames = additions.values.flatten().map { localScores.getValue(it.target.player).name }.toSet()
        val loops = bodies.filterKeys { it in additions }
        val accesses = MirAnalysis(loops).instructionEffects.values.flatten().flatMap { it.nbtReads + it.nbtWrites }
        assertFalse(accesses.any { location ->
            location.nbtAddress()?.path?.segments?.any { it is NbtSegment.Field && it.name in accumulatorNames } == true
        })
        val commands = bodies.mapValues { (_, body) -> body.map(MirCodec::render) } +
            top.mcfpp.Project.macroFunction.map { (name, body) -> "mcfpp:dynamic/$name" to body.lines() }
        val runtime = ScoreCommandExecutor(listOf("function default.test:main"), commands)
        for ((field, expected) in listOf("empty" to 7, "populated" to 12)) {
            assertEquals(expected, (runtime.readNbt("demo:results", field) as top.mcfpp.nbt.tags.primitive.IntTag).value)
        }
    }

    @Test fun helloBuildProducesOneSmallPackAndReadablePipelineDumps() {
        val previousConfig = top.mcfpp.Project.config
        val root = Files.createTempDirectory("mcfpp-experience-")
        try {
            ProjectTemplates.create(root, false)
            val output = StringWriter()
            val errors = StringWriter()
            assertEquals(0, ProjectCli.run(arrayOf("build", "--dump-ir", "--stack-leak-check", "-level=WARN"),
                PrintWriter(output, true), PrintWriter(errors, true), root), errors.toString())
            val pack = root.resolve("build/${root.fileName}")
            val paths = Files.walk(pack).use { files -> files.filter(Files::isRegularFile).map { pack.relativize(it).toString().replace('\\','/') }.toList() }
            assertTrue(paths.any { it.endsWith("/main.mcfunction") })
            assertFalse(paths.any { it.startsWith("data/math/") || it.startsWith("data/mcfpp.minecraft.resource/") })
            assertFalse(Files.exists(root.resolve("build/Imports")))
            val load = Files.readString(pack.resolve("data/${root.fileName}/function/load.mcfunction"))
            assertFalse(load.contains("scoreboard objectives add mcfpp_pointer_counter"), load)
            assertFalse(load.contains("math:_init") || load.contains("summon item") || load.contains("summon marker"), load)
            assertFalse("data/mcfpp/function/sys.tick.mcfunction" in paths)
            val tick = Files.readString(pack.resolve("data/minecraft/tags/function/tick.json"))
            assertTrue("mcfpp:sys.stack_tick" in tick, tick)
            assertFalse("${root.fileName}:__tick" in tick, tick)
            val loadTag = Files.readString(pack.resolve("data/minecraft/tags/function/load.json"))
            assertFalse("${root.fileName}:init" in loadTag, loadTag)
            assertTrue("data/${root.fileName}/function/__tick.mcfunction" in paths)
            assertTrue("data/${root.fileName}/function/init.mcfunction" in paths)
            val ir = root.resolve("build/ir")
            assertTrue(Files.readString(ir.resolve("01-compiled.ir")).contains("stage=compiled"))
            assertTrue(Files.readString(ir.resolve("02-optimized.ir")).contains("commands {"))
            val linked = Files.readString(ir.resolve("03-linked.ir"))
            assertTrue(linked.contains("omit math/function/") && linked.contains("keep ${root.fileName}/function/main.mcfunction"), linked)
            assertTrue(output.toString().contains("MCFPP IR:"))
        } finally {
            top.mcfpp.Project.config = previousConfig
            root.toFile().deleteRecursively()
        }
    }

    @Test fun keepsLiteralCommandArgumentsAcrossReadOnlyTextInterpolation() {
        MCFPPStringTest.readFromString("""
            import mcfpp.lang:*
            func label(points: int): text {
                return "Points: ${'$'}{Text.of(points).color("green")}"
                    .hover(Text.of("Help"))
                    .suggestCommand("/help")
            }
            func main() {
                var points = 25
                print(label(points))
                print("Key: ${'$'}{Text.keybind("key.jump")}")
                /scoreboard objectives add example dummy
                /scoreboard players set #points example ${'$'}{points}
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val output = Files.createTempDirectory("mcfpp-text-command-")
        try {
            val commands = top.mcfpp.test.util.exportDatapackFunctions(output).getValue("default.test:main")
            assertTrue("scoreboard players set #points example 25" in commands, commands.joinToString("\n"))
            assertTrue("# print(label(points))" in commands, commands.joinToString("\n"))
            assertTrue("# /scoreboard players set #points example ${'$'}{points}" in commands)
        } finally {
            output.toFile().deleteRecursively()
        }
    }

    @Test fun inlinesFixedReferenceCallsAndRemovesTheirDescriptor() {
        MCFPPStringTest.readFromString("""
            func increment(points: ScoreRef) {
                points.tryRead { value -> points.set(value + 1) }
            }
            func main() {
                /scoreboard objectives add example dummy
                const points = scoreRef("#player", "example")
                points.set(10)
                increment(points)
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val output = Files.createTempDirectory("mcfpp-fixed-reference-")
        try {
            val functions = top.mcfpp.test.util.exportDatapackFunctions(output)
            val commands = functions.getValue("default.test:main").joinToString("\n")
            assertFalse("increment-call" in commands || "\"score_holder\"" in commands, commands)
            assertTrue("execute if score #player example matches -2147483648..2147483647 run scoreboard players add #player example 1"
                in commands, commands)
            assertTrue("# points.set(10)" in commands, commands)
            assertTrue("# increment(points)" in commands, commands)
            assertFalse("reference_read_entry_" in commands || functions.keys.any { "reference_read_entry_" in it }, commands)
            for (generic in listOf("Check a score before continuing", "Read a score and save its result", "Update scores",
                "Call a function", "Display text", "Prepare runtime command data"))
                assertFalse(functions.values.any { "# $generic" in it }, generic)
        } finally {
            output.toFile().deleteRecursively()
        }
    }

    @Test fun testsScorePresenceWithoutReadingAnUnusedValue() {
        MCFPPStringTest.readFromString("""
            func check(): bool {
                const address = scoreRef("#point", "example")
                return address.tryRead { value ->
                    /say Score exists
                }
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val output = Files.createTempDirectory("mcfpp-score-presence-")
        try {
            val commands = top.mcfpp.test.util.exportDatapackFunctions(output).getValue("default.test:check").joinToString("\n")
            assertTrue("if score #point example matches -2147483648..2147483647" in commands, commands)
            assertFalse("scoreboard players get #point example" in commands, commands)
        } finally {
            output.toFile().deleteRecursively()
        }
    }

    @Test fun authoredLifecycleOverridesAndTagEntriesArePreserved() {
        val previousConfig = top.mcfpp.Project.config
        val root = Files.createTempDirectory("mcfpp-lifecycle-")
        try {
            val definition = ProjectTemplates.create(root, false)
            val namespace = definition.values.getValue("namespace")
            val resources = root.resolve("src/main/resources/data")
            val tick = "$namespace/function/__tick.mcfunction"
            Files.writeString(Files.createDirectories(resources.resolve("$namespace/function")).resolve("__tick.mcfunction"),
                "say custom tick\n")
            Files.writeString(Files.createDirectories(resources.resolve("minecraft/tags/function")).resolve("load.json"),
                """{"values":["$namespace:init"]}""")
            Files.writeString(definition.file, """resourceOverrides = ["$tick"]""" + "\n" + Files.readString(definition.file))

            val errors = StringWriter()
            assertEquals(0, ProjectCli.run(arrayOf("build", "-level=WARN"),
                PrintWriter(StringWriter()), PrintWriter(errors, true), root), errors.toString())
            val data = root.resolve("build/${root.fileName}/data")
            assertEquals("say custom tick\n", Files.readString(data.resolve(tick)))
            assertTrue("$namespace:__tick" in Files.readString(data.resolve("minecraft/tags/function/tick.json")))
            assertTrue("$namespace:init" in Files.readString(data.resolve("minecraft/tags/function/load.json")))
        } finally {
            top.mcfpp.Project.config = previousConfig
            root.toFile().deleteRecursively()
        }
    }

    @Test fun aLinkedMacroThatSpawnsGarbageCollectionMarkersKeepsTheCleanupTick() {
        val previousConfig = top.mcfpp.Project.config
        try {
            MCFPPStringTest.readFromString("""
                func main() {
                    external x = 0
                    /summon minecraft:marker ${'$'}{x} 0 0 {Tags:["mcfpp_gc"]}
                }
            """.trimIndent(), version = "26.3")
            assertEquals(0, top.mcfpp.Project.errorCount)
            assertTrue(top.mcfpp.Project.macroFunction.values.any { "mcfpp_gc" in it })
            assertTrue(FunctionTag.TICK.functions.any { it === top.mcfpp.Project.mcfppSystemTick })
            assertTrue("scoreboard objectives add mcfpp_pointer_counter" in top.mcfpp.Project.projectLoad.cmdStr)
        } finally {
            top.mcfpp.Project.config = previousConfig
        }
    }
}
