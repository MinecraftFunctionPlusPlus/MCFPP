package top.mcfpp.test

import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import top.mcfpp.Project
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.language.VersionPreprocessor
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.syntax.IdentifierSyntax
import top.mcfpp.test.util.MCFPPStringTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EscapedIdentifierTest {
    @Test
    fun rendersAndLexesCanonicalNames() {
        val cases = mapOf("alpha" to "alpha", "Type" to "`Type`", " a.b\\ " to "` a.b\\ `", "é9" to "é9")
        for ((name, spelling) in cases) {
            assertEquals(spelling, IdentifierSyntax.sourceSpelling(name))
            val token = CommonTokenStream(mcfppLexer(CharStreams.fromString(spelling))).LT(1)
            assertEquals(mcfppLexer.Identifier, token.type)
            assertEquals(name, IdentifierSyntax.canonicalName(token.text))
        }
        listOf("", "a`b", "a\nb", "a\rb", "a\u0000b").forEach { assertFalse(IdentifierSyntax.isRepresentable(it)) }
    }

    @Test
    fun directivesRemainVisibleAfterEscapedIdentifiers() {
        val source = "#if MC >= 26.3\nvar `\"\"\" // #endif` = 1\n#else\nvar old = 2\n#endif\n"
        val current = VersionPreprocessor.preprocess(source, "26.3")
        val old = VersionPreprocessor.process(source, "1.21.8")
        assertEquals(source.length, current.text().length)
        assertEquals(source.length, old.length)
        assertTrue(current.text().contains("`\"\"\" // #endif`"))
        assertTrue(old.contains("var old"))
        assertEquals(3, current.directives().size)
    }

    @Test
    fun declarationsAndNamedArgumentsUseCanonicalNames() {
        MCFPPStringTest.readFromString("""
            func `read-value`(`Type`: int): int { return `Type` }
            context(`source position`: PosContext)
            func `use context`() {}
            func check() {
                var foo = 7
                var `field.name` = `read-value`(`foo`)
                withPosCtx(~ ~ ~) { frame -> `use context`(`source position` = frame) }
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = assertNotNull(GlobalScope.localNamespaces["default.test"]).scope.functions
        assertNotNull(functions["read-value"])
        assertNotNull(functions["check"]?.single()?.scope?.getVar("field.name"))
    }

    @Test
    fun ordinaryDataUsesOnePathSegmentForADottedKey() {
        assertEquals("stack_frame[0].\"a.b\"", NBTPath.stack.intIndex(0).fieldIndex("a.b").pathToCommandPart().analyze())
        MCFPPStringTest.readFromString("""
            data Packet { var `a.b`: int }
            func roundTrip(`a.b`: int): int {
                var packet: Packet = { `a.b` }
                return packet.`a.b`
            }
        """.trimIndent())
        assertEquals(0, Project.errorCount)
    }
}
