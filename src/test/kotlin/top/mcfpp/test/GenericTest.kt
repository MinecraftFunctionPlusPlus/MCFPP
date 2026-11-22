package top.mcfpp.test

import top.mcfpp.Project
import top.mcfpp.analysis.Instruction
import top.mcfpp.core.lang.MCInt
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.executePublishedFunctions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class GenericTest {

    @Test fun typedCallsShareSpecializationsForTheSameReadonlyValue() {
        MCFPPStringTest.readFromString("""
            func add<step: int>(input: int): int { return input + step; }
            func main() {
                external input = 9;
                external first = add<2>(input);
                external again = add<2>(5);
                external different = add<4>(input);
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        val specializations = functions.getValue("add").single().compiledFunctions.values
        assertEquals(2, specializations.size)
        specializations.forEach { assertNotNull(it.typedIR) }
        val main = functions.getValue("main").single()
        val calls = assertNotNull(main.typedIR).blocks.flatMap { it.instructions }.filterIsInstance<Instruction.Call>()
        assertEquals(3, calls.size)
        assertEquals(specializations.map { it.declarationId }.toSet(), calls.map { it.declaration }.toSet())
        val machine = executePublishedFunctions(main)
        for ((name, expected) in mapOf("first" to 11, "again" to 7, "different" to 13))
            assertEquals(expected, machine.read(main.scope.getVar(name) as MCInt), name)
    }

    @Test
    fun genericFunctionTest(){
        val test =
            """
                func test<i: int>(p: int){
                     print(i)
                     print(p)
                }

                func main(){
                    external qwq: int
                    test<2>(qwq)
                }
            """.trimIndent()
        MCFPPStringTest.readFromString(test)
    }

    @Test
    fun typeFieldTest(){
        val test =
            """
                func main(){
                    test<int>()
                }
                
                func test<T>(){
                    var i: T = 5
                    print(i)
                }
            """.trimIndent()
        MCFPPStringTest.readFromString(test, arrayOf("debug"))
    }
}
