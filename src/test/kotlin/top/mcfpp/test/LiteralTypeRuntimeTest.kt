package top.mcfpp.test

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import org.junit.jupiter.api.io.TempDir
import top.mcfpp.Project
import top.mcfpp.analysis.Instruction
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.io.DatapackCreator
import top.mcfpp.io.MCFPPFile
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.DatapackSandbox263
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.util.LogProcessor
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LiteralTypeRuntimeTest {
    @Test
    fun scalarLiteralParametersAndLocalsExecute(@TempDir root: Path) {
        val chat = runPack(root, """
            func report(word: "a", negative: -1, tiny: 1b, small: 1s, wide: 1L,
                        decimal: 1.5f, precise: 1.5d, flag: true) {
                var exact: "a" = word
                var number: -1 = negative
                var joined: string = exact + "!"
                var sum: int = number + 10
                var positive: int = -number
                var multiplied: float = decimal * 2.0f
                var inverted: bool = !flag
                var byteSum: byte = tiny + 2b
                var shortSum: short = small + 2s
                print(exact)
                print(number)
                print(tiny)
                print(small)
                print(wide)
                print(decimal)
                print(precise)
                print(flag)
                print("scalar=${'$'}{exact}:${'$'}{sum}")
                external result: nbt = { joined: joined, sum: sum, positive: positive, multiplied: multiplied,
                    inverted: inverted, byteSum: byteSum, shortSum: shortSum, tiny: tiny, small: small, wide: wide, precise: precise }
                /data modify storage fixture:literal scalar set from storage mcfpp:system stack_frame[0].result
            }
            func main() { report("a", -1, 1b, 1s, 1L, 1.5f, 1.5d, true) }
        """, """scalar:{joined:"a!",sum:9,positive:1,multiplied:3.0f,inverted:0b,
            byteSum:3b,shortSum:3s,tiny:1b,small:1s,wide:1L,precise:1.5d}""")
        assertEquals(listOf("a", "-1", "1", "1", "1", "1.5", "1.5", "1", "scalar=a:9"),
            chat.map { if (it.firstOrNull()?.isDigit() == true) it.trimEnd('b', 's', 'L', 'l', 'f', 'd') else it })
    }

    @Test
    fun homogeneousUnionsUseTheirScalarAndEnumMembers(@TempDir root: Path) {
        runPack(root, """
            enum Mode { idle = 7, active = 12, paused = 15 }
            func dataFor(mode: Mode): int { return mode.data }
            func addFromUnion(integer: (1 | 2)): int { return integer + 10 }
            func multiplyFromUnion(decimal: (1.5f | 2.5f)): float { return decimal * 2.0f }
            func addByteUnion(value: (-1b | 1b)): byte { return value + 2b }
            func report(exact: Mode.active, mode: (Mode.idle | Mode.active),
                        integer: (1 | 2), decimal: (1.5f | 2.5f), small: (-1b | 1b),
                        word: ("a" | "b"), flag: (true | false)) {
                var exactData: int = exact.data
                var memberData: int = mode.data
                var fromExact: int = dataFor(exact)
                var fromUnion: int = dataFor(mode)
                var same: bool = exact == Mode.active
                var different: bool = mode != Mode.active
                var memberMatch: bool = Mode.idle == mode
                var sum: int = addFromUnion(integer)
                var scaled: float = multiplyFromUnion(decimal)
                var smallSum: byte = addByteUnion(small)
                var length: int = word.length()
                var joined: string = word + "!"
                var contacted: string = word.contact("?")
                var wordMatch: bool = word == "a"
                var wordDiff: bool = word != "b"
                var both: bool = flag && same
                print(exact)
                print(mode)
                print(word)
                print("union=${'$'}{word}:${'$'}{mode}:${'$'}{memberData}")
                external result: nbt = { exactData: exactData, memberData: memberData, fromExact: fromExact,
                    fromUnion: fromUnion, same: same, different: different, memberMatch: memberMatch,
                    sum: sum, scaled: scaled, smallSum: smallSum, length: length, joined: joined, contacted: contacted,
                    wordMatch: wordMatch, wordDiff: wordDiff, both: both }
                /data modify storage fixture:literal homogeneous set from storage mcfpp:system stack_frame[0].result
            }
            func main() { report(Mode.active, Mode.idle, 2, 2.5f, -1b, "a", true) }
        """, """homogeneous:{exactData:12,memberData:7,fromExact:12,fromUnion:7,same:1b,different:1b,
            memberMatch:1b,sum:12,scaled:5.0f,smallSum:1b,length:1,joined:"a!",contacted:"a?",wordMatch:1b,wordDiff:1b,both:1b}""",
            typedOperations = mapOf("addFromUnion" to "+", "multiplyFromUnion" to "*", "addByteUnion" to "+"))
            .also { assertEquals(listOf("12", "7", "a", "union=a:7:7"), it) }
    }

    @Test
    fun heterogeneousUnionEqualityPreservesNbtTagKinds(@TempDir root: Path) {
        val chat = runPack(root, """
            func report(mixed: ("auto" | 1), candidate: string, payload: (string | byte)) {
                var equalText: bool = mixed == "auto"
                var equalNumber: bool = mixed == 1
                var differentText: bool = "auto" != mixed
                var differentNumber: bool = 1 != mixed
                var digitMatch: bool = mixed == candidate
                var nativeMatch: bool = payload == "ready"
                var nativeDifferent: bool = payload != "ready"
                var raw: nbt = mixed
                print(mixed)
                external result: nbt = { raw: raw, equalText: equalText, equalNumber: equalNumber,
                    differentText: differentText, differentNumber: differentNumber, digitMatch: digitMatch,
                    nativeMatch: nativeMatch, nativeDifferent: nativeDifferent }
                /data modify storage fixture:literal mixed append from storage mcfpp:system stack_frame[0].result
            }
            func main() {
                /data modify storage fixture:literal mixed set value []
                report("auto", "1", "ready")
                report(1, "1", 1b)
            }
        """, """mixed:[{raw:"auto",equalText:1b,equalNumber:0b,differentText:0b,differentNumber:1b,
            digitMatch:0b,nativeMatch:1b,nativeDifferent:0b},
            {raw:1,equalText:0b,equalNumber:1b,differentText:1b,differentNumber:0b,
            digitMatch:0b,nativeMatch:0b,nativeDifferent:1b}]""")
        assertEquals(listOf("auto", "1"), chat)
    }

    @Test
    fun wrappersPreserveLiteralUnionElementTypesAcrossRuntimeReadsAndWrites(@TempDir root: Path) {
        runPack(root, """
            func update(words: list<("a" | "b")>, numbers: list<(1 | 2)>,
                        word: ("a" | "b"), number: (1 | 2)) {
                words[0] = word
                numbers[1] = number
                var readWord: ("a" | "b") = words[0]
                var readNumber: (1 | 2) = numbers[1]
                var wordRef: NBTRef<("a" | "b")> = nbtStorageRef<("a" | "b")>("fixture:literal", "word")
                var numberRef: NBTRef<(1 | 2)> = nbtStorageRef<(1 | 2)>("fixture:literal", "number")
                wordRef.set(readWord)
                numberRef.set(readNumber)
                wordRef.tryRead { value ->
                    nbtStorageRef<("a" | "b")>("fixture:literal", "copiedWord").set(value)
                    nbtStorageRef<string>("fixture:literal", "decorated").set(value.contact("!"))
                }
                numberRef.tryRead { value ->
                    nbtStorageRef<(1 | 2)>("fixture:literal", "copiedNumber").set(value)
                    nbtStorageRef<int>("fixture:literal", "incremented").set(value + 10)
                }
            }
            func main() {
                var words: list<("a" | "b")> = ["a", "b"]
                var numbers: list<(1 | 2)> = [1, 2]
                update(words, numbers, "b", 1)
            }
        """, """word:"b",number:1,copiedWord:"b",decorated:"b!",copiedNumber:1,incremented:11""")
    }

    @Test
    fun lambdasCaptureLiteralValuesAndExplicitWritableReferences(@TempDir root: Path) {
        runPack(root, """
            func report(exact: -1, choice: ("a" | "b"), address: NBTRef<("a" | "b")>) {
                var current: ("a" | "b") = choice
                var read: () -> string = { current + "!" }
                var count: () -> int = { exact + 10 }
                var write: () -> void = { address.set(current); }
                current = "b"
                write()
                external result: nbt = { word: read(), total: count(), current: current }
                /data modify storage fixture:literal captured set from storage mcfpp:system stack_frame[0].result
            }
            func main() { report(-1, "a", nbtStorageRef<("a" | "b")>("fixture:literal", "written")) }
        """, """captured:{word:"a!",total:9,current:"b"},written:"a"""")
    }

    @Test
    fun literalOverloadsDispatchToDistinctDatapackFunctions(@TempDir root: Path) {
        val chat = runPack(root, """
            func handle(op: "add"): int { print(op); return 21 }
            func handle(op: "sub"): int { print(op); return 22 }
            func handle(op: string): int { print("fallback:${'$'}{op}"); return 23 }
            func main() {
                var general: string = "add"
                external result: nbt = { added: handle("add"), subtracted: handle("sub"), fallback: handle(general) }
                /data modify storage fixture:literal dispatch set from storage mcfpp:system stack_frame[0].result
            }
        """, "dispatch:{added:21,subtracted:22,fallback:23}")
        assertEquals(listOf("add", "sub", "fallback:add"), chat)
    }

    @Test
    fun heterogeneousArithmeticAndWritesOutsideWrapperContractsAreRejected() {
        for ((source, expected) in listOf(
            """func bad(value: ("auto" | 1)): int { return value + 1 }""" to Regex("operat(?:ion|or).*\\+"),
            """
                func bad(address: NBTRef<("a" | "b")>) { address.set("c") }
                func main() { bad(nbtStorageRef<("a" | "b")>("fixture:literal", "word")) }
            """ to Regex("reference target"),
            """func bad(values: list<("a" | "b")>) { values[0] = "c" }""" to Regex("assign"),
        )) CompilationSession.runIsolated {
            val messages = compile(source)
            assertTrue(Project.errorCount > 0, source)
            assertTrue(messages.any { expected.containsMatchIn(it.lowercase()) }, messages.joinToString("\n"))
        }
    }

    private fun runPack(
        root: Path, source: String, expectedStorage: String, typedOperations: Map<String, String> = emptyMap(),
    ): List<String> = CompilationSession.runIsolated {
        assertTrue(DatapackSandbox263.jar.isRegularFile(), "Datapack Sandbox 26.3 is required at ${DatapackSandbox263.jar}")
        val messages = compile(source)
        assertEquals(0, Project.errorCount, messages.joinToString("\n"))
        for ((name, operation) in typedOperations) {
            val function = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue(name).single()
            val ir = assertNotNull(function.typedIR, name)
            assertTrue(ir.blocks.any { block ->
                block.instructions.any { it is Instruction.Binary && it.operation == operation }
            }, name)
            assertNotNull(function.mirBody, name)
        }
        DatapackCreator.createDatapack(root.toString())
        val pack = Files.walk(root).use { paths ->
            paths.filter { it.name == "pack.mcmeta" }.findFirst().orElseThrow().parent
        }
        val match = expectedStorage.lineSequence().joinToString("") { it.trim() }
        val manifest = root.resolve("literals.dps.json").apply {
            writeText(JSON.toJSONString(mapOf(
                "version" to "26.3",
                "packs" to listOf(pack.toString()),
                "steps" to listOf(mapOf("load" to true), mapOf("function" to "default.test:main"), mapOf("commands" to listOf(
                    "scoreboard objectives add literal_check dummy",
                    "execute store success score #result literal_check if data storage fixture:literal {$match}",
                ))),
                "assertions" to listOf(mapOf("score" to mapOf("target" to "#result", "objective" to "literal_check", "equals" to 1))),
            )))
        }
        val report = root.resolve("report.json")
        DatapackSandbox263.run(root, "check", manifest.toString(), "--strict", "--validate-schema", "--report-file", report.toString())
        val result = JSON.parseArray(report.readText()).getJSONObject(0)
        assertTrue(result.getBooleanValue("passed"), result.toString())
        assertEquals(0, result.getIntValue("diagnosticCount"), result.toString())
        result.getJSONArray("outputs").filterIsInstance<JSONObject>()
            .filter { it.getString("command") == "tellraw" }.map { it.getString("text") }
    }

    private fun compile(source: String): List<String> = LogProcessor.beginDiagnosticCapture().use { capture ->
        MCFPPStringTest.readFromString("import mcfpp.lang:*\n" + source.trimIndent(), version = "26.3")
        val messages = capture.seal().diagnostics.map { it.message }
        assertFalse(MCFPPFile.currFile?.syntaxError == true, messages.joinToString("\n"))
        messages
    }
}
