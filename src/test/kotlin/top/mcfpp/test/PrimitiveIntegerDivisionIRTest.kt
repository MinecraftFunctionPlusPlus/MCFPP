package top.mcfpp.test

import top.mcfpp.Project
import top.mcfpp.core.lang.MCInt
import top.mcfpp.io.FunctionInventory
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.ScoreCommandExecutor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PrimitiveIntegerDivisionIRTest {
    @Test
    fun dynamicIntegerQuotientUsesTypedIRAndPreservesScoreboardDivision() {
        MCFPPStringTest.readFromString("""
            func quotient(a: int, b: int): int { return a / b; }
            func main() { external result = quotient(-7, 3); }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)

        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        val quotient = functions.getValue("quotient").single()
        assertTrue(quotient.backendValid == true && quotient.typedIR != null,
            "Dynamic integer division must lower through TypedIR")

        val main = functions.getValue("main").single()
        val machine = ScoreCommandExecutor(main.commands.analyzeAll(), FunctionInventory.all().associate {
            it.namespaceID.toString() to it.commands.analyzeAll()
        })
        assertEquals(-3, machine.read(main.scope.getVar("result") as MCInt))
    }
}
