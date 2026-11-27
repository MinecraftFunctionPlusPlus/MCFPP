package top.mcfpp.test

import top.mcfpp.CompilerFlags
import top.mcfpp.UuidOriginMode
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.parseCompilerArgs
import top.mcfpp.readProjectConfig
import top.mcfpp.cli.ProjectCli
import top.mcfpp.project.*
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.test.*
import kotlin.test.Test

class CompilationCacheTest {
    @Test fun stackLeakCheckPrecedenceAndCacheIdentity() = project { project, _ ->
        val original = Files.readString(project.file)
        fun read(vararg cli: String) = CompilationSession.runIsolated {
            val options = parseCompilerArgs(arrayOf(project.file.toString(), *cli))
            assertTrue(options.parseResult.errors().isEmpty())
            readProjectConfig(options).behavior.stackLeakCheck
        }
        assertFalse(read())
        Files.writeString(project.file, "$original\n[behavior]\nstackLeakCheck = true\n")
        assertTrue(read())
        assertFalse(read("--no-stack-leak-check"))
        Files.writeString(project.file, "args = [\"--no-stack-leak-check\"]\n$original\n[behavior]\nstackLeakCheck = true\n")
        assertFalse(read())
        assertTrue(read("--stack-leak-check"))

        val input = CompilationCache.create(project, "build", CompilerFlags(), "compiler-a")!!.inputFingerprint()
        val enabled = CompilerFlags().apply { stackLeakCheck = true }
        assertNotEquals(input, CompilationCache.create(project, "build", enabled, "compiler-a")!!.inputFingerprint())
    }

    @Test fun uuidOriginPrecedenceAndParsing() = project { project, _ ->
        val original = Files.readString(project.file)
        fun read(vararg cli: String) = CompilationSession.runIsolated {
            val options = parseCompilerArgs(arrayOf(project.file.toString(), *cli))
            assertTrue(options.parseResult.errors().isEmpty())
            readProjectConfig(options).behavior.uuidOrigin
        }
        assertEquals(UuidOriginMode.GLOBAL, read())
        for (mode in UuidOriginMode.entries) {
            val label = mode.name.lowercase().replace('_', '-')
            Files.writeString(project.file, "$original\n[behavior]\nuuidOrigin = \"$label\"\n")
            assertEquals(mode, read())
            assertEquals(mode, read("--uuid-origin=$label"))
        }
        Files.writeString(project.file, "args = [\"--uuid-origin=global-checked\"]\n$original\n[behavior]\nuuidOrigin = \"ephemeral\"\n")
        assertEquals(UuidOriginMode.GLOBAL_CHECKED, read())
        assertEquals(UuidOriginMode.GLOBAL, read("--uuid-origin=global"))
    }

    private fun project(action: (ProjectDefinition, Path) -> Unit) {
        val root = Files.createTempDirectory("mcfpp-cache-")
        try { action(ProjectTemplates.create(root, false), root) } finally { root.toFile().deleteRecursively() }
    }

    @Test fun reuseRequiresUnchangedInputsAndCompleteUnmodifiedOutputs() = project { project, root ->
        val source = Files.createDirectories(root.resolve("src/main/mcfpp")).resolve("input.mcfpp")
        Files.writeString(source, "first")
        val output = Files.createDirectories(project.output).resolve("pack.mcmeta")
        Files.writeString(output, "valid")
        val cache = assertNotNull(CompilationCache.create(project, "build", CompilerFlags(), "compiler-a"))
        val input = assertNotNull(cache.inputFingerprint())
        cache.store(input, listOf(project.output))
        assertTrue(cache.matches(input, listOf(project.output)))
        Files.writeString(source, "other") // Same size, and no timestamp dependency.
        assertFalse(cache.matches(cache.inputFingerprint(), listOf(project.output)))
        Files.writeString(source, "first")
        Files.writeString(output, "broken")
        assertFalse(cache.matches(input, listOf(project.output)))
        Files.delete(output)
        assertFalse(cache.matches(input, listOf(project.output)))
    }

    @Test fun resourcesCompilerAndOptionsAreInputs() = project { project, root ->
        val output = Files.createDirectories(project.output)
        Files.writeString(output.resolve("pack.mcmeta"), "pack")
        val cache = assertNotNull(CompilationCache.create(project, "tests", CompilerFlags(), "compiler-a"))
        val input = assertNotNull(cache.inputFingerprint())
        cache.store(input, listOf(output))
        val resource = Files.createDirectories(root.resolve("src/main/resources/data")).resolve("resource.json")
        Files.writeString(resource, "{}")
        assertFalse(cache.matches(cache.inputFingerprint(), listOf(output)))
        Files.delete(resource)
        val compiler = assertNotNull(CompilationCache.create(project, "tests", CompilerFlags(), "compiler-b"))
        assertFalse(compiler.matches(compiler.inputFingerprint(), listOf(output)))
        val flags = assertNotNull(CompilationCache.create(project, "tests", CompilerFlags().also { it.debugInfo = true }, "compiler-a"))
        assertFalse(flags.matches(flags.inputFingerprint(), listOf(output)))
    }

    @Test fun undeclaredNativeAndLibraryInputsDisableReuse() = project { project, _ ->
        assertNull(CompilationCache.create(project.copy(values = project.values + ("mni" to mapOf("enabled" to true))), "build", CompilerFlags()))
        assertNull(CompilationCache.create(project.copy(packages = PackageDeclarations(mapOf("example:library" to "1.0.0"))), "build", CompilerFlags()))
        assertNull(CompilationCache.create(project.copy(values = project.values + ("includes" to listOf("external"))), "build", CompilerFlags()))
    }

    @Test fun projectCommandsReuseOnlyTheOutputsOfTheirMode() = project { project, root ->
        val tests = Files.createDirectories(root.resolve("src/test/mcfpp"))
        Files.writeString(tests.resolve("smoke.mcfpp"), """
            import mcfpp.test:*
            @Test
            func smoke() { assertEquals(1, 1); }
        """.trimIndent())
        fun compile(vararg args: String, cached: Boolean = false) {
            val output = StringWriter()
            val writer = PrintWriter(output, true)
            assertEquals(0, ProjectCli.run(arrayOf(*args, "--offline", "--reuse-build"), writer, writer, root), output.toString())
            assertEquals(cached, "up-to-date" in output.toString(), output.toString())
        }
        val modes = listOf(
            "build" to arrayOf("build"),
            "run" to arrayOf("build", "--run-info"),
            "debug" to arrayOf("build", "--debug-info"),
            "preview" to arrayOf("build", "--render-info"),
            "tests" to arrayOf("test", "--list"),
            "tests-debug" to arrayOf("test", "--list", "--debug-info"),
            "tests-preview" to arrayOf("test", "--list", "--render-info"),
        )
        for ((variant, args) in modes) {
            compile(*args)
            assertTrue(Files.isRegularFile(project.generated.resolve("compilation-cache/$variant.json")), variant)
        }
        for ((_, args) in modes) compile(*args, cached = true)
        val index = project.output.resolve("mcfpp.run.json")
        Files.delete(index)
        compile("build", "--run-info")
        assertTrue(Files.isRegularFile(index))
        compile("build", "--run-info", cached = true)
        compile("build", "--uuid-origin=ephemeral")
        compile("build", "--uuid-origin=ephemeral", cached = true)
        compile("build", "--uuid-origin=global-checked")
        compile("build", "--uuid-origin=global-checked", cached = true)

        val source = Files.list(root.resolve("src/main/mcfpp")).use { it.findFirst().orElseThrow() }
        Files.writeString(source, "\n// Changed source input\n", StandardOpenOption.APPEND)
        compile("build", "--run-info")
        compile("build", "--debug-info")
        compile("test", "--list", "--debug-info")
    }
}
