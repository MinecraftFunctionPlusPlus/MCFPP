package top.mcfpp.project

import com.alibaba.fastjson2.JSON
import top.mcfpp.CompilerFlags
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** Opt-in reuse of complete outputs for projects whose inputs are local and declared. */
internal class CompilationCache private constructor(
    private val project: ProjectDefinition,
    variant: String,
    flags: CompilerFlags,
    private val compiler: String,
) {
    private val stamp = project.generated.resolve("compilation-cache/$variant.json")
    // CLI behavior overrides are compiler flags; the TOML table and args are hashed with project.file.
    private val options = JSON.toJSONString(CompilerFlags::class.java.declaredFields.filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
        .sortedBy { it.name }.associate { it.isAccessible = true; it.name to it.get(flags) })

    fun inputFingerprint(): String? {
        val root = project.root.resolve(project.values["root"] as? String ?: "").normalize()
        val inputs = listOf(project.file, project.root.resolve("mcfpp-packages.json"), project.root.resolve("mcfpp.lock"),
            root.resolve(project.values["sourcePath"] as? String ?: "src/main/mcfpp"), project.root.resolve("src/test/mcfpp"),
            root.resolve(project.values["dataPath"] as? String ?: "src/main/resources/data"),
            root.resolve(project.values["assetsPath"] as? String ?: "src/main/resources/assets"))
        val packs = project.packs.map { it.path() }
        if (packs.any { project.output.startsWith(it) }) return null
        return digest(inputs + packs, "mcfpp-compilation-v2\n$compiler\n$options")
    }

    fun matches(input: String?, outputs: List<Path>): Boolean = input != null && runCatching {
        val previous = JSON.parseObject(Files.readString(stamp))
        previous.getString("input") == input && outputs.all(Files::exists) && previous.getString("output") == digest(outputs, "outputs")
    }.getOrDefault(false)

    fun invalidate() { Files.deleteIfExists(stamp) }

    fun store(input: String?, outputs: List<Path>) {
        if (input == null || input != inputFingerprint() || outputs.any { !Files.exists(it) }) return
        val output = digest(outputs, "outputs") ?: return
        atomicWrite(stamp, JSON.toJSONBytes(mapOf("input" to input, "output" to output)))
    }

    companion object {
        private val compilerIdentity by lazy {
            val path = Path.of(CompilerFlags::class.java.protectionDomain.codeSource.location.toURI())
            digest(listOf(path), "compiler")
        }

        fun create(project: ProjectDefinition, variant: String, flags: CompilerFlags, compiler: String? = null): CompilationCache? {
            // Native providers and imported local libraries may read undeclared inputs.
            if (project.mniEnabled || project.packages.mcfpp.isNotEmpty() ||
                listOf("includes", "jars", "stdLib").any { project.values.containsKey(it) }) return null
            return CompilationCache(project, variant, flags, compiler ?: compilerIdentity ?: return null)
        }

        private fun digest(roots: List<Path>, prefix: String): String? = runCatching {
            val hash = MessageDigest.getInstance("SHA-256")
            fun text(value: String) { hash.update(value.toByteArray()); hash.update(0.toByte()) }
            text(prefix)
            for (root in roots) {
                text(root.toAbsolutePath().normalize().toString())
                if (!Files.exists(root)) { text("missing"); continue }
                val files = if (Files.isDirectory(root)) Files.walk(root).use { it.sorted().toList() } else listOf(root)
                if (files.any(Files::isSymbolicLink)) return@runCatching null
                for (file in files) {
                    if (!Files.isRegularFile(file)) continue
                    text(root.relativize(file).toString())
                    Files.newInputStream(file).use { stream ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) { val size = stream.read(buffer); if (size < 0) break; hash.update(buffer, 0, size) }
                    }
                    hash.update(0.toByte())
                }
            }
            hash.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }
}
