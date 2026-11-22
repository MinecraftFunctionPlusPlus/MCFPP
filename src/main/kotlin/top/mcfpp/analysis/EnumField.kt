package top.mcfpp.analysis

import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPEnumType
import top.mcfpp.type.MCFPPNBTType
import top.mcfpp.type.TypeId

enum class EnumField(val sourceName: String, val type: TypeId) {
    ORDINAL("value", MCFPPBaseType.Int.typeId),
    IDENTIFIER("identifier", MCFPPBaseType.String.typeId),
    DATA("data", MCFPPNBTType.NBT.typeId);

    internal fun constant(descriptor: MCFPPEnumType, value: CompilerValue): CompilerValue? {
        val record = ((value as? CompilerValue.Typed)?.payload ?: value) as? CompilerValue.Record ?: return null
        return when (this) {
            ORDINAL -> record.fields["ordinal"] as? CompilerValue.Integral
            IDENTIFIER -> {
                val ordinal = (record.fields["ordinal"] as? CompilerValue.Integral)?.value ?: return null
                descriptor.enum.getMember(ordinal.toInt())?.let { CompilerValue.Text(it.identifier) }
            }
            DATA -> record.fields["data"] as? CompilerValue.Nbt
        }
    }
}
