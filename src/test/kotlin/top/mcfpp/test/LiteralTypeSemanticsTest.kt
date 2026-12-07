package top.mcfpp.test

import top.mcfpp.Project
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.core.lang.MCInt
import top.mcfpp.io.MCFPPFile
import top.mcfpp.mni.api.ConstantValue
import top.mcfpp.mni.api.SourceSpan
import top.mcfpp.mni.expand.SourceBindingFailure
import top.mcfpp.mni.expand.SourceConstantFacts
import top.mcfpp.mni.expand.SourceTypeCatalog
import top.mcfpp.model.compound.CompiledGenericDataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.FunctionScope
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.ScoreCommandExecutor
import top.mcfpp.test.util.exportDatapackFunctions
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.MCFPPListType
import top.mcfpp.type.MCFPPLiteralType
import top.mcfpp.type.MCFPPNBTRefType
import top.mcfpp.type.MCFPPType
import top.mcfpp.util.LogProcessor
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LiteralTypeSemanticsTest {
    @Test
    fun contextualValuesFitSingletonAndUnionDeclarations() = CompilationSession.runIsolated {
        val main = compile("""
            $enumDeclaration
            func main() {
                var exact: "a" = "a"
                exact = "a"
                var words: ("a" | "b") = exact
                words = "b"
                var wider: ("a" | "b" | "c") = words
                var exactString: string = exact
                var unionString: string = words
                var exactNbt: nbt = exact
                var unionNbt: nbt = words
                var enumValue: Mode.active = Mode.active
                var enumUnion: (Mode.idle | Mode.active) = enumValue
                enumUnion = Mode.idle
                var widenedEnum: Mode = enumUnion
                var enumNbt: nbt = enumUnion
                var numericUnion: (-1 | 0 | 1) = -1
                numericUnion = 0
                var widenedNumber: int = numericUnion
                var numericNbt: nbt = numericUnion
                var decimals: (-1.5 | 2.5) = -1.5
                decimals = 2.5
                ${signedNumbers.mapIndexed { i, literal -> "var number$i: $literal = $literal" }.joinToString("\n")}
            }
        """)
        assertLocalType(main, "exact", "\"a\"")
        assertLocalType(main, "words", "(\"a\" | \"b\")")
        assertLocalType(main, "wider", "(\"a\" | \"b\" | \"c\")")
        assertLocalType(main, "enumValue", "Mode.active")
        assertLocalType(main, "enumUnion", "(Mode.idle | Mode.active)")
        assertLocalType(main, "numericUnion", "(-1 | 0 | 1)")
        signedNumbers.forEachIndexed { i, literal -> assertLocalType(main, "number$i", literal) }
    }

    @Test
    fun constantsRetainTheirIdentityAndMutableInferenceWidens() = CompilationSession.runIsolated {
        val main = compile("""
            $enumDeclaration
            func main() {
                const label = "a"
                const negative = -1
                const folded = 1 + 1
                const member = Mode.active
                var exact: "a" = label
                var signed: -1 = negative
                var exactFolded: 2 = folded
                var exactMember: Mode.active = member
                var alternatives: ("a" | "b") = label
                var baseLabel: string = label
                var baseMode: Mode = member

                var mutableText = "a"
                mutableText = "b"
                var mutableInt = 1
                mutableInt = 2
                var mutableMode = Mode.active
                mutableMode = Mode.idle
                var copy = label
                copy = "b"
            }
        """)
        assertLocalType(main, "label", "\"a\"")
        assertLocalType(main, "negative", "-1")
        assertLocalType(main, "folded", "2")
        assertLocalType(main, "member", "Mode.active")
        assertLocalType(main, "mutableText", "string")
        assertLocalType(main, "mutableInt", "int")
        assertLocalType(main, "mutableMode", "Mode")
        assertLocalType(main, "copy", "string")
    }

    @Test
    fun incompatibleValuesAndMutableWideningCannotSatisfyLiteralContracts() {
        for (body in listOf(
            """var value: "a" = "b"""",
            """var value: ("a" | "b") = "a"; value = "c"""",
            "var value: -1b = -1s",
            "var value: -1.5 = -1.5f",
            "var value: Mode.active = Mode.idle",
            "var value: (Mode.idle | Mode.active) = Mode.paused",
            """var source = "a"; var value: "a" = source""",
            """var source: string = "a"; var value: ("a" | "b") = source""",
            """var source: ("a" | "b") = "a"; var value: "a" = source""",
        )) rejected("$enumDeclaration\nfunc main() { $body }")
    }

    @Test
    fun genericTemplatesAndBuiltinWrappersResolveLiteralTypeArguments() = CompilationSession.runIsolated {
        val arguments = listOf("(\"a\" | \"b\")", "\"ok\"", "1", "-1", "1.5f", "true", "Mode.active")
        val parameters = arguments.mapIndexed { i, type -> "box$i: Box<$type>" }.joinToString()
        val main = compile("""
            $enumDeclaration
            data Box<T> {
                var value: T
                new(initial: T) { return { value: initial } }
            }
            func typed($parameters, words: list<("a" | "b")>, address: NBTRef<("a" | "b")>) {}
            func main() {
                var words = Box<("a" | "b")>("a")
                var number = Box<-1>(-1)
                var member = Box<Mode.active>(Mode.active)
            }
        """)
        val types = functions.getValue("typed").single().normalParams.map { it.type }
        for ((index, argument) in arguments.withIndex()) {
            val box = assertIs<MCFPPDataTemplateType>(types[index])
            val instance = assertIs<CompiledGenericDataTemplate>(box.template)
            assertEquals(parse(argument), instance.scope.getVar("value")?.type, argument)
        }
        val words = parse("(\"a\" | \"b\")")
        assertEquals(MCFPPListType(words), types[arguments.size])
        assertEquals(MCFPPNBTRefType(words), types.last())
        for ((local, index) in mapOf("words" to 0, "number" to 3, "member" to 6)) {
            assertEquals(types[index], main.scope.getVar(local)?.type, local)
        }
    }

    @Test
    fun explicitFunctionTypeArgumentsKeepLiteralSignaturesAndInferenceWidens() = CompilationSession.runIsolated {
        val main = compile("""
            $enumDeclaration
            func id<T>(value: T): T { return value }
            func main() {
                var exact: "a" = id<"a">("a")
                var words: ("a" | "b") = id<("a" | "b")>("a")
                var member: Mode.active = id<Mode.active>(Mode.active)
                var negative: -1 = id<-1>(-1)
                var decimal: -1.5 = id<-1.5>(-1.5)
                var inferred = id("a")
                inferred = "b"
            }
        """)
        val instances = functions.getValue("id").single().compiledFunctions.values
        val expected = listOf("\"a\"", "(\"a\" | \"b\")", "Mode.active", "-1", "-1.5", "string").map(::parse).toSet()
        assertEquals(expected, instances.map { it.returnType }.toSet())
        for (instance in instances) {
            assertEquals(instance.returnType, instance.normalParams.single().type)
            assertTrue(instance.bodyCompiled, instance.returnType.typeName)
        }
        assertEquals(MCFPPBaseType.String, main.scope.getVar("inferred")?.type)
    }

    @Test
    fun genericFunctionRejectsArgumentOutsideExplicitLiteralType() {
        rejected("""
            func id<T>(value: T): T { return value }
            func main() { var wrong = id<"a">("b") }
        """)
    }

    @Test
    fun nestedTemplateAndObjectWritesRespectLiteralFields() = CompilationSession.runIsolated {
        compile("""
            $settingsDeclaration
            data Container { var cfg: Settings }
            data Factory {
                var mode: ("fast" | "slow")
                var retries: 1
                new(selected: ("fast" | "slow")) { return { mode: selected, retries: 1 } }
            }
            func main() {
                var container: Container = { cfg: { mode: "fast", retries: 1, choice: false } }
                container.cfg.mode = "slow"
                container.cfg.retries = 1
                container.cfg.choice = "auto"
                container.cfg.choice = 1
                container.cfg.choice = false
                var objectValue: { mode: ("fast" | "slow"), retry: 1 } = { mode: "fast", retry: 1 }
                objectValue.mode = "slow"
                objectValue.retry = 1
                var picked = Factory("fast")
                picked.mode = "slow"
                var result: string = container.cfg.mode
                var count: int = container.cfg.retries
                var mixed: nbt = container.cfg.choice
            }
        """)
    }

    @Test
    fun directAndNestedWritesRejectValuesOutsideLiteralContracts() {
        val initializer = """{ mode: "fast", retries: 1, choice: false }"""
        for (body in listOf(
            """var mixed: ("auto" | 1 | false) = "auto"; mixed = true""",
            "var cfg: Settings = $initializer; cfg.mode = \"bad\"",
            "var cfg: Settings = $initializer; cfg.retries = 2",
            "var cfg: Settings = $initializer; cfg.choice = 2",
            """var cfg: Settings = { mode: "bad", retries: 1, choice: false }""",
            """var obj: { nested: { mode: ("fast" | "slow") } } = { nested: { mode: "bad" } }""",
            """var obj: { mode: ("fast" | "slow") } = { mode: "fast" }; obj.mode = "bad"""",
        )) rejected("$settingsDeclaration\nfunc main() { $body }")
        rejected("""
            data Factory {
                var mode: ("fast" | "slow")
                new() { return { mode: "bad" } }
            }
            func main() { var value = Factory() }
        """)
    }

    @Test
    fun literalOverloadsRankByContainmentAndDispatchThroughValidResourcePaths() = CompilationSession.runIsolated {
        val main = compile("""
            $enumDeclaration
            func route(x: nbt): int { return 15 }
            func route(x: ("a" | "b" | "c")): int { return 13 }
            func route(x: "a"): int { return 11 }
            func route(x: string): int { return 14 }
            func route(x: ("a" | "b")): int { return 12 }
            func handle(op: "add"): int {
                /say literal-handle add
                return 21
            }
            func handle(op: "sub"): int {
                /say literal-handle sub
                return 22
            }
            func handle(op: string): int {
                /say literal-handle fallback
                return 23
            }
            func step(n: int): int { return 34 }
            func step(n: -1): int { return 31 }
            func step(n: (1 | 2)): int { return 33 }
            func step(n: 1): int { return 32 }
            func step(n: nbt): int { return 35 }
            func on(m: Mode): int { return 44 }
            func on(m: Mode.active): int { return 41 }
            func on(m: (Mode.idle | Mode.active)): int { return 43 }
            func on(m: Mode.idle): int { return 42 }
            func on(m: nbt): int { return 45 }
            func main() {
                const literal = "a"
                var mutableText: string = "a"
                var word: ("a" | "b") = "a"
                var mutableNumber: int = 1
                var mutableMode: Mode = Mode.active
                var member: (Mode.idle | Mode.active) = Mode.active
                const memberConst = Mode.active
                external textLiteral = route("a")
                external textConst = route(literal)
                external textSmall = route("b")
                external textUnion = route(word)
                external textLarge = route("c")
                external textBase = route(mutableText)
                external textNbt = route(7)
                external added = handle("add")
                external subtracted = handle("sub")
                external fallback = handle(mutableText)
                external negative = step(-1)
                external positive = step(1)
                external numericUnion = step(2)
                external numericBase = step(mutableNumber)
                external active = on(Mode.active)
                external idle = on(Mode.idle)
                external enumConst = on(memberConst)
                external enumUnion = on(member)
                external enumBase = on(mutableMode)
            }
        """)
        val output = Files.createTempDirectory("mcfpp-literal-overloads-")
        try {
            val exported = exportDatapackFunctions(output)
            val validPath = Regex("[a-z0-9/._-]+")
            for ((name, count) in mapOf("route" to 5, "handle" to 3, "step" to 5, "on" to 5)) {
                val overloads = functions.getValue(name)
                assertEquals(count, overloads.size, name)
                val ids = overloads.map { it.namespaceID.toString() }
                assertEquals(count, ids.toSet().size, ids.joinToString())
                for (id in ids) {
                    assertTrue(validPath.matches(id.substringAfter(':')), id)
                    assertTrue(id in exported, "Missing exported function $id")
                }
            }
            val entry = main.namespaceID.toString()
            val load = Project.projectLoadOrNull?.namespaceID?.toString()
            val initialize = if (load != null && load != entry && load in exported) listOf("function $load") else emptyList()
            val machine = ScoreCommandExecutor(initialize + exported.getValue(entry), exported)
            val results = mapOf(
                "textLiteral" to 11, "textConst" to 11, "textSmall" to 12, "textUnion" to 12,
                "textLarge" to 13, "textBase" to 14, "textNbt" to 15,
                "added" to 21, "subtracted" to 22, "fallback" to 23,
                "negative" to 31, "positive" to 32, "numericUnion" to 33, "numericBase" to 34,
                "active" to 41, "idle" to 42, "enumConst" to 41, "enumUnion" to 43, "enumBase" to 44,
            )
            for ((name, expected) in results) {
                assertEquals(expected, machine.read(assertIs<MCInt>(main.scope.getVar(name), name)), name)
            }
            assertEquals(listOf("literal-handle add", "literal-handle sub", "literal-handle fallback"),
                machine.messages.filter { it.startsWith("literal-handle ") })
        } finally {
            output.toFile().deleteRecursively()
        }
    }

    @Test
    fun incomparableMatchingUnionsAreAmbiguousInEitherDeclarationOrder() {
        val left = """func choose(x: ("a" | "b")): int { return 1 }"""
        val right = """func choose(x: ("a" | "c")): int { return 2 }"""
        for (declarations in listOf(listOf(left, right), listOf(right, left))) {
            val messages = rejected(declarations.joinToString("\n") + "\nfunc main() { choose(\"a\") }")
            assertTrue(messages.any { "ambiguous" in it.lowercase() && "choose" in it }, messages.joinToString("\n"))
        }
    }

    @Test
    fun mutableBaseAndUnionArgumentsCannotMatchSingletonOverloads() {
        for (body in listOf(
            """var source: string = "a"; choose(source)""",
            """var source: ("a" | "b") = "a"; choose(source)""",
        )) rejected("""
            func choose(x: "a") {}
            func main() { $body }
        """)
    }

    @Test
    fun sourceCatalogKeepsExactLiteralConstantSchemas(): Unit = CompilationSession.runIsolated {
        compile("$enumDeclaration\nfunc main() {}")
        val examples = mapOf(
            "\"a\"" to ConstantValue.Text("a"),
            "-1" to ConstantValue.Integral(-1),
            "-2b" to ConstantValue.Integral(-2),
            "-3s" to ConstantValue.Integral(-3),
            "4294967296L" to ConstantValue.Integral(4294967296L),
            "-1.5f" to ConstantValue.FloatBits((-1.5f).toRawBits()),
            "-1.5d" to ConstantValue.DoubleBits((-1.5).toRawBits()),
            "true" to ConstantValue.Bool(true),
            "Mode.active" to ConstantValue.Text("active"),
        )
        val types = examples.keys.associateWith { assertIs<MCFPPLiteralType>(parse(it)) }
        val catalog = SourceTypeCatalog.snapshot(types.values, emptyList(), emptyList())
        val source = SourceSpan.unknown()
        for ((syntax, expected) in examples) {
            val literal = types.getValue(syntax)
            val ref = catalog.ref(literal)
            val value = CompilerValue.Typed(literal.typeId, literal.value)
            assertEquals(expected, SourceConstantFacts.compilerConstant(value, ref, catalog, source), syntax)
            assertTrue(catalog.isSubtype(ref, catalog.ref(literal.primitive)), syntax)
        }
        val text = catalog.ref(types.getValue("\"a\""))
        assertFailsWith<SourceBindingFailure> {
            SourceConstantFacts.validateClosed(text, ConstantValue.Text("b"), catalog, source)
        }
    }

    private val functions get() = GlobalScope.localNamespaces.getValue("default.test").scope.functions

    private fun compile(source: String): Function {
        val messages = diagnostics(source)
        assertEquals(0, Project.errorCount, messages.joinToString("\n"))
        return functions.getValue("main").single()
    }

    private fun rejected(source: String): List<String> = CompilationSession.runIsolated {
        val messages = diagnostics(source)
        assertTrue(Project.errorCount > 0, "Expected a compile error for\n$source")
        messages
    }

    private fun diagnostics(source: String): List<String> = LogProcessor.beginDiagnosticCapture().use { capture ->
        MCFPPStringTest.readFromString(source.trimIndent(), version = "26.3")
        val messages = capture.seal().diagnostics.map { it.message }
        assertFalse(MCFPPFile.currFile?.syntaxError == true, messages.joinToString("\n"))
        messages
    }

    private fun parse(source: String): MCFPPType =
        assertNotNull(MCFPPType.parseFromString(source, FunctionScope(null)), source)

    private fun assertLocalType(function: Function, name: String, type: String) {
        assertEquals(parse(type), function.scope.getVar(name)?.type, name)
    }

    private val signedNumbers = listOf("-1", "-1b", "-1s", "-1L", "-1.5f", "-1.5d", "-1.5")
    private val enumDeclaration = "enum Mode { idle = 7, active = 12, paused = 15 }"
    private val settingsDeclaration = """
        data Settings {
            var mode: ("fast" | "slow")
            var retries: 1
            var choice: ("auto" | 1 | false)
        }
    """.trimIndent()
}
