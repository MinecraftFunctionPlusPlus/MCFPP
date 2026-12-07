package top.mcfpp.test

import top.mcfpp.Project
import top.mcfpp.analysis.Instruction
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.executePublishedFunctions
import top.mcfpp.type.MCFPPBaseType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class GenericTest {

    @Test fun expectedResultsCompleteMissingTypeArguments() {
        MCFPPStringTest.readFromString("""
            func source<T>(): T { return 7; }
            func identity<T>(input: T): T { return input; }
            func seeded<T, number: int = 13>(): T { return number; }
            func empty<T>(): list<T> { var items: list<T> = []; return items; }
            func consume(value: int): int { return value; }
            func relay(): int { return source(); }
            func main() {
                external first: int = source();
                external second: int = 0;
                second = source();
                external third = consume(source());
                external fourth = relay();
                external fifth: int = identity(5);
                external sixth = source<int>();
                external seventh: int = seeded();
                var nested: list<int> = empty();
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        assertEquals(1, functions.getValue("source").single().compiledFunctions.size)
        assertEquals(1, functions.getValue("empty").single().compiledFunctions.size)
        assertNotNull(functions.getValue("relay").single().typedIR)
        val main = functions.getValue("main").single()
        assertNotNull(main.typedIR)
        val machine = executePublishedFunctions(main)
        for (name in listOf("first", "second", "third", "fourth", "sixth"))
            assertEquals(7, machine.read(main.scope.getVar(name) as MCInt), name)
        assertEquals(5, machine.read(main.scope.getVar("fifth") as MCInt))
        assertEquals(13, machine.read(main.scope.getVar("seventh") as MCInt))
    }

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

    @Test fun explicitTypeArgumentsBindRuntimeSignaturesAndLocalsInTypedIR() {
        MCFPPStringTest.readFromString("""
            func identity<T>(value: T): T {
                var copied: T = value;
                return copied;
            }
            func forward<T>(value: T): T { return identity<T>(value); }
            func main() {
                external input = 9;
                external result = forward<int>(input);
                external flag = identity<bool>(true);
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        val declarations = functions.getValue("identity").single().compiledFunctions.values
        assertEquals(setOf(MCFPPBaseType.Int, MCFPPBaseType.Bool), declarations.map { it.returnType }.toSet())
        for (declaration in declarations) {
            assertEquals(declaration.returnType, declaration.normalParams.single().type)
            assertNotNull(declaration.typedIR)
        }
        assertNotNull(functions.getValue("forward").single().compiledFunctions.values.single().typedIR)
        val main = functions.getValue("main").single()
        assertNotNull(main.typedIR)
        val machine = executePublishedFunctions(main)
        assertEquals(9, machine.read(main.scope.getVar("result") as MCInt))
        assertEquals(1, machine.read(main.scope.getVar("flag") as ScoreBool))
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
