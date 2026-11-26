package top.mcfpp.io

import top.mcfpp.model.function.Function
import top.mcfpp.optimization.mir.LinkedMirProgram
import top.mcfpp.optimization.mir.MirCodec
import top.mcfpp.optimization.mir.MirInstruction

/** Render the source statements associated with the final commands. */
internal object DatapackComments {
    fun render(path: String, function: Function?, resource: LinkedMirProgram.Resource.FunctionBody): ByteArray =
        buildString {
            val id = LinkedMirProgram.functionId(path) ?: path
            appendLine("# MCFPP function $id")
            function?.document?.markdown?.lineSequence()?.filter { it.isNotBlank() }?.firstOrNull()?.let {
                appendLine("# ${it.trim()}")
            }
            var previous = emptyList<String>()
            for (statement in resource.body) {
                if (statement.op !is MirInstruction.Comment) {
                    if (statement.sources != previous) statement.sources.filter(String::isNotBlank).forEach { appendLine("# $it") }
                    previous = statement.sources
                }
                appendLine(MirCodec.render(statement))
            }
        }.encodeToByteArray()

}
