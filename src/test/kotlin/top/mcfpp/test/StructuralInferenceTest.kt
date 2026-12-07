package top.mcfpp.test

import top.mcfpp.Project
import top.mcfpp.core.lang.MCInt
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.executePublishedFunctions
import kotlin.test.Test
import kotlin.test.assertEquals

class StructuralInferenceTest {
    @Test
    fun infersGenericArgumentsFromNamedAndNestedObjectsAndExpectedResults() {
        MCFPPStringTest.readFromString("""
            data Packet { var value: int; var enabled: bool }
            func unwrap<T>(packet: { value: T }): T { return packet.value }
            func firstOf<T>(packet: { nested: { values: list<T> } }): T { return packet.nested.values[0] }
            func supply<T>(): { nested: { value: T } } { return { nested: { value: 5 } } }
            func main() {
                var packet: Packet = { value: 7, enabled: true }
                var input: { nested: { values: list<int> }, enabled: bool } = { nested: { values: [11] }, enabled: true }
                var output: { nested: { value: int } } = supply()
                external result = unwrap(packet) + firstOf(input) + output.nested.value
            }
        """.trimIndent(), arrayOf("-ignoreStdLib"), version = "26.3")
        assertEquals(0, Project.errorCount)
        val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
        assertEquals(23, executePublishedFunctions(main).read(main.scope.getVar("result") as MCInt))
    }
}
