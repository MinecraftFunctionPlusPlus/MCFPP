package top.mcfpp.debug

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONWriter
import top.mcfpp.Project
import top.mcfpp.io.PackEntrypoints
import java.nio.file.Files
import java.nio.file.Path

/** Entry points for headless execution and visual replay. */
internal object RenderMetadata {
    fun write(output: Path) {
        if (!Project.config.renderInfo && !Project.config.runInfo) return
        val pack = output.resolve(Project.config.name)
        val name = if (Project.config.runInfo) "mcfpp.run.json" else "mcfpp.render.json"
        Files.write(output.resolve(name), JSON.toJSONBytes(mapOf("schema" to 2,
            "version" to Project.config.version, "pack" to pack.toAbsolutePath().normalize().toString(),
            "entrypoints" to PackEntrypoints.manualEntries()), JSONWriter.Feature.PrettyFormat))
    }
}
