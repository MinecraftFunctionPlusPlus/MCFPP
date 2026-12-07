package top.mcfpp.test

import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.Token
import top.mcfpp.Project
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.model.compound.CompiledGenericDataTemplate
import top.mcfpp.model.scope.FunctionScope
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.MCFPPLiteralType
import top.mcfpp.type.MCFPPListType
import top.mcfpp.type.MCFPPNBTType
import top.mcfpp.type.MCFPPNeverType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPUnionType
import top.mcfpp.type.TypeCompositions
import top.mcfpp.type.TypeRelationSnapshot
import top.mcfpp.type.TypeRelations
import top.mcfpp.util.LogProcessor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiteralTypeSyntaxTest {
    @Test
    fun castTypeLeavesBinaryPipeOutsideItsType() {
        val tokens = CommonTokenStream(mcfppLexer(CharStreams.fromString("value as -1 | 2")))
        val parser = mcfppParser(tokens)
        val expression = assertNotNull(parser.expression().commonBinaryOperatorExpression())
        assertEquals(0, parser.numberOfSyntaxErrors)
        assertEquals(Token.EOF, tokens.LA(1))
        assertEquals(mcfppParser.PIPE, expression.op.single().type)
        assertEquals(listOf("valueas-1", "2"), expression.conditionalOrExpression().map { it.text })
    }

    @Test
    fun scalarTypesInVariableParameterReturnAndCompositePositions() = CompilationSession.runIsolated {
        compile(buildString {
            for ((index, literal) in scalars.withIndex()) {
                val type = literal.canonical
                appendLine("func echo$index(input: $type): $type {")
                appendLine("    var local: $type = input")
                appendLine("    var optional: ($type | \"other\")?")
                appendLine("    var items: list<$type>")
                appendLine("    return local")
                appendLine("}")
            }
            appendLine("data Options { var opt: (\"a\" | \"b\")? }")
        })

        val scope = GlobalScope.localNamespaces.getValue("default.test").scope
        val fallback = MCFPPLiteralType(MCFPPBaseType.String, CompilerValue.Text("other"))
        for ((index, literal) in scalars.withIndex()) {
            val function = scope.functions.getValue("echo$index").single()
            val expected = literal.type
            assertEquals(expected, function.normalParams.single().type)
            assertEquals(expected, function.returnType)
            assertEquals(expected, function.scope.getVar("local")?.type)
            val option = assertNotNull(function.scope.getVar("optional"))
            assertTrue(option.nullable)
            assertEquals(TypeCompositions.union(expected, fallback), option.type)
            assertEquals(MCFPPListType(expected), function.scope.getVar("items")?.type)
        }
        val field = assertNotNull(scope.getTemplate("Options")?.scope?.getVar("opt"))
        assertTrue(field.nullable)
        assertEquals(parse("(\"a\" | \"b\")"), field.type)
    }

    @Test
    fun scalarSpellingsRoundTripThroughCanonicalNamesAndTypeIds() = CompilationSession.runIsolated {
        for (literal in scalars) {
            val type = assertIs<MCFPPLiteralType>(parse(literal.source))
            assertEquals(literal.type, type, literal.source)
            assertEquals(literal.type.hashCode(), type.hashCode(), literal.source)
            assertEquals(literal.primitive, type.primitive, literal.source)
            assertEquals(literal.value, type.value, literal.source)
            assertEquals(literal.canonical, type.typeName, literal.source)
            assertEquals(type, parse(type.typeName))
            assertEquals(type, MCFPPType.resolveTypeId(type.typeId))
            assertEquals(type.primitive, TypeCompositions.widen(type))
        }
        val types = scalars.map { it.type }
        val union = assertIs<MCFPPUnionType>(parse(types.joinToString(" | ", "(", ")") { it.typeName }))
        assertEquals(types.toSet(), union.types.toSet())
        assertEquals(union, parse(union.typeName))
        assertEquals(union, MCFPPType.resolveTypeId(union.typeId))
        assertEquals(TypeCompositions.union(parse("1"), parse("2")), parse("(1|2)"))
        assertEquals(0, Project.errorCount)
    }

    @Test
    fun enumMemberTypesResolveBeforeValuesAndPreserveNestedTypeLookup() = CompilationSession.runIsolated {
        compile("""
            namespace fixture.literal
            func forward(mode: Mode.active, qualified: fixture.literal:Mode.active, nested: Outer.Inner): ("ok" | "err") {
                return "ok"
            }
            enum Mode { idle = 7, active = 12 }
            data Outer { data Inner {} }
            data Box<T> { var item: T }
            func boxes(words: Box<("a" | "b")>, number: Box<1>, mode: Box<Mode.active>) {}
            func retain(mode: Mode.active): Mode.active { return mode }
            func main() {
                var current: Mode.active = Mode.active
                var modes: (Mode.idle | Mode.active)
                var returned: Mode.active = retain(Mode.active)
                var memberData: int = current.data
            }
        """)

        val scope = GlobalScope.localNamespaces.getValue("fixture.literal").scope
        val mode = assertNotNull(scope.getEnum("Mode")).getType()
        val active = MCFPPLiteralType(mode, CompilerValue.Text("active"))
        val idle = MCFPPLiteralType(mode, CompilerValue.Text("idle"))
        val forward = scope.functions.getValue("forward").single()
        assertEquals(active, forward.normalParams[0].type)
        assertEquals(active, forward.normalParams[1].type)
        assertEquals(assertNotNull(scope.getTemplate("Outer.Inner")).getType(), forward.normalParams[2].type)
        assertEquals(parse("(\"ok\" | \"err\")"), forward.returnType)
        assertEquals("fixture.literal:Mode.active", active.typeName)
        assertEquals(active, parse(active.typeName))
        assertEquals(active, MCFPPType.resolveTypeId(active.typeId))
        assertNotEquals(active.typeId, parse("\"active\"").typeId)

        val main = scope.functions.getValue("main").single()
        assertEquals(active, main.scope.getVar("current")?.type)
        assertEquals(active, main.scope.getVar("returned")?.type)
        assertEquals(MCFPPBaseType.Int, main.scope.getVar("memberData")?.type)
        assertEquals(TypeCompositions.union(idle, active), main.scope.getVar("modes")?.type)

        val boxes = scope.functions.getValue("boxes").single()
        for ((parameter, expected) in boxes.normalParams.zip(listOf(parse("(\"a\" | \"b\")"), parse("1"), active))) {
            val box = assertIs<CompiledGenericDataTemplate>(assertIs<MCFPPDataTemplateType>(parameter.type).template)
            assertEquals(expected, box.scope.getVar("item")?.type)
        }
        assertLiteralRelations(active, idle)
    }

    @Test
    fun literalRelationsKeepNumericKindsAndValuesDistinct() = CompilationSession.runIsolated {
        val one = assertIs<MCFPPLiteralType>(parse("1"))
        val two = assertIs<MCFPPLiteralType>(parse("2"))
        assertLiteralRelations(one, two)
        for (other in listOf("1b", "1s", "1L", "1.0f", "1.0d").map(::parse)) {
            assertNotEquals(one.typeId, other.typeId)
            assertFalse(TypeRelations.isSubtype(one, other))
            assertFalse(TypeRelations.isSubtype(other, one))
            assertNull(TypeRelations.resolveImplicitConversion(one, other))
        }
    }

    @Test
    fun invalidNumericRangesAndUnknownEnumMembersProduceDiagnostics() = CompilationSession.runIsolated {
        val badLiterals = listOf("999b", "-99999s", "2147483648", "-9223372036854775809L")
        val messages = diagnostics(buildString {
            appendLine("enum Mode { active }")
            appendLine("func missing(mode: Mode.missing) {}")
            for ((index, literal) in badLiterals.withIndex()) {
                appendLine("func range$index(value: $literal) {}")
            }
        })
        assertTrue(Project.errorCount > 0)
        for (literal in badLiterals) {
            assertTrue(messages.any { literal in it && "range" in it.lowercase() }, messages.joinToString("\n"))
        }
        assertTrue(messages.any { "Mode" in it && "missing" in it && "member" in it.lowercase() }, messages.joinToString("\n"))
    }

    private fun assertLiteralRelations(literal: MCFPPLiteralType, other: MCFPPLiteralType) {
        val base = literal.primitive
        val union = TypeCompositions.union(literal, other)
        val nbt = MCFPPNBTType.NBT
        assertEquals(base, TypeCompositions.widen(literal))
        assertEquals(base, TypeCompositions.widen(union))
        assertEquals(base, TypeCompositions.union(literal, base))
        assertEquals(literal, TypeCompositions.intersection(literal, base))
        assertEquals(MCFPPNeverType, TypeCompositions.intersection(literal, other))
        assertNotNull(TypeRelations.resolveImplicitConversion(literal, union))

        val snapshot = TypeRelationSnapshot.capture(listOf(literal, other, base, union, nbt))
        val expected = listOf(literal to true, base to true, union to true, other to false, nbt to base.isSubOf(nbt))
        for ((target, subtype) in expected) {
            assertEquals(subtype, TypeRelations.isSubtype(literal, target), target.typeName)
            assertEquals(subtype, snapshot.isSubtype(literal.typeId, target.typeId), target.typeName)
        }
        assertFalse(TypeRelations.isSubtype(base, literal))
        assertFalse(snapshot.isSubtype(base.typeId, literal.typeId))
    }

    private fun parse(source: String): MCFPPType {
        return assertNotNull(MCFPPType.parseFromString(source, FunctionScope(null)), source)
    }

    private fun compile(source: String) {
        val messages = diagnostics(source)
        assertEquals(0, Project.errorCount, messages.joinToString("\n"))
    }

    private fun diagnostics(source: String): List<String> = LogProcessor.beginDiagnosticCapture().use { capture ->
        MCFPPStringTest.readFromString(source.trimIndent(), version = "26.3")
        capture.seal().diagnostics.map { it.message }
    }

    private data class Scalar(
        val source: String,
        val primitive: MCFPPType,
        val value: CompilerValue,
        val canonical: String = source,
    ) {
        val type get() = MCFPPLiteralType(primitive, value)
    }

    private val scalars = listOf(
        Scalar("\"active\"", MCFPPBaseType.String, CompilerValue.Text("active")),
        Scalar("\"hello\\nworld\\\"\\\\\"", MCFPPBaseType.String, CompilerValue.Text("hello\nworld\"\\")),
        Scalar("true", MCFPPBaseType.Bool, CompilerValue.Bool(true)),
        Scalar("false", MCFPPBaseType.Bool, CompilerValue.Bool(false)),
        Scalar("1b", MCFPPNBTType.Byte, CompilerValue.Integral(1)),
        Scalar("-128b", MCFPPNBTType.Byte, CompilerValue.Integral(-128)),
        Scalar("0B", MCFPPNBTType.Byte, CompilerValue.Integral(0), "0b"),
        Scalar("1s", MCFPPNBTType.Short, CompilerValue.Integral(1)),
        Scalar("-32768s", MCFPPNBTType.Short, CompilerValue.Integral(-32768)),
        Scalar("0S", MCFPPNBTType.Short, CompilerValue.Integral(0), "0s"),
        Scalar("1", MCFPPBaseType.Int, CompilerValue.Integral(1)),
        Scalar("-2147483648", MCFPPBaseType.Int, CompilerValue.Integral(Int.MIN_VALUE.toLong())),
        Scalar("0", MCFPPBaseType.Int, CompilerValue.Integral(0)),
        Scalar("1L", MCFPPNBTType.Long, CompilerValue.Integral(1)),
        Scalar("-9223372036854775808L", MCFPPNBTType.Long, CompilerValue.Integral(Long.MIN_VALUE)),
        Scalar("0l", MCFPPNBTType.Long, CompilerValue.Integral(0), "0L"),
        Scalar("1.5f", MCFPPBaseType.Float, CompilerValue.FloatBits(1.5f.toRawBits())),
        Scalar("-1.5f", MCFPPBaseType.Float, CompilerValue.FloatBits((-1.5f).toRawBits())),
        Scalar("0.0F", MCFPPBaseType.Float, CompilerValue.FloatBits(0f.toRawBits()), "0.0f"),
        Scalar("1.5", MCFPPNBTType.Double, CompilerValue.DoubleBits(1.5.toRawBits()), "1.5d"),
        Scalar("-1.5", MCFPPNBTType.Double, CompilerValue.DoubleBits((-1.5).toRawBits()), "-1.5d"),
        Scalar("0.0d", MCFPPNBTType.Double, CompilerValue.DoubleBits(0.0.toRawBits())),
    )
}
