package top.mcfpp.backend

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.command.Command
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.nbt.*
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.lib.*
import top.mcfpp.mni.NativeCallContext
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.primitive.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.NBTUtil

object NativePrintOperations {
    fun print(context: NativeCallContext) = context.withArguments { arguments ->
        val argument = arguments[0]
        val value = StorageAccess.read(if (argument is PropertyVar) argument.get() else argument)
        if (!StorageAccess.hasRuntimeRepresentation(value)) {
            LogProcessor.error("Compiler-only values cannot be printed at runtime")
            return@withArguments
        }
        val payload = when (value) {
            is JsonText -> value.toCommandPart()
            is MCInt -> if (StorageAccess.snapshot(value) != null)
                PlainChatComponent(value.value.toString()).toCommandPart()
            else ScoreChatComponent(value).toCommandPart()
            is ScoreBool -> if (StorageAccess.snapshot(value) != null)
                PlainChatComponent(if (value.value) "1" else "0").toCommandPart()
            else ScoreChatComponent(value.asIntVar()).toCommandPart()
            is MCString -> if (StorageAccess.snapshot(value) != null)
                PlainChatComponent(value.value.value).toCommandPart()
            else NBTChatComponent(value).toCommandPart()
            is DataTemplateObject -> StorageAccess.constantEncoding(value)?.let { PlainChatComponent(Tag.toSNBT(it)).toCommandPart() }
                ?: NBTChatComponent(value.toNBTVar()).toCommandPart()
            is MCAny -> constantNumericText(value) ?: run {
                val encoded = NBTBasedData().apply {
                    isTemp = true
                    nbtPath = NBTPath.getNormalStackPath(this)
                }
                StorageAccess.encodeTo(encoded.nbtPath, value)
                NBTChatComponent(encoded).toCommandPart()
            }
            is NBTBasedData -> if (top.mcfpp.analysis.StorageAccess.snapshot(value) != null)
                PlainChatComponent(Tag.toSNBT(NBTUtil.varToNBT(value)!!)).toCommandPart()
            else NBTChatComponent(value).toCommandPart()
            else -> {
                LogProcessor.error("Cannot print ${value.type.typeName} at runtime")
                return@withArguments
            }
        }
        val command = Command.buildAll("tellraw @a", payload)
        Function.addCommands(command.buildMacroFunction())
    }

    private fun constantNumericText(value: MCAny): Command? = when (val tag = StorageAccess.constantEncoding(value)) {
        is ByteTag, is ShortTag, is IntTag, is LongTag, is FloatTag, is DoubleTag ->
            PlainChatComponent(Tag.toSNBT(tag)).toCommandPart()
        else -> null
    }
}
