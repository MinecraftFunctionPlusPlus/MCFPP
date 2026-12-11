package top.mcfpp.test

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.cli.ProjectCli
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.io.DatapackCreator
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.primitive.IntTag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.test.util.DatapackSandbox263
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.executePublishedFunctions
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPListType
import top.mcfpp.type.MCFPPMapType
import top.mcfpp.type.MCFPPVectorType
import top.mcfpp.type.MCFPPNBTType
import top.mcfpp.type.MCFPPUnionType
import top.mcfpp.util.LogProcessor
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isRegularFile
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EnumGeneralizedValueTest {
    @Test
    fun factoryDefaultCanReferenceAnEnumMemberWithALaterFunctionDeclaration() = CompilationSession.runIsolated {
        compile("""
            enum Curve { Linear = linear }
            data Animation {
                var curve: Curve
                new(curve: Curve = Curve.Linear) { return { curve } }
            }
            func linear(p: float): float { return p }
            func main() { var animation = Animation() }
        """)
        val member = enumeration("Curve").members.getValue("Linear")
        assertEquals(functions.getValue("linear").single(), member.dataCallable)
        val animation = assertNotNull(GlobalScope.getTemplate("default.test", "Animation"))
        val default = animation.factories.single().normalParams.single().defaultValue
        assertEquals(enumeration("Curve").getType().snapshot(member), default)
    }

    @Test
    fun namedCallableEnumMembersCanBeInvokedThroughRuntimeState() = CompilationSession.runIsolated {
        compile("""
            enum Curve {
                Linear = linear
                Square = square
            }
            data State { var curve: Curve }
            func linear(p: int): int { return p }
            func square(p: int): int { return p * p }
            func project(curve: Curve, p: int): int {
                var callable = curve.data
                return callable(p)
            }
            func directly(state: State, p: int): int { return state.curve(p) }
            func main() {
                external curve: Curve = Curve.Square
                external projected = project(curve, 3)
                external applied = directly({ curve }, 4)
            }
        """)
        val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
        val machine = executePublishedFunctions(main)
        assertEquals(9, machine.read(main.scope.getVar("projected") as top.mcfpp.core.lang.MCInt))
        assertEquals(16, machine.read(main.scope.getVar("applied") as top.mcfpp.core.lang.MCInt))
    }

    @Test
    fun example05RoundStateKeepsItsDeclaredBinding(@TempDir root: Path) = CompilationSession.runIsolated {
        val example = Path.of("../MCFPP-Example/05-score-nbt")
        val sandbox = DatapackSandbox263.jar
        assumeTrue(example.isDirectory() && sandbox.isRegularFile(), "Example 05 and Datapack Sandbox are required")
        for (name in listOf("mcfpp.toml", "mcfpp-packages.json", "src/main/mcfpp/round_state.mcfpp",
            "src/test/mcfpp/round_state_test.mcfpp")) {
            val target = root.resolve(name)
            Files.createDirectories(target.parent)
            Files.copy(example.resolve(name), target)
        }
        val output = StringWriter()
        val log = PrintWriter(output, true)
        val exit = ProjectCli.run(arrayOf("test", "--offline", "--dsb-jar=$sandbox"), log, log, root)
        assertEquals(0, exit, output.toString())
        assertTrue("1 passed, 0 failed, 0 skipped" in output.toString(), output.toString())
    }

    @Test
    fun evaluatesExpressionsAndKeepsTheirWidenedTypes() = CompilationSession.runIsolated {
        compile("""
            const seed = 9
            var folded = 3 * 7
            enum Values {
                /// Keep omitted values and following declarations in source order.
                Default,
                FromConst = seed + 1,
                FromVar = folded,
                Arithmetic = -(2 + 3) * 2,
                Text = "left".contact("right"),
                Float = 1.5f,
                Record = Packet(),
                FromObject = Defaults.payload,
                WholeObject = Defaults,
                FromList = [1, 2 + 1],
                FromDict = ({alpha: 4, beta: 5} as dict<int>),
                FromMap = ({entries: [{key: "a", value: 2}]} as map<int>),
                Position = 1 2 3,
                Range = 2 .. 8,
                Vector = ([4, 5, 6] as vec3),
                FromEnum = Other.A,
                FromData = Other.B.data,
                FromCall = twice(16),
            }

            enum Other { A = 41, B = 42 }
            data Packet { var amount: int = 17 }
            object data Defaults { const payload = [8, 13] }
            const func doubleValue(n: int): int { return n * 2 }
            const func twice(n: int): int {
                var input = n
                if (input > 0) { return doubleValue(input) }
                return 0
            }
            enum Empty {}
        """)
        val values = enumeration("Values")
        val expected = linkedMapOf(
            "Default" to "\"Default\"",
            "FromConst" to "10",
            "FromVar" to "21",
            "Arithmetic" to "-10",
            "Text" to "\"leftright\"",
            "Float" to "1.5f",
            "Record" to "{amount:17}",
            "FromObject" to "[8,13]",
            "WholeObject" to "{payload:[8,13]}",
            "FromList" to "[1,3]",
            "FromDict" to "{alpha:4,beta:5}",
            "FromMap" to "{entries:[{key:\"a\",value:2}]}",
            "Vector" to "[4,5,6]",
            "FromEnum" to "41",
            "FromData" to "42",
            "FromCall" to "32",
        )
        expected.forEach { (member, snbt) ->
            assertEquals(Tag.toNBT(snbt), values.members.getValue(member).data, member)
        }
        assertEquals((0 until values.members.size).toList(), values.members.values.map { it.value })
        assertEquals(MCFPPBaseType.String, values.members.getValue("Default").dataType)
        assertEquals(MCFPPBaseType.Int, values.members.getValue("FromConst").dataType)
        assertEquals(MCFPPBaseType.Float, values.members.getValue("Float").dataType)
        assertEquals(templateType("Packet"), values.members.getValue("Record").dataType)
        assertEquals(MCFPPListType(MCFPPBaseType.Int), values.members.getValue("FromList").dataType)
        assertEquals(MCFPPMapType(MCFPPBaseType.Int), values.members.getValue("FromMap").dataType)
        assertEquals(MCFPPVectorType(3), values.members.getValue("Vector").dataType)
        assertEquals(MCFPPBaseType.Pos3, values.members.getValue("Position").dataType)
        assertEquals(MCFPPBaseType.Range, values.members.getValue("Range").dataType)
        assertEquals(enumeration("Other").getType(), values.members.getValue("FromEnum").dataType)
        assertEquals(MCFPPBaseType.Int, values.members.getValue("FromData").dataType)
        assertEquals(MCFPPNBTType.NBT, enumeration("Empty").dataType)
    }

    @Test
    fun resolvesImportedMembersAndConstantsInTheirOwnFiles(@TempDir sources: Path) = CompilationSession.runIsolated {
        sources.resolve("01-consumer.mcfpp").writeText("""
            namespace fixture.consumer
            import fixture.producer:Source
            const base = 3
            enum Selected { Imported = Source.Direct.data + base }
        """.trimIndent())
        sources.resolve("02-producer.mcfpp").writeText("""
            namespace fixture.producer
            const base = 30
            enum Source { Direct = base }
        """.trimIndent())
        Project.config = ProjectConfig(version = "26.3", sourcePath = sources, rootNamespace = "fixture")
        val diagnostics = diagnostics {
            Project.init()
            Project.readProject()
            Project.indexType()
            Project.resolveField()
            Project.runAnnotation()
            Project.compile()
        }
        assertEquals(0, Project.errorCount, diagnostics.joinToString("\n"))
        assertEquals(IntTag(33), enumeration("Selected", "fixture.consumer").members.getValue("Imported").data)
    }

    @Test
    fun infersKnownMemberAndRuntimeDataTypesAndExportsTheirValues() = CompilationSession.runIsolated {
        compile(runtimeSource)
        val main = functions.getValue("main").single()
        assertEquals(MCFPPBaseType.String, main.scope.getVar("knownWord")?.type)
        assertEquals(MCFPPNBTType.Byte, main.scope.getVar("knownByte")?.type)
        assertEquals(IntTag(11), StorageAccess.constantEncoding(assertNotNull(main.scope.getVar("knownInt"))))
        assertEquals(enumeration("Mixed").dataType, main.scope.getVar("knownUnion")?.type)
        val report = functions.getValue("report").single()
        assertEquals(MCFPPBaseType.Int, report.scope.getVar("integerData")?.type)
        assertEquals(MCFPPBaseType.String, report.scope.getVar("wordData")?.type)
        assertEquals(templateType("Packet"), report.scope.getVar("packetData")?.type)
        assertEquals(MCFPPListType(MCFPPBaseType.Int), report.scope.getVar("listData")?.type)
        val mixed = assertIs<MCFPPUnionType>(report.scope.getVar("mixedData")?.type)
        assertEquals(setOf(MCFPPBaseType.String, MCFPPNBTType.Byte), mixed.types.toSet())
        assertEquals(mixed, enumeration("Mixed").dataType)
        assertEquals(MCFPPNBTType.NBT, report.scope.getVar("mixedNbt")?.type)
        val machine = executePublishedFunctions(main)
        val actual = assertIs<CompoundTag>(machine.readNbt("fixture:enum", "result"))
        fields.forEach { (name, snbt) -> assertEquals(Tag.toNBT(snbt), actual.get(name), name) }
        assertEquals(StringTag("ready"), machine.readNbt("fixture:enum", "mixedWord"))
        assertEquals(listOf("ready", "7"), machine.messages)
    }

    @Test
    fun runtimeDataExecutesInDatapackSandbox(@TempDir root: Path) = CompilationSession.runIsolated {
        assumeTrue(DatapackSandbox263.jar.isRegularFile(), "The bundled Datapack Sandbox is required")
        compile(runtimeSource)
        DatapackCreator.createDatapack(root.toString())
        val pack = Files.walk(root).use { paths ->
            paths.filter { it.name == "pack.mcmeta" }.findFirst().orElseThrow().parent
        }
        val result = DatapackSandbox263.snapshot(root, pack, listOf("function default.test:main"), load = true)
            .getJSONObject("storage").getJSONObject("fixture:enum")
        assertEquals("ready", result.getString("mixedWord"))
        val payload = result.getJSONObject("result")
        assertEquals(12, payload.getIntValue("integer"))
        assertEquals("alpha", payload.getString("word"))
        assertEquals(17, payload.getJSONObject("packet").getIntValue("amount"))
        assertEquals(listOf(4, 9), payload.getJSONArray("items").toList())
        assertEquals(7, payload.getIntValue("mixed"))
    }

    @Test
    fun copiesRuntimePositionDataThroughTypedAndNbtViews() = CompilationSession.runIsolated {
        compile("""
            enum Places { Origin = 1 2 3, Relative = ~ ~1 ~ }
            func save(place: Places) {
                var coords: pos3 = place.data
                external raw: nbt = coords
                /data modify storage fixture:enum position set from storage mcfpp:system stack_frame[0].raw
            }
            func main() { save(Places.Origin) }
        """)
        val main = functions.getValue("main").single()
        val machine = executePublishedFunctions(main)
        val expected = Tag.toNBT("""[{prefix:"",number:1L},{prefix:"",number:2L},{prefix:"",number:3L}]""")
        assertEquals(expected, machine.readNbt("fixture:enum", "position"))
    }

    @Test
    fun rejectsRuntimeAndCompilerOnlyValuesWithMemberDiagnostics() {
        val cases = listOf(
            "external runtimeValue: int = 3" to "runtimeValue",
            "var runtimeValue = produce()" to "runtimeValue",
            "" to "produce()",
            "" to "tryProduce()",
            "" to "null",
            "" to "noResult()",
            "" to "int",
        )
        for ((declaration, expression) in cases) CompilationSession.runIsolated {
            val messages = diagnostics {
                MCFPPStringTest.readFromString("""
                    $declaration
                    enum Broken { Member = $expression }
                    func produce(): int { return 3 }
                    const func tryProduce(): int { return produce() }
                    const func noResult() {}
                """.trimIndent(), version = "26.3")
            }
            assertTrue(Project.errorCount > 0, expression)
            assertTrue(messages.any { "Broken.Member" in it && ("constant" in it.lowercase() || "NBT" in it) },
                "$expression\n${messages.joinToString("\n")}")
            assertTrue(enumeration("Broken").members.isEmpty(), expression)
        }
    }

    @Test
    fun rejectsTopLevelVariableReassignedInNestedFunctionBlock() = CompilationSession.runIsolated {
        val messages = diagnostics {
            MCFPPStringTest.readFromString("""
                var seed = 1
                enum Values { FromVar = seed, Independent = 8 }
                func changeSeed() {
                    if (true) { seed += 1 }
                }
            """.trimIndent(), version = "26.3")
        }
        assertTrue(messages.any { "Values.FromVar" in it && "non-constant variable 'seed'" in it },
            messages.joinToString("\n"))
        assertEquals(setOf("Independent"), enumeration("Values").members.keys)
    }

    @Test
    fun allowsTopLevelValuesWhenAParameterOrLocalIsReassigned() = CompilationSession.runIsolated {
        compile("""
            var seed = 1
            enum Values { FromVar = seed }
            func changeLocal() {
                var seed = 8
                if (true) { seed += 1 }
            }
            func changeParameter(seed: int) { seed += 1 }
        """)
        assertEquals(IntTag(1), enumeration("Values").members.getValue("FromVar").data)
    }

    @Test
    fun diagnosesEnumAndConstantCyclesAndKeepsIndependentMembers() {
        val cases = listOf(
            "enum First { A = Second.B, Good = 8 }\nenum Second { B = First.A }",
            "const loop = First.A.data\nenum First { A = loop, Good = 8 }",
        )
        for (source in cases) CompilationSession.runIsolated {
            val messages = diagnostics { MCFPPStringTest.readFromString(source, version = "26.3") }
            assertTrue(Project.errorCount > 0, source)
            assertTrue(messages.any { "cycl" in it.lowercase() && "First.A" in it }, messages.joinToString("\n"))
            assertEquals(setOf("Good"), enumeration("First").members.keys)
        }
    }

    @Test
    fun detectsDuplicatesAfterConstantFolding() = CompilationSession.runIsolated {
        val messages = diagnostics {
            MCFPPStringTest.readFromString("enum Duplicate { First = 2 + 3, Second = 5b, Third = 6 }", version = "26.3")
        }
        assertEquals(1, Project.errorCount, messages.joinToString("\n"))
        assertTrue(messages.any { "Duplicate.First" in it && "Duplicate.Second" in it && "equivalent NBT" in it })
        val duplicate = enumeration("Duplicate")
        assertEquals(setOf("First", "Third"), duplicate.members.keys)
        assertEquals(1, duplicate.members.getValue("Third").value)
    }

    private fun compile(source: String) {
        val messages = diagnostics { MCFPPStringTest.readFromString(source.trimIndent(), version = "26.3") }
        assertEquals(0, Project.errorCount, messages.joinToString("\n"))
    }

    private fun diagnostics(action: () -> Unit): List<String> = LogProcessor.beginDiagnosticCapture().use { capture ->
        action()
        capture.seal().diagnostics.map { it.message }
    }

    private fun enumeration(name: String, namespace: String = "default.test") =
        assertNotNull(GlobalScope.localNamespaces.getValue(namespace).scope.getEnum(name))

    private fun templateType(name: String) =
        assertNotNull(GlobalScope.localNamespaces.getValue("default.test").scope.getTemplate(name)).getType()

    private val functions get() = GlobalScope.localNamespaces.getValue("default.test").scope.functions

    private val fields = linkedMapOf(
        "integer" to "12", "integerNbt" to "11", "word" to "\"alpha\"", "packet" to "{amount:17}", "amount" to "17",
        "items" to "[4,9]", "item" to "9", "mixed" to "7b", "fraction" to "1.5f", "flag" to "1b",
        "small" to "6b", "shortValue" to "700s", "longValue" to "9007199254740993L", "doubleValue" to "3.25d",
    )

    private val runtimeSource = """
        data Packet { var amount: int = 17 }
        enum Numbers { Eleven = 11, Twelve = 12 }
        enum Words { Alpha = "alpha", Beta = "beta" }
        enum Packets { First = Packet() }
        enum Lists { First = [4, 9], Second = [5, 8] }
        enum Mixed { Word = "ready", Small = 7b }
        enum Fractions { First = 1.5f }
        enum Flags { First = true }
        enum Bytes { First = 6b }
        enum Shorts { First = 700s }
        enum Longs { First = 9007199254740993L }
        enum Doubles { First = 3.25d }

        func report(number: Numbers, word: Words, packet: Packets, items: Lists, mixed: Mixed,
                    fraction: Fractions, flag: Flags, small: Bytes, shortValue: Shorts,
                    longValue: Longs, doubleValue: Doubles) {
            var integerData = number.data
            var wordData = word.data
            var packetData = packet.data
            var listData = items.data
            var mixedData = mixed.data
            print(mixedData)
            var mixedNbt: nbt = mixedData
            var integerNbt: nbt = integerData
            external result: nbt = {
                integer: integerData + 1, integerNbt: integerNbt, word: wordData, packet: packetData, amount: packet.data.amount,
                items: listData, item: items.data[1], mixed: mixedNbt, fraction: fraction.data, flag: flag.data,
                small: small.data, shortValue: shortValue.data, longValue: longValue.data, doubleValue: doubleValue.data
            }
            /data modify storage fixture:enum result set from storage mcfpp:system stack_frame[0].result
        }

        func main() {
            const knownInt = Numbers.Eleven.data
            var knownWord = Mixed.Word.data
            var knownByte = Mixed.Small.data
            var knownUnion: (string | byte) = Mixed.Word.data
            report(Numbers.Eleven, Words.Alpha, Packets.First, Lists.First, Mixed.Word,
                Fractions.First, Flags.First, Bytes.First, Shorts.First, Longs.First, Doubles.First)
            /data modify storage fixture:enum mixedWord set from storage fixture:enum result.mixed
            report(Numbers.Eleven, Words.Alpha, Packets.First, Lists.First, Mixed.Small,
                Fractions.First, Flags.First, Bytes.First, Shorts.First, Longs.First, Doubles.First)
        }
    """
}
