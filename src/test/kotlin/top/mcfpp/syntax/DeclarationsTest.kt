package top.mcfpp.syntax

import org.antlr.v4.runtime.BaseErrorListener
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.RecognitionException
import org.antlr.v4.runtime.Recognizer
import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.annotations.MNIFunction
import top.mcfpp.antlr.ReadonlyParamsDeclarationSyntax
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.mni.NativeCallContext
import top.mcfpp.model.compound.GenericDataTemplate
import top.mcfpp.model.compound.TypeDataTemplate
import top.mcfpp.compiletime.CompileTimeFunction
import top.mcfpp.model.function.GenericFunction
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPConcreteType
import kotlin.test.*
import kotlin.test.Test

class DeclarationsTest {
    @Test fun unicodeIdentifiersUseLettersAndDecimalDigits() {
        for (name in listOf("甲", "函数١", "𐐀a", "𠀋３")) {
            assertEquals(emptyList(), errors("func $name() {}"))
        }
        for (name in listOf("😺", "١name", "x💠y", "x\u0301")) {
            assertTrue(errors("func $name() {}").isNotEmpty(), name)
        }
    }

    @Test fun acceptsNamedParametersAndKeepsAliasesCastsAndReadonlyShorthand() {
        assertEquals(emptyList(), errors("""
            import example:Thing as Renamed
            typealias int as Integer
            data NumberView as int {}
            data Box<T, N: int> {
                var value: T
                const count: int = 1
                new(value: T) { return {value: value, count: 1}; }
            }
            const func fixed(value: int): int { return value; }
            func nativeValue<T, N: int>(value: T) = example.Native.value
            func accept(box: Box<int, 2>, value: int) {}
            func main() {
                var typed: int
                var inferred = 1 as int
                const fixed: int
                external runtime: int
                external inferredRuntime = 2
                import var incoming: int
            }
        """.trimIndent()))
    }

    @Test fun rejectsOldDeclarationFormsWithoutRetiringExpressionAs() {
        for (source in listOf(
            "func main(){var value as int;}",
            "func main(){const var value=1;}",
            "func main(){dynamic var value=1;}",
            "func old(value as int){}",
            "func old(static value: int){}",
            "func old<static T>(){}",
            "data Old{constructor(static value: int){}}",
            "func main(){static var value=1;}",
            "func old<T as type>(){}",
            "data Old<T as type>{}",
            "data Old{var value as int;}",
            "data Old{const var value=1;}",
            "data Old{constructor(value as int){}}"
        )) assertTrue(errors(source).isNotEmpty(), source)
        assertEquals(emptyList(), errors("data NumberView as int {}\nfunc main(){var value=1 as int;}"))
    }

    @Test fun rejectsAnonymousNormalParameters() {
        for (source in listOf(
            "func unnamed(int) {}",
            "func unnamed(SomeClass) {}",
            "func unnamed(value: int, bool) {}",
            "func unnamed<T>(T) {}",
            "func unnamed(int = 0) = example.Native.unnamed",
            "data Example { constructor(int) {} }"
        )) assertTrue(errors(source).isNotEmpty(), source)
    }

    @Test fun readonlyTypeShorthandAndNamedNormalParametersHaveExplicitNames() {
        val parser = parser("<\nT\n,\nN: int\n>(\nitem: SomeClass\n, named: int\n)")
        val params = parser.functionParams()
        assertEquals(0, parser.numberOfSyntaxErrors)
        val readonly = params.readOnlyParams().readOnlyParameterList().readOnlyParameter()
        assertNull(readonly[0].type())
        assertEquals("T", readonly[0].Identifier().text)
        assertEquals("type", ReadonlyParamsDeclarationSyntax.readonlyTypeName(readonly[0]))
        assertEquals("T", ReadonlyParamsDeclarationSyntax.readonlyParameterName(readonly[0]))
        assertEquals("int", ReadonlyParamsDeclarationSyntax.readonlyTypeName(readonly[1]))
        val named = params.normalParams().parameterList().parameter()[0]
        assertEquals("SomeClass", named.type().text)
        assertEquals("item", named.Identifier().text)
    }

    @Test fun compilesMixedGenericFunctionsTemplatesConstructorsAndNamedParameters() = isolated {
        compile("""
            namespace fixture.declarations
            data NumberView as int {}
            data Plain { var value: int = 0; }
            data Box<T, N: int> {
                var value: T
                const count: int = N
                new(value: T) { return {value: value, count: N}; }
            }
            func identity<T, N: int>(value: T): T { return value; }
            func accept(value: Plain) {}
            const func fixed(value: int): int { return value + 1; }
            func main() {
                var box = Box<int, 2>(3)
                var inferred = identity<int, 2>(4)
                var converted = inferred as int
                const local = 5
                accept(Plain())
            }
        """.trimIndent())
        val scope = GlobalScope.localNamespaces.getValue("fixture.declarations").scope
        assertIs<TypeDataTemplate>(scope.getTemplate("NumberView"))
        val template = assertIs<GenericDataTemplate>(scope.getTemplate("Box"))
        assertEquals(listOf("T", "N"), template.readOnlyParams.map { it.identifier })
        assertEquals(listOf(MCFPPConcreteType.Type, MCFPPBaseType.Int), template.readOnlyParams.map { it.type })
        val generic = assertIs<GenericFunction>(scope.functions.getValue("identity").single())
        assertEquals(listOf("T", "N"), generic.readOnlyParams.map { it.identifier })
        assertEquals("T", generic.readOnlyParams[0].toString())
        assertEquals("N: int", generic.readOnlyParams[1].toString())
        val accept = scope.functions.getValue("accept").single()
        assertEquals("value", accept.normalParams.single().identifier)
        assertTrue(accept.normalParams.single().type.typeName.contains("fixture.declarations:Plain"))
        assertIs<CompileTimeFunction>(scope.functions.getValue("fixed").single())
        val main = scope.functions.getValue("main").single()
        assertEquals(MCFPPBaseType.Int, main.scope.getVar("inferred")!!.type)
        assertEquals(MCFPPBaseType.Int, main.scope.getVar("converted")!!.type)
        assertTrue(main.scope.getVar("local")!!.isConst)
    }

    @Test fun preservesUninitializedVariablesLiteralConstantsRuntimeAndInferredDeclarations() = isolated {
        compile("""
            namespace fixture.variables
            func main() {
                var typed: int
                const fixed: int = 2
                external runtime: int
                runtime = 3
                var inferred = 4
                external inferredRuntime = 5
            }
        """.trimIndent())
        val main = GlobalScope.localNamespaces.getValue("fixture.variables").scope.functions.getValue("main").single()
        assertTrue(main.scope.getVar("fixed")!!.isConst)
        val fixedType = assertIs<top.mcfpp.type.MCFPPLiteralType>(main.scope.getVar("fixed")!!.type)
        assertEquals(MCFPPBaseType.Int, fixedType.primitive)
        assertEquals(top.mcfpp.analysis.CompilerValue.Integral(2), fixedType.value)
        assertTrue(main.scope.getVar("runtime")!!.symbol!!.forceRuntime)
        assertTrue(main.scope.getVar("inferredRuntime")!!.symbol!!.forceRuntime)
        val machine = top.mcfpp.test.util.ScoreCommandExecutor(main.commands.analyzeAll())
        assertEquals(3, machine.read(main.scope.getVar("runtime") as top.mcfpp.core.lang.MCInt))
        assertEquals(5, machine.read(main.scope.getVar("inferredRuntime") as top.mcfpp.core.lang.MCInt))
        assertEquals(MCFPPBaseType.Int, main.scope.getVar("inferred")!!.type)
        assertNotNull(StorageAccess.snapshot(main.scope.getVar("inferred")!!))
    }

    @Test fun nativeGenericDeclarationsRegisterTypeNamesBeforeNormalParameters() = isolated {
        compile("""
            namespace fixture.natives
            func nativeIdentity<T>(value: int): int = top.mcfpp.syntax.DeclarationsTest.nativeIdentity
            func main() { var result = nativeIdentity<int>(7); }
        """.trimIndent())
        val native = assertIs<NativeFunction>(GlobalScope.localNamespaces.getValue("fixture.natives").scope.functions.getValue("nativeIdentity").single())
        assertEquals(MCFPPConcreteType.Type, native.readOnlyParams.single().type)
        assertNotNull(native.scope.getType("T"))
    }

    companion object {
        @JvmStatic
        @MNIFunction(readOnlyParams = ["type"], normalParams = ["int"], returnType = "int")
        fun nativeIdentity(context: NativeCallContext) = context.withArguments { arguments ->
            context.publishResult(arguments.last())
        }
    }

    private fun parser(source: String): mcfppParser =
        mcfppParser(CommonTokenStream(mcfppLexer(CharStreams.fromString(source))))

    private fun errors(source: String): List<String> {
        val result = mutableListOf<String>()
        val listener = object : BaseErrorListener() {
            override fun syntaxError(recognizer: Recognizer<*, *>?, offendingSymbol: Any?, line: Int,
                                     charPositionInLine: Int, msg: String?, e: RecognitionException?) {
                result += "$line:$charPositionInLine $msg"
            }
        }
        val lexer = mcfppLexer(CharStreams.fromString(source)).apply { removeErrorListeners(); addErrorListener(listener) }
        mcfppParser(CommonTokenStream(lexer)).apply { removeErrorListeners(); addErrorListener(listener) }.compilationUnit()
        return result
    }

    private fun compile(source: String) {
        assertEquals(emptyList(), errors(source), "Compiler fixtures must parse")
        MCFPPStringTest.readFromString(source, version = "26.3")
        assertEquals(0, Project.errorCount)
    }

    private fun isolated(action: () -> Unit) {
        val config = Project.config
        val ignore = CompileSettings.ignoreStdLib
        try {
            Project.config = ProjectConfig()
            CompileSettings.ignoreStdLib = true
            action()
        } finally {
            Project.config = config
            CompileSettings.ignoreStdLib = ignore
        }
    }
}
