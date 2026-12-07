package top.mcfpp.library.compiler

import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.command.TargetCapabilities
import top.mcfpp.command.FloatBackend
import top.mcfpp.compile
import top.mcfpp.io.LibBinWriter
import top.mcfpp.util.LogLevel
import top.mcfpp.util.LogProcessor
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Rebuild source declarations and their owned resources together for each supported target. */
object BuiltinLibraryGenerator {
    private val libraryData = Path.of("datapack", "stdlib", "data")
    private val legacyVectorPackage = Path.of("math.3vec_float")
    private val floatInit = Path.of("math.float", "function", "hpo", "init.mcfunction")

    @JvmStatic
    fun main(args: Array<String>) {
        val root = Path.of(args[0]).toAbsolutePath().normalize()
        val bundle = root.resolve("src/main/resources/datapack")
        val module = Files.readAllBytes(bundle.resolve("module.json"))
        val targets = args.drop(1).ifEmpty { TargetCapabilities.supportedVersions.toList() }
        require(targets.all { it in TargetCapabilities.supportedVersions })
        LogProcessor.level = LogLevel.INFO
        for (target in targets) {
            val nativeVectors = TargetCapabilities.forVersion(target)?.floatBackend == FloatBackend.NUMBER_PROVIDER
            CompileSettings.ignoreStdLib = true
            CompileSettings.isLib = true
            val output = bundle.resolve("targets/$target")
            val work = Files.createDirectories(root.resolve("build/stdlib-rebuild"))
            val staging = work.resolve(target)
            val sourceData = bundle.resolve("stdlib/data")
            val filteredData = if (nativeVectors) Files.createTempDirectory(work, "$target-data-") else null
            try {
                if (filteredData != null) prepareNativeVectorData(sourceData, filteredData)
                compile(ProjectConfig(version = target, rootNamespace = "mcfpp", root = root, name = "stdlib",
                    sourcePath = root.resolve("src/main/mcfpp"), dataPath = filteredData ?: sourceData,
                    targetPath = staging, copyImport = false, noDatapack = true, noMcLib = true))
                check(Project.errorCount == 0) { "Standard library compilation failed for $target" }
                Project.compileStage = Project.CompileStage.GEN_INDEX
                Project.libraryImportSession?.prepareInitializers()
                LibBinWriter.withStagedExport(staging.toString()) { complete ->
                    // Copy from staging because Windows scanners can hold fresh directory handles.
                    val manifest = if (nativeVectors) String(module, Charsets.UTF_8).lineSequence()
                        .filterNot { it.trimStart().startsWith("\"math.3vec_float\":") }.joinToString("\n")
                        .toByteArray(Charsets.UTF_8) else module
                    Files.write(complete.resolve("module.json"), manifest)
                    copyChanged(complete, output)
                    if (nativeVectors) removeDirectory(output.resolve(libraryData).resolve(legacyVectorPackage))
                }
                Project.stageProcessor[Project.CompileStage.GEN_INDEX.ordinal].forEach { it() }
            } finally {
                filteredData?.let(::removeDirectory)
            }
            if (target == "1.21.8") {
                Files.copy(output.resolve("bin.mclib"), bundle.resolve("bin.mclib"), REPLACE_EXISTING)
                copyChanged(output.resolve("datapack/stdlib/data"), bundle.resolve("datapack/stdlib/data"))
            }
            println("Rebuilt stdlib for Minecraft $target")
        }
    }

    private fun prepareNativeVectorData(source: Path, destination: Path) {
        copyChanged(source, destination, except = legacyVectorPackage)
        val init = destination.resolve(floatInit)
        val commands = Files.readString(init).replace(Regex("(?m)^#浮点数三维向量\\R(?:scoreboard objectives add 3vec_float_[^\\r\\n]*\\R)+\\R"), "")
        Files.writeString(init, commands)
    }

    private fun removeDirectory(path: Path) {
        if (!Files.exists(path)) return
        val files = Files.walk(path).use { it.sorted(Comparator.reverseOrder()).toList() }
        files.forEach(Files::delete)
    }

    private fun copyChanged(source: Path, destination: Path, except: Path? = null) {
        Files.walk(source).use { paths -> paths.filter(Files::isRegularFile).forEach { file ->
            val relative = source.relativize(file)
            if (except != null && relative.startsWith(except)) return@forEach
            val target = destination.resolve(relative)
            Files.createDirectories(target.parent)
            if (!Files.isRegularFile(target) || Files.mismatch(file, target) != -1L)
                Files.copy(file, target, REPLACE_EXISTING)
        } }
    }
}
