package top.mcfpp.mni

import top.mcfpp.annotations.EditorMemberDocumentation
import top.mcfpp.annotations.MNIFunction
import top.mcfpp.backend.VectorCommands
import top.mcfpp.doc.Document
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPVectorType

/** Registers native vector instance members such as length(). */
object VectorData {
    @JvmStatic
    @EditorMemberDocumentation("返回向量的欧几里得长度（float）。要求 Minecraft 26.3 或更高版本。")
    @MNIFunction(caller = "vector", returnType = "float")
    fun length(context: NativeCallContext) = context.withAdapters { receiver, _ ->
        context.publishResult(VectorCommands.evaluate("length", listOf(receiver)))
    }

    internal fun members(vector: MCFPPVectorType): CompoundData = CompoundData(vector.typeName, "mcfpp").apply {
        val data = this
        commonType = vector
        val method = VectorData::class.java.getDeclaredMethod("length", NativeCallContext::class.java)
        val nf = NativeFunction("length", "mcfpp", method).apply {
            owner = data
            caller = vector
            returnType = MCFPPBaseType.Float
            document = Document.parseText(
                method.getAnnotation(EditorMemberDocumentation::class.java)?.text.orEmpty()
            )
        }
        scope.addFunction(nf, false)
    }
}
