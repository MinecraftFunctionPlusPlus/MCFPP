package top.mcfpp.test

import org.junit.jupiter.api.io.TempDir
import top.mcfpp.Project
import top.mcfpp.api.resources.PackResources
import top.mcfpp.lib.NamespaceID
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.util.StringHelper.splitNamespaceID
import top.mcfpp.util.StringHelper.toSnakeCase
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class StringTest {
    @Test fun distinguishesSourceNamesAndMinecraftPaths() {
        assertEquals("a" to "b", "a:b".splitNamespaceID())
        assertEquals(null to "b", "b".splitNamespaceID())
        assertEquals("example:sub/path", NamespaceID.parse("example:sub/path").toString())
        assertEquals("minecraft:sub/path", NamespaceID.parse("sub/path").toString())
        assertEquals("foo_bar", "fooBar".toSnakeCase())
        assertNotEquals("u7532".toSnakeCase(), "甲".toSnakeCase())
        assertEquals("-u20000-", "𠀀".toSnakeCase())
    }

    @Test fun unicodeFunctionIsPublishedAtItsCallTarget(@TempDir output: Path) {
        MCFPPStringTest.readFromString("""
            namespace 测试
            func café甲２() {
                /say unicode
            }
        """.trimIndent(), version = "26.3", targetPath = output.toString())
        assertEquals(0, Project.errorCount)
        val function = GlobalScope.localNamespaces.getValue("测试").scope.functions.getValue("café甲２").single()
        val id = function.namespaceID
        assertTrue(PackResources.validId(id.toString()), id.toString())
        val file = output.resolve(Project.config.name).resolve("data").resolve(id.namespace)
            .resolve("function").resolve("${id.identifier}.mcfunction")
        assertTrue(Files.readString(file).contains("say unicode"))
    }
}
