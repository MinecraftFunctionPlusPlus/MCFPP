package top.mcfpp.doc

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONWriter
import top.mcfpp.annotations.MNIFunction
import top.mcfpp.annotations.EditorMemberDocumentation
import top.mcfpp.analysis.lambda.BuiltinCollectionMember
import top.mcfpp.core.lang.entity.EntityReadCallbacks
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
                    val doc = method.getAnnotation(EditorMemberDocumentation::class.java)
                    linkedMapOf<String, Any>(
                        "caller" to sig.caller,
                        "name" to sig.identifier.ifEmpty { method.name },
                        "returnType" to sig.returnType,
                        "readOnlyParams" to sig.readOnlyParams.toList(),
                        "normalParams" to sig.normalParams.toList(),
                        "documentation" to doc?.text.orEmpty(),
                        "requiresConstantReceiver" to (doc?.requiresConstantReceiver == true),
                    )
                }
        } + intrinsicMembers()
        Files.createDirectories(output.parent)
        Files.write(output, JSON.toJSONBytes(entries, JSONWriter.Feature.PrettyFormat))
    }

    private fun intrinsicMembers(): List<Map<String, Any>> = buildList {
        for (owner in listOf("list", "ImmutableList")) {
            for (member in BuiltinCollectionMember.entries) {
                add(member(owner, member.memberName, member.resultType, member.parameters, member.documentation,
                    member.inferTypesFromArguments))
            }
        }
        for ((owner, value) in listOf("ScoreRef" to "int", "NBTRef" to "T")) {
            add(member(owner, EntityReadCallbacks.memberName, "bool", listOf("callback" to "($value) -> void"),
                EntityReadCallbacks.documentation))
            add(member(owner, "set", "void", listOf("value" to value), "将值写入引用目标。"))
        }
    }

    private fun member(owner: String, name: String, result: String, parameters: List<Pair<String, String>>,
                       documentation: String, inferTypesFromArguments: Map<String, Int> = emptyMap()): Map<String, Any> = linkedMapOf(
        "caller" to owner,
        "name" to name,
        "returnType" to result,
        "normalParams" to parameters.map { it.second },
        "parameterNames" to parameters.map { it.first },
        "documentation" to documentation,
        "inferTypesFromArguments" to inferTypesFromArguments,
    )
}
