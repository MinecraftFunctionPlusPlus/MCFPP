package top.mcfpp.project

import top.mcfpp.CompilerFlags
import java.nio.file.Files
import java.nio.file.Path

internal enum class CompilationOutput(val variant: String, private val directory: String, private val metadata: String? = null) {
    BUILD("build", ""),
    RUN("run", "", "mcfpp.run.json"),
    PREVIEW("preview", "preview", "mcfpp.render.json"),
    DEBUG("debug", "debug", "mcfpp.debug.json");

    fun directory(base: Path): Path = base.resolve(directory)
    fun metadata(output: Path): Path? = metadata?.let(output::resolve)

    fun packFiles(output: Path, name: String): List<Path> = buildList {
        add(output.resolve(name))
        val resources = output.resolve("$name-resources")
        if (Files.exists(resources)) add(resources)
        metadata(output)?.let(::add)
    }

    companion object {
        fun select(flags: CompilerFlags, defaults: CompilerFlags): CompilationOutput = when {
            (flags.runInfo ?: defaults.runInfo) == true -> RUN
            (flags.renderInfo ?: defaults.renderInfo) == true -> PREVIEW
            (flags.debugInfo ?: defaults.debugInfo) == true -> DEBUG
            else -> BUILD
        }
    }
}
