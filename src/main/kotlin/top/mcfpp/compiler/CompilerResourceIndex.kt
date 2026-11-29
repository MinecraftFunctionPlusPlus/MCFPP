package top.mcfpp.compiler

import top.mcfpp.Project
import top.mcfpp.api.resources.PackResources
import top.mcfpp.api.resources.VanillaResources
import top.mcfpp.api.resources.VanillaPacks
import top.mcfpp.io.DatapackLinker
import top.mcfpp.io.VanillaPackInputs
import top.mcfpp.model.Native
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.util.Module
import top.mcfpp.util.ModuleType
import java.nio.file.Files
import java.nio.file.Path

/** Resolves resource arguments against the inputs of the active compilation. */
internal object CompilerResourceIndex {
    fun contains(kind: String, value: String): Boolean =
        PackResources.key(kind, value)?.let { contains(it) } ?: false

    fun isMissing(kind: String, value: String): Boolean {
        val key = PackResources.key(kind, value) ?: return true
        return !contains(key) && (!key.id().startsWith("minecraft:") || state.vanilla().knows(key.kind()))
    }

    private val state get() = CompilationSession.currentState.resourceIndex

    private fun contains(key: PackResources.Key): Boolean =
        state.vanilla().contains(key) || key in state.packResources() || generated(key)

    private fun generated(key: PackResources.Key): Boolean = when (key.kind()) {
        "function" -> key.id() in Project.config.entrypoints ||
            GlobalScope.localNamespaces[key.id().substringBefore(':')]?.scope
                ?.getFunctionCandidates(key.id().substringAfter(':')).orEmpty()
                .any { it !is Native && it.namespaceID.toString() == key.id() }
        "tag/function" -> key.id() in GlobalScope.functionTags
        else -> false
    }

    internal class State {
        private data class PackInputs(val data: Path?, val assets: Path?, val libraries: List<LibraryInputs>, val dependencies: VanillaPackInputs)
        private data class DependencyInputs(val dependencies: List<VanillaPacks.Dependency>, val version: String)

        private data class LibraryInputs(
            val id: String,
            val path: Path,
            val type: ModuleType,
            val snapshot: SnapshotIdentity,
            val namespaces: List<Pair<String, List<String>>>,
        ) {
            constructor(module: Module) : this(
                module.id,
                module.resourcePath,
                module.type,
                SnapshotIdentity(module.resourceSnapshot),
                (module.base + module.packages.filterValues { it }.keys).map { it.id to it.provides.toList() },
            )
        }

        private class SnapshotIdentity(private val bytes: Map<String, ByteArray>?) {
            override fun equals(other: Any?): Boolean = other is SnapshotIdentity && other.bytes === bytes
            override fun hashCode(): Int = System.identityHashCode(bytes)
        }

        private var pack: Pair<PackInputs, Set<PackResources.Key>>? = null
        private var dependencies: Pair<DependencyInputs, VanillaPackInputs>? = null
        private var vanilla: Pair<String, VanillaResources>? = null

        fun vanilla(): VanillaResources {
            val version = Project.config.version
            return vanilla?.takeIf { it.first == version }?.second ?: VanillaResources.forVersion(version).also {
                vanilla = version to it
            }
        }

        fun packResources(): Set<PackResources.Key> {
            val config = Project.config
            val libraries = if (config.copyImport) Project.modules.map(::LibraryInputs) else emptyList()
            val inputs = PackInputs(config.dataPath, config.assetsPath, libraries, packInputs())
            val existing = pack
            if (existing?.first == inputs) return existing.second

            val resources = buildSet {
                addPackFiles(inputs.data, assets = false)
                addPackFiles(inputs.assets, assets = true)
                DatapackLinker.libraryResources().keys.mapNotNullTo(this) { PackResources.definition(it, false) }
                addAll(inputs.dependencies.definitions)
            }
            pack = inputs to resources
            return resources
        }

        private fun MutableSet<PackResources.Key>.addPackFiles(root: Path?, assets: Boolean) {
            if (root == null || !Files.isDirectory(root)) return
            Files.walk(root).use { paths -> paths.filter(Files::isRegularFile).forEach { file ->
                PackResources.definition(root, file, assets)?.let(::add)
                val relative = root.relativize(file)
                if (assets && relative.nameCount == 2 && file.fileName.toString() == "sounds.json") {
                    addAll(PackResources.sounds(relative.getName(0).toString(), Files.readString(file)).keys)
                }
            } }
        }

        fun packInputs(): VanillaPackInputs {
            val config = Project.config
            val inputs = DependencyInputs(config.packs, config.version)
            return dependencies?.takeIf { it.first == inputs }?.second
                ?: VanillaPackInputs(inputs.dependencies, inputs.version).also { dependencies = inputs to it }
        }

        fun resetPacks() { pack = null; dependencies = null }
    }
}
