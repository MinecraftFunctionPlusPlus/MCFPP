package top.mcfpp.cli.repl

import org.jline.reader.EndOfFileException
import org.jline.reader.LineReader
import org.jline.reader.LineReaderBuilder
import org.jline.reader.UserInterruptException
import org.jline.terminal.Terminal
import org.jline.terminal.TerminalBuilder
import top.mcfpp.CompilerOptions
import top.mcfpp.command.TargetCapabilities
import top.mcfpp.io.PackAssembly
import top.mcfpp.library.api.PlaygroundCompilerKernel
import java.io.IOException
import java.io.InputStream
import java.io.PrintWriter
import java.nio.file.Files
import java.nio.file.Path

internal val replCommands = linkedMapOf(
    ":help" to "Show REPL commands",
    ":show" to "List functions or show the full body of a function by ID",
    ":undo" to "Undo the last successful submission",
    ":reset" to "Clear the session",
    ":quit" to "Exit the REPL",
)

internal fun isReplCommand(text: String) = '\n' !in text && text.trimStart().startsWith(':')

internal object ReplCommand {
    fun run(version: String, level: Int?, options: CompilerOptions?, request: Map<String, Any>?,
            input: InputStream, out: PrintWriter, err: PrintWriter, interactive: Boolean): Int {
        require(TargetCapabilities.forVersion(version) != null) { "Unsupported Minecraft target: $version" }
        require(level == null || level in 0..2) { "Expected optimization level 0, 1 or 2" }
        val temp = Files.createTempDirectory("mcfpp-repl-")
        try {
            return terminal(interactive).use { terminal ->
                val output = terminal?.writer() ?: out
                PlaygroundCompilerKernel.openRepl(temp.resolve("kernel"), version, level, options, request).use { kernel ->
                    val session = ReplSession(kernel, output, err)
                    if (terminal != null) {
                        output.println("MCFPP REPL · Minecraft $version · :help")
                        output.flush()
                    }
                    if (!session.start()) return 1
                    val success = if (terminal == null) pipe(input, version, session, output, err)
                        else interact(terminal, version, session, output, err)
                    if (success) 0 else 1
                }
            }
        } finally {
            PackAssembly.delete(temp)
        }
    }

    private fun terminal(interactive: Boolean): Terminal? {
        if (!interactive || System.console()?.isTerminal != true || System.getenv("TERM") == "dumb") return null
        val terminal = try {
            TerminalBuilder.builder().name("mcfpp").system(true).provider("ffm").dumb(false).build()
        } catch (_: IllegalStateException) {
            return null
        }
        if (!terminal.type.startsWith("dumb")) return terminal
        terminal.close()
        return null
    }

    private fun interact(terminal: Terminal, version: String, session: ReplSession, out: PrintWriter, err: PrintWriter): Boolean {
        val editor = ReplEditor(version) { session.symbols }
        val reader = LineReaderBuilder.builder().terminal(terminal).appName("mcfpp")
            .parser(editor).completer(editor).highlighter(editor)
            .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
            .option(LineReader.Option.DISABLE_HIGHLIGHTER, System.getenv("NO_COLOR") != null)
            .variable(LineReader.SECONDARY_PROMPT_PATTERN, "...> ")
            .build()
        val history = Path.of(System.getProperty("user.home"), ".mcfpp", "repl.history")
        try {
            Files.createDirectories(history.parent)
            reader.setVariable(LineReader.HISTORY_FILE, history)
            reader.history.load()
        } catch (failure: IOException) {
            reader.setVariable(LineReader.HISTORY_FILE, null)
            err.println("MCFPP: Cannot load REPL history: " + failure.message)
        }
        try {
            while (session.usable) {
                val line = try {
                    reader.readLine("mcfpp> ")
                } catch (_: UserInterruptException) {
                    continue
                } catch (_: EndOfFileException) {
                    return true
                }
                if (isReplCommand(line)) {
                    if (command(line, session, out, err) == CommandResult.QUIT) return true
                } else {
                    submit(ReplSyntax.read(line, version), session)
                }
                out.flush()
                err.flush()
            }
            return false
        } finally {
            try {
                reader.history.save()
            } catch (failure: IOException) {
                err.println("MCFPP: Cannot save REPL history: " + failure.message)
            }
        }
    }

    private fun pipe(input: InputStream, version: String, session: ReplSession, out: PrintWriter, err: PrintWriter): Boolean {
        val reader = input.bufferedReader(Charsets.UTF_8)
        val buffer = StringBuilder()
        var success = true
        while (session.usable) {
            val line = reader.readLine() ?: break
            if (buffer.isEmpty() && isReplCommand(line)) {
                when (command(line, session, out, err)) {
                    CommandResult.QUIT -> return success
                    CommandResult.ERROR -> success = false
                    CommandResult.DONE -> Unit
                }
                continue
            }
            if (buffer.isNotEmpty()) buffer.append('\n')
            buffer.append(line)
            val submission = ReplSyntax.read(buffer.toString(), version)
            if (submission == ReplSyntax.Input.Incomplete) continue
            if (!submit(submission, session)) success = false
            buffer.clear()
            out.flush()
            err.flush()
        }
        if (buffer.isNotEmpty()) session.invalid(ReplSyntax.Problem(buffer.lineSequence().count(), 0, "Incomplete input at EOF"))
        return success && session.usable && buffer.isEmpty()
    }

    private fun submit(input: ReplSyntax.Input, session: ReplSession): Boolean = when (input) {
        ReplSyntax.Input.Empty -> true
        is ReplSyntax.Input.Ready -> session.submit(input)
        is ReplSyntax.Input.Invalid -> {
            session.invalid(input.problem)
            false
        }
        ReplSyntax.Input.Incomplete -> false
    }

    private enum class CommandResult { DONE, QUIT, ERROR }

    private fun command(line: String, session: ReplSession, out: PrintWriter, err: PrintWriter): CommandResult {
        val words = line.trim().split(whitespace, limit = 2)
        val name = words.first()
        val arg = words.getOrElse(1) { "" }
        if (name !in replCommands || (arg.isNotEmpty() && name != ":show")) {
            err.println("Invalid REPL command '$line'. Use :help for available commands.")
            return CommandResult.ERROR
        }
        return when (name) {
            ":help" -> {
                replCommands.forEach { (key, description) -> out.println("$key  $description") }
                CommandResult.DONE
            }
            ":show" -> if (session.show(arg)) CommandResult.DONE else CommandResult.ERROR
            ":undo" -> { session.undo(); CommandResult.DONE }
            ":reset" -> { session.reset(); CommandResult.DONE }
            else -> CommandResult.QUIT
        }
    }

    private val whitespace = Regex("\\s+")
}
