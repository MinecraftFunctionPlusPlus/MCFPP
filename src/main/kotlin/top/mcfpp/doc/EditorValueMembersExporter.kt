package top.mcfpp.doc

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONWriter
import top.mcfpp.annotations.MNIFunction
import top.mcfpp.mni.EntityInspectionData
import top.mcfpp.mni.JsonTextData
import top.mcfpp.mni.MCStringData
import top.mcfpp.mni.SelectorData
import java.nio.file.Files
import java.nio.file.Path

/**
 * Exports builtin value-member @MNIFunction signatures as a lightweight JSON resource
 * so editor tooling (LSP / IDE plugins) can inspect them without loading compiler runtime classes.
 */
object EditorValueMembersExporter {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 1) { "Usage: EditorValueMembersExporter <output-json-path>" }
        val output = Path.of(args[0])
        val providers = listOf(
            MCStringData::class.java,
            JsonTextData::class.java,
            SelectorData::class.java,
            EntityInspectionData::class.java,
        )
        val entries = providers.flatMap { provider ->
            provider.declaredMethods
                .sortedWith(compareBy({ it.name }, { it.parameterCount }, { it.parameterTypes.joinToString(",") { p -> p.name } }))
                .mapNotNull { method ->
                    val sig = method.getAnnotation(MNIFunction::class.java) ?: return@mapNotNull null
                    linkedMapOf<String, Any>(
                        "caller" to sig.caller,
                        "name" to sig.identifier.ifEmpty { method.name },
                        "returnType" to sig.returnType,
                        "readOnlyParams" to sig.readOnlyParams.toList(),
                        "normalParams" to sig.normalParams.toList(),
                    )
                }
        }
        Files.createDirectories(output.parent)
        Files.write(output, JSON.toJSONBytes(entries, JSONWriter.Feature.PrettyFormat))
    }
}
