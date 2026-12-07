package top.mcfpp.library.api

import top.mcfpp.api.resources.MinecraftNames
import top.mcfpp.CompilerOptions
import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.command.TargetCapabilities
import top.mcfpp.compiler.CompilationPipeline
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.compiler.CompilerSavepoint
import top.mcfpp.compiler.CompilerState
import top.mcfpp.io.DatapackCreator
import top.mcfpp.io.MCFPPFile
import top.mcfpp.optimization.OptimizationConfig
import top.mcfpp.util.LogLevel
import top.mcfpp.util.LogProcessor
import java.nio.file.Files
import java.nio.file.Path

/**
 * A browser/JVM single-file workspace. The immutable protocol and prepared library declarations
 * survive requests. A deep compiler baseline and an import-directory baseline jointly restore
 * every retained mutable library object; source files and output paths are always request-owned.
 * The browser uses bundled inputs. The CLI may supply a prepared project and its plugin inputs.
 */
class PlaygroundCompilerKernel private constructor(
    private val directory: Path,
    private val minecraftVersion: String,
    private val namespace: String,
    private val repl: Boolean = false,
    private val optimizationLevel: Int? = null,
    private val projectOptions: CompilerOptions? = null,
    private val projectInputs: LibraryCompilerSession? = null,
) : AutoCloseable {
    private var closed = false
    private var started = false
    private var nextRequest = 0L
    internal val state = CompilerState()
    private var baseline: CompilerSavepoint? = null
    private var restoreImports: (() -> Unit)? = null
    private var projectSources: Map<Path, String> = emptyMap()
    private var snippetPath: Path? = null

    private fun configuration(root: Path) = ProjectConfig(
        version = minecraftVersion, rootNamespace = namespace, name = "playground", root = root,
        sourcePath = root.resolve("src/main/mcfpp"), targetPath = root.resolve("build"), noMcLib = true,
        optimization = OptimizationConfig(optimizationLevel ?: 2),
    )

    private fun prepare() {
        started = true
        CompilerHostSettings.applyDefaults(LogLevel.ERROR)
        val config = if (projectOptions == null) configuration(directory.resolve("library")) else Project.readConfig(projectOptions)
        check(Project.errorCount == 0) { "Unable to read the REPL project configuration" }
        require(TargetCapabilities.forVersion(config.version) != null) { "Unsupported Minecraft target: ${config.version}" }
        if (projectOptions != null) {
            val sourceRoot = requireNotNull(config.sourcePath).toAbsolutePath().normalize()
            require(Files.isDirectory(sourceRoot)) { "Invalid source path: $sourceRoot" }
            projectSources = MCFPPFile.findFiles(sourceRoot.toString()).associateWith(Files::readString)
            snippetPath = generateSequence("__mcfpp_repl__") { it + "_" }.map { sourceRoot.resolve("$it.mcfpp") }
                .first { it !in projectSources && !Files.exists(it) }
            config.irOutputPath = null
            config.macroExpansion = config.macroExpansion.copy(dump = false)
            config.noMcLib = true
            config.noDatapack = false
            CompileSettings.printAll = false
        }
        Project.config = config
        Project.init()
        if (projectInputs == null) Project.prepareLibraryKernel() else projectInputs.prepareKernelLibraries()
        check(Project.errorCount == 0) { "Unable to prepare the compiler libraries" }
        // Capture private caches first: stable native metadata can enroll additional type views.
        restoreImports = requireNotNull(Project.libraryImportSession).checkpointForReuse()
        baseline = state.checkpoint()
    }

    /** Keep the deep model and its auxiliary directories at the same baseline generation. */
    private fun restoreBaseline() {
        requireNotNull(baseline).restore()
        requireNotNull(restoreImports).invoke()
    }

    @Synchronized
    private fun compile(source: String): KernelCompilationResult =
        CompilationSession.withState(state) { compileInState(source) }

    @Synchronized
    internal fun compileRepl(source: String, inspect: (MCFPPFile) -> Unit): KernelCompilationResult =
        CompilationSession.withState(state) { compileInState(source, inspect) }

    internal fun isReplSource(source: String): Boolean {
        val path = try { Path.of(source).toAbsolutePath().normalize() }
        catch (_: java.nio.file.InvalidPathException) { return false }
        return snippetPath?.let { it == path } ?: path.startsWith(directory)
    }

    private fun compileInState(source: String, inspect: ((MCFPPFile) -> Unit)? = null): KernelCompilationResult {
        check(!closed) { "The playground compiler kernel is closed" }
        val startedAt = System.nanoTime()
        var preparationNanos = 0L
        var restorationNanos = 0L
        var compilationNanos = 0L
        var errors = 0
        val failures = arrayListOf<CompilerDiagnostic>()
        val files = arrayListOf<KernelGeneratedFile>()
        val root = directory.resolve("request-${++nextRequest}")
        val capture = LogProcessor.beginDiagnosticCapture()
        val diagnostics: List<CompilerDiagnostic>
        try {
            try {
                if (baseline == null) {
                    val mark = System.nanoTime()
                    prepare()
                    preparationNanos = System.nanoTime() - mark
                }
                // Each invocation owns its physical paths. This also avoids stale descendant
                // caches when a published directory is replaced in CheerpJ's filesystem.
                Files.createDirectory(root)
                val config = if (projectOptions == null) configuration(root) else Project.config.also {
                    it.targetPath = root.resolve("build")
                }
                val snippet = Project.beginKernelCompilation(config, source, projectSources, snippetPath)
                val mark = System.nanoTime()
                CompilationPipeline.compileSources()
                if (Project.errorCount == 0) {
                    Project.ctx.clear()
                    Project.compileStage = Project.CompileStage.GEN_DATAPACK
                    DatapackCreator.createDatapack(root.resolve("build").toString())
                    Project.stageProcessor[Project.CompileStage.GEN_DATAPACK.ordinal].forEach { it() }
                    if (Project.errorCount == 0) {
                        readFiles(root.resolve("build").resolve(config.name), files)
                        inspect?.invoke(snippet)
                    }
                }
                compilationNanos = System.nanoTime() - mark
                errors = Project.errorCount
            } catch (failure: Exception) {
                errors++
                failures += failureDiagnostic(failure)
            } catch (failure: LinkageError) {
                errors++
                failures += failureDiagnostic(failure)
            } finally {
                try {
                    if (baseline != null) {
                        val mark = System.nanoTime()
                        restoreBaseline()
                        restorationNanos = System.nanoTime() - mark
                    } else close()
                } catch (failure: Exception) {
                    errors++
                    failures += failureDiagnostic(failure)
                    runCatching { close() }.exceptionOrNull()?.let { failures += failureDiagnostic(it) }
                } finally {
                    runCatching { deleteRequest(root) }.exceptionOrNull()?.let {
                        errors++
                        failures += failureDiagnostic(it)
                    }
                }
            }
            val publication = capture.seal()
            diagnostics = publication.diagnostics.filter { it.level != LogLevel.DEBUG }
                .map { CompilerDiagnostic.captured(it, includePosition = repl) } + failures
        } finally { capture.close() }
        val finalDiagnostics = if (repl && errors > 0 && diagnostics.none { it.isError })
            diagnostics + failureDiagnostic(IllegalStateException("Compilation failed with $errors compiler error(s)")) else diagnostics
        return KernelCompilationResult(errors, !closed, if (baseline != null) 1 else 0, finalDiagnostics,
            if (errors == 0 && finalDiagnostics.none { it.isError }) files.toList() else emptyList(),
            KernelTimings(preparationNanos, compilationNanos, restorationNanos, System.nanoTime() - startedAt))
    }

    private fun readFiles(root: Path, result: MutableList<KernelGeneratedFile>) {
        Files.walk(root).use { stream -> stream.filter { Files.isRegularFile(it) }.sorted().forEach { path ->
            val relative = root.relativize(path).joinToString("/")
            if (relative.endsWith(".mcfunction") || !repl && (relative.endsWith(".json") || relative.endsWith(".mcmeta")))
                result += KernelGeneratedFile(relative, Files.readString(path))
        } }
    }

    private fun deleteRequest(root: Path) {
        check(root.parent == directory && root.fileName.toString().startsWith("request-"))
        if (Files.exists(root)) Files.walk(root).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach(Files::delete)
        }
    }

    /** Exposes only counts internally, so regression checks can detect index retention. */
    @Synchronized
    internal fun retainedStateCounts(): List<Int> = state.project.libraryImportSession?.retainedStateCounts().orEmpty()

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            if (started) CompilationSession.withState(state) { Project.closeCompilation() }
        } finally {
            try { projectInputs?.close() } finally {
                baseline = null; restoreImports = null
            }
        }
    }

    companion object {
        @JvmStatic
        fun open(directory: Path, minecraftVersion: String, namespace: String): AutoCloseable {
            require(TargetCapabilities.forVersion(minecraftVersion) != null) { "Unsupported Minecraft target: $minecraftVersion" }
            require(MinecraftNames.isNamespace(namespace)) { "Invalid namespace: $namespace" }
            return open(PlaygroundCompilerKernel(directory.toAbsolutePath().normalize(), minecraftVersion, namespace))
        }

        internal fun openRepl(directory: Path, version: String, level: Int?, options: CompilerOptions?, request: Map<String, Any>?): PlaygroundCompilerKernel =
            open(PlaygroundCompilerKernel(directory.toAbsolutePath().normalize(), version, "repl", true, level,
                options, request?.let(LibraryCompilerSession::kernelInputs)))

        private fun open(kernel: PlaygroundCompilerKernel): PlaygroundCompilerKernel {
            val root = kernel.directory
            require(!Files.exists(root)) { "A compiler kernel requires a new workspace directory: $root" }
            try { Files.createDirectories(root) } catch (failure: Throwable) { kernel.close(); throw failure }
            return kernel
        }

        @JvmStatic
        fun compileSource(kernel: AutoCloseable, source: String): Map<String, Any> {
            require(kernel is PlaygroundCompilerKernel) { "Kernel was not created by PlaygroundCompilerApi.openKernel" }
            return kernel.compile(source).toMap()
        }

        private fun failureDiagnostic(failure: Throwable) = CompilerDiagnostic(
            "MCFPP_COMPILATION_FAILED", DiagnosticSeverity.ERROR, failure.message ?: failure.javaClass.name)
    }
}
