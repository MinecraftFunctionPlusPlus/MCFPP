package top.mcfpp.testing

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONWriter
import com.alibaba.fastjson2.JSONObject
import top.mcfpp.CompilerFlags
import top.mcfpp.CompilerOptions
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.library.mcfpm.McfpmCliCompiler
import top.mcfpp.model.Namespace
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.project.*
import java.io.PrintWriter
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.stream.XMLOutputFactory

data class McfppTestCase(val id: String, val function: String, val file: String, val line: Int,
    val disabled: String?, val before: List<String>, val after: List<String>,
    val worldFixtures: List<JSONObject> = listOf(defaultTestWorld()))

/** Compiles main + test sources, then executes each case in a fresh DSB world. */
class McfppTestRunner(private val out: PrintWriter, private val err: PrintWriter, private val teamcity: Boolean = false) {
    fun run(project: ProjectDefinition, prepared: PreparedProject, jar: Path?, java: String,
            filter: String?, list: Boolean, debugInfo: Boolean = false, reuseBuild: Boolean = false, renderInfo: Boolean = false,
            optimizationLevel: Int? = null): Int {
        val tests = project.root.resolve("src/test/mcfpp")
        val hasTests = Files.isDirectory(tests) && Files.walk(tests).use { paths ->
            paths.anyMatch { Files.isRegularFile(it) && it.toString().endsWith(".mcfpp") }
        }
        if (!hasTests) {
            require(filter == null) { "No MCFPP tests match '$filter'" }
            out.println("No MCFPP source tests found.")
            return 0
        }
        val work = project.output.resolve("tests/mcfpp")
        val configRoot = project.root.resolve(project.values["root"] as? String ?: "").normalize()
        val name = project.values["name"] as? String ?: project.root.fileName.toString()
        val options = CompilerOptions().also {
            it.debugInfo = debugInfo
            it.renderInfo = renderInfo
            it.runInfo = false
            it.optimizationLevel = optimizationLevel
        }
        val mode = CompilationOutput.select(options, CompilerFlags())
        val variant = if (mode == CompilationOutput.BUILD) "tests" else "tests-${mode.variant}"
        val staging = if (mode == CompilationOutput.BUILD) work else work.resolve(mode.variant)
        val compiled = mode.directory(work.resolve("compiled"))
        val source = staging.resolve("sources")
        val config = staging.resolve("mcfpp.toml")
        val allCases = staging.resolve("compiled-tests.json")
        val cache = if (reuseBuild) CompilationCache.create(project, variant, options) else null
        val input = cache?.inputFingerprint()
        fun artifacts() = mode.packFiles(compiled, name) + listOf(source, config, allCases)
        var cases: List<McfppTestCase>
        if (cache?.matches(input, artifacts()) == true) {
            cases = JSON.parseArray(Files.readString(allCases)).map { raw ->
                val item = raw as JSONObject
                McfppTestCase(item.getString("id"), item.getString("function"), item.getString("file"), item.getIntValue("line"),
                    item.getString("disabled"), item.getList("before", String::class.java), item.getList("after", String::class.java),
                    item.getJSONArray("worldFixtures")?.filterIsInstance<JSONObject>() ?: listOf(defaultTestWorld()))
            }
            out.println("MCFPP test compilation is up-to-date.")
        } else {
        cache?.invalidate()
        deleteTree(source, project.root)
        Files.createDirectories(source)
        val origins = linkedMapOf<Path, Path>()
        fun copy(root: Path, test: Boolean) {
            if (!Files.isDirectory(root)) return
            Files.walk(root).use { paths -> paths.filter { Files.isRegularFile(it) && it.toString().endsWith(".mcfpp") }.sorted().forEach { input ->
                val relative = root.relativize(input)
                val output = source.resolve(relative).let { if (test) it.resolveSibling("__test__" + it.fileName) else it }
                require(!Files.exists(output)) { "Test source path collision: $input" }
                Files.createDirectories(output.parent)
                Files.copy(input, output)
                origins[output.toAbsolutePath().normalize()] = input.toAbsolutePath().normalize()
            } }
        }
        copy(configRoot.resolve(project.values["sourcePath"] as? String ?: "src/main/mcfpp"), false)
        copy(tests, true)
        val assertions = source.resolve("__mcfpp_test_api.mcfpp")
        require(!Files.exists(assertions)) { "Reserved test source name: ${assertions.fileName}" }
        val api = requireNotNull(javaClass.getResourceAsStream("/testing/assertions.mcfpp")) { "Missing bundled MCFPP test API" }
        api.use { Files.copy(it, assertions) }
        val values = LinkedHashMap(project.values).apply {
            put("name", name)
            put("root", configRoot.toString()); put("sourcePath", source.toString())
            put("targetPath", work.resolve("compiled").toString())
            put("noMcLib", true); put("noDatapack", false)
            // Test packs are executable consumers, including when the project publishes a library.
            put("args", (project.values["args"] as? List<*>)?.filterIsInstance<String>().orEmpty().filterNot { it == "-isLib" })
        }
        atomicWrite(config, toml(values).toByteArray())
        cases = emptyList()
        val register: () -> Unit = {
            val namespace = Namespace("mcfpp.test")
            registerTestAnnotations(namespace)
            GlobalScope.stdNamespaces["mcfpp.test"] = namespace
        }
        val collect: () -> Unit = { cases = discover(origins, project.root) }
        val init = Project.stageProcessor[Project.CompileStage.INIT.ordinal]
        val emitted = Project.stageProcessor[Project.CompileStage.GEN_DATAPACK.ordinal]
        init.add(register); emitted.add(collect)
        val exit = try {
            URLClassLoader(prepared.classpath.map { it.toUri().toURL() }.toTypedArray(), javaClass.classLoader).use { loader ->
                val request = prepared.compilerRequest(loader).toMutableMap().apply { put("configuration", config) }
                options.file = config.toFile()
                McfpmCliCompiler.compile(options, request, err)
            }
        } finally { init.remove(register); emitted.remove(collect) }
        if (exit != 0) return exit
        if (mode == CompilationOutput.DEBUG) remapDebugSources(requireNotNull(mode.metadata(compiled)), origins)
        if (cache != null) {
            atomicWrite(allCases, JSON.toJSONBytes(cases, JSONWriter.Feature.PrettyFormat))
            cache.store(input, artifacts())
        }
        }
        val pattern = filter?.let { glob(it) }
        cases = cases.filter { pattern == null || pattern.matches(it.id) }
        require(cases.isNotEmpty()) { if (filter == null) "No @Test functions found in src/test/mcfpp" else "No MCFPP tests match '$filter'" }
        atomicWrite(work.resolve("discovery.json"), JSON.toJSONBytes(mapOf("schema" to 1, "tests" to cases), JSONWriter.Feature.PrettyFormat))
        if (list) {
            cases.forEach { out.println("${it.id}\t${it.file}:${it.line}" + if (it.disabled != null) "\tDISABLED ${it.disabled}" else "") }
            return 0
        }
        require(cases.all { it.disabled != null } || jar != null && Files.isRegularFile(jar)) {
            "Set --dsb-jar <datapack-sandbox-cli.jar> or DSB_JAR. See https://dbs.afox.moe/workflows/installation.html"
        }
        val version = project.values["version"] as? String ?: ProjectConfig.DEFAULT_VERSION
        event("testSuiteStarted", "name" to "MCFPP")
        val results = try {
            top.mcfpp.api.resources.VanillaPacks.flatCopy(compiled.resolve(name),
                top.mcfpp.api.resources.VanillaPacks.Kind.DATAPACK, version).use { pack ->
                cases.mapIndexed { index, test -> execute(test, index, project, work, pack.path(), jar, java) }
            }
        } finally { event("testSuiteFinished", "name" to "MCFPP") }
        atomicWrite(work.resolve("results.json"), JSON.toJSONBytes(mapOf("schema" to 1, "tests" to results), JSONWriter.Feature.PrettyFormat))
        writeXml(work.resolve("TEST-mcfpp.xml"), results)
        val failed = results.count { it["status"] == "failed" }
        val skipped = results.count { it["status"] == "skipped" }
        out.println("MCFPP tests: ${results.size - failed - skipped} passed, $failed failed, $skipped skipped.")
        out.println("MCFPP test report: ${work.resolve("TEST-mcfpp.xml")}")
        return if (failed == 0) 0 else 1
    }

    private fun remapDebugSources(path: Path, origins: Map<Path, Path>) {
        val metadata = JSON.parseObject(Files.readString(path))
        val sources = metadata.getJSONObject("sources")
        val mapped = linkedMapOf<String, String>()
        sources.keys.forEach { file ->
            val original = origins[Path.of(file).toAbsolutePath().normalize()] ?: Path.of(file)
            mapped[original.toString()] = top.mcfpp.debug.DebugMetadata.hash(original)
        }
        metadata["sources"] = mapped
        metadata.getJSONObject("functions").values.forEach { function ->
            (function as com.alibaba.fastjson2.JSONObject).getJSONArray("locations").forEach { entry ->
                val point = (entry as com.alibaba.fastjson2.JSONObject).getJSONObject("point")
                val original = origins[Path.of(point.getString("file")).toAbsolutePath().normalize()]
                if (original != null) {
                    point["statement"] = point.getString("statement").replace(point.getString("file"), original.toString())
                    point.getString("scope")?.let { point["scope"] = it.replace(point.getString("file"), original.toString()) }
                    point["file"] = original.toString()
                }
                point.getJSONArray("expansion")?.forEach { frame ->
                    val expansion = frame as com.alibaba.fastjson2.JSONObject
                    origins[Path.of(expansion.getString("file")).toAbsolutePath().normalize()]?.let { expansion["file"] = it.toString() }
                }
            }
        }
        atomicWrite(path, JSON.toJSONBytes(metadata, JSONWriter.Feature.PrettyFormat))
    }

    private fun discover(origins: Map<Path, Path>, root: Path): List<McfppTestCase> {
        val functions = mutableListOf<Function>()
        GlobalScope.localNamespaces.values.forEach { it.scope.forEachFunction { f -> functions.add(f) } }
        return functions.filter { f -> f.annotations.any { it is Test } }.map { f ->
            val file = f.declarationFile?.toPath()?.toAbsolutePath()?.normalize()
            val original = origins[file] ?: error("Missing source location for test ${f.identifier}")
            require(original.toString().replace('\\', '/').contains("/src/test/mcfpp/")) { "@Test must be declared in src/test/mcfpp: $original" }
            require(f.annotations.count { it is TestAnnotation && it !is Disabled } == 1) { "Conflicting test lifecycle annotations on ${f.identifier}" }
            fun hooks(before: Boolean) = functions.filter { hook ->
                hook.declarationFile?.toPath()?.toAbsolutePath()?.normalize() == file &&
                    hook.annotations.any { if (before) it is BeforeEach else it is AfterEach }
            }.sortedBy { it.sourceDeclarationContext?.start?.line ?: 0 }.map { it.namespaceID.toString() }
            val world = f.annotations.filterIsInstance<Test>().single().world()?.resolveFixturePaths(root)
            McfppTestCase("${f.namespace}:${f.identifier}", f.namespaceID.toString(), original.toString(),
                f.sourceDeclarationContext?.start?.line ?: f.ast?.start?.line ?: 1,
                f.annotations.filterIsInstance<Disabled>().firstOrNull()?.reason, hooks(true), hooks(false),
                listOfNotNull(defaultTestWorld(), world))
        }.sortedBy { it.id }
    }

    private fun execute(test: McfppTestCase, index: Int, project: ProjectDefinition, work: Path,
                        pack: Path, jar: Path?, java: String): Map<String, Any?> {
        val start = System.nanoTime()
        var status = "skipped"
        var message = test.disabled.orEmpty()
        event("testStarted", "name" to test.id, "locationHint" to "mcfpp://${Path.of(test.file).toUri().rawPath}:${test.line}")
        if (test.disabled == null) {
            var wrapper: Path? = null
            try {
                val directory = Files.createDirectories(work.resolve("cases/$index"))
                val function = pack.resolve("data/mcfpp_test/function/case_$index.mcfunction")
                require(!Files.exists(function)) { "Reserved test function already exists: $function" }
                Files.createDirectories(function.parent)
                Files.writeString(function, (test.before + test.function + test.after).joinToString("\n") {
                    "data modify storage mcfpp:system stack_frame prepend value {}\nfunction $it\ndata remove storage mcfpp:system stack_frame[0]"
                } + "\n")
                wrapper = function
                val manifest = directory.resolve("test.dps.json")
                atomicWrite(manifest, JSON.toJSONBytes(mapOf(
                    "version" to (project.values["version"] ?: ProjectConfig.DEFAULT_VERSION), "packs" to listOf(pack.toString()),
                    "unsupported" to "error", "failOnMissingResources" to true,
                    "defaultPlayerName" to TEST_PLAYER, "world" to testManifestWorld(test.worldFixtures, directory),
                    "steps" to listOf(mapOf("load" to true), mapOf("commands" to listOf(
                        "scoreboard objectives add mcfpp_test dummy", "scoreboard players set #failures mcfpp_test 0")),
                        mapOf("function" to "mcfpp_test:case_$index")),
                    "assertions" to listOf(mapOf("score" to mapOf("target" to "#failures", "objective" to "mcfpp_test", "equals" to 0)))
                ), JSONWriter.Feature.PrettyFormat))
                val report = directory.resolve("dsb-report.json")
                val outputs = directory.resolve("dsb-outputs.jsonl")
                val log = directory.resolve("dsb.log")
                val process = ProcessBuilder(java, "--sun-misc-unsafe-memory-access=allow", "-Dfile.encoding=UTF-8", "-jar", requireNotNull(jar).toAbsolutePath().toString(),
                    "check", manifest.toString(), "--report-file", report.toString(), "--outputs-file", outputs.toString()).directory(project.root.toFile())
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start()
                val code = try { process.waitFor() } catch (interrupted: InterruptedException) {
                    process.destroyForcibly(); Thread.currentThread().interrupt(); throw interrupted
                }
                val result = if (Files.isRegularFile(report)) JSON.parseArray(Files.readString(report)).firstOrNull() as? Map<*, *> else null
                status = if (code == 0 && result?.get("passed") == true) "passed" else "failed"
                if (status == "failed") message = buildString {
                    appendLine("DSB exit code: $code")
                    if (result != null) {
                        result.filterKeys { it in setOf("passed", "messages", "diagnostics") }.forEach { (key, value) ->
                            appendLine("$key: ${JSON.toJSONString(value).take(2000)}")
                        }
                        val assertions = (result["outputs"] as? List<*>).orEmpty().asSequence()
                            .filterIsInstance<Map<*, *>>()
                            .filter { it["command"] == "tellraw" && it["channel"] == "chat" }
                            .mapNotNull { it["text"] as? String }
                            .distinct().take(20)
                        for (text in assertions) appendLine("Test output: ${text.take(500)}")
                    }
                    appendLine("DSB report: $report")
                    appendLine("DSB command outputs: $outputs")
                    append("DSB execution log: $log")
                }
            } catch (failure: Exception) {
                if (failure is InterruptedException) throw failure
                status = "failed"; message = failure.message ?: failure.toString()
            } finally {
                wrapper?.let { Files.deleteIfExists(it) }
            }
        }
        val seconds = (System.nanoTime() - start) / 1_000_000_000.0
        if (status == "failed") event("testFailed", "name" to test.id, "message" to "MCFPP assertion or DSB execution failed", "details" to message)
        if (status == "skipped") event("testIgnored", "name" to test.id, "message" to message)
        event("testFinished", "name" to test.id, "duration" to (seconds * 1000).toLong().toString())
        out.println("${status.uppercase()} ${test.id} (${test.file}:${test.line})" + if (status == "skipped") " $message" else "")
        if (status == "failed") err.println(message)
        out.flush(); err.flush()
        return linkedMapOf("id" to test.id, "file" to test.file, "line" to test.line, "status" to status, "message" to message, "seconds" to seconds)
    }

    private fun writeXml(path: Path, results: List<Map<String, Any?>>) {
        Files.newBufferedWriter(path).use { output ->
            val xml = XMLOutputFactory.newFactory().createXMLStreamWriter(output)
            xml.writeStartDocument("UTF-8", "1.0"); xml.writeStartElement("testsuite")
            xml.writeAttribute("name", "MCFPP"); xml.writeAttribute("tests", results.size.toString())
            xml.writeAttribute("failures", results.count { it["status"] == "failed" }.toString())
            xml.writeAttribute("errors", "0"); xml.writeAttribute("skipped", results.count { it["status"] == "skipped" }.toString())
            results.forEach { result ->
                val id = result["id"].toString()
                xml.writeStartElement("testcase"); xml.writeAttribute("name", id.substringAfter(':'))
                xml.writeAttribute("classname", id.substringBefore(':')); xml.writeAttribute("file", result["file"].toString())
                xml.writeAttribute("line", result["line"].toString()); xml.writeAttribute("time", result["seconds"].toString())
                if (result["status"] != "passed") {
                    xml.writeStartElement(if (result["status"] == "skipped") "skipped" else "failure")
                    xml.writeCharacters(result["message"].toString().filter { it == '\n' || it == '\r' || it == '\t' || it >= ' ' })
                    xml.writeEndElement()
                }
                xml.writeEndElement()
            }
            xml.writeEndElement(); xml.writeEndDocument(); xml.close()
        }
    }

    private fun glob(value: String): Regex = Regex(value.split('*').joinToString(".*") { Regex.escape(it) })

    private fun event(name: String, vararg attributes: Pair<String, String>) {
        if (!teamcity) return
        fun escape(value: String) = value.replace("|", "||").replace("'", "|'").replace("\n", "|n")
            .replace("\r", "|r").replace("[", "|[").replace("]", "|]")
        out.println("##teamcity[$name " + attributes.joinToString(" ") { "${it.first}='${escape(it.second)}'" } + "]")
        out.flush()
    }
}
