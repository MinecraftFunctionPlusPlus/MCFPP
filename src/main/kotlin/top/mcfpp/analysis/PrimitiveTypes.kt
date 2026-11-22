package top.mcfpp.analysis

import top.mcfpp.type.*
import top.mcfpp.model.compound.GenericDataTemplate

/** 标量、擦除值及集合 IR 共同支持的类型集合；分析和生成使用同一份能力判断。 */
internal object PrimitiveTypes {
    val int = MCFPPBaseType.Int.typeId
    val float = MCFPPBaseType.Float.typeId
    val bool = MCFPPBaseType.Bool.typeId
    val any = MCFPPBaseType.Any.typeId
    val obj = MCFPPBaseType.Object.typeId
    val erased = setOf(any, obj)
    val types = listOf(MCFPPBaseType.Int, MCFPPBaseType.Float, MCFPPBaseType.Bool, MCFPPBaseType.Any, MCFPPBaseType.Object,
        MCFPPBaseType.String, MCFPPBaseType.JsonText, MCFPPBaseType.Range, MCFPPNBTType.Byte, MCFPPNBTType.Short, MCFPPNBTType.Long,
        MCFPPNBTType.Double, MCFPPNBTType.NBT,
        MCFPPNBTType.ByteArray, MCFPPNBTType.IntArray, MCFPPNBTType.LongArray, MCFPPScoreRefType).associateBy { it.typeId }
    /** 此 IR 后端仅将 int/bool 放入记分板，其余支持类型使用 NBT 布局。 */
    fun nbt(type: TypeId) = type != int && type != bool
    private val commandTypes = setOf(int, bool, float, MCFPPBaseType.String.typeId, MCFPPNBTType.Byte.typeId,
        MCFPPNBTType.Short.typeId, MCFPPNBTType.Long.typeId, MCFPPNBTType.Double.typeId)
    fun commandArgument(type: TypeId) = type in commandTypes

    fun supportedType(type: MCFPPType): Boolean = supportedType(type, hashSetOf())

    private fun supportedType(type: MCFPPType, pending: MutableSet<TypeId>): Boolean = when (type) {
        is MCFPPEnumType -> type.hasRuntimeRepresentation
        is MCFPPObjectType -> type.fields.all { supportedType(it.type, pending) }
        is MCFPPDataTemplateType -> nominalRuntimeType(type, pending)
        is MCFPPNBTRefType -> supportedType(type.valueType, pending)
        is MCFPPListType, is MCFPPDictType, is MCFPPImmutableListType, is MCFPPMapType -> (type as MCFPPTypeWithGeneric).generic.all {
            it === MCFPPPrivateType.Wildcard || supportedType(it, pending)
        }
        is MCFPPUnionType -> type.types.all { supportedType(it, pending) }
        else -> type.typeId in types
    }

    private fun nominalRuntimeType(type: MCFPPDataTemplateType, pending: MutableSet<TypeId>): Boolean {
        if (!TemplateLiteralSupport.isTemplateLiteralType(type) || type.template is GenericDataTemplate ||
            type.template.isEntityTemplate || !type.hasRuntimeRepresentation || !pending.add(type.typeId)) return false
        return try {
            type.instanceFields.all { supportedType(it.type, pending) }
        } finally {
            pending.remove(type.typeId)
        }
    }
}
