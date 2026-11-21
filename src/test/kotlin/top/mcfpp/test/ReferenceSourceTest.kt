package top.mcfpp.test

import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.LibraryPublicationConfig
import top.mcfpp.command.Commands
import top.mcfpp.io.DatapackCreator
import top.mcfpp.io.LibBinWriter
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.IntTag
import top.mcfpp.nbt.tags.primitive.ShortTag
import top.mcfpp.test.util.*
import top.mcfpp.util.LogProcessor
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlin.test.Test

/** Actual standard-library declarations -> source compiler -> exported Minecraft commands. */
class ReferenceSourceTest {
    @Test fun enumReferencesDecodeNativeTagsAndWriteDeclaredRepresentations() = fixture("""
        enum Wire { named, one=1b, pair={v:[2b,3b]}, large=9007199254740993L }
        func readWire(){
            nbtStorageRef<Wire>("test:wire", "input").tryRead { value ->
                nbtStorageRef<Wire>("test:wire", "output").set(value)
                nbtStorageRef<string>("test:wire", "name").set(value.identifier)
                /say decoded
            }
        }
        func main(){
            /data modify storage test:wire input set value 1
            readWire()
            /data modify storage test:wire byteResult set from storage test:wire output
            /data modify storage test:wire byteName set from storage test:wire name
            /data modify storage test:wire input set value {v:[2L,3L]}
            readWire()
            /data modify storage test:wire pairResult set from storage test:wire output
            /data modify storage test:wire input set value {v:[3,2]}
            readWire()
            /data modify storage test:wire input set value {v:[2,3],extra:0}
            readWire()
            /data modify storage test:wire input set value 9007199254740992.0d
            readWire()
            /data modify storage test:wire input set value "named"
            readWire()
            /data remove storage test:wire input
            readWire()
        }
    """.trimIndent()) { main, functions ->
        val machine = execute(main, functions)
        assertEquals(listOf("decoded", "decoded", "decoded"), machine.messages)
        assertEquals(top.mcfpp.nbt.tags.primitive.ByteTag(1), machine.readStorage("test:wire", "byteResult"))
        assertEquals("one", machine.readStorage("test:wire", "byteName").value)
        assertEquals(top.mcfpp.nbt.tags.Tag.toNBT("{v:[2b,3b]}"), machine.readStorage("test:wire", "pairResult"))
        assertEquals("named", machine.readStorage("test:wire", "output").value)
    }

    @Test fun scalarEnumReadsMatchTheFixedStoragePathAndRejectDifferentValues() = fixture("""
        enum Mode { waiting, running=5b, large=9007199254740993L }
        func checkMode() {
            nbtStorageRef<Mode>("test:mode", "current.stage").tryRead { mode ->
                nbtStorageRef<Mode>("test:mode", "output").set(mode)
                /say decoded
            }
        }
        func main() {
            /data modify storage test:mode current set value {stage:5L}
            checkMode()
            /data modify storage test:mode current.stage set value "5"
            checkMode()
            /data modify storage test:mode current.stage set value 5.000000000000001d
            checkMode()
            /data modify storage test:mode current.stage set value 9007199254740992d
            checkMode()
            /data remove storage test:mode current.stage
            checkMode()
        }
    """.trimIndent()) { main, functions ->
        val commands = functions.values.flatten()
        assertTrue(commands.any { it.startsWith("execute if data storage test:mode {\"current\":{\"stage\":5L}} run ") })
        val machine = execute(main, functions)
        assertEquals(listOf("decoded"), machine.messages)
        assertEquals(top.mcfpp.nbt.tags.primitive.ByteTag(5), machine.readStorage("test:mode", "output"))
    }

    @Test fun explicitFactoriesReferenceCopiesAndAddressAssignmentUseTheSameBackend() = fixture("""
        func main() {
            /data modify storage test:data first set value 0
            /data modify storage test:data second set value 99
            var objective = "hp"
            const fixed: ScoreRef = scoreRef("#fixed", objective)
            objective = "other"
            fixed.set(7)
            var current: NBTRef<int> = nbtStorageRef<int>("test:data", "first")
            var copied = current
            var projected = current as NBTRef<int>
            current = nbtStorageRef<int>("test:data", "second")
            projected.set(10)
            copied.set(11)
            fixed.tryRead { value ->
                if (value == 7) {
                    /say fixed-score
                }
            }
            copied.tryRead { value ->
                if (value == 11) {
                    /say copied-storage
                }
            }
            var target = entityByName("Alice")
            var air: NBTRef<short> = target.dat.air
            target.dat.air = 4s
            air.tryRead { value ->
                nbtStorageRef<short>("test:data", "observedAir").set(value)
                /say address-assignment
            }
            nbtEntityRef<short>(target, "Air").set(5s)
            nbtBlockRef<int>("minecraft:overworld", 1, 64, 2, "count").set(6)
        }
    """.trimIndent()) { main, functions ->
        val machine = execute(main, functions)
        assertEquals(listOf("fixed-score", "copied-storage", "address-assignment"), machine.messages)
        assertEquals(7, machine.score("#fixed", "hp"))
        assertEquals(11, (machine.readStorage("test:data", "first").value as Number).toInt())
        assertEquals(99, (machine.readStorage("test:data", "second").value as Number).toInt())
        assertEquals(4, (machine.readStorage("test:data", "observedAir").value as Number).toInt())
        assertEquals(5, (machine.readEntity("Alice", "Air").value as Number).toInt())
        assertEquals(6, (machine.readBlock("minecraft:overworld", 1, 64, 2, "count").value as Number).toInt())
    }

    @Test fun entityProjectionsCaptureArgumentsAndScopedCallbacksResolveTheirOriginalExecutor() = fixture("""
        func nextIndex(): int {
            /say index-once
            return 0;
        }
        func nextObjective(): string {
            /say objective-once
            return "points";
        }
        func readBound(value: ScoreRef) {
            value.tryRead { points ->
                if (points == 13) {
                    /say bound-alice
                }
            }
        }
        func main() {
            var target = entityByName("Alice")
            var score: ScoreRef = target.score[nextObjective()]
            score.set(13)
            var index = nextIndex()
            var first: NBTRef<short> = target.dat.passengers[index].air
            index = 1
            first.set(8s)
            target.dat.fields["a.b\"c\\d"].set(9)
            target.withEntityCtx { origin ->
                const saved: ScoreRef = origin.executor.score["points"]
                entityByName("Bob").withEntityCtx { nested ->
                    readBound(saved)
                }
            }
        }
    """.trimIndent()) { main, functions ->
        val machine = execute(main, functions)
        assertEquals(listOf("objective-once", "index-once", "bound-alice"), machine.messages)
        assertEquals(8, (machine.readEntity("Alice", "Passengers[0].Air").value as Number).toInt())
        assertEquals(2, (machine.readEntity("Alice", "Passengers[1].Air").value as Number).toInt())
        assertEquals(9, (machine.readEntity("Alice", "Fields.\"a.b\\\"c\\\\d\"").value as Number).toInt())
        assertEquals(13, machine.score("Alice", "points"))
        assertEquals(5, machine.score("Bob", "points"))
    }

    @Test fun knownScoreAddressesSurviveCallsAndMissingScoresSkipTheCallback() = fixture("""
        func increment(ref: ScoreRef) {
            ref.tryRead { points ->
                ref.set(points + 1)
                /say found-score
            }
        }
        func remember(ref: ScoreRef, amount: int): () -> void {
            var local = ref
            var write: () -> void = { local.set(amount); }
            local = scoreRef("#other", "hp")
            return write;
        }
        func observe(ref: ScoreRef) {
            ref.tryRead { value ->
                ref.set(value + 1)
                /data modify storage test:data observed set from storage mcfpp:system stack_frame[0].value
            }
        }
        func copyToVisibleScore(ref: ScoreRef) {
            ref.tryRead { value ->
                /execute store result score #copy hp run data get storage mcfpp:system stack_frame[0].value 1
            }
        }
        func main() {
            /scoreboard players set #fixed hp 0
            /scoreboard players set #dynamic hp 0
            /scoreboard players set #other hp 41
            /scoreboard players set #observed hp 5
            /scoreboard players set #copy hp 41
            /data modify storage test:data holder set value "#dynamic"
            const fixed = scoreRef("#fixed", "hp")
            increment(fixed)
            nbtStorageRef<string>("test:data", "holder").tryRead { holder ->
                increment(scoreRef(holder, "hp"))
            }
            increment(scoreRef("#missing", "hp"))
            observe(scoreRef("#observed", "hp"))
            copyToVisibleScore(scoreRef("#missing", "hp"))
            external amount = 7;
            var write = remember(scoreRef("#remembered", "hp"), amount)
            write()
        }
    """.trimIndent()) { main, functions ->
        val commands = functions.values.flatten()
        val fixedRead = functions.values.single { body -> body.any { it.endsWith("run scoreboard players get #fixed hp") } }
        assertTrue(fixedRead.none { "\"environment\"" in it || ".environment.capture_" in it })
        assertTrue(fixedRead.any { "store result score" in it && it.endsWith("run scoreboard players get #fixed hp") })
        assertTrue(fixedRead.none { "run data remove storage" in it })
        assertTrue(commands.any { "store result storage" in it && it.endsWith("run scoreboard players get #observed hp") })
        assertTrue(commands.any { it.startsWith("scoreboard players operation #fixed hp = ") })
        assertTrue(commands.any { "scoreboard players get \$(" in it && it.endsWith(" hp") })
        val machine = execute(main, functions)
        assertEquals(listOf("found-score", "found-score"), machine.messages)
        assertEquals(1, machine.score("#fixed", "hp"))
        assertEquals(1, machine.score("#dynamic", "hp"))
        assertEquals(7, machine.score("#remembered", "hp"))
        assertEquals(41, machine.score("#other", "hp"))
        assertEquals(6, machine.score("#observed", "hp"))
        assertEquals(5, machine.readStorage("test:data", "observed").value)
        assertEquals(41, machine.score("#copy", "hp"))
    }

    @Test fun sourceRejectsInvalidExplicitAddressOperandsAndSetTypes() = fixture("""
        func main() {
            var invalid = scoreRef("@a", "hp")
            var valid = nbtStorageRef<int>("test:data", "first")
            valid.set("wrong")
            var relative = nbtBlockRef<int>("minecraft:overworld", "~1", 64, 2, "count")
        }
    """.trimIndent(), expectErrors = true) { _, _ -> }

    private fun fixture(program: String, expectErrors: Boolean = false,
                        action: (Function, Map<String, List<String>>) -> Unit) {
        val previousConfig = Project.config
        val previousIgnore = CompileSettings.ignoreStdLib
        val previousDebug = CompileSettings.isDebug
        val temporary = Files.createTempDirectory("mcfpp-reference-source-")
        try {
            Project.config = ProjectConfig().apply { includes = arrayListOf() }
            CompileSettings.ignoreStdLib = true
            fun exportLibrary(name: String, source: String): Path {
                val output = temporary.resolve(name)
                Project.config.library = LibraryPublicationConfig("fixture:reference-source-$name", "1.0.0")
                MCFPPStringTest.readFromString(source, version = "26.3")
                assertEquals(0, Project.errorCount)
                LibBinWriter.write(output.toString())
                assertTrue(Files.isRegularFile(output.resolve("bin.mclib")), "Library export must produce bin.mclib")
                Files.writeString(output.resolve("module.json"), "{}")
                return output
            }
            val result = exportLibrary("result", "namespace mcfpp.minecraft.std\n" +
                Files.readString(Path.of("src/main/mcfpp/minecraft/std/CommandResult.mcfpp")))
            Project.config.includes = arrayListOf(result.toString())
            val resources = listOf("ResourceID", "Advancement", "EntityType", "LootTablePredicate")
                .joinToString("\n") { Files.readString(Path.of("src/main/mcfpp/minecraft/resource/$it.mcfpp")) }
            val resource = exportLibrary("resource", "namespace mcfpp.minecraft.resource\nimport mcfpp.minecraft.std:*\n$resources")
            Project.config.includes = arrayListOf(result.toString(), resource.toString())
            val schema = exportLibrary("entity", """
                namespace mcfpp.minecraft.entity
                import mcfpp.minecraft.std:*
                import mcfpp.minecraft.resource:*
                data EntityData {
                    @Name("Air") var air: short
                    @Name("Passengers") var passengers: list<EntityData>
                    @Name("Fields") var fields: dict<int>
                }
            """.trimIndent())
            Project.config.includes = arrayListOf(result.toString(), resource.toString(), schema.toString())
            val factorySource = Files.readString(Path.of("src/main/mcfpp/lang/reference.mcfpp"))
            val entitySource = Files.readString(Path.of("src/main/mcfpp/lang/entity.mcfpp"))
            val (sourceImports, sourceDeclarations) = (factorySource.lines() + entitySource.lines())
                .partition { it.trimStart().startsWith("import ") }
            val source = (listOf("import mcfpp.minecraft.entity:*", "import mcfpp.minecraft.resource:*") +
                sourceImports + sourceDeclarations + program).joinToString("\n")
            val diagnostics = LogProcessor.beginDiagnosticCapture().use { capture ->
                MCFPPStringTest.readFromString(source, version = "26.3")
                capture.seal().diagnostics.map { it.message }
            }
            if (expectErrors) {
                assertTrue(Project.errorCount > 0)
                assertTrue(diagnostics.any { "fixed scoreboard holder" in it }, diagnostics.joinToString("\n"))
                assertFalse(diagnostics.any { "no viable alternative" in it || "extraneous input" in it }, diagnostics.joinToString("\n"))
            } else assertEquals(0, Project.errorCount, diagnostics.joinToString("\n"))
            val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
            val functions = linkedMapOf<String, List<String>>()
            if (!expectErrors) {
                val output = temporary.resolve("export")
                DatapackCreator.createDatapack(output.toString())
                val data = output.resolve(Project.config.name).resolve("data")
                Files.walk(data).use { paths -> paths.filter { Files.isRegularFile(it) && it.toString().endsWith(".mcfunction") }.forEach { file ->
                    val relative = data.relativize(file)
                    if (relative.nameCount >= 3 && relative.getName(1).toString() == "function") {
                        val name = relative.subpath(2, relative.nameCount).joinToString("/") { it.toString() }.removeSuffix(".mcfunction")
                        functions["${relative.getName(0)}:$name"] = Files.readAllLines(file)
                    }
                } }
            }
            action(main, functions)
        } finally {
            Project.config = previousConfig
            CompileSettings.ignoreStdLib = previousIgnore
            CompileSettings.isDebug = previousDebug
            temporary.toFile().deleteRecursively()
        }
    }

    private fun execute(main: Function, functions: Map<String, List<String>>): ContextCommandExecutor {
        val position = ContextPosition(0.0, 64.0, 0.0)
        val rotation = ContextRotation(0.0, 0.0)
        val alice = ContextEntity("Alice", "minecraft:player", position = position, rotation = rotation, nbt = mapOf(
            "Air" to ShortTag(9),
            "Passengers" to ListTag().apply { add(CompoundTag("Air" to ShortTag(1))); add(CompoundTag("Air" to ShortTag(2))) },
            "Fields" to CompoundTag("a.b\"c\\d" to IntTag(3))))
        val bob = ContextEntity("Bob", "minecraft:player", position = position, rotation = rotation)
        return ContextCommandExecutor(listOf(Commands.stackIn().analyze(), "function ${main.namespaceID}"), functions,
            listOf(alice, bob), bob, initialScores = mapOf("Alice points" to 7, "Bob points" to 5),
            world = { _, _, _ -> ContextBlock("minecraft:chest", nbt = mapOf("count" to IntTag(0))) },
            macros = Project.macroFunction.toMap())
    }
}
