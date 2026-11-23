package top.mcfpp.test

import top.mcfpp.cli.ProjectCli
import top.mcfpp.io.DatapackLinker
import top.mcfpp.project.ProjectTemplates
import top.mcfpp.model.function.FunctionTag
import top.mcfpp.optimization.mir.*
import top.mcfpp.command.CommandTag
import top.mcfpp.optimization.ScalarCallbackInlining
import top.mcfpp.optimization.FoldAccumulatorScores
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.ScoreCommandExecutor
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DatapackExperienceTest {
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

    @Test fun inlinesOnlyScoreCallbacksWithOneUnconditionalCallInTheLinkedPack() {
        val loop = "demo/function/loop_header_1.mcfunction"
        val callback = "demo/function/lambda_2_int.mcfunction"
        val target = "demo:lambda_2_int"
        val tail = "return run function demo:loop_header_1\n"
        val holder = "lambda_2.return.a"
        val predicate = "execute store success score $holder mcfpp_boolean if score value mcfpp_default matches 0\n"
        val resources = mapOf(loop to "function $target\n$tail", callback to "${predicate}return 0\n")
            .mapValues { (_, text) -> text.toByteArray() }
        fun optimize(input: Map<String, ByteArray>): Pair<Set<String>, Map<String, ByteArray>> {
            lateinit var result: ScalarCallbackInlining.Result
            val replacements = rewrite(input) {
                result = ScalarCallbackInlining.run(it, setOf(target), setOf(LinkedMirProgram.functionId(loop)!!))
            }
            return result.omitted.mapTo(hashSetOf(), LinkedMirProgram::functionPath) to replacements
        }

        val result = optimize(resources)
        assertEquals(setOf(callback), result.first)
        assertEquals(predicate + tail, result.second.getValue(loop).decodeToString())

        val other = "demo/function/other.mcfunction"
        val branch = "execute if score $holder mcfpp_boolean matches 1 run say even\n"
        val sequence = resources + (loop to "function $target\n$branch$tail".toByteArray())
        assertEquals("execute if score value mcfpp_default matches 0 run say even\n$tail",
            optimize(sequence).second.getValue(loop).decodeToString())
        assertEquals("$predicate$branch$tail", optimize(sequence +
            (other to "scoreboard players get $holder mcfpp_boolean\n".toByteArray())).second.getValue(loop).decodeToString())

        assertTrue(optimize(resources + (other to "function $target\n".toByteArray())).first.isEmpty())
        assertTrue(optimize(resources + (other to "\$function demo:lambda_\$(suffix)\n".toByteArray())).first.isEmpty())
        assertTrue(optimize(resources + (loop to "execute store result score out scores run function $target\n$tail".toByteArray())).first.isEmpty())
    }

    @Test fun keepsAnIntegerFoldInScoreStorageAndReturnsTheInitialValueWhenEmpty() {
        val wrapper = "demo/function/fold.mcfunction"
        val loop = "demo/function/loop_header_1.mcfunction"
        val frame = "storage mcfpp:system stack_frame[0]"
        val carry = "callback.total mcfpp_default"
        val returned = "callback.return mcfpp_default"
        val resources = mapOf(
            wrapper to listOf("data modify $frame.accumulator set from $frame.initial", "data modify $frame.temp_1 set from $frame.source",
                "function demo:loop_header_1", "data modify $frame.return set from $frame.accumulator", "return 1"),
            loop to listOf("execute unless data $frame.temp_1[0] run return 0",
                "execute store result score $carry run data get $frame.accumulator 1",
                "execute store result score element mcfpp_default run data get $frame.temp_1[0] 1",
                "scoreboard players operation temp_2 mcfpp_default = $carry",
                "scoreboard players operation $returned = temp_2 mcfpp_default",
                "scoreboard players operation $returned += element mcfpp_default",
                "execute store result $frame.accumulator int 1 run scoreboard players get $returned",
                "data remove $frame.temp_1[0]", "return run function demo:loop_header_1")
        ).mapValues { (_, lines) -> lines.joinToString("\n", postfix = "\n").toByteArray() }
        fun optimize(input: Map<String, ByteArray>) = rewrite(input) {
            FoldAccumulatorScores.run(it, setOf(LinkedMirProgram.functionId(wrapper)!!), setOf(LinkedMirProgram.functionId(loop)!!))
        }
        val folded = optimize(resources)
        val loopBody = folded.getValue(loop).decodeToString()
        assertTrue("scoreboard players operation $carry += element mcfpp_default" in loopBody)
        assertFalse(".accumulator" in loopBody || "temp_2" in loopBody)
        val functions = mapOf("demo:fold" to folded.getValue(wrapper).decodeToString().lines(), "demo:loop_header_1" to loopBody.lines())
        for ((source, expected) in listOf("[]" to 7, "[2,3]" to 12)) {
            val runtime = ScoreCommandExecutor(listOf("data modify storage mcfpp:system stack_frame prepend value {}",
                "data modify $frame.initial set value 7", "data modify $frame.source set value $source", "function demo:fold"), functions)
            assertEquals(expected, (runtime.readNbt("mcfpp:system", "stack_frame[0].return") as top.mcfpp.nbt.tags.primitive.IntTag).value)
        }
        val additionalCaller = "demo/function/other.mcfunction" to "function demo:loop_header_1\n".toByteArray()
        assertTrue(optimize(resources + additionalCaller).isEmpty())
    }

    @Test fun helloBuildProducesOneSmallPackAndReadablePipelineDumps() {
        val previousConfig = top.mcfpp.Project.config
        val root = Files.createTempDirectory("mcfpp-experience-")
        try {
            ProjectTemplates.create(root, false)
            val output = StringWriter()
            val errors = StringWriter()
            assertEquals(0, ProjectCli.run(arrayOf("build", "--dump-ir", "-level=WARN"),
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
