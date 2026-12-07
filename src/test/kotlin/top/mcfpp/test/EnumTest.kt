package top.mcfpp.test

import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.Project
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.core.lang.obj.EnumVar
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.model.Member
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.nbt.tags.primitive.IntTag
import top.mcfpp.test.util.ScoreCommandExecutor
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPEnumType
import kotlin.test.*
import kotlin.test.Test

class EnumTest {
    @Test
    fun enumMembersCanBeSeparatedByNewlines() {
        MCFPPStringTest.readFromString("""
            enum Choice {
                First = 3
                Second
                Third = [1, 2]
            }
            func main() {}
        """.trimIndent())
        assertEquals(0, Project.errorCount)
        val type = assertIs<MCFPPEnumType>(GlobalScope.getEnum(null, "Choice")?.getType())
        assertEquals(listOf("First", "Second", "Third"), type.enum.members.keys.toList())
        assertEquals(IntTag(3), type.enum.members.getValue("First").data)
        assertEquals(StringTag("Second"), type.enum.members.getValue("Second").data)
    }

    @Test
    fun declareTest(){
        val test =
            """
                enum Test{
                    A=1,B=5,C,D
                } 
                
                func main(){
                    var qwq: Test = A
                    print(qwq)
                }
            """.trimIndent()
        MCFPPStringTest.readFromString(test)
        assertEquals(0, Project.errorCount)
        val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
        val selected = assertIs<EnumVar>(main.scope.getVar("qwq"))
        assertEquals(StringTag("C"), selected.enum.members.getValue("C").data)
        assertEquals(StringTag("D"), selected.enum.members.getValue("D").data)
        assertEquals(CompilerValue.Typed(selected.type.typeId, CompilerValue.Record(mapOf(
            "ordinal" to CompilerValue.Integral(0), "data" to CompilerValue.Nbt("1")
        ))), StorageAccess.snapshot(selected))
    }

    @Test
    fun enumSnapshotsKeepOrdinalIdentifierDataAndIndependentCopies() {
        MCFPPStringTest.readFromString("enum Choice { first=3, second=7 }\nfunc main(){}")
        assertEquals(0, Project.errorCount)
        val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
        Function.currFunction = main
        main.commands.clear()
        Function.addCommand("data modify storage mcfpp:system stack_frame prepend value {}")
        val type = assertIs<MCFPPEnumType>(GlobalScope.getEnum(null, "Choice")?.getType())
        val selected = EnumVar(type.enum, type.enum.members.getValue("second"))
        val expected = CompilerValue.Typed(type.typeId, CompilerValue.Record(mapOf(
            "ordinal" to CompilerValue.Integral(1), "data" to CompilerValue.Nbt("7"))))
        assertEquals(expected, StorageAccess.snapshot(selected))
        assertEquals(CompilerValue.Typed(MCFPPBaseType.Int.typeId, CompilerValue.Integral(1)), StorageAccess.snapshot(selected.asIntVar()))
        assertEquals(CompilerValue.Typed(MCFPPBaseType.String.typeId, CompilerValue.Text("second")),
            StorageAccess.snapshot(assertNotNull(selected.getMemberVar("identifier", Member.AccessModifier.PUBLIC).candidate)))
        assertEquals(IntTag(7), StorageAccess.constantEncoding(selected.asNBTVar()))
        val copy = EnumVar(type.enum, "copy")
        StorageAccess.declare(copy, top.mcfpp.analysis.Symbol(top.mcfpp.analysis.SymbolId.fresh(), "copy", type.typeId, mutable = true))
        StorageAccess.write(copy, selected)
        assertNotEquals(StorageAccess.ensure(selected).place, StorageAccess.ensure(copy).place)
        StorageAccess.write(copy, EnumVar(type.enum, type.enum.members.getValue("first")))
        assertEquals(expected, StorageAccess.snapshot(selected))
        assertEquals(IntTag(3), StorageAccess.constantEncoding(copy.asNBTVar()))

        assertEquals(0, Project.errorCount)
    }

    @Test
    fun runtimeMembersAndComparisonsSurviveCopiesAndCalls() {
        MCFPPStringTest.readFromString("""
            enum Choice { zebra, apple, middle=6, last=7 }
            func pick(): Choice { return last }
            func echo(choice: Choice): Choice { return choice }
            func main(){
                external selected: Choice = pick()
                var copy = selected
                selected = middle
                external ordinal = copy.value
                external label = copy.identifier
                external payload = copy.data
                external different = selected != copy
                external same = copy == last
                var choices: list<Choice> = [middle, echo(last)]
                external stored = choices[1].value
                /data modify storage fixture:enum label set from storage mcfpp:system stack_frame[0].label
                /data modify storage fixture:enum payload set from storage mcfpp:system stack_frame[0].payload
            }
        """.trimIndent(), version = "1.21.8")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        val main = functions.getValue("main").single()
        val machine = ScoreCommandExecutor(main.commands.analyzeAll(), functions.values.flatten().associate {
            it.namespaceID.toString() to it.commands.analyzeAll()
        })
        assertEquals(3, machine.read(assertIs<MCInt>(main.scope.getVar("ordinal"))))
        assertEquals(3, machine.read(assertIs<MCInt>(main.scope.getVar("stored"))))
        assertEquals(StringTag("last"), machine.readNbt("fixture:enum", "label"))
        assertEquals(IntTag(7), machine.readNbt("fixture:enum", "payload"))
        assertEquals(1, machine.read(assertIs<ScoreBool>(main.scope.getVar("different"))))
        assertEquals(1, machine.read(assertIs<ScoreBool>(main.scope.getVar("same"))))
    }

    @Test
    fun duplicateMemberPreservesFirstDeclaration() {
        MCFPPStringTest.readFromString("enum Choice { first=1, first=2, last }\nfunc main(){}")
        assertEquals(1, Project.errorCount)
        val members = assertNotNull(GlobalScope.getEnum(null, "Choice")).members
        assertEquals(IntTag(1), members.getValue("first").data)
        assertEquals(1, members.getValue("last").value)
    }

    @Test
    fun duplicateBindingsRespectNumericValuesCompoundKeysAndListOrder() {
        val diagnostics = top.mcfpp.util.LogProcessor.beginDiagnosticCapture().use { capture ->
            MCFPPStringTest.readFromString("""
                enum Choice {
                    defaultName, explicitName="defaultName",
                    byteOne=1b, doubleOne=1.0d,
                    first={x:[1b,2b],y:"x"}, same={y:"x",x:[1L,2L]}, reversed={x:[2,1],y:"x"},
                    large=9007199254740993L, rounded=9007199254740992.0d
                }
                func main(){}
            """.trimIndent())
            capture.seal().diagnostics.map { it.message }
        }
        assertEquals(3, Project.errorCount, diagnostics.joinToString("\n"))
        for ((first, second) in listOf("defaultName" to "explicitName", "byteOne" to "doubleOne", "first" to "same"))
            assertTrue(diagnostics.any { "Choice.$first'" in it && "Choice.$second'" in it })
        assertEquals(setOf("defaultName", "byteOne", "first", "reversed", "large", "rounded"),
            assertNotNull(GlobalScope.getEnum(null, "Choice")).members.keys)
    }

    @Test
    fun memberPropertiesRejectAssignment() {
        MCFPPStringTest.readFromString("""
            enum Mode { low, high }
            func main(){
                external mode: Mode = low
                mode.value = 1
                mode.identifier = "high"
                mode.data = 1b
            }
        """.trimIndent())
        assertEquals(3, Project.errorCount)
    }

    @Test
    fun rejectComparisonAcrossEnums() {
        MCFPPStringTest.readFromString("""
            enum First { A }
            enum Second { A }
            func main(){ var invalid = First.A == Second.A }
        """.trimIndent())
        assertTrue(Project.errorCount > 0)
    }
}
