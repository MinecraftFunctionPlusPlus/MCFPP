package top.mcfpp.test

import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.analysis.Effect
import top.mcfpp.analysis.Instruction
import top.mcfpp.analysis.Terminator
import top.mcfpp.annotations.MNIMacro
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
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.ScoreCommandExecutor
import top.mcfpp.type.MCFPPType
import top.mcfpp.util.LogProcessor
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Consumer
import kotlin.test.*
import kotlin.test.Test
import top.mcfpp.antlr.mcfppParser as Parser

class MniMacroTypedIrTest {
    private val provider = BatchThreeMacroEntries::class.java
    private val declaration = "func adapt(input:int, output:int, seed:int, body:(int)->int):int = ${provider.name}.adapt"
    private val exercise = """
        func main() {
            external input = 4;
            external destination = 3;
            external capture = 10;
            external result = adapt(input, destination, 2, { x ->
                if (x > 2) { return x + capture; }
                return 999999;
            });
            external after = destination + 1;
        }
    """.trimIndent()

    @Test fun projectMacroBindsAllModesAndKeepsCallbackReturnsInsideTheExpression() = isolated {
        BatchThreeMacroEntries.adaptCalls.set(0)
        compile("$declaration\n$exercise")
        checkAdaptResult()
    }

    @Test fun importedBinaryMacroUsesTheSameTypedIrPath() = isolated {
        BatchThreeMacroEntries.adaptCalls.set(0)
        val folder = Files.createTempDirectory("mcfpp-macro-ir-")
        val binary = folder.resolve("bin.mclib")
        val pkg = PackageKey("fixture:typed-macro", "1")
        val native = object : ManagedNativeBindings {
            override fun loader(provider: PackageKey?) = BatchThreeMacroEntries::class.java.classLoader
            override fun provider(owner: Class<*>) = pkg.takeIf { owner === BatchThreeMacroEntries::class.java }
        }
        try {
            lateinit var source: MCFPPFile
            compile("namespace fixture.macros\n$declaration\nfunc main(){}") { source = it }
            val namespace = GlobalScope.localNamespaces.getValue("fixture.macros")
            val descriptor = namespace.macroDeclarations().single { it.identifier == "adapt" }
            val annotations = PortableAnnotationCodecs.builtins()
            val services = LibraryExportServices(native, annotations, { pkg }, { _, expression ->
                MCFPPType.parseFromString(expression, source.field, Function.currFunction)
                    ?: error("Unknown provider type $expression")
            })
            LibraryExport.write(OwnedLibrarySelection(LibraryIdentity(pkg, "main"), LibraryTarget("26.3"),
                emptyList(), listOf(source), macros = listOf(OwnedLibraryMacro(namespace.identifier, descriptor, source)),
                services = services), binary)
            LibraryImportSession().use { session ->
                session.configureNative(native, annotations)
                compile("import fixture.macros:*\n$exercise") {
                    session.stage(binary)
                    session.bindAll()
                    session.commit()
                }
                checkAdaptResult()
            }
        } finally {
            Files.deleteIfExists(binary)
            Files.deleteIfExists(folder)
        }
    }

    @Test fun branchesLoopsAndOrdinaryCallsRunInTypedIrAndOptimizeAtO2() = isolated {
        BatchThreeMacroEntries.loopCalls.set(0)
        compile("""
            func sumViaMacro(limit:int):int { return foldScores(limit); }
            func increment(input:int):int { return input+1; }
            func foldScores(limit:int):int = ${provider.name}.loop
            func main() {
                external count=4;
                external result=sumViaMacro(count);
            }
        """.trimIndent())
        val wrapper = function("sumViaMacro")
        val ir = assertNotNull(wrapper.typedIR)
        assertEquals(Effect.Pure, wrapper.runtimeEffect)
        assertTrue(ir.blocks.any { it.terminator is Terminator.Branch })
        assertTrue(ir.blocks.any { block -> block.instructions.any { it is Instruction.Call } })
        assertFalse(commands().values.flatten().any { it.startsWith("function default.test:increment") })
        assertEquals(3, execution().read(function("main").scope.getVar("result") as MCInt))
        assertEquals(1, BatchThreeMacroEntries.loopCalls.get())
    }

    @Test fun valueArgumentsWithEffectsExecuteOnceInSourceOrder() = isolated {
        BatchThreeMacroEntries.orderCalls.set(0)
        compile("""
            func ordered(first:int, second:int):int = ${provider.name}.ordered
            func first():int {
                /say first
                return 1;
            }
            func second():int {
                /say second
                return 2;
            }
            func main() { external result=ordered(first(), second()); }
        """.trimIndent())
        val main = function("main")
        assertNotNull(main.typedIR)
        val machine = execution()
        assertEquals(listOf("first", "second"), machine.messages)
        assertEquals(12, machine.read(main.scope.getVar("result") as MCInt))
        assertEquals(1, BatchThreeMacroEntries.orderCalls.get())
    }

    @Test fun receiverGenericMacrosLowerInExpressionAndStatementPositions() = isolated {
        BatchThreeMacroEntries.memberCalls.set(0)
        compile("""
            func list<E>.adaptMember<E>(input:int):int = ${provider.name}.member
            func main() {
                var values:list<int> = [4];
                values.adaptMember(0);
                external result = values.adaptMember(7);
            }
        """.trimIndent())
        val main = function("main")
        assertNotNull(main.typedIR)
        assertEquals(8, execution().read(main.scope.getVar("result") as MCInt))
        assertEquals(2, BatchThreeMacroEntries.memberCalls.get())
    }

    @Test fun fallbackRebindsCallerRefAndPublishesTheDetachedHelperAndResourceOnce() = isolated {
        BatchThreeMacroEntries.stagedCalls.set(0)
        compile("""
            func staged(value:int):int = ${provider.name}.staged
            func main() {
                var local = 8;
                var result = staged(local);
                /scoreboard players set batch3 mcfpp_default ${'$'}{result}
                /scoreboard players set changed mcfpp_default ${'$'}{local}
            }
        """.trimIndent())
        assertNull(function("main").typedIR)
        assertEquals(1, BatchThreeMacroEntries.stagedCalls.get())
        assertEquals(1, Project.projectLoad.commands.analyzeAll().count { it.startsWith("data modify storage ") && it.endsWith("set value 91") })
        val machine = execution()
        assertEquals(12, machine.values["batch3 mcfpp_default"])
        assertEquals(12, machine.values["changed mcfpp_default"])
        assertTrue(machine.failedScoreOperations.isEmpty(), machine.failedScoreOperations.toString())
    }

    @Test fun fallbackKeepsConstSpecializationsSeparateAtOneSourceSite() = isolated {
        BatchThreeMacroEntries.stagedConstCalls.set(0)
        compile("""
            func stagedConst(seed:int):int = ${provider.name}.stagedConst
            func specialized<n:int>():int { return stagedConst(n); }
            func main() {
                var first = specialized<2>();
                var second = specialized<5>();
                /scoreboard players set spec_first mcfpp_default ${'$'}{first}
                /scoreboard players set spec_second mcfpp_default ${'$'}{second}
            }
        """.trimIndent())
        assertEquals(2, BatchThreeMacroEntries.stagedConstCalls.get())
        assertEquals(2, Project.projectLoad.commands.analyzeAll().count { it.startsWith("data modify storage ") && it.endsWith("set value 91") })
        val machine = execution()
        assertEquals(6, machine.values["spec_first mcfpp_default"])
        assertEquals(9, machine.values["spec_second mcfpp_default"])
    }

    @Test fun failedExpansionPublishesOneOriginalDiagnosticAndRollsBackStaging() = isolated {
        BatchThreeMacroEntries.failedCalls.set(0)
        val log = arrayListOf<String>()
        compile("""
            func broken() = ${provider.name}.broken
            func main() { broken(); }
        """.trimIndent(), errors = 1) {
            val previous = LogProcessor.logger
            val listener = java.lang.reflect.Proxy.newProxyInstance(previous.javaClass.classLoader,
                arrayOf(org.apache.logging.log4j.Logger::class.java)) { _, method, args ->
                if (method.name == "error") log += args?.joinToString().orEmpty()
                method.invoke(previous, *(args ?: emptyArray()))
            }
            LogProcessor.logger = listener as org.apache.logging.log4j.Logger
        }
        assertNull(function("main").typedIR)
        assertEquals(1, BatchThreeMacroEntries.failedCalls.get())
        assertEquals(1, log.count { "staged macro failure" in it && "provider-fixture.mcfpp:2:3" in it }, log.toString())
        assertEquals(0, Project.warningCount)
        assertFalse(Project.projectLoad.commands.analyzeAll().any { it.endsWith("set value 91") })
        assertFalse(commands().keys.any { "batch3_helper" in it || ":mniu2f" in it })
    }

    private fun checkAdaptResult() {
        val main = function("main")
        val ir = assertNotNull(main.typedIR)
        assertEquals(1, ir.blocks.count { it.terminator is Terminator.Return })
        val machine = execution()
        assertEquals(19, machine.read(main.scope.getVar("result") as MCInt))
        assertEquals(19, machine.read(main.scope.getVar("destination") as MCInt))
        assertEquals(20, machine.read(main.scope.getVar("after") as MCInt))
        assertEquals(1, BatchThreeMacroEntries.adaptCalls.get())
    }

    private fun compile(source: String, errors: Int = 0, install: ((MCFPPFile) -> Unit)? = null) {
        Project.config = ProjectConfig(optimization = OptimizationConfig(level = 2))
        MCFPPStringTest.readFromString(source, arrayOf("-ignoreStdLib"), version = "26.3") { file ->
            install?.invoke(file)
            Project.stageProcessor[Project.CompileStage.INDEX_TYPE.ordinal].add {
                fun enroll(node: ParseTree) {
                    if (node is Parser.FunctionCallContext) when (node.namespaceID().text) {
                        "adapt" -> MacroCallPipeline.bindInternalReferences(node, setOf(1))
                        "staged" -> MacroCallPipeline.bindInternalReferences(node, setOf(0))
                    }
                    for (index in 0 until node.childCount) enroll(node.getChild(index))
                }
                enroll(Project.trees.getValue(file))
            }
        }
        assertEquals(errors, Project.errorCount)
    }

    private fun function(name: String) =
        GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue(name).single()

    private fun commands(): Map<String, List<String>> = FunctionInventory.all().associate {
        it.namespaceID.toString() to it.commands.analyzeAll()
    } + Project.macroFunction.mapKeys { "mcfpp:dynamic/${it.key}" }.mapValues { it.value.lines() }

    private fun execution(): ScoreCommandExecutor {
        val functions = commands()
        val main = functions.getValue(function("main").namespaceID.toString())
        return ScoreCommandExecutor(listOf("data modify storage mcfpp:system stack_frame prepend value {}") + main, functions)
    }

    private fun isolated(action: () -> Unit) = CompilationSession.runIsolated { action() }
}

class BatchThreeMacroEntries {
    companion object {
        val adaptCalls = AtomicInteger()
        val loopCalls = AtomicInteger()
        val orderCalls = AtomicInteger()
        val memberCalls = AtomicInteger()
        val stagedCalls = AtomicInteger()
        val stagedConstCalls = AtomicInteger()
        val failedCalls = AtomicInteger()
        val failureSpan = SourceSpan("provider-fixture.mcfpp", 8, 12, 2, 3, 2, 7)

        @JvmStatic
        @MNIMacro(normalParams = ["int", "int", "int", "(int)->int"], returnType = "int")
        fun adapt(context: MacroContext, input: Value<IntT>, output: Ref<IntT>, seed: Const<IntT>,
                  body: InlineFn<IntT>): Expr<IntT> {
            adaptCalls.incrementAndGet()
            return context.quote().expression(context.types().intType(), Consumer { code ->
                val mapped = code.inline<IntT>(body, listOf(InlineArgument.value(input.expr())))
                code.assign(output, code.add(code.add(output.load(), mapped), seed.expr()))
                code.yield(output.load())
            })
        }

        @JvmStatic
        @MNIMacro(normalParams = ["int"], returnType = "int")
        fun loop(context: MacroContext, limit: Value<IntT>): Expr<IntT> {
            loopCalls.incrementAndGet()
            @Suppress("UNCHECKED_CAST")
            val increment = context.types().function("increment", listOf(context.types().intType())) as FunctionRef<IntT>
            return context.quote.expression(context.types().intType()) {
                val index = local("index", literal(0))
                val sum = local("sum", literal(0))
                whileLoop({ index.value lt limit.value }) {
                    ifThen(index.value lt literal(2)) {
                        sum.value = sum.value + call(increment, index.value)
                    }
                    index += 1
                }
                yield(sum.value)
            }
        }

        @JvmStatic
        @MNIMacro(normalParams = ["int", "int"], returnType = "int")
        fun ordered(context: MacroContext, first: Value<IntT>, second: Value<IntT>): Expr<IntT> {
            orderCalls.incrementAndGet()
            return context.quote.expression(context.types().intType()) {
                yield(first.value * literal(10) + second.value)
            }
        }

        @JvmStatic
        @MNIMacro(normalParams = ["int"], returnType = "int")
        fun member(context: MacroContext, receiver: Value<*>, input: Value<IntT>): Expr<IntT> {
            memberCalls.incrementAndGet()
            check(receiver.type().name() == "list")
            return context.quote.expression(context.types().intType()) { yield(input.value + literal(1)) }
        }

        @JvmStatic
        @MNIMacro(normalParams = ["int"], returnType = "int")
        fun staged(context: MacroContext, value: Ref<IntT>): Expr<IntT> {
            stagedCalls.incrementAndGet()
            val helper = stage(context)
            return context.quote().expression(context.types().intType(), Consumer { code ->
                code.assign(value, code.call(helper, listOf(CallArgument.value(value.load()))))
                code.yield(value.load())
            })
        }

        @JvmStatic
        @MNIMacro(normalParams = ["int"], returnType = "int")
        fun stagedConst(context: MacroContext, seed: Const<IntT>): Expr<IntT> {
            stagedConstCalls.incrementAndGet()
            val helper = stage(context)
            return context.quote.expression(context.types().intType()) {
                yield(call(helper, seed.expr()))
            }
        }

        @JvmStatic
        @MNIMacro
        fun broken(context: MacroContext): Block {
            failedCalls.incrementAndGet()
            stage(context)
            context.diagnostics().warning(failureSpan, "discard this warning")
            context.diagnostics().error(failureSpan, "staged macro failure")
            error("diagnostic must stop expansion")
        }

        private fun stage(context: MacroContext): FunctionRef<IntT> {
            context.resources().reserve(ResourceKind.STORAGE, "batch3_storage",
                ResourceData.of(ConstantValue.Record(mapOf("initial" to ConstantValue.Integral(91)))))
            val int = context.types().intType()
            return context.helpers().define("batch3_helper",
                FunctionSignature.of(listOf(ParameterView.of("input", int, ParamMode.VALUE)), int),
                GeneratedBody { code, arguments ->
                    val input = assertIs<Value<IntT>>(arguments.single())
                    code.yield(code.add(input.expr(), code.intLiteral(4)))
                })
        }
    }
}
