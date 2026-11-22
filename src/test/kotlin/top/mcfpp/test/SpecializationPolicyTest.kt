package top.mcfpp.test

import top.mcfpp.Project
import top.mcfpp.core.lang.MCFPPTypeVar
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.GenericFunction
import top.mcfpp.model.function.SpecializationPolicy
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.type.MCFPPBaseType
import kotlin.test.Test
import kotlin.test.*

class SpecializationPolicyTest {

    @Test fun compilerTypePayloadsCannotBecomeDynamicErasedValues() {
        for (type in listOf("object", "any")) {
            MCFPPStringTest.readFromString("func main(){ external payload: $type = int; }", version = "26.3")
            assertTrue(Project.errorCount > 0, type)
            assertTrue(function("main").commands.analyzeAll().none { it.contains("minecraft:from_int") })
        }
    }

    @Test fun missingReturnPathsAreRejectedWhileAContinuationReturnIsAccepted() {
        MCFPPStringTest.readFromString("""
            func choose(flag: bool): int {
                if(flag){ return 1; }
            }
        """.trimIndent(), version = "26.3")
        assertTrue(Project.errorCount > 0)
        MCFPPStringTest.readFromString("""
            func choose(flag: bool): int {
                if(flag){ return 1; }
                return 2
            }
            func main(){ external first = choose(true); external second = choose(false); }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val machine = executeMain()
        assertEquals(1, machine.read(function("main").scope.getVar("first") as top.mcfpp.core.lang.MCInt))
        assertEquals(2, machine.read(function("main").scope.getVar("second") as top.mcfpp.core.lang.MCInt))
    }
    private fun function(name: String) = GlobalScope.localNamespaces["default.test"]!!.scope.functions.getValue(name).single()
    private fun executeMain(): top.mcfpp.test.util.ScoreCommandExecutor {
        val declarations = GlobalScope.localNamespaces["default.test"]!!.scope.functions.values.flatten()
        val functions = declarations.flatMap { listOf(it) + it.compiledFunctions.values }.associate { it.namespaceID.toString() to it.commands.analyzeAll() }
        return top.mcfpp.test.util.ScoreCommandExecutor(function("main").commands.analyzeAll(), functions).also { assertEquals(0, it.stackDepth) }
    }

    @Test fun ordinaryConstantCallsKeepOneSemanticBodyAndRuntimeResults() {
        MCFPPStringTest.readFromString("""
            func increment(value: int): int { return value + 1; }
            func main(){
                external first = increment(1)
                external second = increment(2)
                external third = increment(3)
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val increment = function("increment")
        assertTrue(increment.compiledFunctions.isEmpty())
        val main = function("main")
        assertEquals(3, main.typedIR!!.blocks.flatMap { it.instructions }.filterIsInstance<top.mcfpp.analysis.Instruction.Call>().size)
        assertNull(top.mcfpp.analysis.StorageAccess.snapshot(assertNotNull(main.scope.getVar("first"))))
        val machine = executeMain()
        for ((name, value) in listOf("first" to 2, "second" to 3, "third" to 4))
            assertEquals(value, machine.read(function("main").scope.getVar(name) as top.mcfpp.core.lang.MCInt))
    }

    @Test fun genericCacheIgnoresOrdinaryConstantValuesButKeepsGenericValues() {
        MCFPPStringTest.readFromString("""
            func add<offset: int>(value: int): int { return offset + value; }
            func main(){
                external first = add<10>(1)
                external second = add<10>(2)
                external third = add<20>(1)
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val generic = function("add") as GenericFunction
        assertEquals(2, generic.compiledFunctions.size)
        generic.compiledFunctions.values.forEach { compiled ->
            assertNotNull(compiled.typedIR)
            assertEquals(listOf(MCFPPBaseType.Int), compiled.normalParams.map { it.type })
            assertNull(top.mcfpp.analysis.StorageAccess.snapshot(assertNotNull(compiled.scope.getVar("value"))))
        }
        val machine = executeMain()
        for ((name, value) in listOf("first" to 11, "second" to 12, "third" to 21))
            assertEquals(value, machine.read(function("main").scope.getVar(name) as top.mcfpp.core.lang.MCInt))
    }

    @Test fun genericTypeBindingsApplyBeforeNormalParameterAndReturnConstruction() {
        MCFPPStringTest.readFromString("""
            func identity<T>(value: T): T { return value; }
            func main(){
                var first = identity<int>(1)
                var second = identity<int>(2)
                var third = identity<float>(3.0)
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val generic = function("identity") as GenericFunction
        assertEquals(2, generic.compiledFunctions.size)
        assertEquals(setOf(MCFPPBaseType.Int, MCFPPBaseType.Float), generic.compiledFunctions.values.map { it.returnType }.toSet())
        val parameterIds = generic.compiledFunctions.values.map { compiled ->
            val ir = assertNotNull(compiled.typedIR)
            val parameter = ir.declarations.getValue(ir.parameters.single())
            assertEquals(compiled.returnType.typeId, parameter.declaredType)
            parameter.id
        }
        assertEquals(2, parameterIds.distinct().size)
        assertEquals(MCFPPBaseType.Int, function("main").scope.getVar("first")!!.type)
        assertEquals(MCFPPBaseType.Float, function("main").scope.getVar("third")!!.type)
    }

    @Test fun requiredValuesRemainInKeysWhileOrdinaryValuesDoNot() {
        val declaration = Function("specialize", context = null)
        val first = SpecializationPolicy.key(declaration, listOf(top.mcfpp.core.lang.MCInt(10), top.mcfpp.core.lang.MCInt(1)), listOf(true, false))
        val second = SpecializationPolicy.key(declaration, listOf(top.mcfpp.core.lang.MCInt(10), top.mcfpp.core.lang.MCInt(2)), listOf(true, false))
        val third = SpecializationPolicy.key(declaration, listOf(top.mcfpp.core.lang.MCInt(20), top.mcfpp.core.lang.MCInt(1)), listOf(true, false))
        assertEquals(first, second)
        assertNotEquals(first, third)
        assertFalse(SpecializationPolicy.requiresParameter(MCFPPBaseType.Int, top.mcfpp.core.lang.MCInt(1)))
        assertTrue(SpecializationPolicy.requiresParameter(top.mcfpp.type.MCFPPConcreteType.Type, MCFPPTypeVar(MCFPPBaseType.Int)))
    }

    @Test fun nestedCallsDoNotOverwriteAnUnconsumedIntegerReturn() {
        MCFPPStringTest.readFromString("""
            func increment(value: int): int { return value + 1; }
            func add(left: int, right: int): int { return left + right; }
            func main(){
                external expression = increment(1) + increment(2)
                external arguments = add(increment(3), increment(4))
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val machine = executeMain()
        assertEquals(5, machine.read(function("main").scope.getVar("expression") as top.mcfpp.core.lang.MCInt))
        assertEquals(9, machine.read(function("main").scope.getVar("arguments") as top.mcfpp.core.lang.MCInt))
        assertTrue(function("increment").compiledFunctions.isEmpty())
        assertTrue(function("add").compiledFunctions.isEmpty())
    }

    @Test fun booleanCallResultsAreCapturedBeforeTheNextCall() {
        MCFPPStringTest.readFromString("""
            func identity(value: bool): bool { return value; }
            func main(){ external different = identity(true) != identity(false); }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val machine = executeMain()
        assertEquals(1, machine.read(function("main").scope.getVar("different") as top.mcfpp.core.lang.bool.ScoreBool))
        assertTrue(function("identity").compiledFunctions.isEmpty())
    }

    @Test fun runtimeBranchesDoNotTurnTheLastCompiledReturnIntoAConstant() {
        MCFPPStringTest.readFromString("""
            func choose(flag: bool): int {
                if(flag){ return 1; } else { return 2; }
            }
            func main(){ external first = choose(true); external second = choose(false); }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        assertNull(top.mcfpp.analysis.StorageAccess.snapshot(function("choose").returnVar))
        assertNull(top.mcfpp.analysis.StorageAccess.snapshot(assertNotNull(function("main").scope.getVar("first"))))
        val machine = executeMain()
        assertEquals(1, machine.read(function("main").scope.getVar("first") as top.mcfpp.core.lang.MCInt))
        assertEquals(2, machine.read(function("main").scope.getVar("second") as top.mcfpp.core.lang.MCInt))
    }
}
