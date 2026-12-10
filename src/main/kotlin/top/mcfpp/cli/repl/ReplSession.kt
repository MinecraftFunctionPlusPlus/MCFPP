package top.mcfpp.cli.repl

import top.mcfpp.library.api.PlaygroundCompilerKernel
import top.mcfpp.library.api.DiagnosticSeverity
import java.io.PrintWriter

internal class ReplSession(
    private val kernel: PlaygroundCompilerKernel,
    private val out: PrintWriter,
    private val err: PrintWriter,
) {
    private data class State(val source: ReplSource, val files: Map<String, String>, val symbols: ReplSymbols)
    private val revisions = arrayListOf<State>()
    private var submission = 0
    val symbols: ReplSymbols get() = revisions.last().symbols
    var usable = true
        private set

    fun start(): Boolean {
        val baseline = compile(ReplSource()) ?: return false
        revisions.add(baseline)
        return true
    }

    fun submit(input: ReplSyntax.Input.Ready): Boolean {
        val number = ++submission
        val old = revisions.last()
        val source = try {
            old.source.add(input, number)
        } catch (failure: IllegalArgumentException) {
            err.println("input $number: " + failure.message)
            return false
        }
        val next = compile(source) ?: return false
        revisions.add(next)
        displayChanges(old.files, next.files)
        return true
    }

    fun invalid(problem: ReplSyntax.Problem) {
        err.println("input ${++submission}:${problem.line}:${problem.column + 1}: error: ${problem.message}")
    }

    fun undo() {
        if (revisions.size == 1) {
            out.println("Nothing to undo.")
            return
        }
        val old = revisions.removeLast()
        displayChanges(old.files, revisions.last().files)
    }

    fun reset() {
        revisions.subList(1, revisions.size).clear()
        out.println("Session reset.")
    }

    fun show(name: String): Boolean {
        val files = revisions.last().files
        if (name.isEmpty()) {
            files.keys.forEach { out.println(functionLabel(it)) }
            return true
        }
        val matches = files.filterKeys { it == name || functionLabel(it) == name }
        if (matches.isEmpty()) err.println("No function '$name'.")
        else matches.forEach { (path, contents) -> display(path, contents) }
        return matches.isNotEmpty()
    }

    private fun compile(source: ReplSource): State? {
        val rendered = source.render()
        var symbols = ReplSymbols()
        val result = kernel.compileRepl(rendered.text) { symbols = ReplSymbols.capture(it) }
        usable = result.kernelUsable
        result.diagnostics.forEach { diagnostic ->
            val severity = diagnostic.severity
            if (severity == DiagnosticSeverity.INFO) return@forEach
            val file = diagnostic.entry
            val isSnippet = file?.let(kernel::isReplSource) == true
            val line = diagnostic.line
            val column = diagnostic.column ?: 0
            val location = if (isSnippet && line != null) rendered.location(line, column) else null
            val label = when {
                location != null -> "input ${location.submission}:${location.line}:${location.column}"
                isSnippet -> "input"
                file != null && line != null -> "$file:$line:${column + 1}"
                else -> file ?: "MCFPP"
            }
            val detail = diagnostic.detail.trim()
            err.println("$label: ${severity.wireName}: $detail")
        }
        if (!result.success) return null
        val files = result.files.associate { it.path to it.content }
        return State(source, files, symbols)
    }

    private fun displayChanges(before: Map<String, String>, after: Map<String, String>) {
        var changed = false
        for (path in (before.keys + after.keys).sorted()) {
            val old = before[path]
            val next = after[path]
            if (old == next) continue
            val oldLines = old?.lineSequence()?.toList().orEmpty().dropLastWhile(String::isEmpty)
            val nextLines = next?.lineSequence()?.toList().orEmpty().dropLastWhile(String::isEmpty)
            when {
                next == null -> out.println("# Removed ${functionLabel(path)}")
                old != null && nextLines.take(oldLines.size) == oldLines -> {
                    val added = nextLines.drop(oldLines.size)
                    if (added.all { it.isBlank() || it.startsWith("#") }) continue
                    display(path, added.joinToString("\n"))
                }
                else -> display(path, next)
            }
            changed = true
        }
        if (!changed) out.println("# No new commands.")
    }

    private fun display(path: String, text: String) {
        out.println("# ${functionLabel(path)}")
        if (text.isNotEmpty()) out.println(text.removeSuffix("\n"))
    }

    private fun functionLabel(path: String): String {
        val dataIndex = when {
            path.startsWith("data/") -> 0
            else -> path.indexOf("/data/").let { if (it >= 0) it + 1 else return path }
        }
        val overlay = path.take(dataIndex).trimEnd('/')
        val data = path.substring(dataIndex + "data/".length)
        val namespace = data.substringBefore('/', "")
        val rest = data.substringAfter('/', "")
        val label = when {
            namespace.isEmpty() || rest.isEmpty() -> path
            rest.startsWith("function/") -> "$namespace:${rest.removePrefix("function/").removeSuffix(".mcfunction")}"
            rest.startsWith("functions/") -> "$namespace:${rest.removePrefix("functions/").removeSuffix(".mcfunction")}"
            else -> "$namespace:$rest"
        }
        return if (overlay.isEmpty()) label else "$label [$overlay]"
    }
}
