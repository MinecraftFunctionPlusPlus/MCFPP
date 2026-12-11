package top.mcfpp.cli

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import java.awt.Desktop
import java.io.PrintWriter
import java.net.URI
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal class SubmissionGithub(
    private val root: Path,
    private val err: PrintWriter = PrintWriter(System.err, true),
) {
    data class Source(val repository: String, val commit: String)

    fun preflight(settings: SubmissionSettings, createIssue: Boolean): Source {
        val source = settings.sourceRepository ?: run {
            val remote = command("git", "remote", "get-url", "origin")
            parseGithubRepository(remote)
                ?: error("Set publish.source-repo to the public GitHub owner/name")
        }
        clean()
        val commit = command("git", "rev-parse", "HEAD")
        check(commit.matches(Regex("[0-9a-f]{40}"))) { "Expected a GitHub commit SHA" }
        val repo = json("repos/$source")
        require(repo.getString("visibility") == "public") { "The source repository must be public so reviewers can download the assets" }
        require(json("repos/$source/commits/$commit").getString("sha") == commit) { "Push the source commit to $source first" }
        if (createIssue) require(json("repos/${settings.issueRepository}").getBooleanValue("has_issues")) {
            "The submission repository does not accept issues"
        }
        return Source(repo.getString("full_name"), commit)
    }

    fun submit(settings: SubmissionSettings, minecraft: String, source: Source, files: List<Path>, createIssue: Boolean): String {
        clean()
        check(command("git", "rev-parse", "HEAD") == source.commit) { "HEAD changed while preparing the submission" }
        val assets = files.associate { it.fileName.toString() to submissionSha256(Files.readAllBytes(it)) }
        val endpoint = "repos/${source.repository}/releases"
        val tag = settings.releaseTag
        val existing = tryJson("$endpoint/tags/${component(tag)}")
        val tagRef = pages("repos/${source.repository}/git/matching-refs/tags/${component(tag)}")
            .firstOrNull { it.getString("ref") == "refs/tags/$tag" }
        if (tagRef != null) require(resolveCommit(source.repository, tagRef.getJSONObject("object")) == source.commit) {
            "Release tag $tag points to a different commit; choose a new library version"
        }
        if (existing == null) {
            val args = mutableListOf("gh", "release", "create", tag, "--repo", source.repository,
                "--target", source.commit, "--title", tag, "--notes", "MCFPP library ${settings.library.version}")
            if ('-' in settings.library.version.substringBefore('+')) args += "--prerelease"
            args += files.map { it.toString() }
            command(*args.toTypedArray())
        } else {
            require(tagRef != null && !existing.getBooleanValue("draft")) { "Publish the existing draft and verify its tag before submitting" }
            val remoteAssets = pages("$endpoint/${existing.getLongValue("id")}/assets").associateBy { it.getString("name") }
            assets.forEach { (name, digest) ->
                remoteAssets[name]?.let { require(it.getString("digest") == "sha256:$digest") {
                    "Release already has different or unverifiable bytes for $name; use a new version"
                } }
            }
            val missing = files.filter { it.fileName.toString() !in remoteAssets }
            if (missing.isNotEmpty()) command(*(listOf("gh", "release", "upload", tag, "--repo", source.repository) + missing.map { it.toString() }).toTypedArray())
        }
        val release = json("$endpoint/tags/${component(tag)}")
        val finalRef = json("repos/${source.repository}/git/ref/tags/${component(tag)}")
        require(resolveCommit(source.repository, finalRef.getJSONObject("object")) == source.commit) { "Published tag does not match the built commit" }
        val remoteAssets = pages("$endpoint/${release.getLongValue("id")}/assets").associateBy { it.getString("name") }
        assets.forEach { (name, digest) -> check(remoteAssets[name]?.getString("digest") == "sha256:$digest") { "GitHub did not confirm the bytes for $name" } }
        val descriptor = "${settings.baseName}.mcfpkg"
        val payload = "${settings.baseName}-${settings.library.classifier}.zip"
        val jar = "${settings.baseName}-mni.jar"
        val hasMni = jar in assets
        val metadata = linkedMapOf(
            "protocol" to if (hasMni) "mcfpp-library/v2" else "mcfpp-library/v1",
            "coordinate" to settings.library.coordinate, "version" to settings.library.version,
            "minecraft" to minecraft, "classifier" to settings.library.classifier, "license" to settings.license,
            "repository" to source.repository, "commit" to source.commit, "release_tag" to tag,
            "descriptor" to descriptor, "descriptor_sha256" to assets.getValue(descriptor),
            "payload" to payload, "payload_sha256" to assets.getValue(payload),
        ).apply {
            if (hasMni) {
                put("mni", jar)
                put("mni_sha256", assets.getValue(jar))
            }
        }
        // Both form and REST submit the same machine-readable field.
        val title = "[MCFPP library] ${settings.library.coordinate}@${settings.library.version}"
        val data = JSON.toJSONString(metadata)
        val searchQuery = "repo:${settings.issueRepository} is:issue in:title \"${title.replace("\"", "\\\"")}\""
        val prior = json("search/issues?q=${component(searchQuery)}&per_page=20")
            .getJSONArray("items")
            ?.mapNotNull { it as? JSONObject }
            ?.firstOrNull { it["pull_request"] == null && it.getString("title") == title }
        if (prior != null) {
            require(prior.getString("body").orEmpty().lineSequence().any { line ->
                line.trim().startsWith('{') && runCatching { JSON.parseObject(line.trim()) == metadata }.getOrDefault(false)
            }) {
                "A different submission already uses this coordinate and version: ${prior.getString("html_url")}"
            }
            return prior.getString("html_url")
        }
        if (createIssue) return command("gh", "issue", "create", "--repo", settings.issueRepository,
            "--title", title, "--body", "### Submission\n\n$data\n")
        val url = "https://github.com/${settings.issueRepository}/issues/new?template=mcfpp_library.yml" +
            "&title=${component(title)}&submission=${component(data)}"
        val opened = try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(URI.create(url))
                true
            } else {
                err.println("Browser launch is not supported in this environment; open the submission URL manually:")
                false
            }
        } catch (failure: Exception) {
            err.println("Could not open browser (${failure.message ?: failure.javaClass.simpleName}); open the submission URL manually:")
            false
        }
        if (!opened) err.println(url)
        return "Review and submit: $url"
    }

    private fun resolveCommit(repo: String, start: JSONObject): String {
        var ref = start
        repeat(8) {
            val sha = ref.getString("sha")
            if (ref.getString("type") == "commit") return sha
            require(ref.getString("type") == "tag") { "Release tag does not resolve to a commit" }
            ref = json("repos/$repo/git/tags/$sha").getJSONObject("object")
        }
        error("Too many nested annotated tags")
    }

    private fun clean() = require(command("git", "status", "--porcelain").isBlank()) {
        "Commit tracked and unignored project inputs before submitting; --dry-run does not require a clean checkout"
    }

    private fun pages(endpoint: String): List<JSONObject> =
        JSON.parseArray(command("gh", "api", "--hostname", "github.com", "--paginate", "--slurp", endpoint))
            .flatMap { page -> (page as List<*>).map { it as JSONObject } }

    private fun json(endpoint: String): JSONObject = JSON.parseObject(command("gh", "api", "--hostname", "github.com", endpoint))

    private fun tryJson(endpoint: String): JSONObject? = try {
        json(endpoint)
    } catch (failure: IllegalStateException) {
        val message = failure.message.orEmpty()
        if ("HTTP 404" in message || "Not Found" in message) null else throw failure
    }

    private fun command(vararg args: String): String {
        val scratch = root.resolve(".mcfpp").also { Files.createDirectories(it) }
        val stdout = Files.createTempFile(scratch, "submit-stdout-", ".log")
        val diagnostic = Files.createTempFile(scratch, "submit-command-", ".log")
        try {
            val process = try {
                ProcessBuilder(*args)
                    .directory(root.toFile())
                    .redirectOutput(stdout.toFile())
                    .redirectError(diagnostic.toFile())
                    .apply {
                        if (args.first() == "gh") environment()["GH_HOST"] = "github.com"
                    }.start()
            } catch (err: java.io.IOException) {
                error("Could not start ${args.first()}; install it and ensure it is on PATH")
            }
            process.outputStream.close()
            if (!process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                error("${args.first()} timed out after ${COMMAND_TIMEOUT_SECONDS}s")
            }
            check(process.exitValue() == 0) {
                "${args.first()} failed: ${Files.readString(diagnostic).trim().take(600)}"
            }
            return Files.readString(stdout).trim()
        } finally {
            Files.deleteIfExists(stdout)
            Files.deleteIfExists(diagnostic)
        }
    }

    private fun component(value: String): String = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")

    companion object {
        private const val COMMAND_TIMEOUT_SECONDS = 60L
        private val githubRemotePattern = Regex(
            "^(?:(?:https?|ssh|git)://(?:[^/@\\s]+@)?github\\.com(?::\\d+)?/|[^/@:\\s]+@github\\.com:)([^/]+/[^/]+?)(?:\\.git)?$"
        )

        internal fun parseGithubRepository(remote: String): String? {
            val trimmed = remote.trim().trimEnd('/')
            val repo = githubRemotePattern.matchEntire(trimmed)?.groupValues?.get(1) ?: return null
            return repo.takeIf {
                it.matches(SubmissionSettings.repositoryPattern) && it.split('/').none { part -> part in setOf(".", "..") }
            }
        }
    }
}
