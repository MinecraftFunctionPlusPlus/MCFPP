package top.mcfpp.io

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import top.mcfpp.optimization.mir.LinkedMirProgram
import top.mcfpp.optimization.mir.LinkedMirProgram.Resource
import top.mcfpp.Project
import top.mcfpp.api.resources.PackResources
import top.mcfpp.api.resources.PackFormat
import top.mcfpp.api.resources.VanillaPacks
import top.mcfpp.api.resources.VanillaPacks.Kind
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.antlr.mcfppParserBaseVisitor
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator

/** Assemble in a staging directory. A failed resource check keeps the previous installable packs. */
internal object PackAssembly {
    fun read(root: Path?): Map<String, ByteArray> {
        return files(root).mapValues { (_, file) -> Files.readAllBytes(file) }
    }

    private fun files(root: Path?): Map<String, Path> {
        if (root == null || !Files.isDirectory(root)) return emptyMap()
        return Files.walk(root).use { paths -> paths.filter(Files::isRegularFile).sorted().toList()
            .associateBy { root.relativize(it).joinToString("/") } }
    }

    fun mergeData(
        emitted: Map<String, Resource>,
        libraries: Map<String, Resource>,
        user: Map<String, Resource>,
        entrypoints: Map<String, Resource>,
    ): Map<String, Resource> {
        entrypoints.keys.forEach { require(it !in emitted) { "Entrypoint conflicts with generated resource: $it" } }
        val generated = emitted + entrypoints
        val result = generated.toMutableMap()
        user.forEach { (path, resource) ->
            val lower = generated[path] ?: libraries[path]
            if (lower != null && "/tags/" in path && path.endsWith(".json")) {
                val lowerTag = (lower as Resource.Json).value as? JSONObject ?: error("Invalid inherited tag: $path")
                val upperTag = (resource as Resource.Json).value as? JSONObject ?: error("Invalid project tag: $path")
                result[path] = LinkedMirProgram.combineTags(lowerTag, upperTag, inheritReplacement = false)
            } else {
                require(lower == null || path in Project.config.resourceOverrides) {
                    "Resource conflicts with compiler output: $path. Rename it or explicitly list it in resourceOverrides."
                }
                require(path !in entrypoints) { "Cannot replace exported entrypoint: $path" }
                result[path] = resource
            }
        }
        return result.toSortedMap()
    }

    fun validate(data: Path, assets: Path) {
        val version = Project.config.version
        val dependencies = VanillaPackInputs.current
        val dependencyNamespaces = dependencies.namespaces
        val dataPack = VanillaPacks.open(data, Kind.DATAPACK, version)
        val assetPack = assets.takeIf(Files::isDirectory)?.let { VanillaPacks.open(it, Kind.RESOURCEPACK, version) }
        val definitions = linkedSetOf<PackResources.Key>()
        val ownNamespaces = linkedSetOf<String>()
        fun collect(pack: VanillaPacks.Pack) {
            val client = pack.kind().assets()
            val paths = pack.entries().keys
            paths.forEach { relative ->
                PackResources.definition(relative, client)?.let { definitions += it; ownNamespaces += it.id().substringBefore(':') }
            }
            pack.readEntries(paths.filter { VanillaPacks.soundCatalog(it, client) }) { relative, stream ->
                definitions += PackResources.sounds(relative.substringBefore('/'), stream.readAllBytes().decodeToString()).keys
            }
        }
        collect(dataPack)
        assetPack?.let(::collect)
        definitions += dependencies.definitions
        ownNamespaces += dependencyNamespaces
        val errors = arrayListOf<String>()
        fun checkReferences(file: String, text: String, refs: List<PackResources.Reference>, namespaces: Set<String>, startLine: Int = 1) {
            refs.filter { !it.optional() && it.key().id().substringBefore(':') != "minecraft" &&
                it.key().id().substringBefore(':') in namespaces && it.key() !in definitions }.forEach {
                errors += "$file:${text.take(it.start()).count { c -> c == '\n' } + startLine}: missing ${it.key().kind()} ${it.key().id()}"
            }
        }
        fun check(pack: VanillaPacks.Pack, paths: Set<String>, origin: (String) -> String) {
            val client = pack.kind().assets()
            pack.readEntries(paths.filter { it.endsWith(".json") || it.endsWith(".mcfunction") }) { relative, stream ->
                val file = origin(relative)
                val text = stream.readAllBytes().decodeToString()
                if (relative.endsWith(".json")) require(JSON.isValid(text)) { "Invalid JSON resource: $file" }
                val owner = PackResources.definition(relative, client)
                val refs = if (VanillaPacks.soundCatalog(relative, client)) PackResources.soundReferences(text)
                    else if (owner != null) PackResources.references(text, owner, false) else emptyList()
                checkReferences(file, text, refs, ownNamespaces)
            }
        }
        val authoredData = files(Project.config.dataPath).keys
        val bundledData = dependencies.bundledData.flatMap { it.pack.entries().keys }.toSet()
        check(dataPack, (authoredData + bundledData).intersect(dataPack.entries().keys)) { relative ->
            if (relative in authoredData) Project.config.dataPath!!.resolve(relative).toString()
            else dependencies.bundledData.last { relative in it.pack.entries() }.origin(relative)
        }
        assetPack?.let { pack -> check(pack, pack.entries().keys) { relative ->
            dependencies.bundledAssets.firstOrNull { relative in it.pack.entries() }?.origin(relative)
                ?: Project.config.assetsPath!!.resolve(relative).toString()
        } }
        dependencies.all.filterNot { it.dependency.bundle() }.forEach { check(it.pack, it.pack.entries().keys, it::origin) }
        if (dependencyNamespaces.isNotEmpty()) for ((file, tree) in Project.trees) {
            object : mcfppParserBaseVisitor<Unit>() {
                override fun visitOrgCommand(ctx: mcfppParser.OrgCommandContext) {
                    val parts = ctx.orgCommandContent()
                    if (parts.all { it.OrgCommandText() != null }) {
                        val text = parts.joinToString("") { it.OrgCommandText().text }
                        checkReferences(file.absolutePath, text, PackResources.references(text, null, false),
                            dependencyNamespaces, ctx.start.line)
                    } else visitChildren(ctx)
                }
            }.visit(tree)
        }
        require(errors.isEmpty()) { errors.distinct().joinToString("\n") }
    }

    fun resourceMetadata(version: String, description: String, overlays: List<String> = emptyList()): String =
        metadata(version, description, true, overlays)

    fun metadata(version: String, description: String, assets: Boolean, overlays: List<String>): String {
        val format = PackFormat.forVersion(version, assets)
        val modern = PackFormat.modern(version)
        val pack = linkedMapOf<String, Any>("description" to description)
        if (modern) {
            pack["min_format"] = format.pair()
            pack["max_format"] = format.pair()
        } else pack["pack_format"] = format.major()
        val metadata = linkedMapOf<String, Any>("pack" to pack)
        if (overlays.isNotEmpty()) {
            val fields = if (modern) mapOf("min_format" to format.pair(), "max_format" to format.pair())
                else mapOf("formats" to format.major())
            metadata["overlays"] = mapOf("entries" to overlays.map { mapOf("directory" to it) + fields })
        }
        return JSON.toJSONString(metadata)
    }

    fun publish(output: Path, stage: Path, names: List<String>) {
        val backup = Files.createTempDirectory(output, ".mcfpp-previous-")
        val installed = arrayListOf<String>()
        val saved = arrayListOf<String>()
        try {
            names.forEach { name ->
                val destination = output.resolve(name)
                if (Files.exists(destination)) { movePack(destination, backup.resolve(name)); saved += name }
                if (Files.exists(stage.resolve(name))) { movePack(stage.resolve(name), destination); installed += name }
            }
        } catch (failure: Exception) {
            var restored = true
            installed.forEach { name -> runCatching { delete(output.resolve(name)) }.onFailure { restored = false; failure.addSuppressed(it) } }
            saved.forEach { name -> runCatching { movePack(backup.resolve(name), output.resolve(name)) }.onFailure { restored = false; failure.addSuppressed(it) } }
            if (restored) delete(backup)
            throw failure
        }
        delete(backup)
    }

    /** Windows can briefly deny directory renames while newly written files are being scanned. */
    private fun movePack(source: Path, target: Path) {
        repeat(4) { attempt ->
            try {
                Files.move(source, target)
                return
            } catch (denied: AccessDeniedException) {
                if (attempt == 3) throw denied
                try {
                    Thread.sleep(50L shl attempt)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    denied.addSuppressed(interrupted)
                    throw denied
                }
            }
        }
    }

    fun delete(path: Path) {
        if (Files.exists(path)) Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }
}
