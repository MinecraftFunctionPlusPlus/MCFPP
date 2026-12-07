package top.mcfpp.test

import com.alibaba.fastjson2.JSON
import org.antlr.v4.runtime.tree.ParseTree
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.annotations.MNIMacro
import top.mcfpp.antlr.mcfppParser.FunctionCallContext
import top.mcfpp.cli.ProjectCli
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.core.lang.MCInt
import top.mcfpp.io.FunctionInventory
import top.mcfpp.io.MCFPPFile
import top.mcfpp.library.api.LibraryExport
import top.mcfpp.library.api.LibraryImportSession
import top.mcfpp.library.compiler.*
import top.mcfpp.library.model.LibraryTarget
import top.mcfpp.library.syntax.PackageKey
import top.mcfpp.mni.api.*
import top.mcfpp.mni.expand.MacroCallPipeline
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.optimization.OptimizationConfig
import top.mcfpp.optimization.mir.*
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.ScoreCommandExecutor
import top.mcfpp.type.MCFPPType
import top.mcfpp.util.LogLevel
import top.mcfpp.util.LogProcessor
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.*
import kotlin.test.*

class MniAcceptanceTest {
    @TempDir lateinit var temporary: Path
    private val provider = AcceptanceMacroProvider::class.java
    private val pkg = PackageKey("fixture:acceptance", "1")
    private val native = object : ManagedNativeBindings {
        override fun loader(provider: PackageKey?) = AcceptanceMacroProvider::class.java.classLoader
        override fun provider(owner: Class<*>) = pkg.takeIf { owner === provider }
    }

    @Test fun dependencyAliasesOverloadsAndParameterModesSurviveBinaryRoundTrip() {
        val library = export(
            "func choose(value:int):int = ${provider.name}.chooseInt",
            "func choose(value:string):int = ${provider.name}.chooseString",
            "func modes(seed:int, output:int, callback:(int)->int):int = ${provider.name}.modes"
        )
        consume(library, """
            import fixture.acceptance:choose as select
            func main() {
                var first = select(3)
                var second = select("three")
                /scoreboard players set first mcfpp_default ${'$'}{first}
                /scoreboard players set second mcfpp_default ${'$'}{second}
            }
        """.trimIndent()) { _ ->
            val machine = executeMain()
            assertEquals(13, machine.values["first mcfpp_default"])
            assertEquals(23, machine.values["second mcfpp_default"])
        }
        val invalidCalls = mapOf(
            "expand(runtime, destination, { x -> x })" to "CONST requires a proven constant",
            "expand(2, 3, { x -> x })" to "REF parameters require compiler-issued location handles",
            "expand(2, destination, callback)" to "INLINE requires a static lambda body"
        )
        for ((call, message) in invalidCalls) {
            consume(library, """
                import fixture.acceptance:modes as expand
                func ordinary(value:int):int { return value; }
                func main() {
                    external runtime: int;
                    var destination = 8
                    var callback: (int) -> int = ordinary
                    var result = $call
                }
            """.trimIndent(), errors = 1,
                internalRefs = if ("destination" in call) mapOf("expand" to setOf(1)) else emptyMap()) { diagnostics ->
                assertContains(diagnostics.single(), message)
            }
        }
    }

    @Test fun dependencyFallbackReusesPlanRebindsRefAndPublishesStagingOnce() {
        val library = export("func staged(value:int):int = ${provider.name}.staged")
        AcceptanceMacroProvider.stagedCalls = 0
        consume(library, """
            import fixture.acceptance:staged as apply
            func main() {
                var destination = 8
                var result = apply(destination)
                /scoreboard players set result mcfpp_default ${'$'}{result}
                /scoreboard players set changed mcfpp_default ${'$'}{destination}
            }
        """.trimIndent(), internalRefs = mapOf("apply" to setOf(0))) { _ ->
            assertNull(main().typedIR)
            assertEquals(1, AcceptanceMacroProvider.stagedCalls)
            assertEquals(1, resourceInitializers().size)
            assertEquals(1, helpers().size)
            val machine = executeMain()
            assertEquals(12, machine.values["result mcfpp_default"])
            assertEquals(12, machine.values["changed mcfpp_default"])
            assertTrue(machine.failedScoreOperations.isEmpty(), machine.failedScoreOperations.toString())
        }
    }

    @Test fun dependencyFailurePreservesOriginalDiagnosticAndRollsBackStaging() {
        val library = export("func broken() = ${provider.name}.broken")
        AcceptanceMacroProvider.failedCalls = 0
        consume(library, """
            import fixture.acceptance:broken as fail
            func main() { fail(); }
        """.trimIndent(), errors = 1) { diagnostics ->
            assertEquals(1, AcceptanceMacroProvider.failedCalls)
            assertContains(diagnostics.single(), "acceptance-provider.mcfpp:2:3")
            assertContains(diagnostics.single(), "dependency expansion failed")
            assertEquals(0, Project.warningCount)
            assertTrue(resourceInitializers().isEmpty())
            assertTrue(helpers().isEmpty())
        }
    }

    private fun export(vararg declarations: String): Path = CompilationSession.runIsolated {
        lateinit var source: MCFPPFile
        compile("namespace fixture.acceptance\n" + declarations.joinToString("\n")) { source = it }
        assertEquals(0, Project.errorCount)
        val namespace = GlobalScope.localNamespaces.getValue("fixture.acceptance")
        val services = LibraryExportServices(native, PortableAnnotationCodecs.builtins(), { pkg }, { _, type ->
            requireNotNull(MCFPPType.parseFromString(type, source.field, Function.currFunction)) { type }
        })
        temporary.resolve("acceptance.mclib").also { path ->
            LibraryExport.write(OwnedLibrarySelection(
                LibraryIdentity(pkg, "main"), LibraryTarget("26.3"), emptyList(), listOf(source),
                macros = namespace.macroDeclarations().map { OwnedLibraryMacro(namespace.identifier, it, source) },
                services = services
            ), path)
        }
    }

    private fun consume(
        binary: Path, source: String, errors: Int = 0, internalRefs: Map<String, Set<Int>> = emptyMap(),
        verify: (List<String>) -> Unit
    ) = CompilationSession.runIsolated {
        LibraryImportSession().use { session ->
            session.configureNative(native, PortableAnnotationCodecs.builtins())
            val capture = LogProcessor.beginDiagnosticCapture()
            val diagnostics = capture.use {
                compile(source) { file ->
                    session.stage(binary)
                    session.bindAll()
                    session.commit()
                    if (internalRefs.isNotEmpty()) {
                        Project.stageProcessor[Project.CompileStage.INDEX_TYPE.ordinal].add {
                            fun bind(node: ParseTree) {
                                if (node is FunctionCallContext) {
                                    internalRefs[node.namespaceID().text]?.let { MacroCallPipeline.bindInternalReferences(node, it) }
                                }
                                for (index in 0 until node.childCount) bind(node.getChild(index))
                            }
                            bind(Project.trees.getValue(file))
                        }
                    }
                }
                capture.seal().diagnostics.filter { it.level == LogLevel.ERROR }
                    .map { it.message }.filterNot { it.startsWith("Compiler Stack trace:") }
            }
            assertEquals(errors, Project.errorCount, source + "\n" + diagnostics.joinToString("\n"))
            assertEquals(errors, diagnostics.size, diagnostics.joinToString("\n"))
            verify(diagnostics)
        }
    }

    private fun compile(source: String, prepare: (MCFPPFile) -> Unit) {
        Project.config = ProjectConfig(optimization = OptimizationConfig(level = 2))
        MCFPPStringTest.readFromString(source, arrayOf("-ignoreStdLib"), version = "26.3", afterFileCreated = prepare)
    }

    private fun main() = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()

    private fun resourceInitializers() = Project.projectLoad.commands.analyzeAll()
        .filter { it.startsWith("data modify storage ") && it.endsWith("set value 97") }

    private fun helpers() = FunctionInventory.all().filter { "acceptance_helper" in it.namespaceID.toString() }

    private fun executeMain(prependFrame: Boolean = true): ScoreCommandExecutor {
        val functions = FunctionInventory.all().associate { it.namespaceID.toString() to it.commands.analyzeAll() } +
            Project.macroFunction.mapKeys { "mcfpp:dynamic/${it.key}" }.mapValues { it.value.lines() }
        val setup = if (prependFrame) listOf("data modify storage mcfpp:system stack_frame prepend value {}") else emptyList()
        return ScoreCommandExecutor(setup + functions.getValue(main().namespaceID.toString()), functions, Project.config.version)
    }

    @Test fun runtimeListMacrosWorkOnMinecraft120InBothLowerings() {
        for (legacy in listOf(false, true)) CompilationSession.runIsolated {
            Project.config = ProjectConfig(optimization = OptimizationConfig(level = 2))
            val forceLegacy = if (legacy) MCFPPStringTest.LEGACY_TYPE_EXPRESSION else ""
            MCFPPStringTest.readFromString("""
                func main() {
                    $forceLegacy
                    external values: list<int> = [2, 4, 7];
                    var mapped = values.map { it * 2 };
                    var selected = mapped.filter { it < 10 };
                    external result = selected.fold(0) { total, entry -> total + entry };
                }
            """.trimIndent(), version = "1.20")
            assertEquals(0, Project.errorCount, "legacy=$legacy")
            assertEquals(legacy, main().typedIR == null)
            assertTrue(Project.macroFunction.isEmpty(), Project.macroFunction.toString())
            val commands = FunctionInventory.all().flatMap { it.commands.analyzeAll() }
            val poppedHeads = commands.filter { it.startsWith("data remove storage ") && it.endsWith("[0]") }
                .map { it.removePrefix("data remove ") }.toSet()
            assertTrue(poppedHeads.any { head -> commands.any { " data $head run " in it } }, "legacy=$legacy")
            assertEquals(12, executeMain(prependFrame = false).read(main().scope.getVar("result") as MCInt), "legacy=$legacy")
        }
    }

    @Test fun example03O2ExecutesSourceTestsAndEntrypointsInSandbox263() = CompilationSession.runIsolated {
        val example = Path.of("../MCFPP-Example/03-functions-collections").toAbsolutePath().normalize()
        val sandbox = Path.of("../mcfpp-language-support/intellij-plugin/src/main/resources/dps/datapack-sandbox-cli.jar")
            .toAbsolutePath().normalize()
        assumeTrue(example.isDirectory() && sandbox.isRegularFile(), "Example 03 and the bundled Datapack Sandbox are required")
        for (name in listOf("mcfpp.toml", "mcfpp-packages.json")) example.resolve(name).copyTo(temporary.resolve(name))
        Files.walk(example.resolve("src")).use { paths ->
            paths.filter { it.isRegularFile() }.forEach { source ->
                val copy = temporary.resolve(example.relativize(source))
                copy.parent.createDirectories()
                source.copyTo(copy)
            }
        }
        val output = StringWriter()
        val log = PrintWriter(output, true)
        val java = Path.of(System.getProperty("java.home"), "bin",
            if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        val exit = ProjectCli.run(arrayOf("--offline", "test", "--optimization-level=2", "--tests=*",
            "--dsb-java=$java", "--dsb-jar=$sandbox"), log, log, temporary)
        assertEquals(0, exit, output.toString())
        val work = temporary.resolve("build/tests/mcfpp")
        val results = JSON.parseObject(work.resolve("results.json").readText()).getJSONArray("tests")
        val statuses = results.indices.associate { index ->
            results.getJSONObject(index).let { it.getString("id").substringAfter(':') to it.getString("status") }
        }
        assertEquals(listOf("filteredRewards", "functionValues", "runtimeCollections", "transformsPreserveTheSource")
            .associateWith { "passed" }, statuses)
        val testFunctions = functionsIn(work.resolve("compiled/collections"))
        val genericFrame = Regex("^(list|collection)_(map|filter|fold)_")
        val testFrames = testFunctions.filter { genericFrame.containsMatchIn(it.nameWithoutExtension) }
        for (frame in testFrames) {
            assertTrue(frame.name.startsWith("list_fold_"), frame.name)
            val target = "showcase.collections:" + frame.nameWithoutExtension
            val callers = testFunctions.filter { path ->
                val body = LinkedMirProgram.parseBody(path.readText()).body
                MirAnalysis(mapOf("test:caller" to body)).directCallers(target).isNotEmpty()
            }
            assertEquals(1, callers.size, callers.joinToString())
            assertTrue(callers.single().name.startsWith("fold_with-call-"), callers.toString())
        }

        assertEquals(0, ProjectCli.run(arrayOf("--offline", "build", "--optimization-level=2"), log, log, temporary), output.toString())
        val pack = temporary.resolve("build/collections")
        val functions = functionsIn(pack)
        val frames = functions.filter { genericFrame.containsMatchIn(it.nameWithoutExtension) }
        assertTrue(frames.isEmpty(), frames.joinToString())
        verifyCollectionOptimization(pack, functions)
        for ((name, input, expectedTotal) in listOf(Triple("default", null, "50"), Triple("external", "[2,4,7]", "30"))) {
            verifyEntrypoints(sandbox, java, pack, name, input, expectedTotal)
        }
        println("Example 03 O2: ${functions.size} .mcfunction files, ${countCommands(functions)} commands, ${frames.size} generic frames")
        println("Example 03 O2 test pack: ${testFunctions.size} .mcfunction files, ${countCommands(testFunctions)} commands, ${testFrames.size} runtime foldWith frames")
        println("Datapack Sandbox 26.3: ${statuses.size} source tests and two entrypoint scenarios passed")
    }

    @Test fun example05O2ExecutesSourceTestsInSandbox263() = CompilationSession.runIsolated {
        val example = Path.of("../MCFPP-Example/05-score-nbt").toAbsolutePath().normalize()
        val sandbox = Path.of("../mcfpp-language-support/intellij-plugin/src/main/resources/dps/datapack-sandbox-cli.jar")
            .toAbsolutePath().normalize()
        assumeTrue(example.isDirectory() && sandbox.isRegularFile(), "Example 05 and the bundled Datapack Sandbox are required")
        for (name in listOf("mcfpp.toml", "mcfpp-packages.json")) example.resolve(name).copyTo(temporary.resolve(name))
        Files.walk(example.resolve("src")).use { paths ->
            paths.filter { it.isRegularFile() }.forEach { source ->
                val copy = temporary.resolve(example.relativize(source))
                copy.parent.createDirectories()
                source.copyTo(copy)
            }
        }
        val output = StringWriter()
        val log = PrintWriter(output, true)
        val java = Path.of(System.getProperty("java.home"), "bin",
            if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        assertEquals(0, ProjectCli.run(arrayOf("--offline", "test", "--optimization-level=2", "--tests=*",
            "--dsb-java=$java", "--dsb-jar=$sandbox"), log, log, temporary), output.toString())
        val results = JSON.parseObject(temporary.resolve("build/tests/mcfpp/results.json").readText()).getJSONArray("tests")
        val statuses = results.indices.associate { index ->
            results.getJSONObject(index).let { it.getString("id").substringAfter(':') to it.getString("status") }
        }
        assertTrue(statuses.keys.containsAll(listOf("addressCopiesKeepTheirTarget", "missingScoreDiffersFromZero")), statuses.toString())
        assertTrue(statuses.values.all { it == "passed" }, statuses.toString())
        println("Example 05 Datapack Sandbox 26.3: ${statuses.size} source tests passed")
        assertEquals(0, ProjectCli.run(arrayOf("--offline", "build", "--optimization-level=2"), log, log, temporary), output.toString())
        val pack = temporary.resolve("build/references")
        val main = pack.resolve("data/showcase.references/function/main.mcfunction").readText()
        println(main)
        assertContains(main, "# points.set(10)")
        assertContains(main, "execute if score #player showcase_points matches -2147483648..2147483647 run scoreboard players add #player showcase_points 1")
        assertContains(main, "execute if data storage showcase:references missing run ")
        assertContains(main, "execute unless data storage showcase:references missing run ")
        assertFalse("stack_frame[0].present" in main || "mcfpp_boolean" in main, main)
    }

    private fun verifyCollectionOptimization(pack: Path, functions: List<Path>) {
        val dynamic = pack.resolve("data/mcfpp/function/dynamic")
        val indexMacros = functions.filter { it.startsWith(dynamic) && "\$data modify" in it.readText() }
        assertTrue(indexMacros.isEmpty(), indexMacros.joinToString())
        val references = functions.filter { it.name.startsWith("reference_access_") }
        assertTrue(references.isEmpty(), references.joinToString())

        val folder = pack.resolve("data/showcase.collections/function")
        val local = functions.filter { it.parent == folder }.associate { it.nameWithoutExtension to it.readLines() }
        val main = local.getValue("main")
        assertTrue(main.none { "stack_frame" in it }, main.joinToString("\n"))

        val call = Regex("function showcase\\.collections:([a-z0-9_]+)")
        fun reachable(prefix: String): Map<String, List<String>> {
            val seen = linkedMapOf<String, List<String>>()
            val pending = ArrayDeque(listOf(local.keys.single { it.startsWith(prefix) }))
            while (pending.isNotEmpty()) {
                val name = pending.removeFirst()
                if (name in seen) continue
                val commands = local.getValue(name)
                seen[name] = commands
                commands.mapNotNull { call.find(it)?.groupValues?.get(1) }.forEach(pending::add)
            }
            return seen
        }
        for (name in listOf("map_test_", "for_test_")) {
            val commands = reachable(name).values.flatten()
            assertTrue(commands.any { "append compute default integer " in it }, "$name\n${commands.joinToString("\n")}")
        }
        for (prefix in listOf("reward_total_", "doubled_total_", "reference_read_entry_")) {
            val traversal = reachable(prefix)
            val commands = traversal.values.flatten()
            val description = "$prefix\n${commands.joinToString("\n")}"
            val head = Regex("execute (?:if|unless) data (storage .*\\[0]) run ")
            val reads = commands.mapNotNull { head.find(it) }
            assertEquals(1, reads.size, description)
            val consumed = reads.single().groupValues[1]
            assertEquals(1, commands.count { it == "data remove $consumed" }, description)
            assertTrue(commands.none { " append " in it || " set value []" in it }, description)
            if (prefix != "reference_read_entry_") {
                val ops = commands.map { MirCodec.parse(it).op }
                val returnStore = ops.filterIsInstance<MirInstruction.Execute>().single { execute ->
                    val store = execute.clauses.singleOrNull() as? ExecuteClause.StoreNbt
                    store?.location?.nbtAddress()?.path?.segments?.lastOrNull() == NbtSegment.Field("return") &&
                        execute.body is MirInstruction.ScoreGet
                }
                val accumulator = (returnStore.body as MirInstruction.ScoreGet).target
                assertTrue(ops.filterIsInstance<MirInstruction.ScoreOp>().any { it.op == "+=" && it.target == accumulator },
                    returnStore.toString())
                for ((name, lines) in traversal) {
                    println("Example 03 O2 $name.mcfunction:\n${lines.joinToString("\n")}")
                }
            }
        }
        val files = functions.size
        val commands = countCommands(functions)
        assertTrue(files < 38 && commands < 150, "$files .mcfunction files, $commands commands")
        println("Example 03 O2 main.mcfunction:\n${main.joinToString("\n")}")
    }

    private fun functionsIn(pack: Path): List<Path> = Files.walk(pack).use { paths ->
        paths.filter { it.isRegularFile() && it.extension == "mcfunction" }.toList()
    }.also { assertTrue(it.isNotEmpty(), pack.toString()) }

    private fun countCommands(functions: List<Path>) = functions.sumOf { file ->
        file.readLines().count { it.isNotBlank() && !it.trimStart().startsWith('#') }
    }

    private fun verifyEntrypoints(sandbox: Path, java: Path, pack: Path, name: String, input: String?, total: String) {
        val steps = buildList {
            add(mapOf("load" to true))
            if (input != null) add(mapOf("command" to "data modify storage showcase:inputs values set value $input"))
            add(mapOf("function" to "showcase.collections:main"))
            add(mapOf("function" to "showcase.collections:another_main"))
        }
        val manifest = temporary.resolve("$name.dps.json")
        manifest.writeText(JSON.toJSONString(mapOf(
            "version" to "26.3", "packs" to listOf(pack.toString()),
            "steps" to steps, "assertions" to listOf(
                mapOf("storage" to mapOf("id" to "showcase:inputs", "path" to "values", "equals" to listOf(0, 0, 0))),
                mapOf("storage" to mapOf("id" to "mcfpp:frames", "path" to "\"showcase.collections:another_main\".r", "equals" to listOf(2, 4, 6))),
                mapOf("storage" to mapOf("id" to "mcfpp:frames", "path" to "\"showcase.collections:another_main\".a", "equals" to listOf(2, 4, 6))),
                mapOf("storage" to mapOf("id" to "mcfpp:frames", "path" to "\"showcase.collections:another_main\".test", "equals" to listOf(1, 2, 3)))
            )
        )))
        val report = temporary.resolve("$name-report.json")
        val log = temporary.resolve("$name.log")
        val process = ProcessBuilder(java.toString(), "--enable-native-access=ALL-UNNAMED", "-jar", sandbox.toString(),
            "check", manifest.toString(), "--strict", "--validate-schema", "--report-file", report.toString())
            .directory(temporary.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "$name sandbox run timed out")
            assertEquals(0, process.exitValue(), log.readText())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
        val result = JSON.parseArray(report.readText()).getJSONObject(0)
        assertTrue(result.getBooleanValue("passed"), result.getString("messages"))
        assertEquals(0, result.getIntValue("diagnosticCount"))
        val events = result.getJSONArray("outputs")
        val chat = events.indices.map(events::getJSONObject).filter { it.getString("command") == "tellraw" }
        val messages = chat.map { it.getString("text") }
        assertEquals(listOf("5", "8", "6", "10", "mcfpp", total), messages.dropLast(1))
        assertEquals("[0,0,0]", messages.last().filterNot(Char::isWhitespace))
        println("Datapack Sandbox 26.3 $name: ${chat.size} ordered outputs, 4 storage assertions, 0 diagnostics")
    }
}

@Suppress("UNUSED_PARAMETER")
class AcceptanceMacroProvider {
    companion object {
        var stagedCalls = 0
        var failedCalls = 0

        @JvmStatic
        @MNIMacro(normalParams = ["int"], returnType = "int")
        fun chooseInt(context: MacroContext, value: Value<IntT>): Expr<IntT> =
            context.quote.expression(context.types().intType()) { yield(value.value + literal(10)) }

        @JvmStatic
        @MNIMacro(normalParams = ["string"], returnType = "int")
        fun chooseString(context: MacroContext, value: Value<*>): Expr<IntT> =
            context.quote.expression(context.types().intType()) { yield(literal(23)) }

        @JvmStatic
        @MNIMacro(normalParams = ["int", "int", "(int)->int"], returnType = "int")
        fun modes(context: MacroContext, seed: Const<IntT>, output: Ref<IntT>, callback: InlineFn<IntT>): Expr<IntT> =
            error("Invalid arguments must be rejected before expansion")

        @JvmStatic
        @MNIMacro(normalParams = ["int"], returnType = "int")
        fun staged(context: MacroContext, output: Ref<IntT>): Expr<IntT> {
            stagedCalls++
            val helper = stage(context)
            return context.quote.expression(context.types().intType()) {
                assign(output, call(helper, output.load()))
                yield(output.load())
            }
        }

        @JvmStatic
        @MNIMacro
        fun broken(context: MacroContext): Block {
            failedCalls++
            stage(context)
            val span = SourceSpan("acceptance-provider.mcfpp", 8, 12, 2, 3, 2, 7)
            context.diagnostics().warning(span, "discard this warning")
            context.diagnostics().error(span, "dependency expansion failed")
            error("The diagnostic must end expansion")
        }

        private fun stage(context: MacroContext): FunctionRef<IntT> {
            context.resources().reserve(ResourceKind.STORAGE, "acceptance_storage",
                ResourceData.of(ConstantValue.Record(mapOf("initial" to ConstantValue.Integral(97)))))
            val type = context.types().intType()
            return context.helpers().define("acceptance_helper",
                FunctionSignature.of(listOf(ParameterView.of("input", type, ParamMode.VALUE)), type),
                GeneratedBody { code, arguments ->
                    val input = assertIs<Value<IntT>>(arguments.single())
                    code.yield(code.add(input.expr(), code.intLiteral(4)))
                })
        }
    }
}
