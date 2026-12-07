package top.mcfpp.test

import org.antlr.v4.runtime.tree.ParseTree
import org.junit.jupiter.api.io.TempDir
import top.mcfpp.Project
import top.mcfpp.analysis.Instruction
import top.mcfpp.annotations.MNIMacro
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.io.DatapackCreator
import top.mcfpp.io.MCFPPFile
import top.mcfpp.mni.api.Block
import top.mcfpp.mni.api.MacroContext
import top.mcfpp.mni.api.Ref
import top.mcfpp.mni.api.StringT
import top.mcfpp.mni.api.kotlin
import top.mcfpp.mni.expand.MacroCallPipeline
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.optimization.OptimizationConfig
import top.mcfpp.test.util.DatapackSandbox263
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.util.LogLevel
import top.mcfpp.util.LogProcessor
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiteralNarrowingTest {
    @Test
    fun stringEqualityAndSubtractionSelectLiteralOverloads(@TempDir root: Path) {
        runPack(root, """
            $overloads
            func remaining(x: ("b" | "c")): string { return x }
            func dispatch(x: string): int {
                const target = "a"
                if (x == target) { return handle(x) }
                else if ("b" == x) { return handle(x) }
                return handle(x)
            }
            func dispatchLegacy(x: string): int {
                ${MCFPPStringTest.LEGACY_TYPE_EXPRESSION}
                if ("a" == x) { return handle(x) }
                return handle(x)
            }
            func unequalOpen(x: string): int {
                if (x != "a") { return handle(x) }
                return handle(x)
            }
            func finite(x: ("a" | "b")): int {
                if (x != "a") { return handle(x) }
                return handle(x)
            }
            func finiteThree(x: ("a" | "b" | "c")): string {
                if (x != "a") { return remaining(x) }
                var exact: "a" = x
                return exact
            }
            func main() {
                external result: nbt = { a: dispatch("a"), b: dispatch("b"), other: dispatch("z"),
                    legacyA: dispatchLegacy("a"), legacyOther: dispatchLegacy("z"),
                    unequal: unequalOpen("z"), equal: unequalOpen("a"), first: finite("a"), second: finite("b"),
                    finiteA: finiteThree("a"), finiteB: finiteThree("b"), finiteC: finiteThree("c") }
                /data modify storage fixture:narrowing result set from storage mcfpp:system stack_frame[0].result
            }
        """, mapOf("a" to 11, "b" to 12, "other" to 19, "legacyA" to 11, "legacyOther" to 19,
            "unequal" to 19, "equal" to 11,
            "first" to 11, "second" to 12, "finiteA" to "a", "finiteB" to "b", "finiteC" to "c"))
    }

    @Test
    fun enumComplementsUseAllRemainingMemberTypes(@TempDir root: Path) {
        runPack(root, """
            enum Mode { idle = 7, active = 12, paused = 15 }
            func onlyActive(m: Mode.active): int { return m.data }
            func onlyIdle(m: Mode.idle): int { return m.data }
            func nonActive(m: (Mode.idle | Mode.paused)): int { return m.data }
            func base(m: Mode): int {
                if (m == Mode.active) { return onlyActive(m) }
                return nonActive(m)
            }
            func union(m: (Mode.idle | Mode.active)): int {
                if (m != Mode.active) { return onlyIdle(m) }
                var active: Mode.active = m
                return onlyActive(active)
            }
            func main() {
                external result: nbt = { active: base(Mode.active), idle: base(Mode.idle), paused: base(Mode.paused),
                    unionIdle: union(Mode.idle), unionActive: union(Mode.active) }
                /data modify storage fixture:narrowing result set from storage mcfpp:system stack_frame[0].result
            }
        """, mapOf("active" to 12, "idle" to 7, "paused" to 15, "unionIdle" to 7, "unionActive" to 12))
    }

    @Test
    fun heterogeneousUnionSupportsArithmeticAndStringMembersInBothBackends(@TempDir root: Path) {
        for (level in listOf(0, 2)) {
            runPack(root.resolve("O$level").createDirectories(), """
                func mixed(u: ("auto" | 1), increment: int): int {
                    if (u == 1) {
                        var exact: 1 = u
                        return u + increment
                    } else {
                        var word: "auto" = u
                        return u.length()
                    }
                }
                func mixedLegacy(u: ("auto" | 1), alternate: bool): int {
                    ${MCFPPStringTest.LEGACY_TYPE_EXPRESSION}
                    if (1 == u) { return u + 20 }
                    else if (alternate) {}
                    var suffix: string = u + "!"
                    return suffix.length()
                }
                func main() {
                    external result: nbt = { number: mixed(1, 10), word: mixed("auto", 10),
                        legacyNumber: mixedLegacy(1, false), legacyWord: mixedLegacy("auto", false),
                        legacyAlternate: mixedLegacy("auto", true) }
                    /data modify storage fixture:narrowing result set from storage mcfpp:system stack_frame[0].result
                }
            """, mapOf("number" to 11, "word" to 4, "legacyNumber" to 21, "legacyWord" to 5, "legacyAlternate" to 5),
                level, snapshotOptions = arrayOf("--max-snapshot-bytes=16000000")) {
                val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
                val mixed = functions.getValue("mixed").single()
                val ir = assertNotNull(mixed.typedIR, "O$level mixed TypedIR")
                assertTrue(ir.blocks.any { block ->
                    block.instructions.any { it is Instruction.Binary && it.operation == "+" }
                }, "O$level mixed integer addition")
                assertNotNull(mixed.mirBody, "O$level mixed MIR")
                assertNull(functions.getValue("mixedLegacy").single().typedIR, "O$level legacy fixture")
            }
        }
    }

    @Test
    fun booleanFactsAndCombinatorsExecute(@TempDir root: Path) {
        runPack(root, """
            $overloads
            func either(x: ("a" | "b")): int { return x.length() + 20 }
            func onlyC(x: "c"): int { return x.length() + 30 }
            func one(y: 1): int { return y + 40 }
            func both(x: string, y: int): int {
                if (x == "a" && y == 1) { return handle(x) + one(y) }
                return 9
            }
            func exclude(x: ("a" | "b" | "c")): int {
                if (x != "a" && x != "b") { return onlyC(x) }
                return 8
            }
            func include(x: ("a" | "b" | "c")): int {
                if (x == "a" || x == "b") { return either(x) }
                else { return onlyC(x) }
            }
            func invert(x: ("a" | "b" | "c")): int {
                if (!(x == "a" || x == "b")) { return onlyC(x) }
                return 7
            }
            func boolFalse(b: false): int { return 61 }
            func boolTrue(b: true): int { return 62 }
            func flags(x: bool, y: (true | false)): int {
                if (x != true && y != false) { return boolFalse(x) + boolTrue(y) }
                return 6
            }
            func flag(x: bool): int {
                if (x != false) { return boolTrue(x) }
                return boolFalse(x)
            }
            func main() {
                external result: nbt = { both: both("a", 1), neither: both("a", 2), excluded: exclude("c"),
                    includedA: include("a"), includedB: include("b"), includedC: include("c"),
                    inverted: invert("c"), flags: flags(false, true), flagTrue: flag(true), flagFalse: flag(false) }
                /data modify storage fixture:narrowing result set from storage mcfpp:system stack_frame[0].result
            }
        """, mapOf("both" to 52, "neither" to 9, "excluded" to 31, "includedA" to 21, "includedB" to 21,
            "includedC" to 31, "inverted" to 31, "flags" to 123, "flagTrue" to 62, "flagFalse" to 61))
    }

    @Test
    fun earlyExitsDeclaredWritesAndPresenceFactsExecute(@TempDir root: Path) {
        runPack(root, """
            $overloads
            data Box { var number: int? }
            func early(x: ("a" | "b")) {
                if (x == "a") { return; }
                var exact: "b" = x
                nbtStorageRef<string>("fixture:narrowing", "early").set(exact)
            }
            func earlyElse(x: string): int {
                if (x == "a") {} else { return 5 }
                return handle(x)
            }
            func replace(input: ("a" | "b")): string {
                var x: ("a" | "b") = input
                if (x == "a") { x = "b" }
                return x
            }
            func presence(x: string, box: Box): int {
                if (x == "a") {
                    if (box.number != null) { return handle(x) + box.number }
                }
                return 4
            }
            func main() {
                early("a")
                early("b")
                var box: Box = { number: 13 }
                external result: nbt = { earlyElse: earlyElse("a"),
                    replaced: replace("a"), original: replace("b"), presence: presence("a", box) }
                /data modify storage fixture:narrowing result set from storage mcfpp:system stack_frame[0].result
                /data modify storage fixture:narrowing result.early set from storage fixture:narrowing early
            }
        """, mapOf("early" to "b", "earlyElse" to 11, "replaced" to "b", "original" to "b", "presence" to 24))
    }

    @Test
    fun issuingAWritableRefInvalidatesTheNarrowedRead() {
        val source = """
            func mutateRef(value: string) = top.mcfpp.test.LiteralNarrowingMacroFixture.mutateRef
            func test(input: string) {
                var x: string = input
                if (x == "a") {
                    mutateRef(x)
                    var exact: "a" = x
                }
            }
            func main() { test("a"); }
        """
        CompilationSession.runIsolated {
            val errors = compile(source.replace("var exact: \"a\"", "var exact: string"), bindRef = true)
            assertEquals(0, Project.errorCount, errors.joinToString("\n") { it.message })
        }
        CompilationSession.runIsolated {
            val errors = compile(source, bindRef = true)
            assertTrue(Project.errorCount > 0)
            assertTrue(errors.any { "\"a\"" in it.message && "string" in it.message }, errors.joinToString("\n") { it.message })
        }
    }

    @Test
    fun mutationAndAlternativePathsCannotLeaveStaleNarrowing() {
        val cases = mapOf(
            "direct reassignment" to """if (x == "a") { x = other; var exact: "a" = x; }""",
            "compound reassignment" to """if (x == "a") { x += other; var exact: "a" = x; }""",
            "conditional reassignment" to """if (x == "a") { if (flag) { x = other; }; var exact: "a" = x; }""",
            "fallthrough from both branches" to """if (x == "a") {}; var exact: "a" = x;""",
            "disjunction has a path without the equality" to """if (x == "a" || flag) { var exact: "a" = x; }""",
            "conjunction has a path without the inequality" to """if (x != "a" && flag) {} else { var exact: "a" = x; }""",
            "while loop" to """if (x == "a") { while (flag) { var exact: "a" = x; x = other; } }""",
            "do while loop" to """if (x == "a") { do { var exact: "a" = x; x = other; } while (flag); }""",
            "for loop" to """if (x == "a") { for (i: 1 .. 2) { var exact: "a" = x; x = other; } }""",
        )
        for ((description, body) in cases) {
            for (prefix in listOf("", MCFPPStringTest.LEGACY_TYPE_EXPRESSION + ";")) CompilationSession.runIsolated {
                val source = """
                    func test(input: string, other: string, flag: bool) {
                        $prefix
                        var x: string = input
                        $body
                    }
                    func main() { test("a", "other", true); }
                """
                val errors = compile(source)
                assertTrue(Project.errorCount > 0, description)
                assertTrue(errors.any { "\"a\"" in it.message && "string" in it.message },
                    "$description\n${errors.joinToString("\n") { it.message }}")
            }
        }
    }

    @Test
    fun compilerOnlyRefCannotBePassedANarrowedSourceRead() = CompilationSession.runIsolated {
        val errors = compile("""
            func mutateRef(value: string) = top.mcfpp.test.LiteralNarrowingMacroFixture.mutateRef
            func test(input: string) {
                var x: string = input
                if (x == "a") {
                    mutateRef(x)
                    var exact: "a" = x
                }
            }
            func main() { test("a"); }
        """)
        assertTrue(Project.errorCount > 0)
        assertTrue(errors.any { "REF" in it.message && "location" in it.message }, errors.joinToString("\n") { it.message })
    }

    private fun runPack(
        root: Path, source: String, expected: Map<String, Any>, level: Int = 0,
        snapshotOptions: Array<String> = emptyArray(), checkIr: () -> Unit = {},
    ) = CompilationSession.runIsolated {
        assertTrue(DatapackSandbox263.jar.isRegularFile(), "Datapack Sandbox 26.3 is required at ${DatapackSandbox263.jar}")
        Project.config.optimization = OptimizationConfig(level)
        val errors = compile(source)
        assertEquals(0, Project.errorCount, errors.joinToString("\n") { it.message })
        checkIr()
        DatapackCreator.createDatapack(root.toString())
        val pack = Files.walk(root).use { paths ->
            paths.filter { it.name == "pack.mcmeta" }.findFirst().orElseThrow().parent
        }
        val storage = DatapackSandbox263.snapshot(root, pack, listOf("function default.test:main"), load = true, extra = snapshotOptions)
            .getJSONObject("storage").getJSONObject("fixture:narrowing")
        val result = assertNotNull(storage?.getJSONObject("result"), "O$level fixture output")
        assertEquals(expected, result.toMap(), "O$level fixture output")
    }

    private fun compile(source: String, bindRef: Boolean = false): List<LogProcessor.CapturedDiagnostic> =
        LogProcessor.beginDiagnosticCapture().use { capture ->
            MCFPPStringTest.readFromString("import mcfpp.lang:*\n" + source.trimIndent(), version = "26.3") { file ->
                if (bindRef) Project.stageProcessor[Project.CompileStage.INDEX_TYPE.ordinal].add {
                    fun enroll(node: ParseTree) {
                        if (node is mcfppParser.FunctionCallContext && node.namespaceID().text == "mutateRef")
                            MacroCallPipeline.bindInternalReferences(node, setOf(0))
                        for (index in 0 until node.childCount) enroll(node.getChild(index))
                    }
                    enroll(Project.trees.getValue(file))
                }
            }
            val errors = capture.seal().diagnostics.filter { it.level == LogLevel.ERROR }
            assertFalse(MCFPPFile.currFile?.syntaxError == true, errors.joinToString("\n") { it.message })
            errors
        }

    private val overloads = """
        func handle(op: "a"): int { return 11 }
        func handle(op: "b"): int { return 12 }
        func handle(op: string): int { return 19 }
    """.trimIndent()
}

object LiteralNarrowingMacroFixture {
    @JvmStatic
    @MNIMacro(normalParams = ["string"])
    fun mutateRef(context: MacroContext, target: Ref<StringT>): Block = context.quote().kotlin().block {
        assign(target, stringLiteral("other"))
    }
}
