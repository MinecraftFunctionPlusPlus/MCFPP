package top.mcfpp.cli

import picocli.CommandLine
import picocli.CommandLine.*
import top.mcfpp.CompilerFlags
import top.mcfpp.CompilerOptions
import top.mcfpp.MCFPP
import top.mcfpp.ProjectConfig
import top.mcfpp.api.library.LibraryCompilerApi
import top.mcfpp.cli.repl.ReplCommand
import top.mcfpp.library.api.LibraryCompilerSession
import top.mcfpp.library.mcfpm.McfpmCliCompiler
import top.mcfpp.compilerCommandLine
import top.mcfpp.util.LogLevel
import top.mcfpp.project.*
import java.io.PrintWriter
import java.io.InputStream
import java.net.URLClassLoader
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.Callable

object ProjectCli {
    fun run(args: Array<String>, out: PrintWriter, err: PrintWriter, directory: Path = Path.of("")): Int =
        run(args, out, err, directory, System.`in`, interactive = true)

    internal fun run(args: Array<String>, out: PrintWriter, err: PrintWriter, directory: Path,
        input: InputStream, interactive: Boolean = false): Int {
        val root = Root(directory.toAbsolutePath().normalize())
        val cli = CommandLine(root).setOut(out).setErr(err)
        cli.addSubcommand("init", Init(root))
        cli.addSubcommand("build", Build(root))
        cli.addSubcommand("repl", Repl(root, input, interactive))
        cli.addSubcommand("submit", Submit(root))
        cli.addSubcommand("doc", Documentation(root))
        cli.addSubcommand("test", TestSources(root))
        cli.addSubcommand("debug", Debug(root))
        cli.addSubcommand("ide-model", IdeModel(root))
        val actions = linkedMapOf("install" to "Prepare locked dependencies without compiling sources.",
            "update" to "Update dependencies within their declared version ranges.",
            "clean" to "Remove project build outputs.")
        for ((name, description) in actions) {
            val command = CommandLine(Action(root, name))
            command.commandSpec.usageMessage().description(description)
            cli.addSubcommand(name, command)
        }
        for ((name, remove) in listOf("add" to false, "remove" to true)) {
            val command = CommandLine(Dependency(root, remove))
            command.commandSpec.usageMessage().description(if (remove) "Remove a direct dependency and refresh its lock." else "Add a direct dependency and install it.")
            cli.addSubcommand(name, command)
        }
        cli.setExecutionExceptionHandler { exception, _, _ ->
            var cause: Throwable = exception
            while (cause is java.lang.reflect.InvocationTargetException && cause.cause != null) cause = cause.cause!!
            err.println("MCFPP: ${cause.message ?: cause.javaClass.name}")
            err.flush()
            if (cause is IllegalArgumentException) 2 else 1
        }
        return cli.execute(*args)
    }

    @Command(name = "mcfpp", description = ["MCFPP projects, dependencies, and builds."], mixinStandardHelpOptions = true,
        version = ["MCFPP ${MCFPP.VERSION} (toolchain ${ProjectDefinition.TOOLCHAIN})"])
    private class Root(val directory: Path) : Callable<Int> {
        @Spec lateinit var spec: Model.CommandSpec
        @Option(names = ["--project"], scope = ScopeType.INHERIT, description = ["Project directory or mcfpp.toml."])
        var project: Path? = null
        @Option(names = ["--offline"], scope = ScopeType.INHERIT, description = ["Forbid network access, including tool downloads."])
        var offline = false
        @Option(names = ["--locked"], scope = ScopeType.INHERIT, description = ["Require current lockfiles without modifying them."])
        var locked = false
        val out: PrintWriter get() = spec.commandLine().out
        val err: PrintWriter get() = spec.commandLine().err
        override fun call(): Int { spec.commandLine().usage(out); return 0 }

        fun <T> withProject(action: (ProjectDefinition) -> T): T {
            val file = ProjectDefinition.find(directory, project)
            val generated = file.parent.resolve(".mcfpp")
            Files.createDirectories(generated)
            return FileChannel.open(generated.resolve("command.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                val lock = channel.tryLock() ?: error("Another MCFPP command is using this project")
                lock.use { action(ProjectDefinition.load(file)) }
            }
        }
    }

    @Command(description = ["Create an MCFPP project."], mixinStandardHelpOptions = true)
    private class Init(val root: Root) : Callable<Int> {
        @Parameters(index = "0", arity = "0..1", defaultValue = ".") lateinit var directory: Path
        @Option(names = ["--mni"], description = ["Include Kotlin MNI sources and tests."]) var mni = false
        override fun call(): Int {
            val project = ProjectTemplates.create(root.directory.resolve(directory), mni)
            root.out.println("Created ${project.file}. Run mcfpp build.")
            return 0
        }
    }

    @Command(description = ["Package a library for Mcfpm review."], mixinStandardHelpOptions = true)
    private class Submit(val root: Root) : Callable<Int> {
        @Option(names = ["--dry-run"], description = ["Build a local submission without uploading or filing an issue."])
        var dryRun = false
        @Option(names = ["--create-issue"], description = ["File the issue with gh instead of opening a prefilled form."])
        var createIssue = false
        override fun call(): Int = root.withProject { project ->
            LibrarySubmission(root.out, root.err).run(project, root.offline, root.locked, dryRun, createIssue)
        }
    }

    @Command(description = ["Prepare dependencies and compile the datapack."], mixinStandardHelpOptions = true)
    private class Build(val root: Root) : Callable<Int> {
        @Mixin var flags = CompilerFlags()
        @Option(names = ["--reuse-build"], negatable = true, description = ["Reuse unchanged local source compilation outputs."])
        var reuseBuild = false
        override fun call(): Int = root.withProject { project ->
            val fileFlags = CompilerFlags()
            val fileArgs = (project.values["args"] as? List<*>)?.filterIsInstance<String>().orEmpty()
            compilerCommandLine(fileFlags).parseArgs(*fileArgs.toTypedArray())
            val level = flags.level ?: fileFlags.level
            val progress = if (level != null && level >= LogLevel.WARN) PrintWriter(java.io.Writer.nullWriter()) else root.err
            ProjectPackages(progress).prepare(project, root.offline, root.locked, mode = "build").use { prepared ->
                prepared.commit()
                val mode = CompilationOutput.select(flags, fileFlags)
                val output = mode.directory(project.output)
                val name = project.values["name"] as? String ?: project.root.fileName.toString()
                val irFiles = (flags.dumpIR ?: fileFlags.dumpIR)?.let { directory ->
                    val path = project.output.resolve(directory).normalize()
                    listOf("01-compiled.ir", "02-optimized.ir", "03-linked.ir").map(path::resolve)
                }.orEmpty()
                fun artifacts(): List<Path> = buildList {
                    if (project.values["noDatapack"] != true || mode != CompilationOutput.BUILD)
                        addAll(mode.packFiles(output, name))
                    if (project.values["noMcLib"] != true) {
                        add(output.resolve("bin.mclib"))
                        add(output.resolve("module.json"))
                        val resources = output.resolve("datapack").resolve(name)
                        if (Files.exists(resources)) add(resources)
                    }
                    addAll(irFiles)
                }
                val cache = if (reuseBuild) CompilationCache.create(project, mode.variant, flags) else null
                val input = cache?.inputFingerprint()
                val cached = cache?.matches(input, artifacts()) == true
                if (!cached) {
                    cache?.invalidate()
                    mode.metadata(output)?.let(Files::deleteIfExists)
                }
                URLClassLoader(prepared.classpath.map { it.toUri().toURL() }.toTypedArray(), LibraryCompilerApi::class.java.classLoader).use { loader ->
                    val options = CompilerOptions().also {
                        it.file = project.file.toFile()
                        it.debug = flags.debug; it.ignoreStdLib = flags.ignoreStdLib; it.isLib = flags.isLib
                        it.maxWhileInline = flags.maxWhileInline; it.printAll = flags.printAll; it.level = flags.level
                        it.dumpIR = flags.dumpIR
                        it.debugInfo = flags.debugInfo
                        it.renderInfo = flags.renderInfo
                        it.runInfo = flags.runInfo
                        it.optimizationLevel = flags.optimizationLevel; it.disabledPasses = flags.disabledPasses
                        it.uuidOrigin = flags.uuidOrigin
                        it.stackLeakCheck = flags.stackLeakCheck
                        it.checkedNbtPath = flags.checkedNbtPath
                        it.checkedMath = flags.checkedMath
                        it.macroMaxDepth = flags.macroMaxDepth; it.macroMaxNodes = flags.macroMaxNodes; it.dumpMacroExpansion = flags.dumpMacroExpansion
                    }
                    val exit = if (cached) 0 else McfpmCliCompiler.compile(options, prepared.compilerRequest(loader), root.err,
                        project.generated.resolve("annotations.json"))
                    if (exit == 0) {
                        if (!cached) cache?.store(input, artifacts())
                        root.out.println(if (cached) "Build is up-to-date: $output" else "Built $output")
                        root.out.println("Data pack: ${output.resolve(name)}")
                        val resourcePack = output.resolve(name + "-resources")
                        if (Files.isDirectory(resourcePack)) root.out.println("Resource pack: $resourcePack")
                        irFiles.forEach { root.out.println("MCFPP IR: $it") }
                    }
                    exit
                }
            }
        }
    }

    @Command(description = ["Compile MCFPP interactively and display generated Minecraft functions."], mixinStandardHelpOptions = true)
    private class Repl(val root: Root, val input: InputStream, val interactive: Boolean) : Callable<Int> {
        @Option(names = ["--mc-version"], description = ["Minecraft target for a standalone session."])
        var version: String? = null

        @Option(names = ["-O", "--optimization-level"], description = ["Optimization level: 0, 1 or 2."])
        var level: Int? = null

        override fun call(): Int {
            if (root.project == null)
                return ReplCommand.run(version ?: ProjectConfig.DEFAULT_VERSION, level, null, null, input, root.out, root.err, interactive)
            require(version == null) { "--project selects the Minecraft target; use --mc-version for a standalone session" }
            require(level == null || level in 0..2) { "Expected optimization level 0, 1 or 2" }
            val context = root.withProject { project ->
                ProjectPackages(root.err).prepare(project, root.offline, root.locked, mode = "build").use { prepared ->
                    val loader = URLClassLoader(prepared.classpath.map { it.toUri().toURL() }.toTypedArray(), LibraryCompilerApi::class.java.classLoader)
                    try {
                        val request = prepared.compilerRequest(loader)
                        prepared.commit()
                        val options = CompilerOptions().also {
                            it.file = project.file.toFile()
                            it.optimizationLevel = level
                            it.debugInfo = false
                            it.renderInfo = false
                            it.runInfo = false
                        }
                        ReplProject(project.values["version"] as? String ?: ProjectConfig.DEFAULT_VERSION, options, request, loader)
                    } catch (failure: Throwable) {
                        runCatching { loader.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                        throw failure
                    }
                }
            }
            return context.loader.use {
                ReplCommand.run(context.version, level, context.options, context.request, input, root.out, root.err, interactive)
            }
        }
    }

    private data class ReplProject(val version: String, val options: CompilerOptions, val request: Map<String, Any>, val loader: URLClassLoader)

    @Command(name = "doc", description = ["Export API documentation after declaration checking."], mixinStandardHelpOptions = true)
    private class Documentation(val root: Root) : Callable<Int> {
        @Option(names = ["--format"], description = ["Output format: html, json, both (default: both)."])
        var format = top.mcfpp.doc.DocumentationFormat.both
        @Option(names = ["--output"], description = ["Destination directory, relative to the project (default: build output/docs)."])
        var output: Path? = null
        @Option(names = ["--include-private"], description = ["Include private project declarations."])
        var includePrivate = false
        @Option(names = ["--include-dependencies"], description = ["Include loaded dependency library APIs."])
        var includeDependencies = false

        override fun call(): Int = root.withProject { project ->
            ProjectPackages(root.err).prepare(project, root.offline, root.locked, mode = "build").use { prepared ->
                prepared.commit()
                URLClassLoader(prepared.classpath.map { it.toUri().toURL() }.toTypedArray(), LibraryCompilerApi::class.java.classLoader).use { loader ->
                    val model = top.mcfpp.doc.DocumentationExport.generate(prepared.compilerRequest(loader),
                        top.mcfpp.doc.DocumentationOptions(includePrivate, includeDependencies))
                    model.warnings.forEach(root.err::println)
                    val destination = output?.let { project.root.resolve(it).normalize() } ?: project.output.resolve("docs")
                    val result = top.mcfpp.doc.DocumentationExport.write(model, destination, format)
                    result.files.forEach { root.out.println("Documentation: $it") }
                    0
                }
            }
        }
    }

    @Command(name = "ide-model", description = ["Prepare dependencies and export the editor project model."], mixinStandardHelpOptions = true)
    private class IdeModel(val root: Root) : Callable<Int> {
        @Option(names = ["--json"], description = ["Emit the versioned JSON model (the default)."])
        var json = false
        override fun call(): Int = root.withProject { project ->
            ProjectPackages(root.err).prepare(project, root.offline, root.locked).use { prepared ->
                val model = IdeProjectModel.create(project, prepared)
                prepared.commit()
                val bytes = com.alibaba.fastjson2.JSON.toJSONBytes(model, com.alibaba.fastjson2.JSONWriter.Feature.PrettyFormat)
                atomicWrite(project.generated.resolve("ide-model.json"), bytes)
                root.out.println(String(bytes, Charsets.UTF_8))
                root.out.flush()
            }
            0
        }
    }

    @Command(mixinStandardHelpOptions = true)
    private class Debug(val root: Root) : Callable<Int> {
        @Option(names = ["--stdio"], required = true, description = ["Serve the Debug Adapter Protocol on stdin/stdout."])
        var stdio = false
        override fun call(): Int {
            val selected = root.project?.let { root.directory.resolve(it).normalize() } ?: root.directory
            val directory = if (Files.isRegularFile(selected)) selected.parent else selected
            val adapter = top.mcfpp.debug.McfppDebugAdapter(directory)
            val dispatch = java.util.concurrent.Executors.newCachedThreadPool { task -> Thread(task, "mcfpp-dap-io").apply { isDaemon = true } }
            val launcher = org.eclipse.lsp4j.debug.launch.DSPLauncher.createServerLauncher(adapter, System.`in`, System.out, dispatch, { it })
            adapter.connect(launcher.remoteProxy)
            try { launcher.startListening().get() } finally { adapter.close(); dispatch.shutdownNow() }
            return 0
        }
    }

    @Command(mixinStandardHelpOptions = true)
    private class TestSources(val root: Root) : Callable<Int> {
        @Option(names = ["--debug-info"], description = ["Compile source tests with debugger metadata."])
        var debugInfo = false
        @Option(names = ["--render-info"], description = ["Compile optimized source tests with render entry metadata."])
        var renderInfo = false
        @Option(names = ["-O", "--optimization-level"], description = ["Optimization level: 0, 1 or 2."])
        var optimizationLevel: Int? = null
        @Option(names = ["--dsb-jar"], description = ["Datapack Sandbox CLI JAR (default: DSB_JAR)."])
        var jar: Path? = System.getenv("DSB_JAR")?.takeIf { it.isNotBlank() }?.let(Path::of)
        @Option(names = ["--dsb-java"], description = ["Java executable for DSB (default: DSB_JAVA or the current JDK)."])
        var java: String = System.getenv("DSB_JAVA")?.takeIf { it.isNotBlank() }
            ?: Path.of(System.getProperty("java.home"), "bin", if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java").toString()
        @Option(names = ["--tests"], description = ["Select MCFPP namespace:function IDs; '*' is a wildcard. Runs MCFPP tests only."])
        var filter: String? = null
        @Option(names = ["--list"], description = ["Compile and list MCFPP tests without executing them or Java tests."])
        var list = false
        @Option(names = ["--teamcity"], description = ["Emit IDE test service messages."])
        var teamcity = false
        @Option(names = ["--reuse-build"], negatable = true, description = ["Reuse unchanged local source test compilation; execute tests in fresh worlds."])
        var reuseBuild = false
        override fun call(): Int = root.withProject { project ->
            val mode = if (list || filter != null) "build" else "test"
            ProjectPackages(root.err).prepare(project, root.offline, root.locked, mode = mode).use { prepared ->
                prepared.commit()
                if (project.mniEnabled && mode == "test") root.out.println("Java tests completed.")
                top.mcfpp.testing.McfppTestRunner(root.out, root.err, teamcity).run(project, prepared,
                    jar?.let { root.directory.resolve(it).normalize() }, java, filter, list, debugInfo, reuseBuild, renderInfo, optimizationLevel)
            }
        }
    }

    @Command(mixinStandardHelpOptions = true)
    private class Action(val root: Root, val action: String) : Callable<Int> {
        override fun call(): Int = root.withProject { project ->
            if (action == "clean") {
                deleteTree(project.output, project.root)
                root.out.println("Cleaned ${project.output}")
            } else {
                require(action != "update" || !root.locked) { "update cannot be used with --locked" }
                ProjectPackages(root.err).prepare(project, root.offline, root.locked, action == "update", action).use { prepared -> prepared.commit() }
                root.out.println("Dependencies ready.")
            }
            0
        }
    }

    @Command(mixinStandardHelpOptions = true)
    private class Dependency(val root: Root, val remove: Boolean) : Callable<Int> {
        @Parameters(index = "0", paramLabel = "COORDINATE") lateinit var coordinate: String
        @Option(names = ["--mni"], description = ["Manage a Java/Maven dependency."]) var mni = false
        @Option(names = ["--configuration"], description = ["Gradle dependency configuration (default: implementation)."])
        var configuration: String? = null
        override fun call(): Int = root.withProject { project ->
            require(!root.locked) { "Dependency changes cannot be used with --locked" }
            require(mni || configuration == null) { "--configuration requires --mni" }
            var next = project.packages
            if (mni) {
                val old = next.mni
                val entries = if (remove) {
                    require(coordinate.count { it == ':' } == 1) { "MNI removal requires group:artifact" }
                    old.filterNot { it.module == coordinate && (configuration == null || it.configuration == configuration) }.also {
                        require(it.size != old.size) { "No matching direct MNI dependency: $coordinate" }
                    }
                } else {
                    val dependency = MniDependency(coordinate, configuration ?: "implementation")
                    old.filterNot { it.module == dependency.module && it.configuration == dependency.configuration } + dependency
                }
                next = next.copy(mni = entries)
            } else {
                val entries = LinkedHashMap(next.mcfpp)
                if (remove) require(entries.remove(coordinate) != null) { "No direct MCFPP dependency: $coordinate" }
                else {
                    val separator = coordinate.indexOf('@')
                    require(separator > 0 && separator < coordinate.lastIndex) { "Use group:name@VERSION_REQUIREMENT" }
                    entries[coordinate.substring(0, separator)] = coordinate.substring(separator + 1)
                }
                next = next.copy(mcfpp = entries)
            }
            val enable = mni && !remove && !project.mniEnabled
            val candidate = (if (enable) project.withMniEnabled() else project).copy(packages = next)
            ProjectPackages(root.err).prepare(candidate, root.offline, false).use { prepared ->
                val writes = linkedMapOf(project.root.resolve("mcfpp-packages.json") to next.bytes())
                if (enable) writes[project.file] = toml(candidate.values).toByteArray()
                prepared.commit(writes)
            }
            if (enable) Files.createDirectories(project.root.resolve("src/main/java"))
            root.out.println(if (remove) "Removed $coordinate" else "Added $coordinate")
            0
        }
    }
}
