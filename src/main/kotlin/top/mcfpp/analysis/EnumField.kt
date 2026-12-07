package top.mcfpp.analysis

import top.mcfpp.backend.NbtEncoding
import top.mcfpp.model.compound.EnumMember
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPEnumType
import top.mcfpp.type.MCFPPFunctionType
import top.mcfpp.type.MCFPPNBTType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPUnionType
import top.mcfpp.type.TypeCompositions

/** A function-valued enum supplies a callable only when every payload has the same signature. */
internal fun MCFPPType.callableSignature(): MCFPPFunctionType? = when (val base = TypeCompositions.runtimeBase(this) ?: this) {
    is MCFPPFunctionType -> base
    is MCFPPEnumType -> base.enum.dataType as? MCFPPFunctionType
    else -> null
}

enum class EnumField(val sourceName: String) {
    ORDINAL("value"),
    IDENTIFIER("identifier"),
    DATA("data");

    internal fun type(descriptor: MCFPPEnumType, member: EnumMember? = null): MCFPPType = when (this) {
        ORDINAL -> MCFPPBaseType.Int
        IDENTIFIER -> MCFPPBaseType.String
        DATA -> member?.dataType ?: descriptor.enum.dataType
    }

    internal fun constant(descriptor: MCFPPEnumType, value: CompilerValue, target: MCFPPType): CompilerValue? {
        val member = descriptor.member(value) ?: return null
        return when (this) {
            ORDINAL -> CompilerValue.Integral(member.value.toLong())
            IDENTIFIER -> CompilerValue.Text(member.identifier)
            DATA -> member.dataConstant(target)?.payload
        }
    }
}

internal fun EnumMember.dataConstant(target: MCFPPType = dataType): CompilerValue.Typed? {
    if (target == MCFPPNBTType.NBT) return CompilerValue.Typed(target.typeId, CompilerValue.Nbt(NbtEncoding.snbt(data)))
    val semantic = dataValue as? CompilerValue.Typed
    val value = when {
        semantic == null -> (data as? StringTag)?.takeIf { dataType == MCFPPBaseType.String }
            ?.let { CompilerValue.Typed(dataType.typeId, CompilerValue.Text(it.value)) } ?: return null
        dataType is MCFPPUnionType -> {
            val alternative = (if (semantic.type == dataType.typeId) semantic.payload else semantic) as? CompilerValue.Typed
                ?: return null
            val actual = dataValueTypes[alternative.type] ?: MCFPPType.resolveTypeId(alternative.type)
            CompilerValue.Typed(dataType.typeId, CompilerValue.Typed(
                actual?.let(TypeCompositions::widen)?.typeId ?: alternative.type, alternative.payload))
        }
        else -> CompilerValue.Typed(dataType.typeId, semantic.payload)
    }
    if (target.typeId == value.type) return value
    val alternative = if (dataType is MCFPPUnionType) value.payload else value
    return if (target is MCFPPUnionType) CompilerValue.Typed(target.typeId, alternative)
        else CompilerValue.Typed(target.typeId, value.payload)
}
