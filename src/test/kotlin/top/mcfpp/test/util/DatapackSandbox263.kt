package top.mcfpp.test.util

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal object DatapackSandbox263 {
    val jar: Path = Path.of("../mcfpp-language-support/intellij-plugin/src/main/resources/dps/datapack-sandbox-cli.jar")
        .toAbsolutePath().normalize()

    fun snapshot(root: Path, pack: Path, steps: List<String>, load: Boolean = false, vararg extra: String): JSONObject {
        val input = root.resolve("commands.mcfunction").apply { writeText(steps.joinToString("\n", postfix = "\n")) }
        val snapshot = root.resolve("snapshot.json")
        val report = root.resolve("report.json")
        val options = arrayOf("run", "--strict", "--version", "26.3", "--pack", pack.toString(),
            "--command-file", input.toString(), "--snapshot-file", snapshot.toString(), "--report-file", report.toString())
        run(root, *(if (load) options + "--load" else options), *extra)
        val reportText = report.readText()
        val result = JSON.parseObject(reportText)
        assertTrue(result.getBooleanValue("passed"), reportText)
        assertEquals(0, result.getInteger("diagnosticCount"), reportText)
        return JSON.parseObject(snapshot.readText())
    }

    fun run(root: Path, vararg args: String) {
        val log = root.resolve("sandbox.log")
        val java = Path.of(System.getProperty("java.home"), "bin",
            if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        val process = ProcessBuilder(java.toString(), "--enable-native-access=ALL-UNNAMED", "-jar", jar.toString(), *args)
            .directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "Datapack Sandbox timed out")
            assertEquals(0, process.exitValue(), log.readText())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
