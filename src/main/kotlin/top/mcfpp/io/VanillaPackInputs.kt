package top.mcfpp.io

import com.alibaba.fastjson2.JSONObject
import top.mcfpp.Project
import top.mcfpp.api.resources.PackResources
import top.mcfpp.api.resources.VanillaPacks
import top.mcfpp.api.resources.VanillaPacks.Kind
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.optimization.mir.LinkedMirProgram
import top.mcfpp.optimization.mir.LinkedMirProgram.Resource
import java.nio.file.Files
import java.nio.file.Path

internal class VanillaPackInputs(dependencies: List<VanillaPacks.Dependency>, version: String) {
    data class Input(val dependency: VanillaPacks.Dependency, val pack: VanillaPacks.Pack) {
        val assets get() = dependency.kind().assets()
        fun origin(relative: String) = "pack '${dependency.id()}' (${pack.origin(relative)})"
    }

    data class Data(val resource: Resource, val input: Input)

    val all = dependencies.map { Input(it, VanillaPacks.open(it, version)) }
    val bundledData = all.filter { it.dependency.bundle() && !it.assets }
    val bundledAssets = all.filter { it.dependency.bundle() && it.assets }
    private val dataBytes by lazy {
        bundledData.associateWith { input ->
            buildMap {
                input.pack.readEntries(input.pack.entries().keys) { relative, stream -> put(relative, stream.readAllBytes()) }
            }
        }
    }

    val definitions: Set<PackResources.Key> by lazy {
        buildSet {
            for (input in all) {
                val paths = input.pack.entries().keys
                paths.mapNotNullTo(this) { PackResources.definition(it, input.assets) }
                input.pack.readEntries(paths.filter { VanillaPacks.soundCatalog(it, input.assets) }) { relative, stream ->
                    addAll(PackResources.sounds(relative.substringBefore('/'), stream.readAllBytes().decodeToString()).keys)
                }
            }
        }
    }
    val namespaces: Set<String> by lazy {
        all.flatMapTo(hashSetOf()) { input -> input.pack.entries().keys.map { it.substringBefore('/') } }
    }

    fun data(lowering: LinkedMirProgram.Lowering, checkConflicts: Boolean): Map<String, Data> = buildMap {
        for ((input, files) in dataBytes) for ((path, bytes) in files) {
            val upper = lowering.resource(path, bytes)
            val previous = get(path)
            val resource = when {
                previous == null -> upper
                isTag(path) -> LinkedMirProgram.merge(previous.resource, upper)
                checkConflicts -> error("Resource conflict at $path between ${previous.input.origin(path)} and ${input.origin(path)}")
                else -> upper
            }
            put(path, Data(resource, input))
        }
    }

    fun link(
        baseline: Map<String, Resource>,
        dependencies: Map<String, Data>,
        userPaths: Set<String>,
        entrypoints: Set<String>,
        checkConflicts: Boolean,
    ): Map<String, Resource> = baseline + dependencies.mapValues { (path, dependency) ->
        val project = baseline[path]
        when {
            project == null -> dependency.resource
            isTag(path) -> {
                val main = (project as? Resource.Json)?.value as? JSONObject ?: error("Invalid project tag: $path")
                val extra = (dependency.resource as? Resource.Json)?.value as? JSONObject ?: error("Invalid dependency tag: ${dependency.input.origin(path)}")
                val combined = LinkedMirProgram.combineTags(main, extra, inheritReplacement = true).value as JSONObject
                Resource.Json(JSONObject(main).apply {
                    this["values"] = combined["values"]
                    if (combined.getBooleanValue("replace")) this["replace"] = true
                })
            }
            !checkConflicts || path in userPaths && path in Project.config.resourceOverrides && path !in entrypoints -> project
            else -> error("Resource conflict at $path between project or library output and ${dependency.input.origin(path)}")
        }
    }

    fun writeAssets(pack: Path, project: Map<String, ByteArray>): List<String> {
        val owners = linkedMapOf<String, Input>()
        for (input in bundledAssets) for (path in input.pack.entries().keys) {
            val previous = owners.putIfAbsent(path, input)
            require(previous == null && path !in project) {
                "Resource conflict at $path between ${previous?.origin(path) ?: "project assets"} and ${input.origin(path)}"
            }
        }
        return bundledAssets.filter { it.pack.entries().isNotEmpty() }.map { input ->
            val directory = input.dependency.overlay()
            val assets = pack.resolve(directory).resolve(Kind.RESOURCEPACK.directory)
            input.pack.readEntries(input.pack.entries().keys) { relative, stream ->
                val file = assets.resolve(relative)
                Files.createDirectories(file.parent)
                Files.copy(stream, file)
            }
            directory
        }
    }

    companion object {
        val current: VanillaPackInputs get() = CompilationSession.currentState.resourceIndex.packInputs()
        private fun isTag(path: String) = path.substringAfter('/').startsWith("tags/") && path.endsWith(".json")
    }
}
