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
    val scalarFrameArguments = setOf(MCFPPBaseType.Int, MCFPPBaseType.Bool, MCFPPBaseType.Float, MCFPPBaseType.String)
    fun scalarCallbackCapture(type: MCFPPType): Boolean = when (type) {
        is MCFPPLiteralType -> supportedType(type.primitive)
        is MCFPPUnionType -> type.types.all { member ->
            member is MCFPPLiteralType || member is MCFPPEnumType || member.typeId in commandTypes
        }
        else -> type in scalarFrameArguments
    }
    fun commandArgument(type: TypeId) = TypeCompositions.runtimeBase(type) in commandTypes
    fun closedCommandOperand(type: MCFPPType?): Boolean =
        type is MCFPPEntityType || type == MCFPPBaseType.Pos2 || type == MCFPPBaseType.Pos3

    fun supportsTypedView(type: MCFPPType): Boolean =
        type.typeId in setOf(int, bool, float, MCFPPBaseType.Range.typeId, MCFPPNBTType.NBT.typeId) ||
            type is MCFPPTypeWithGeneric || TypeRelations.arrayElementType(type.typeId) != null ||
            type is MCFPPVectorType || type is MCFPPTypeDataTemplateType ||
            nominalShape(type) != null

    fun supportedType(type: MCFPPType): Boolean = supportedType(type, hashMapOf(), 0)

    private fun supportedType(type: MCFPPType, pending: MutableMap<TypeId, Int>, indirect: Int): Boolean = when (type) {
        is MCFPPLiteralType -> supportedType(type.primitive, pending, indirect)
        is MCFPPEnumType, is MCFPPVectorType -> type.hasRuntimeRepresentation
        is MCFPPObjectType -> type.fields.all { supportedType(it.type, pending, if (it.optional) indirect + 1 else indirect) }
        is MCFPPTypeDataTemplateType -> type.hasRuntimeRepresentation && supportedType(type.typeAs, pending, indirect)
        is MCFPPDataTemplateType -> nominalRuntimeType(type, pending, indirect)
        is MCFPPNBTViewType -> true
        MCFPPBlockRefType -> true
        is MCFPPEntityRefType -> true
        is MCFPPNBTRefType -> supportedType(type.valueType, pending, indirect + 1)
        is MCFPPListType, is MCFPPDictType, is MCFPPImmutableListType, is MCFPPMapType -> (type as MCFPPTypeWithGeneric).generic.all {
            it === MCFPPPrivateType.Wildcard || supportedType(it, pending, indirect + 1)
        }
        is MCFPPUnionType -> type.types.all { supportedType(it, pending, indirect) }
        else -> type.typeId in types
    }

    private fun nominalRuntimeType(type: MCFPPDataTemplateType, pending: MutableMap<TypeId, Int>, indirect: Int): Boolean {
        // An optional child, collection element or reference target can close a type cycle without
        // requiring an infinite stored value. Required named children cannot.
        pending[type.typeId]?.let { return indirect > it }
        if (!TemplateLiteralSupport.isTemplateLiteralType(type) || type.template is GenericDataTemplate ||
            type.template.isEntityTemplate || !type.hasRuntimeRepresentation) return false
        pending[type.typeId] = indirect
        return try {
            type.instanceFields.all { supportedType(it.type, pending, if (it.nullable) indirect + 1 else indirect) }
        } finally {
            pending.remove(type.typeId)
        }
    }
}
