package top.mcfpp.test

import kotlin.test.Test
import kotlin.test.assertEquals
import top.mcfpp.optimization.DeadReferenceDescriptors
import top.mcfpp.optimization.MinecraftLowering

class DeadReferenceDescriptorsTest {
    private val write = "data modify storage mcfpp:system stack_frame[0].reference set value " +
        "{kind:\"nbt_storage\",storage:\"out:values\",path:\"key\"}"

    @Test fun removesAnUnusedLiteralFromACompilerManagedLocal() {
        assertEquals(listOf("function out:body"), optimize("data get storage out:values key"))
        assertEquals(listOf("function out:body"), optimize("data modify storage mcfpp:system stack_frame[0].\$ir set value {}"))
    }

    @Test fun retainsTheDescriptorWhenCodeCanObserveIt() {
        for (read in listOf(
            "data get storage mcfpp:system",
            "data get storage mcfpp:system stack_frame[0]",
            """tellraw @a {"nbt":"stack_frame[1].\"reference\".path","storage":"mcfpp:system"}""",
            """tellraw @a [{"nbt":"stack_frame[1].reference.path","storage":"mcfpp:\u0073ystem"}]""",
            """tellraw @a {"nbt":"message","storage":"out:values","interpret":true}""",
            "function out:unlinked",
            "function mcfpp:dynamic/macro_0 with storage out:arguments",
        )) {
            assertEquals(listOf(write, "function out:body"), optimize(read), read)
        }
    }

    private fun optimize(body: String): List<String> {
        val input = mapOf("out:main" to listOf(write, "function out:body"), "out:body" to listOf(body))
            .mapValues { (_, lines) -> lines.map(MinecraftLowering::lower) }
        val macros = mapOf("macro_0" to "\$data get storage \$(storage) \$(path)")
        return DeadReferenceDescriptors.run(input, macros, mapOf("out:main" to setOf(0)))
            .getValue("out:main").map { it.render() }
    }
}
