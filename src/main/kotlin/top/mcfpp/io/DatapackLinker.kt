package top.mcfpp.io

import top.mcfpp.Project
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.optimization.mir.LinkedMirProgram
import top.mcfpp.optimization.mir.LinkedMirProgram.Resource
import top.mcfpp.model.Native
import top.mcfpp.model.scope.GlobalScope
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator

/** Link generated commands and resource references into one self-contained datapack. */
internal object DatapackLinker {
    data class Plan(val retained: Map<String, String>, val omitted: Set<String>)

    private val lifecycleTags = listOf("minecraft/tags/function/load.json", "minecraft/tags/function/tick.json")

    private fun roots(
        resources: Map<String, Resource>, user: Map<String, Resource>, exported: Map<String, Resource>,
        functions: List<top.mcfpp.model.function.Function>,
    ): Map<String, String> = buildMap {
        putAll(PackEntrypoints.sourceRoots(functions))
        exported.keys.forEach { put(it, "exported entrypoint") }
        lifecycleTags.filter { it in resources }.forEach { put(it, "lifecycle tag") }
        user.keys.filter { LinkedMirProgram.functionId(it) == null }.forEach { put(it, "project resource") }
    }

    fun libraryResources(): Map<String, ByteArray> {
        if (!Project.config.copyImport || Project.modules.isEmpty()) return emptyMap()
        val resources = linkedMapOf<String, ByteArray>()
        for (module in Project.modules) {
            val snapshot = module.resources()
            if (snapshot != null) {
                resources.putAll(snapshot)
            } else {
                val staging = Files.createTempDirectory("mcfpp-link-")
                try {
                    module.extract(staging)
                    resources.putAll(read(staging))
                } finally {
                    Files.walk(staging).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
                }
            }
        }
        return resources
    }

    private fun read(root: Path): Map<String, ByteArray> {
        if (!Files.isDirectory(root)) return emptyMap()
        return Files.walk(root).use { paths -> paths.filter(Files::isRegularFile).sorted().toList()
            .associate { root.relativize(it).joinToString("/") to Files.readAllBytes(it) } }
    }

    internal fun merge(libraries: Map<String, ByteArray>, generated: Map<String, ByteArray>): Map<String, ByteArray> {
        fun decode(resources: Map<String, ByteArray>) = resources.mapValues { (path, bytes) -> LinkedMirProgram.decode(path, bytes) }
        return mergeResources(decode(libraries), decode(generated)).mapValues { (_, resource) -> resource.encode() }
    }

    private fun mergeResources(libraries: Map<String, Resource>, generated: Map<String, Resource>): Map<String, Resource> =
        libraries + generated.mapValues { (path, resource) ->
            if ("/tags/" in path && path.endsWith(".json")) LinkedMirProgram.merge(libraries[path], resource) else resource
        }

    fun resolve(resources: Map<String, ByteArray>, roots: Map<String, String>): Plan =
        LinkedMirProgram.fromBytes(resources).resolve(roots)

    /** Demand before startup commands are appended, so initialization cannot make itself reachable. */
    fun runtimeCommands(): top.mcfpp.backend.RuntimeDemand {
        val lowering = CompilationSession.currentState.mirLowering
        val resources = libraryResources().mapValues { (path, bytes) -> lowering.resource(path, bytes) }.toMutableMap()
        val config = Project.config
        val functions = FunctionInventory.all()
        functions.filterNot { it is Native }.forEach { function ->
            val path = LinkedMirProgram.functionPath(function.namespaceID.toString())
            if (function.commands.isNotEmpty()) resources[path] = lowering.function(function)
        }
        for ((name, body) in Project.macroFunction)
            resources[LinkedMirProgram.functionPath(top.mcfpp.command.macroResourceId(name))] = lowering.macro(body)
        for (tag in GlobalScope.functionTags.values) {
            val path = "${tag.namespace}/tags/function/${tag.identifier}.json"
            val resource = lowering.json(tag.tagJSON)
            resources[path] = LinkedMirProgram.merge(resources[path], resource)
        }
        val raw = PackAssembly.read(config.dataPath).mapValues { (path, bytes) -> lowering.resource(path, bytes) }
        val exported = PackEntrypoints.mirResources(lowering)
        resources.putAll(mergeResources(resources, raw + exported))
        val packs = VanillaPackInputs.current
        val dependencies = packs.data(lowering, checkConflicts = false)
        val roots = roots(resources, raw, exported, functions) + dependencies.keys.associateWith { "bundled datapack" }
        val program = LinkedMirProgram.fromResources(packs.link(resources, dependencies, raw.keys, exported.keys, checkConflicts = false))
        val plan = program.resolve(roots)
        return top.mcfpp.backend.RuntimeDemand(plan.retained.keys.asSequence()
            .mapNotNull { program.resource(it) as? Resource.FunctionBody }
            .flatMap { body -> body.body.asSequence().map(top.mcfpp.optimization.mir.MirCodec::render) }.toList())
    }

    fun link(data: Path, emitted: Map<String, Resource>): List<String> {
        val config = Project.config
        val lowering = CompilationSession.currentState.mirLowering
        val libraries = libraryResources().mapValues { (path, bytes) -> lowering.resource(path, bytes) }
        val user = PackAssembly.read(config.dataPath).mapValues { (path, bytes) -> lowering.resource(path, bytes) }
        val entrypoints = PackEntrypoints.mirResources(lowering)
        val overrides = user.keys + config.resourceOverrides
        val generated = PackAssembly.mergeData(emitted, libraries, user, entrypoints)
        val baseline = mergeResources(libraries, generated)
        val packs = VanillaPackInputs.current
        val dependencies = packs.data(lowering, checkConflicts = true)
        val overlayPaths = dependencies.filterKeys { it !in baseline }
        val program = LinkedMirProgram.fromResources(packs.link(baseline, dependencies, user.keys, entrypoints.keys, checkConflicts = true))
        val functions = FunctionInventory.all()
        val roots = roots(baseline, user, entrypoints, functions) + dependencies.keys.associateWith { "bundled datapack" }
        val initial = program.resolve(roots)
        program.retain(initial.retained.keys)
        if (!config.debugInfo) {
            val writable = generated.keys.intersect(initial.retained.keys).asSequence().filter { it !in overrides }
                .mapNotNull(LinkedMirProgram::functionId).toSet()
            val local = functions.filter { it.namespace in GlobalScope.localNamespaces }.mapTo(hashSetOf()) { it.namespaceID.toString() }
            val privateHelpers = writable - roots.keys.mapNotNull(LinkedMirProgram::functionId).toSet()
            program.optimize(writable, local, functions, Project.projectLoadOrNull?.namespaceID?.toString(),
                config.optimization, privateHelpers, overlayPaths.keys.mapNotNullTo(hashSetOf(), LinkedMirProgram::functionId),
                entrypoints.keys.mapNotNullTo(hashSetOf(), LinkedMirProgram::functionId))
        }
        val plan = if (config.debugInfo) initial else program.resolve(roots)
        val byPath = functions.associateBy { LinkedMirProgram.functionPath(it.namespaceID.toString()) }
        plan.retained.keys.forEach { path ->
            val root = overlayPaths[path]?.input?.dependency?.overlay()?.let { data.parent.resolve(it).resolve("data") } ?: data
            val output = root.resolve(path).normalize()
            require(output.startsWith(root.normalize())) { "Invalid datapack resource path: $path" }
            Files.createDirectories(output.parent)
            val resource = program.resource(path)!!
            val contents = if (!config.debugInfo && config.commentLevel <= top.mcfpp.command.CommentLevel.INFO &&
                resource is Resource.FunctionBody && path in emitted && path !in overrides) {
                DatapackComments.render(path, byPath[path], resource)
            } else resource.encode()
            Files.write(output, contents)
        }
        IrTextDump.link(plan.copy(omitted = initial.omitted + (initial.retained.keys - plan.retained.keys)))
        val used = overlayPaths.values.mapTo(hashSetOf()) { it.input }
        return packs.bundledData.filter { it in used }.map { it.dependency.overlay() }
    }
}
