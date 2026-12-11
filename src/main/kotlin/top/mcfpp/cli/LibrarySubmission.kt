package top.mcfpp.cli

import org.tomlj.Toml
import top.mcfpp.CompilerOptions
import top.mcfpp.LibraryPublicationConfig
import top.mcfpp.api.library.LibraryCompilerApi
import top.mcfpp.io.LibBinReader
import top.mcfpp.library.format.*
import top.mcfpp.library.mcfpm.McfpmCliCompiler
import top.mcfpp.library.model.*
import top.mcfpp.project.*
import java.io.PrintWriter
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal class LibrarySubmission(private val out: PrintWriter, private val err: PrintWriter) {
    fun run(project: ProjectDefinition, offline: Boolean, locked: Boolean, dryRun: Boolean, createIssue: Boolean): Int {
        require(!offline || dryRun) { "submit --offline requires --dry-run" }
        require(!createIssue || !dryRun) { "--dry-run cannot create a GitHub issue" }
        val settings = SubmissionSettings.read(project)
        val github = SubmissionGithub(project.root, err)
        val source = if (dryRun) null else github.preflight(settings, createIssue)
        val work = Files.createTempDirectory(project.generated, "submit-")
        try {
            val export = work.resolve("export")
            val candidateJar = if (project.mniEnabled) work.resolve("provider.jar") else null
            val (minecraft, pins, jar) = ProjectPackages(err).prepare(
                project, offline, locked, mode = "build", publicationJar = candidateJar,
            ).use { prepared ->
                val options = CompilerOptions().also {
                    it.file = project.file.toFile()
                    it.submissionOutput = export
                }
                val request = prepared.compilerRequest(LibraryCompilerApi::class.java.classLoader)
                val exit = McfpmCliCompiler.compile(options, request.withSubmissionProvider(settings, candidateJar), err)
                if (exit != 0) return exit
                val model = LibraryModelCodec(listOf(CompoundCodec, NativeCodec)).decode(Files.readAllBytes(export.resolve("bin.mclib")))
                val manifest = model.manifest
                check(manifest.library.coordinate == settings.library.coordinate && manifest.library.version == settings.library.version &&
                    manifest.classifier == settings.library.classifier) { "Exported binary identity does not match [library]" }
                val providers = model.declarations.declarations.mapNotNull { declaration ->
                    when (declaration) {
                        is FunctionDeclaration -> declaration.native?.let { requireSubmissionProvider(it.providerPackage) }
                        is MacroDeclaration -> requireSubmissionProvider(declaration.binding.native.providerPackage)
                        is AnnotationProviderDeclaration -> requireSubmissionProvider(declaration.binding.providerPackage)
                        else -> null
                    }
                }
                val provider = candidateJar?.takeIf { manifest.library in providers }
                val builtin = if (manifest.dependencies.isEmpty()) null else ManifestCodec.decode(requireNotNull(
                    LibraryWire.decode(LibBinReader.builtinForImport(LibraryCompilerApi::class.java.classLoader,
                        manifest.target.minecraftVersion).binary).section(LibrarySectionId.MANIFEST)).payload)
                val dependencies = submissionDependencies(project.packages.mcfpp,
                    manifest.dependencies.filterNot { builtin != null && it.library == builtin.library && it.classifier == builtin.classifier },
                    prepared.lock)
                Triple(manifest.target.minecraftVersion, dependencies, provider)
            }
            val packed = SubmissionPack.create(settings, minecraft, pins, export, jar)
            val destination = project.generated.resolve("submission").resolve(settings.baseName)
            val files = packed.map { (name, bytes) -> destination.resolve(name).also { atomicWrite(it, bytes) } }
            out.println("Prepared ${settings.library.coordinate}@${settings.library.version}")
            files.forEach { out.println(it) }
            if (source != null) out.println(github.submit(settings, minecraft, source, files, createIssue))
            return 0
        } finally {
            deleteTree(work, project.root)
        }
    }
}

private fun requireSubmissionProvider(provider: top.mcfpp.library.syntax.PackageKey?) =
    requireNotNull(provider) { "A native binding is missing its package identity. Enable MNI and use a packaged provider." }

private fun Map<String, Any>.withSubmissionProvider(settings: SubmissionSettings, jar: Path?): Map<String, Any> {
    if (jar == null) return this
    val coordinate = settings.library.coordinate
    val version = settings.library.version
    val provider = Files.readAllBytes(jar)
    require(provider.size <= 64 * 1024 * 1024) { "MNI JAR exceeds the 64 MiB review limit" }
    val packages = getValue("lockedPackages") as List<*>
    require(packages.none { (it as Map<*, *>)["coordinate"] == coordinate }) { "A library cannot depend on its own published coordinate" }
    return this + mapOf(
        "lockedPackages" to packages.plusElement(mapOf("coordinate" to coordinate, "version" to version, "dependencies" to emptyList<Any>())),
        "plugins" to (getValue("plugins") as List<*>).plusElement(mapOf(
            "coordinate" to coordinate, "version" to version, "classifier" to "mni",
            "path" to jar, "sha256" to MessageDigest.getInstance("SHA-256").digest(provider),
        )),
    )
}

internal data class SubmissionSettings(
    val library: LibraryPublicationConfig,
    val license: String,
    val sourceRepository: String?,
    val issueRepository: String,
    val releaseTag: String,
) {
    val baseName = "${library.coordinate.substringAfter(':')}-${library.version}"

    companion object {
        /**
         * Fallback GitHub `owner/name` repository for library review issues when
         * `[publish.github].issue-repo` is omitted. Can be overridden via the JVM property
         * `-Dmcfpp.submission.issueRepo` or environment variable `MCFPP_SUBMISSION_ISSUE_REPO`.
         */
        const val DEFAULT_ISSUE_REPOSITORY = "Alumopper/datapack-index-mcfpm-staging"
        const val ISSUE_REPO_PROPERTY = "mcfpp.submission.issueRepo"
        const val ISSUE_REPO_ENV = "MCFPP_SUBMISSION_ISSUE_REPO"
        val repositoryPattern = Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
        private val tagPattern = Regex("[A-Za-z0-9][A-Za-z0-9_.+-]{0,127}")

        internal fun defaultIssueRepository(): String =
            System.getProperty(ISSUE_REPO_PROPERTY)?.takeIf { it.isNotBlank() }
                ?: System.getenv(ISSUE_REPO_ENV)?.takeIf { it.isNotBlank() }
                ?: DEFAULT_ISSUE_REPOSITORY

        fun read(project: ProjectDefinition): SubmissionSettings {
            val library = table(project.values["library"], "library")
            val publish = table(project.values["publish"], "publish")
            val github = table(publish["github"], "publish.github")
            fun text(map: Map<String, Any?>, key: String): String? = map[key]?.let {
                require(it is String && it.isNotBlank()) { "$key must be a nonempty string" }
                it
            }
            val identity = LibraryPublicationConfig(
                requireNotNull(text(library, "coordinate")) { "Set library.coordinate before submitting" },
                requireNotNull(text(library, "version")) { "Set library.version before submitting" },
                text(library, "classifier") ?: "mcfpp",
            )
            val group = identity.coordinate.substringBefore(':')
            require(group != "local" && group.split('.').none(String::isEmpty) && identity.coordinate.length <= 150 &&
                identity.version.length <= 80 && identity.classifier.length <= 40) { "Use a valid public Maven coordinate and classifier" }
            val license = requireNotNull(text(publish, "license")) { "Set publish.license to the library's SPDX license" }
            require(license.length <= 160 && license.matches(Regex("[A-Za-z0-9][A-Za-z0-9.()+ -]*")) &&
                license.uppercase() !in setOf("NONE", "UNLICENSED", "NOASSERTION")) { "Invalid publish.license" }
            val source = text(publish, "source-repo")
            val issue = text(github, "issue-repo") ?: defaultIssueRepository()
            require(listOfNotNull(source, issue).all { it.matches(repositoryPattern) && it.split('/').none { s -> s in setOf(".", "..") } }) {
                "GitHub repositories must use owner/name"
            }
            val tag = text(github, "release-tag") ?: "v${identity.version}"
            require(tag.matches(tagPattern) && !tag.contains("..") && !tag.endsWith('.') && !tag.endsWith(".lock")) {
                "Invalid publish.github.release-tag"
            }
            return SubmissionSettings(identity, license, source, issue, tag)
        }
    }
}

internal fun submissionDependencies(authored: Map<String, Any?>, used: List<LibraryDependency>, lock: Path): Map<String, Any?> {
    val dependencies = authored.toMutableMap()
    val resolved = Toml.parse(lock)
    check(!resolved.hasErrors()) { "Unable to read the build lock" }
    val packages = resolved.getArray("packages")
    val byId = (0 until (packages?.size() ?: 0)).map { requireNotNull(packages?.getTable(it)) }
        .associateBy { it.getString("id") }
    used.forEach { dependency ->
        val id = dependency.library.coordinate
        val version = dependency.library.version
        val entry = requireNotNull(byId[id]) { "Exported dependency $id@$version is not available from the build lock" }
        val artifacts = entry.getArray("artifacts")
        require(entry.getString("version") == version && (0 until (artifacts?.size() ?: 0)).any {
            val artifact = artifacts?.getTable(it)
            artifact?.getString("type") == "compiler.mcfpp.library" && artifact.getString("classifier") == dependency.classifier
        }) { "Build lock does not contain $id@$version#${dependency.classifier}" }
        val original = (authored[id] as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }.orEmpty()
        val features = entry.getArray("features")
        val selected = (0 until (features?.size() ?: 0)).map { requireNotNull(features?.getString(it)) }
        dependencies[id] = original + mapOf("version" to version, "optional" to false, "features" to selected)
    }
    return dependencies.toSortedMap()
}

/** Calls the bundled Mcfpm codecs without imposing its Kotlin ABI on the compiler. */
private object SubmissionPack {
    private inline fun <T> invokeMcfpm(block: () -> T): T = try {
        block()
    } catch (failure: java.lang.reflect.InvocationTargetException) {
        throw failure.targetException ?: failure
    }

    fun create(settings: SubmissionSettings, minecraft: String, dependencies: Map<String, Any?>, export: Path,
               provider: Path?): Map<String, ByteArray> {
        val zipType = Class.forName("moe.afox.mcfpm.core.ReproducibleZip")
        val zip = invokeMcfpm {
            zipType.getMethod("fromDirectory", Path::class.java)
                .invoke(zipType.getField("INSTANCE").get(null), export) as ByteArray
        }
        require(zip.size <= 64 * 1024 * 1024) { "Library ZIP exceeds the 64 MiB review limit" }
        val jar = provider?.let(Files::readAllBytes)
        val library = mapOf("type" to "compiler.mcfpp.library", "classifier" to settings.library.classifier,
            "extension" to "zip", "sha256" to submissionSha256(zip), "size" to zip.size)
        val artifacts = if (jar == null) listOf(library) else listOf(
            library + ("requires" to listOf("jvm.plugin:mni")),
            mapOf("type" to "jvm.plugin", "classifier" to "mni", "extension" to "jar",
                "sha256" to submissionSha256(jar), "size" to jar.size, "executable" to true),
        )
        val manifest = toml(mapOf("schema" to 1,
            "package" to mapOf("id" to settings.library.coordinate, "version" to settings.library.version,
                "license" to settings.license, "minecraft" to minecraft),
            "dependencies" to dependencies,
            "artifacts" to artifacts))
        val manifestCodec = Class.forName("moe.afox.mcfpm.core.PackageManifestCodec")
        val model = invokeMcfpm {
            manifestCodec.getMethod("decode", String::class.java).invoke(manifestCodec.getField("INSTANCE").get(null), manifest)
        }
        val canonical = Class.forName("moe.afox.mcfpm.model.CanonicalJson")
        val descriptor = invokeMcfpm {
            canonical.getMethod("encodeManifest", model.javaClass).invoke(canonical.getField("INSTANCE").get(null), model) as ByteArray
        }
        require(descriptor.size <= 1024 * 1024) { "Descriptor exceeds the 1 MiB review limit" }
        return buildMap {
            put("${settings.baseName}.mcfpkg", descriptor)
            put("${settings.baseName}-${settings.library.classifier}.zip", zip)
            jar?.let { put("${settings.baseName}-mni.jar", it) }
        }
    }
}

internal fun submissionSha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
