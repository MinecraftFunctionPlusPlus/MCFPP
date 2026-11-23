package top.mcfpp.debug

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONWriter
import top.mcfpp.Project
import top.mcfpp.io.FunctionInventory
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.InternalFunction
import top.mcfpp.model.function.NoStackFunction
import java.nio.file.Files
import java.nio.file.Path

/** Entry points for headless execution and visual replay. */
internal object RenderMetadata {
    fun write(output: Path) {
        if (!Project.config.renderInfo && !Project.config.runInfo) return
        val pack = output.resolve(Project.config.name)
        val functions = FunctionInventory.all().filter { function ->
            function.ownerType == Function.Companion.OwnerType.NONE && function.normalParams.isEmpty() &&
                function !is NoStackFunction && function !is InternalFunction &&
                Files.isRegularFile(pack.resolve("data/${function.namespaceID.namespace}/function/${function.namespaceID.identifier}.mcfunction"))
        }.associate { it.namespaceID.toString() to mapOf("name" to it.identifier, "entry" to true) }
        val name = if (Project.config.runInfo) "mcfpp.run.json" else "mcfpp.render.json"
        Files.write(output.resolve(name), JSON.toJSONBytes(mapOf("schema" to 1,
            "version" to Project.config.version, "pack" to pack.toAbsolutePath().normalize().toString(),
            "functions" to functions), JSONWriter.Feature.PrettyFormat))
    }
}
