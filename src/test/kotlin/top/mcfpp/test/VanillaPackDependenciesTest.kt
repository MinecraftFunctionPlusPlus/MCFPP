package top.mcfpp.test

import com.alibaba.fastjson2.JSON
import top.mcfpp.Project
import top.mcfpp.api.resources.VanillaPacks
import top.mcfpp.cli.ProjectCli
import top.mcfpp.project.ProjectTemplates
import top.mcfpp.test.util.DatapackSandbox263
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*
import kotlin.test.Test

class VanillaPackDependenciesTest {
    @Test fun buildsLegacyOverlaysAndRefreshesTheCachedBuild() = project("1.21.8") { root, config ->
        val declarations = """
            [[packs]]
            id = "vendor"
            kind = "datapack"
            path = "vendor"

            [[packs]]
            id = "visuals"
            kind = "resourcepack"
            path = "visuals.zip"

            [[packs]]
            id = "external"
            kind = "datapack"
            path = "external"
            bundle = false
        """.trimIndent()
        Files.writeString(root.resolve("mcfpp.toml"), config + declarations)
        put(root, "vendor/pack.mcmeta", """{"pack":{"pack_format":81},"overlays":{"entries":[{"directory":"older","formats":71},{"directory":"current","formats":81}]}}""")
        put(root, "vendor/data/vendor/function/paint.mcfunction", "say base\n")
        put(root, "vendor/current/data/vendor/function/paint.mcfunction", "say selected\n")
        put(root, "vendor/older/data/vendor/function/inactive.mcfunction", "say inactive\n")
        put(root, "vendor/data/vendor/function/boot.mcfunction", "function demo:on_use\n")
        put(root, "vendor/data/minecraft/tags/function/load.json", """{"values":["vendor:boot"]}""")
        put(root, "external/pack.mcmeta", """{"pack":{"pack_format":81}}""")
        put(root, "external/data/ext/function/setup.mcfunction", "say external\n")
        put(root, "src/main/mcfpp/main.mcfpp", """
            func use(@Resource("function") id: string) {}
            @Run
            func main() {
                use("ext:setup")
                /function vendor:paint
            }
        """.trimIndent())
        fun visuals(model: String, unsafe: Boolean = false) = zip(root.resolve("visuals.zip"), buildMap {
            put("pack.mcmeta", """{"pack":{"pack_format":64}}""")
            put("assets/art/models/item/example.json", model)
            if (unsafe) put("../outside", "bad")
        })
        visuals("{}")
        val datapack = root.resolve("build/demo")
        val assets = root.resolve("build/demo-resources")
        val resource = assets.resolve("mcfpp_dep_visuals/assets/art/models/item/example.json")
        val first = build(root)
        assertEquals(0, first.first, first.second)
        assertFalse(first.second.contains("Unknown function resource"), first.second)
        assertEquals(81, overlay(datapack).getIntValue("formats"))
        assertEquals(64, overlay(assets).getIntValue("formats"))
        assertEquals("say selected\n", Files.readString(datapack.resolve("mcfpp_dep_vendor/data/vendor/function/paint.mcfunction")))
        assertFalse(Files.exists(datapack.resolve("mcfpp_dep_vendor/data/vendor/function/inactive.mcfunction")))
        assertFalse(Files.exists(datapack.resolve("mcfpp_dep_external")))
        assertTrue(Files.isRegularFile(datapack.resolve("data/demo/function/on_use.mcfunction")))
        val load = JSON.parseObject(Files.readString(datapack.resolve("data/minecraft/tags/function/load.json"))).getJSONArray("values")
        assertTrue(load.indexOf("demo:load") in 0 until load.indexOf("vendor:boot"), load.toString())
        assertContains(build(root).second, "Build is up-to-date")

        val updated = """{"parent":"minecraft:item/generated"}"""
        visuals(updated)
        val fresh = build(root)
        assertEquals(0, fresh.first, fresh.second)
        assertEquals(updated, Files.readString(resource))
        visuals("{}", unsafe = true)
        val unsafe = build(root)
        assertNotEquals(0, unsafe.first)
        assertContains(unsafe.second, "Invalid ZIP entry")
        assertEquals(updated, Files.readString(resource))
        visuals(updated)
        put(root, "src/main/resources/data/vendor/function/paint.mcfunction", "say conflict\n")
        val conflict = build(root)
        assertNotEquals(0, conflict.first)
        assertContains(conflict.second, "pack 'vendor'")
        assertEquals("say selected\n", Files.readString(datapack.resolve("mcfpp_dep_vendor/data/vendor/function/paint.mcfunction")))
        Files.writeString(root.resolve("mcfpp.toml"), "resourceOverrides = [\"vendor/function/paint.mcfunction\"]\n" + config + declarations)
        val override = build(root)
        assertEquals(0, override.first, override.second)
        assertEquals("say conflict\n", Files.readString(datapack.resolve("data/vendor/function/paint.mcfunction")))
        assertFalse(Files.exists(datapack.resolve("mcfpp_dep_vendor/data/vendor/function/paint.mcfunction")))
        Files.writeString(root.resolve("mcfpp.toml"), config + declarations.replaceAfter("path = \"vendor\"", ""))
        put(root, "src/main/mcfpp/main.mcfpp", "@Run\nfunc main() {}\n")
        Files.delete(root.resolve("src/main/resources/data/vendor/function/paint.mcfunction"))
        val removed = build(root)
        assertEquals(0, removed.first, removed.second)
        assertFalse(Files.exists(assets))
    }

    @Test fun modernOverlayLoadsThroughTheSandboxCopy() = project("26.3") { root, config ->
        Files.writeString(root.resolve("mcfpp.toml"), config + """
            [[packs]]
            id = "extra"
            kind = "datapack"
            path = "extra.zip"
        """.trimIndent())
        fun pack(format: Int) = zip(root.resolve("extra.zip"), mapOf(
            "pack.mcmeta" to """{"pack":{"min_format":[$format,0],"max_format":[$format,0]}}""",
            "data/vendor/function/boot.mcfunction" to "scoreboard objectives add foreign dummy\n",
            "data/vendor/function/call.mcfunction" to "scoreboard players set #loaded foreign 42\n",
            "data/minecraft/tags/function/load.json" to """{"values":["vendor:boot"]}""",
        ))
        put(root, "src/main/mcfpp/main.mcfpp", "@Run\nfunc main() {\n    /function vendor:call\n}\n")
        pack(121)
        val first = build(root)
        assertEquals(0, first.first, first.second)
        val output = root.resolve("build/demo")
        assertEquals(listOf(121, 0), overlay(output).getJSONArray("min_format").toList())
        assertEquals(listOf(121, 0), overlay(output).getJSONArray("max_format").toList())
        VanillaPacks.flatCopy(output, VanillaPacks.Kind.DATAPACK, "26.3").use { flat ->
            assertTrue(Files.isRegularFile(flat.path().resolve("data/vendor/function/call.mcfunction")))
            DatapackSandbox263.snapshot(root, flat.path(), listOf("function demo:main", "scoreboard players get #loaded foreign"), load = true)
        }
        put(root, "src/main/mcfpp/main.mcfpp", "@Run\nfunc main() {\n    /function vendor:missing\n}\n")
        val missing = build(root)
        assertNotEquals(0, missing.first)
        assertContains(missing.second, "missing function vendor:missing")
        pack(107)
        val incompatible = build(root)
        assertNotEquals(0, incompatible.first)
        assertContains(incompatible.second, "does not support datapack format 121.0")
        assertTrue(Files.isRegularFile(output.resolve("mcfpp_dep_extra/data/vendor/function/call.mcfunction")))
    }

    private fun overlay(pack: Path) = JSON.parseObject(Files.readString(pack.resolve("pack.mcmeta")))
        .getJSONObject("overlays").getJSONArray("entries").getJSONObject(0)

    private fun build(root: Path): Pair<Int, String> {
        val log = StringWriter()
        val writer = PrintWriter(log, true)
        val code = ProjectCli.run(arrayOf("build", "--offline", "--reuse-build", "-level=WARN"), writer, writer, root)
        return code to log.toString()
    }

    private fun project(version: String, run: (Path, String) -> Unit) {
        val previous = Project.config
        val root = Files.createTempDirectory("mcfpp-pack-deps-")
        try {
            ProjectTemplates.create(root, false)
            run(root, """
                schema = 1
                name = "demo"
                namespace = "demo"
                version = "$version"
                noMcLib = true
                [entrypoints]
                "demo:on_use" = "demo:main"
            """.trimIndent() + "\n\n")
        } finally {
            Project.config = previous
            root.toFile().deleteRecursively()
        }
    }

    private fun put(root: Path, relative: String, text: String) {
        val file = root.resolve(relative)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
    }

    private fun zip(file: Path, entries: Map<String, String>) {
        ZipOutputStream(Files.newOutputStream(file)).use { zip ->
            for ((path, text) in entries) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.encodeToByteArray())
                zip.closeEntry()
            }
        }
    }
}
