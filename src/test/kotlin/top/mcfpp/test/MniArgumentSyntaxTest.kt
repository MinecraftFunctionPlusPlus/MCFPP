package top.mcfpp.test

import top.mcfpp.antlr.inlineLambda
import top.mcfpp.antlr.mixedArguments
import top.mcfpp.antlr.positionalArguments

import org.antlr.v4.runtime.BaseErrorListener
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.RecognitionException
import org.antlr.v4.runtime.Recognizer
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MniArgumentSyntaxTest {
    @Test fun refIsAnOrdinaryIdentifierWithOriginalSourceSpans() {
        val tokens = mcfppLexer(CharStreams.fromString("ref reference ref_value Ref")).allTokens
        assertEquals(
            List(4) { mcfppLexer.Identifier },
            tokens.map { it.type }
        )
        assertEquals(listOf("ref", "reference", "ref_value", "Ref"), tokens.map { it.text })
        assertEquals(0, tokens.first().startIndex)
        assertEquals(2, tokens.first().stopIndex)
    }

    @Test fun mixedArgumentsPreserveSourceOrderKindsAndSpans() {
        val source = "func main(){ macro(7, destination = slots[index()], { i, j -> target(i, j); }, tail); }"
        val parsed = parse(source)
        assertEquals(emptyList(), parsed.errors)
        val arguments = parsed.call("macro").arguments().normalArgs()
        assertNull(arguments.positionalArguments())
        val values = assertNotNull(arguments.callArgumentList()).callArgument()
        assertEquals(4, values.size)
        assertEquals("7", values[0].expression().text)
        assertNull(values[0].ASSIGNMENT())
        assertNotNull(values[1].ASSIGNMENT())
        assertEquals("destination", values[1].Identifier().text)
        assertEquals("slots[index()]", values[1].expression().text)
        assertEquals("destination = slots[index()]", source.substring(values[1].start.startIndex, values[1].stop.stopIndex + 1))
        val lambda = assertNotNull(values[2].inlineLambda())
        assertEquals(listOf("i", "j"), lambda.lambdaParameterList().lambdaParameter().map { it.Identifier().text })
        assertEquals("target(i,j);", lambda.lambdaBody().text)
        assertEquals("{ i, j -> target(i, j); }", source.substring(lambda.start.startIndex, lambda.stop.stopIndex + 1))
        assertEquals("tail", values[3].expression().text)
    }

    @Test fun callbacksAcceptZeroOneMultipleAndNestedParametersWithNewlines() {
        val parsed = parse(
            """
            func main(){
                zero({ var local:int = 0; });
                one({ i: int -> return i; });
                many({ i,
                    j ->
                    target(i, j); });
                outer({ i -> inner(state, { j -> target(i, j); }); });
            }
            """.trimIndent()
        )
        assertEquals(emptyList(), parsed.errors)
        fun names(call: String): List<String> {
            fun first(node: ParseTree): mcfppParser.InlineLambdaContext? {
                if (node is mcfppParser.InlineLambdaContext) return node
                return (0 until node.childCount).firstNotNullOfOrNull { first(node.getChild(it)) }
            }
            return assertNotNull(first(parsed.call(call))).lambdaParameterList()?.lambdaParameter()
                .orEmpty().map { it.Identifier().text }
        }
        assertEquals(emptyList(), names("zero"))
        assertEquals(listOf("i"), names("one"))
        assertEquals(listOf("i", "j"), names("many"))
        assertEquals(listOf("i"), names("outer"))
        assertEquals(listOf("j"), names("inner"))
    }

    @Test fun ordinaryAndReadonlyArgumentsKeepTheExistingExpressionListShape() {
        val parsed = parse(
            """
            func main(){
                select<2, int>(1 + 2, (state), nested(3), receiver.field, slots[0]);
                mixed<2, int>(state, { i -> target(i); });
                empty();
            }
            """.trimIndent()
        )
        assertEquals(emptyList(), parsed.errors)
        val select = parsed.call("select").arguments()
        assertEquals(listOf("2", "int"), select.readOnlyArgs().expressionList().expression().map { it.text })
        assertEquals(
            listOf("1+2", "(state)", "nested(3)", "receiver.field", "slots[0]"),
            assertNotNull(select.normalArgs().positionalArguments()).map { it.text }
        )
        assertNull(select.normalArgs().mixedArguments())
        val mixed = parsed.call("mixed").arguments()
        assertEquals(listOf("2", "int"), mixed.readOnlyArgs().expressionList().expression().map { it.text })
        assertNotNull(mixed.normalArgs().positionalArguments())
        assertNull(parsed.call("empty").arguments().normalArgs().positionalArguments())
        assertNull(parsed.call("empty").arguments().normalArgs().callArgumentList())
    }

    @Test fun readonlyCallBoundariesPreserveComparisonsAndNestedGenericArguments() {
        val siblings = parse("func main(){ combine(copy<int>(1),copy<float>(2.0f),copy(3)); }")
        assertEquals(emptyList(), siblings.errors)
        val copies = siblings.calls("copy")
        assertEquals(listOf("int", "float", null), copies.map {
            it.arguments().readOnlyArgs()?.expressionList()?.text
        })
        assertEquals(listOf("1", "2.0f", "3"), copies.map {
            assertNotNull(it.arguments().normalArgs().positionalArguments()).joinToString(",") { argument -> argument.text }
        })

        val comparisons = parse("""
            func main(){
                select<3 > (2)>();
                var plain = 3 > (2);
                var result = copy<int>(1) > (2);
                copyFloat<float>(2.0f);
                outer<Box<list<int>>>();
                if (display.exists() && display.checkType<ItemDisplay>() && display.checkType<DisplayEntity>()) {}
            }
        """.trimIndent())
        assertEquals(emptyList(), comparisons.errors)
        assertEquals("3>(2)", comparisons.call("select").arguments().readOnlyArgs().expressionList().text)
        assertNull(comparisons.call("select").arguments().normalArgs().positionalArguments())
        assertEquals("int", comparisons.call("copy").arguments().readOnlyArgs().expressionList().text)
        assertEquals("float", comparisons.call("copyFloat").arguments().readOnlyArgs().expressionList().text)
        assertEquals("Box<list<int>>", comparisons.call("outer").arguments().readOnlyArgs().expressionList().text)
        assertEquals(listOf("ItemDisplay", "DisplayEntity"), comparisons.calls("checkType").map {
            it.arguments().readOnlyArgs().expressionList().text
        })
        val relations = arrayListOf<String>()
        fun visit(node: ParseTree) {
            if (node is mcfppParser.RelationalExpressionContext && node.op.isNotEmpty()) relations.add(node.text)
            for (index in 0 until node.childCount) visit(node.getChild(index))
        }
        visit(comparisons.tree)
        assertEquals(listOf("3>(2)", "3>(2)", "copy<int>(1)>(2)"), relations)
    }

    @Test fun retiredReferenceArgumentIsRejectedByTheGrammar() {
        val parsed = parse("func main(){ macro(ref state + 1, 2); }")
        assertTrue(parsed.errors.isNotEmpty())
    }

    @Test fun refOutsideCallsAndLegacyArrowFormsAreRejected() {
        for (statement in listOf(
            "var callback = (i) => {};",
            "var location = ref state;",
            "macro<ref state>();",
            "macro<(i) => {}>();"
        )) assertTrue(parse("func main(){ $statement }").errors.isNotEmpty(), statement)
    }

    @Test fun malformedCallbacksAreRejected() {
        for (arguments in listOf(
            "(i: int) => {}",
            "i => {}",
            "(i,) => {}",
            "(i) => i",
            "(i) -> { target(i); }"
        )) assertTrue(parse("func main(){ macro($arguments); }").errors.isNotEmpty(), arguments)
    }

    @Test fun refCanNameAnOrdinaryVariable() {
        assertEquals(emptyList(), parse("func main(){ var ref = 1; macro(ref); }").errors)
        val infix = parse("func main(){ macro(ref ref state); }")
        assertEquals(emptyList(), infix.errors)
        val expression = assertNotNull(infix.call("macro").arguments().normalArgs().positionalArguments()).single()
        assertEquals("ref", expression.commonBinaryOperatorExpression().op.single().text)
    }

    @Test fun namedArgumentsUseTheExistingCallArgumentGrammar() {
        assertEquals(emptyList(), parse("func main(){ macro(name = 1); }").errors)
    }

    private data class Parsed(val tree: mcfppParser.CompilationUnitContext, val errors: List<String>) {
        fun call(name: String): mcfppParser.FunctionCallContext = calls(name).single()

        fun calls(name: String): List<mcfppParser.FunctionCallContext> {
            val calls = arrayListOf<mcfppParser.FunctionCallContext>()
            fun visit(node: ParseTree) {
                if (node is mcfppParser.FunctionCallContext && node.namespaceID().text == name) calls.add(node)
                for (index in 0 until node.childCount) visit(node.getChild(index))
            }
            visit(tree)
            return calls
        }
    }

    private fun parse(source: String): Parsed {
        val errors = arrayListOf<String>()
        val listener = object : BaseErrorListener() {
            override fun syntaxError(
                recognizer: Recognizer<*, *>?,
                offendingSymbol: Any?,
                line: Int,
                charPositionInLine: Int,
                msg: String?,
                e: RecognitionException?
            ) {
                errors.add("$line:$charPositionInLine $msg")
            }
        }
        val lexer = mcfppLexer(CharStreams.fromString(source)).apply {
            removeErrorListeners()
            addErrorListener(listener)
        }
        val parser = mcfppParser(CommonTokenStream(lexer)).apply {
            removeErrorListeners()
            addErrorListener(listener)
        }
        return Parsed(parser.compilationUnit(), errors)
    }
}
