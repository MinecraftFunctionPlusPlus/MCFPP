package top.mcfpp.test

import top.mcfpp.compiletime.JavaScriptInterpreter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class JavaScriptInterpreterTest {
    @Test
    fun missingOptionalEngineReportsItsRequirement() {
        val error = assertFailsWith<IllegalStateException> {
            JavaScriptInterpreter.eval("print(\"hello world\")")
        }
        assertEquals("JavaScript evaluation requires an installed Nashorn script engine", error.message)
    }
}

