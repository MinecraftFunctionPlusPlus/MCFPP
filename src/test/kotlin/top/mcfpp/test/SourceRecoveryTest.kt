package top.mcfpp.test

import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.language.VersionPreprocessor
import top.mcfpp.syntax.SourceParser
import top.mcfpp.syntax.SourcePositions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceRecoveryTest {
    private fun parse(text: String, mode: SourceParser.Mode = SourceParser.Mode.EDITOR): SourceParser.Result =
        SourceParser.parse(CommonTokenStream(mcfppLexer(CharStreams.fromString(text))), mode)

    @Test fun missingBraceLeavesTheFollowingFunctionInTheTree() {
        val first = "func first(){\r\n    var message = \"😀\""
        val result = parse("$first\r\nfunc next(){}")
        val problem = result.problems().single()
        assertEquals("Expected '}'", problem.message())
        assertEquals(SourcePositions.Span(first.length, first.length), problem.span())
        assertEquals(listOf("first", "next"), result.root().typeDeclaration().map {
            it.declarations().functionDeclaration().functionDeclarationPart().Identifier().text
        })
    }

    @Test fun strictFastPathReportsMisplacedStatements() {
        val result = parse("func first(){}\nreturn\n", SourceParser.Mode.STRICT)
        assertTrue(result.problems().single().message().startsWith("Move these top-level statements"))
    }

    @Test fun invalidCharactersAreNamedInBothModes() {
        val source = "func next() { var value = § }"
        val offset = source.indexOf('§')
        for (mode in SourceParser.Mode.entries) {
            val results = parse(source, mode).problems()
            val invalid = results.single { it.code() == "invalid-character" }
            assertEquals("Invalid character '§'", invalid.message())
            assertEquals(SourcePositions.Span(offset, offset + 1), invalid.span())
        }
    }

    @Test fun annotationArgumentsRecoverAtTheFollowingDeclaration() {
        val annotation = "@From(\"host\""
        val result = parse("$annotation\ndata Example {}\n")
        val problem = result.problems().single()
        assertEquals("Expected ')' after annotation arguments", problem.message())
        assertEquals(SourcePositions.Span(annotation.length, annotation.length), problem.span())
        assertTrue(result.root().typeDeclaration(1).declarations().templateDeclaration() != null)
    }

    @Test fun incompleteExpressionDoesNotExposeTheParserPredicate() {
        val source = "func x() { var n = ? }"
        val offset = source.indexOf('?')
        val problem = parse(source).problems().single()
        assertEquals("Unexpected '?'. Expected an expression", problem.message())
        assertEquals(SourcePositions.Span(offset, offset + 1), problem.span())
    }

    @Test fun unfinishedMemberBodyKeepsLocalVariablesInsideTheMethod() {
        val result = parse("data Box {\nfunc first() {\nvar local = 1\nfunc next() {}\n}")
        assertEquals("Expected '}'", result.problems().single().message())
        val template = result.root().typeDeclaration(0).declarations().templateDeclaration().templateBody()
        val functions = template.templateMemberDeclaration().map {
            it.templateMember().templateFunctionDeclaration()
        }
        assertEquals(listOf("first", "next"), functions.map { it.functionDeclarationPart().Identifier().text })
        assertEquals("local", functions.first().curlBlock().statement(0).fieldDeclaration().Identifier().text)
    }

    @Test fun unterminatedMultilineTextReportsItsOpeningDelimiter() {
        val input = "func first(){\n    var label = \"\"\"\nfunc phantom(){}"
        val result = parse(input)
        val opener = input.indexOf("\"\"\"")
        val problem = result.problems().single { it.code() == "unterminated" }
        assertEquals(SourcePositions.Span(opener, opener + 3), problem.span())
        assertEquals(1, result.root().typeDeclaration().size)
    }

    @Test fun editorPreprocessingRetainsOnlyDeterminateSource() {
        val incomplete = VersionPreprocessor.preprocessEditor("#if MC >= 26.1\nfunc active(){}\n", "26.3")
        assertEquals("Missing #endif", incomplete.errors().single().message)
        assertTrue("func active" in incomplete.source().text())
        val unknown = VersionPreprocessor.preprocessEditor(
            "#if MC >=\nfunc hidden(){}\n#else\nfunc unknown(){}\n#endif\nfunc next(){}\n", "26.3"
        )
        assertEquals(1, unknown.errors().size)
        assertFalse("hidden" in unknown.source().text())
        assertFalse("unknown" in unknown.source().text())
        assertTrue("next" in unknown.source().text())
    }
}
