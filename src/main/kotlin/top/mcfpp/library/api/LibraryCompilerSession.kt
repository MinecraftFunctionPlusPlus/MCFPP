package top.mcfpp.library.api

import top.mcfpp.CompileSettings
import top.mcfpp.CompilerOptions
import top.mcfpp.Project
import top.mcfpp.api.library.LibraryCompilerApi
import top.mcfpp.compiler.CompilationPipeline
import top.mcfpp.io.DatapackCreator
import top.mcfpp.io.LibBinReader
import top.mcfpp.library.compiler.LibraryIdentity
import top.mcfpp.library.compiler.ManagedNativeBindings
import top.mcfpp.library.format.LibraryFormatException
import top.mcfpp.library.syntax.PackageKey
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.util.LogLevel
import top.mcfpp.util.LogProcessor
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Collections
import java.util.zip.ZipFile

private val versionedClassDirectory = Regex("^META-INF/versions/[0-9]+/")

/**
 * Holds the compiler for one project compilation requested through [LibraryCompilerApi].
 * Create a session with [openSession], then execute it with [compileSession].
 *
 * The request contains `apiVersion = 1` and a `configuration` Path.
 * Supply lists named `lockedPackages`, `libraries`, `plugins`, `resourcePacks`, and `datapacks`, using empty lists where appropriate.
 *
 * Locked packages contain `coordinate`, `version`, and a list of `dependencies` with those same identity fields.
 * Libraries contain identity fields, `classifier`, `sha256`, `binary`, `moduleJson`, and a map of `resources` to byte arrays.
 * Other artifacts contain identity fields, `classifier`, `sha256`, and a file `path`.
 * Digests use 32-byte SHA-256 arrays. An optional `hostClassLoader` supplies the parent loader for plugins.
 */
class LibraryCompilerSession private constructor(
    private var request: CompilerRequest?,
    private var options: CompilerOptions?,
) : AutoCloseable {
    private var used = false
    private var closed = false
    private var started = false
    private var pluginLoader: URLClassLoader? = null
    private var documentationOptions: top.mcfpp.doc.DocumentationOptions? = null
    private var annotationCatalogOnly = false

    @Synchronized
    internal fun document(options: top.mcfpp.doc.DocumentationOptions): CompilerResult {
        check(!used && !closed) { "A compiler session can execute only once" }
        documentationOptions = options
        return execute()
    }

    @Synchronized
    internal fun execute(): CompilerResult {
        check(!closed && !used) { "A compiler session can compile only once" }
        used = true
        started = true
        val state = top.mcfpp.compiler.CompilerState()
        state.diagnostics.logger = LogProcessor.logger
        Project.stageProcessor.forEachIndexed { index, callbacks -> state.project.stageProcessor[index].addAll(callbacks) }
        return top.mcfpp.compiler.CompilationSession.withState(state) {
            try {
                executeOnce(requireNotNull(request))
            } finally {
                close()
            }
        }
    }

    private fun executeOnce(input: CompilerRequest): CompilerResult {
        val capture = LogProcessor.beginDiagnosticCapture()
        try {
        val failures = arrayListOf<CompilerDiagnostic>()
        val outputs = arrayListOf<CompilerOutput>()
        var documentation: top.mcfpp.doc.DocumentationModel? = null
        var editorAnnotations: List<top.mcfpp.doc.EditorAnnotations.Entry>? = null
        var loadedLibraries = 0
        var loadedModules = 0
        try {
            CompilerHostSettings.applyDefaults(options?.level ?: LogLevel.INFO)
            Project.errorCount = 0
            Project.warningCount = 0
            val compilerOptions = options ?: CompilerOptions().also { it.file = input.configuration.toFile() }
            require(compilerOptions.file.toPath().toAbsolutePath().normalize() == input.configuration) {
                "Compiler options reference a different configuration"
            }
            val config = Project.readConfig(compilerOptions)
            if (Project.errorCount == 0) {
                Project.config = config
                Project.compileStage = Project.CompileStage.PRE_INIT
                Project.stageProcessor[Project.CompileStage.PRE_INIT.ordinal].forEach { it() }
                val startupErrors = Project.errorCount
                val startupWarnings = Project.warningCount
                Project.init()
                Project.errorCount += startupErrors
                Project.warningCount += startupWarnings
                bindProjectPlugins(input)
                if (Project.errorCount == 0 && Project.checkConfig()) {
                    Project.readProject(input.libraries)
                    loadedLibraries = Project.loadedLibraryCount
                    loadedModules = Project.modules.size
                    val docOptions = documentationOptions
                    if (annotationCatalogOnly) editorAnnotations = top.mcfpp.doc.EditorAnnotations.projectEntries()
                    else if (docOptions == null) CompilationPipeline.compileSources()
                    else {
                        CompilationPipeline.prepareDeclarations()
                        if (Project.errorCount == 0) Project.completeTemplateDeclarations()
                        if (Project.errorCount == 0) documentation = top.mcfpp.doc.DocumentationExport.captureCurrentProject(docOptions)
                    }
                    if (Project.errorCount == 0 && docOptions == null && !annotationCatalogOnly) {
                        val target = requireNotNull(config.targetPath).toAbsolutePath().normalize()
                        if (!config.noMcLib) {
                            Project.genIndex()
                            if (Project.errorCount == 0) {
                                require(Files.isRegularFile(target.resolve("bin.mclib")) && Files.isRegularFile(target.resolve("module.json"))) {
                                    "Library export did not produce bin.mclib and module.json at $target"
                                }
                                outputs += CompilerOutput("compiler.mcfpp.library", target)
                            }
                        }
                        Project.ctx.clear()
                        if (Project.errorCount == 0 && !config.noDatapack) {
                            Project.compileStage = Project.CompileStage.GEN_DATAPACK
                            DatapackCreator.createDatapack(target.toString())
                            Project.stageProcessor[Project.CompileStage.GEN_DATAPACK.ordinal].forEach { it() }
                            if (Project.errorCount == 0) outputs += CompilerOutput("minecraft.datapack", target.resolve(config.name))
                        }
                        if (Project.errorCount == 0) {
                            input.resourcePacks.forEach { outputs += CompilerOutput("minecraft.resourcepack", it.path) }
                            input.datapacks.forEach { outputs += CompilerOutput("minecraft.datapack", it.path) }
                        }
                        if (CompileSettings.printAll) GlobalScope.printAll()
                    }
                }
            }
        } catch (failure: Exception) {
            LogProcessor.recordProjectError()
            failures += diagnostic(failure)
        } catch (failure: LinkageError) {
            LogProcessor.recordProjectError()
            failures += diagnostic(failure)
        }
        val publication = capture.seal()
        val diagnostics = publication.diagnostics.filter { it.level != LogLevel.DEBUG }
            .mapTo(arrayListOf(), CompilerDiagnostic::captured)
        diagnostics += failures
        var errors = Project.errorCount
        try {
            if (!annotationCatalogOnly) publication.publishLogs()
        } finally {
            try {
                close()
            } catch (failure: Exception) {
                errors++
                diagnostics += diagnostic(failure)
            }
        }
        if (errors > 0 && diagnostics.none { it.isError }) {
            diagnostics += CompilerDiagnostic("MCFPP_COMPILER", DiagnosticSeverity.ERROR, "Compilation failed with $errors compiler error(s)")
        }
        return CompilerResult(errors, loadedLibraries, loadedModules, diagnostics.toList(), outputs.toList(), documentation, editorAnnotations)
        } finally {
            capture.close()
        }
    }

    private fun bindProjectPlugins(input: CompilerRequest) {
        val bindings = plugins(input)
        Project.classLoader = pluginLoader ?: input.hostClassLoader
        Project.libraryNativeBindings = bindings.native
        Project.librarySourceProviders = bindings.owners
    }

    internal fun prepareKernelLibraries() {
        val input = requireNotNull(request)
        bindProjectPlugins(input)
        Project.prepareLibraryKernel(input.libraries)
    }

    private fun plugins(input: CompilerRequest): PluginBindings {
        (input.plugins + input.resourcePacks + input.datapacks).forEach(::verifyArtifact)
        val owners = linkedMapOf<String, PackageKey>()
        input.plugins.forEach { artifact -> ZipFile(artifact.path.toFile()).use { zip ->
            zip.entries().asSequence().filter { !it.isDirectory && it.name.endsWith(".class") }.forEach classEntry@ { entry ->
                val logical = entry.name.removePrefix("/").replaceFirst(versionedClassDirectory, "")
                require(!logical.startsWith("top/mcfpp/")) { "Plugin bundles compiler/API classes: ${artifact.path}" }
                if (logical == "module-info.class") return@classEntry
                val name = logical.removeSuffix(".class").replace('/', '.')
                val previous = owners.put(name, artifact.identity)
                require(previous == null || previous == artifact.identity) { "Plugin owner $name is provided by different packages" }
            }
        } }
        if (input.plugins.isNotEmpty()) pluginLoader = URLClassLoader(input.plugins.map { it.path.toUri().toURL() }.toTypedArray(), input.hostClassLoader)
        val providers = input.plugins.associate { it.path.toRealPath() to it.identity }
        val packages = input.plugins.mapTo(hashSetOf()) { it.identity }
        val managed = object : ManagedNativeBindings {
            private val locations = hashMapOf<String, PackageKey?>()

            override fun loader(provider: PackageKey?): ClassLoader {
                if (provider == null) return Project.classLoader
                require(provider in packages) { "No trusted installed plugin provides $provider" }
                return requireNotNull(pluginLoader)
            }
            override fun provider(owner: java.lang.Class<*>): PackageKey? {
                if (providers.isEmpty()) return null
                val source = owner.protectionDomain?.codeSource?.location ?: return null
                if (source.protocol != "file") return null
                val location = source.toExternalForm()
                if (locations.containsKey(location)) return locations[location]
                return providers[Path.of(source.toURI()).toRealPath()].also { locations[location] = it }
            }
        }
        return PluginBindings(managed, Collections.unmodifiableMap(owners))
    }

    private fun verifyArtifact(artifact: Artifact) {
        require(Files.isRegularFile(artifact.path)) { "Installed artifact is missing: ${artifact.identity} at ${artifact.path}; run mcfpm install" }
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(artifact.path).use { stream ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        require(digest.digest().contentEquals(artifact.sha256)) { "Installed artifact checksum changed: ${artifact.identity}; run mcfpm install" }
    }

    @Synchronized
    /** Releases compilation state and plugin files. Repeated calls keep the session closed. */
    override fun close() {
        if (closed) return
        closed = true
        val failures = arrayListOf<Throwable>()
        try {
            if (started) runCatching { Project.closeCompilation() }.exceptionOrNull()?.let(failures::add)
            pluginLoader?.let { runCatching { it.close() }.exceptionOrNull()?.let(failures::add) }
        } finally {
            pluginLoader = null; request = null; options = null
        }
        if (failures.isNotEmpty()) throw IllegalStateException("Unable to close compiler session", failures.first()).also {
            failures.drop(1).forEach(it::addSuppressed)
        }
    }

    private fun diagnostic(failure: Throwable): CompilerDiagnostic {
        val chain = generateSequence(failure) { it.cause }.toList()
        val format = chain.filterIsInstance<LibraryFormatException>().firstOrNull()
        val imported = chain.filterIsInstance<LibraryImportException>().firstOrNull()
        val source = chain.filterIsInstance<LibBinReader.SourceException>().firstOrNull()?.payload
        return CompilerDiagnostic(format?.code ?: imported?.code ?: "MCFPP_COMPILATION_FAILED", DiagnosticSeverity.ERROR,
            failure.message ?: failure.javaClass.name, if (format != null) "bin.mclib" else null,
            source?.identity, format?.byteOffset, format?.sectionId, format?.recordIndex)
    }

    private data class Artifact(val identity: PackageKey, val classifier: String, val path: Path, val sha256: ByteArray)
    private data class PluginBindings(val native: ManagedNativeBindings, val owners: Map<String, PackageKey>)
    private data class CompilerRequest(val configuration: Path, val libraries: List<LibBinReader.Payload>, val plugins: List<Artifact>,
        val resourcePacks: List<Artifact>, val datapacks: List<Artifact>, val hostClassLoader: ClassLoader)

    companion object {
        /** Copies and validates [request] for one compilation. */
        @JvmStatic
        fun openSession(request: Map<String, Any>): AutoCloseable = openWithOptions(request, null)

        /** The prepared compiler closes these plugin inputs with its library baseline. */
        internal fun kernelInputs(request: Map<String, Any>): LibraryCompilerSession =
            LibraryCompilerSession(parse(snapshotMap(request, "request")), null)

        /** Opens a session with CLI [options] applied to the configuration in [request]. */
        fun openWithOptions(request: Map<String, Any>, options: CompilerOptions?): LibraryCompilerSession =
            LibraryCompilerSession(parse(snapshotMap(request, "request")), options)

        /** Compiles an unused session from [openSession] and closes it. Returns the result map described by [LibraryCompilerApi.compile]. */
        @JvmStatic
        fun compileSession(session: AutoCloseable): Map<String, Any> {
            require(session is LibraryCompilerSession) { "Session was not created by LibraryCompilerApi.openSession" }
            return session.execute().toMap()
        }

        /** Collects a detached documentation snapshot after declaration preparation, then closes the session. */
        @JvmStatic
        fun documentSession(session: AutoCloseable, options: top.mcfpp.doc.DocumentationOptions): Map<String, Any> {
            require(session is LibraryCompilerSession) { "Session was not created by LibraryCompilerApi.openSession" }
            return session.document(options).toMap()
        }

        internal fun annotationCatalog(session: AutoCloseable): List<*>? {
            require(session is LibraryCompilerSession && !session.used && !session.closed)
            session.annotationCatalogOnly = true
            return session.execute().annotations
        }

        private fun parse(input: Map<String, Any>): CompilerRequest {
            require(input["apiVersion"] == 1) { "Unsupported compiler request ABI: ${input["apiVersion"]}" }
            val configuration = (input["configuration"] as? Path)?.toAbsolutePath()?.normalize()
                ?: throw IllegalArgumentException("configuration must be a Path")
            require(Files.isRegularFile(configuration)) { "MCFPP configuration does not exist: $configuration" }
            val host = if ("hostClassLoader" in input) input["hostClassLoader"] as? ClassLoader
                ?: throw IllegalArgumentException("hostClassLoader must be a ClassLoader") else LibraryCompilerApi::class.java.classLoader
            val sharesApi = runCatching { host.loadClass(LibraryCompilerApi::class.java.name) === LibraryCompilerApi::class.java }
                .getOrElse { throw IllegalArgumentException("hostClassLoader cannot see the compiler API", it) }
            require(sharesApi) { "hostClassLoader does not share the compiler API identity" }
            val packages = maps(input["lockedPackages"], "lockedPackages")
            val locked = linkedMapOf<String, String>()
            packages.forEach { pkg ->
                val coordinate = text(pkg, "coordinate")
                require(locked.put(coordinate, text(pkg, "version")) == null) { "Duplicate locked package coordinate: $coordinate" }
            }
            packages.forEach { pkg -> maps(pkg["dependencies"], "lockedPackage.dependencies").forEach { dep ->
                require(locked[text(dep, "coordinate")] == text(dep, "version")) { "Missing or inconsistent locked dependency" }
            } }
            fun identity(value: Map<String, Any>): PackageKey {
                val coordinate = text(value, "coordinate"); val version = text(value, "version")
                require(locked[coordinate] == version) { "Missing or inconsistent lock metadata for $coordinate@$version" }
                return PackageKey(coordinate, version)
            }
            val seen = hashSetOf<LibraryIdentity>()
            val libraries = maps(input["libraries"], "libraries").map { lib ->
                val id = LibraryIdentity(identity(lib), text(lib, "classifier"))
                require(seen.add(id)) { "Duplicate installed library payload: $id" }
                digest(lib)
                val resources = readMap(lib["resources"], "library.resources").mapValues { (entry, bytes) ->
                    require(bytes is ByteArray) { "Library resource $entry must be a byte array" }; bytes
                }
                LibBinReader.Payload(lib["binary"] as? ByteArray ?: throw IllegalArgumentException("library.binary must be a byte array"),
                    lib["moduleJson"] as? ByteArray ?: throw IllegalArgumentException("library.moduleJson must be a byte array"),
                    resources, id, "${id.library.coordinate}@${id.library.version}#${id.classifier}")
            }
            val positions = libraries.mapIndexed { index, lib -> requireNotNull(lib.identity).library.coordinate to index }.toMap()
            libraries.forEachIndexed { index, lib ->
                val pkg = packages.single { it["coordinate"] == requireNotNull(lib.identity).library.coordinate }
                maps(pkg["dependencies"], "lockedPackage.dependencies").forEach { dep ->
                    require(positions[text(dep, "coordinate")]?.let { it < index } != false) { "Installed libraries are not in locked dependency order" }
                }
            }
            fun artifacts(key: String): List<Artifact> {
                val identities = hashSetOf<Pair<PackageKey, String>>()
                return maps(input[key], key).map { value ->
                val identity = identity(value); val classifier = text(value, "classifier")
                require(identities.add(identity to classifier)) { "Duplicate $key artifact: $identity#$classifier" }
                Artifact(identity, classifier,
                    (value["path"] as? Path)?.toAbsolutePath()?.normalize() ?: throw IllegalArgumentException("$key.path must be a Path"), digest(value))
                }
            }
            return CompilerRequest(configuration, libraries, artifacts("plugins"), artifacts("resourcePacks"), artifacts("datapacks"), host)
        }

        private fun text(value: Map<String, Any>, key: String): String = (value[key] as? String)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("$key must be a nonempty String")
        private fun digest(value: Map<String, Any>): ByteArray = (value["sha256"] as? ByteArray)?.also {
            require(it.size == 32) { "sha256 must contain 32 bytes" }
        } ?: throw IllegalArgumentException("sha256 must be a byte array")
        private fun maps(value: Any?, location: String): List<Map<String, Any>> {
            require(value is List<*>) { "$location must be a List" }
            return value.mapIndexed { index, entry -> readMap(entry, "$location[$index]") }
        }
        @Suppress("UNCHECKED_CAST")
        private fun readMap(value: Any?, location: String): Map<String, Any> {
            require(value is Map<*, *> && value.keys.all { it is String }) { "$location must be a Map with String keys" }
            return value as Map<String, Any>
        }
        private fun snapshotMap(value: Any?, location: String): Map<String, Any> = Collections.unmodifiableMap(
            readMap(value, location).mapValues { (key, entry) -> snapshot(entry, "$location.$key") })
        private fun snapshot(value: Any?, location: String): Any = when (value) {
            is String, is Int, is Long, is Boolean, is Path, is ClassLoader -> value
            is ByteArray -> value.copyOf()
            is Map<*, *> -> snapshotMap(value, location)
            is List<*> -> Collections.unmodifiableList(value.mapIndexed { index, entry -> snapshot(entry, "$location[$index]") })
            else -> throw IllegalArgumentException("$location contains a non-JDK ABI value: ${value?.javaClass?.name ?: "null"}")
        }
    }
}
