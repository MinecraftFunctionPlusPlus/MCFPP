package top.mcfpp.test

import org.jline.reader.Parser
import org.junit.jupiter.api.io.TempDir
import top.mcfpp.cli.ProjectCli
import top.mcfpp.cli.repl.ReplEditor
import top.mcfpp.cli.repl.ReplSource
import top.mcfpp.cli.repl.ReplSymbols
import top.mcfpp.cli.repl.ReplSyntax
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ReplTest {
    @TempDir lateinit var directory: Path

    @Test fun `continuation follows MCFPP syntax and ignores braces in strings and comments`() {
        for (text in listOf("func greet() {", "print(", "var n =", "#if MC >= 26.3", "print(\"\"\"first\nsecond")) {
            assertEquals(ReplSyntax.Input.Incomplete, ReplSyntax.read(text, version), text)
        }
        for (text in listOf("print(\"}\") // {", "/say {raw}", "func greet() {\nprint(\"hello\")\n}", "var n =\n2", "/{\nsay {} \n}")) {
            assertIs<ReplSyntax.Input.Ready>(ReplSyntax.read(text, version), text)
        }
        assertIs<ReplSyntax.Input.Invalid>(ReplSyntax.read("}", version))
        assertIs<ReplSyntax.Input.Invalid>(ReplSyntax.read("var = 1", version))
        assertIs<ReplSyntax.Input.Invalid>(ReplSyntax.read("print(\"unclosed", version))
        assertIs<ReplSyntax.Input.Ready>(ReplSyntax.read("#if MC >= 26.3\nprint(1)\n#else\n}\n#endif", version))
    }

    @Test fun `session source preserves statement order and replaces a function without touching overloads`() {
        fun snippet(text: String) = assertIs<ReplSyntax.Input.Ready>(ReplSyntax.read(text, version))
        val result = ReplSource().add(snippet("func demo(a: int) { print(a) }\nfunc demo(a: string) { print(a) }"), 1)
            .add(snippet("var n = 2; demo(n)"), 2)
            .add(snippet("typealias int as Count\nfunc demo(renamed: Count) { print(renamed + 1) }"), 3)
            .render()
        assertContains(result.text, "var n = 2; demo(n)")
        assertContains(result.text, "func demo(renamed: Count)")
        assertContains(result.text, "func demo(a: string)")
        assertFalse("func demo(a: int)" in result.text)
        assertEquals(ReplSource.Location(3, 2, 1), result.location(3, 0))
    }

    @Test fun `overload keys respect the role of each identifier`() {
        fun snippet(text: String) = assertIs<ReplSyntax.Input.Ready>(ReplSyntax.read(text, version))
        val source = ReplSource().add(snippet("""
            typealias int as 甲
            func field<T>(x: {T: T}) {}
            func quoted(x: Box<"甲">) {}
            func actual(x: list<int>) {}
        """.trimIndent()), 1).add(snippet("""
            func field<U>(x: {U: U}) {}
            func quoted(x: Box<"int">) {}
            func actual(x: list<甲>) {}
        """.trimIndent()), 2).render().text
        assertContains(source, "func field<T>")
        assertContains(source, "func field<U>")
        assertContains(source, "Box<\"甲\">")
        assertContains(source, "Box<\"int\">")
        assertContains(source, "list<甲>")
        assertFalse("list<int>" in source)
    }

    @Test fun `completion replaces only the word and finds locals and known members`() {
        val symbols = ReplSymbols(
            visible = mapOf("values" to ReplSymbols.Entry("values", "variable", "example:Values")),
            members = mapOf("example:Values" to mapOf("size" to ReplSymbols.Entry("size", "method", "int"))),
        )
        val editor = ReplEditor(version) { symbols }
        val parsed = editor.parse("values.sizX()", 10, Parser.ParseContext.COMPLETE)
        assertEquals("sizX", parsed.word())
        assertEquals(3, parsed.wordCursor())
        val unicode = "print(\"🐱\"); values.siz"
        val unicodeCursor = unicode.codePointCount(0, unicode.length)
        assertEquals(3, editor.parse(unicode, unicodeCursor, Parser.ParseContext.COMPLETE).wordCursor())
        assertEquals(listOf("size"), editor.suggestions(parsed.line(), 7, 10, 11).map { it.name }.filter { it == "size" })
        val constructed = "var result = example:Values<list<int>>()\nresult.siz"
        assertTrue(editor.suggestions(constructed, constructed.length - 3, constructed.length, constructed.length).any { it.name == "size" })
        val local = "func demo(input: int) {\nvar counter = 1\nprint(cou"
        assertTrue(editor.suggestions(local, local.length - 3, local.length, local.length).any { it.name == "counter" })
        val comment = "// cou"
        assertTrue(editor.suggestions(comment, 3, comment.length, comment.length).isEmpty())
        assertTrue(editor.styled("var n = 2 // comment").toAnsi().contains('\u001b'))
    }

    @Test fun `CLI emits additions and rolls back invalid submissions`() {
        val result = runCli(
            """
            var n = 2
            print(n)
            print(n + 1)
            func greet() {
                print("first")
            }
            func greet() { print("second") }
            func greet() { nonexistent() }
            :show repl:greet
            :undo
            :show repl:greet
            :reset
            /say preview
            :quit
            """.trimIndent(),
            "repl",
        )
        assertEquals(1, result.code)
        assertContains(result.err, "input 6:1:")
        assertContains(result.err, "nonexistent")
        assertEquals(1, result.out.lineSequence().count { it == "tellraw @a \"2\"" }, result.out)
        assertEquals(1, result.out.lineSequence().count { it == "tellraw @a \"3\"" }, result.out)
        assertEquals(2, result.out.lineSequence().count { it == "tellraw @a \"second\"" }, result.out)
        assertEquals(3, result.out.lineSequence().count { it == "tellraw @a \"first\"" }, result.out)
        assertContains(result.out, "say preview")
        assertFalse("mcfpp>" in result.out || '\u001b' in result.out)
    }

    @Test fun `project preview resolves project source and matches the build function`() {
        val config = directory.resolve("mcfpp.toml")
        Files.writeString(config, "schema = 1\nname = \"demo\"\nnamespace = \"demo\"\nversion = \"$version\"\nnoMcLib = true\n")
        val source = Files.createDirectories(directory.resolve("src/main/mcfpp"))
        Files.writeString(source.resolve("main.mcfpp"), "func answer(): int { return 42 }\n")
        val preview = "func inspect() { print(answer()) }"
        val repl = runCli("$preview\n:show demo:inspect", "repl", "--offline", "--project", ".")
        assertEquals(0, repl.code, repl.err)
        assertFalse(Files.exists(directory.resolve("build")))
        Files.writeString(source.resolve("__mcfpp_repl__.mcfpp"), "$preview\n")
        val build = runCli("", "build", "--locked", "--offline")
        assertEquals(0, build.code, build.err)
        val expected = Files.readString(directory.resolve("build/demo/data/demo/function/inspect.mcfunction"))
        assertEquals(expected.trimEnd(), repl.out.substringAfterLast("# demo:inspect\n").trimEnd())
    }

    @Test fun `unrelated submissions keep the linked macro helper ID stable`() {
        val result = runCli(
            """
            func emit(value: int) {
                /say value ${'$'}{value}
            }
            print(2)
            print(3)
            """.trimIndent(),
            "repl",
        )
        assertEquals(0, result.code, result.err)
        val helper = result.out.lineSequence().single { it.startsWith("# mcfpp:dynamic/") }.removePrefix("# ")
        val calls = result.out.lineSequence().filter { it.startsWith("function mcfpp:dynamic/") }.toList()
        assertTrue(calls.isNotEmpty() && calls.all { it.startsWith("function $helper with ") }, result.out)
        assertFalse("# Removed" in result.out, result.out)
    }

    private data class Result(val code: Int, val out: String, val err: String)

    private fun runCli(input: String, vararg args: String): Result {
        val out = StringWriter()
        val err = StringWriter()
        val result = ProjectCli.run(arrayOf(*args), PrintWriter(out, true), PrintWriter(err, true), directory, input.byteInputStream())
        return Result(result, out.toString().replace("\r\n", "\n"), err.toString())
    }

    companion object {
        private const val version = "26.3"
    }
}
