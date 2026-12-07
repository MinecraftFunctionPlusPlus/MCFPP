package top.mcfpp.type

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.compiler.compilerBuiltin
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.ref.ReferenceVar
import top.mcfpp.mni.ReferenceData
import top.mcfpp.model.compound.CompoundData

/** Public references describe explicit Minecraft addresses and never inherit the pointee type. */
sealed class MCFPPReferenceType : MCFPPType(arrayListOf(MCFPPBaseType.Object)) {
    abstract val valueType: MCFPPType
    override fun buildUnConcrete(identifier: String): ReferenceVar = ReferenceVar(identifier, this)
    override fun build(identifier: String, value: Any?): Var<*> =
        StorageAccess.literal(this, value as CompilerValue, identifier)
}

object MCFPPScoreRefType : MCFPPReferenceType() {
    override val typeId: TypeId = TypeId.Builtin("ScoreRef")
    override val typeName: String = "ScoreRef"
    override val valueType: MCFPPType get() = MCFPPBaseType.Int
    override val instanceData: CompoundData get() = compilerBuiltin(this) { ReferenceData.members(this) }
}

/** A block location. Select an NBT path through dat before reading or writing. */
object MCFPPBlockRefType : MCFPPReferenceType() {
    override val typeId: TypeId = TypeId.Builtin("BlockRef")
    override val typeName: String = "BlockRef"
    override val valueType: MCFPPType get() = MCFPPNBTType.NBT
}

/** A projection-only address. Its schema describes fields at the current NBT node. */
class MCFPPNBTViewType(override val valueType: MCFPPType) : MCFPPReferenceType(), MCFPPTypeWithGeneric {
    init {
        require(isSchema(valueType)) {
            "NBTView requires an instantiated data schema, got $valueType"
        }
    }

    override val generic = listOf(valueType)
    override val typeId get() = TypeId.Applied(TypeId.Builtin("NBTView"), listOf(valueType.typeId))
    override val typeName get() = "NBTView<${valueType.typeName}>"
    override val simpleName get() = typeName
    override val instanceData by lazy { ReferenceData.members(this) }
    override fun replaceGenericParam(type: Map<String, MCFPPType>): MCFPPType =
        MCFPPNBTViewType((valueType as? MCFPPTypeWithGeneric)?.replaceGenericParam(type) ?: valueType)

    private fun isSchema(type: MCFPPType): Boolean = when (type) {
        MCFPPNBTType.NBT -> true
        is MCFPPGenericParamType -> true
        is MCFPPDataTemplateType -> !type.template.isEntityTemplate &&
            type.template !is top.mcfpp.model.compound.GenericDataTemplate
        is MCFPPUnionType -> type.types.isNotEmpty() && type.types.all(::isSchema)
        is MCFPPIntersectionType -> type.components.all(::isSchema)
        else -> false
    }
}

/** Writable references are invariant: identity includes the exact stored type. */
class MCFPPNBTRefType(override val valueType: MCFPPType) : MCFPPReferenceType(), MCFPPTypeWithGeneric {
    init {
        require(valueType is MCFPPGenericParamType || valueType.hasRuntimeRepresentation) {
            "NBTRef requires a type with a runtime storage layout, got $valueType"
        }
    }
    override val generic: List<MCFPPType> = listOf(valueType)
    override val typeId: TypeId get() = TypeId.Applied(TypeId.Builtin("NBTRef"), listOf(valueType.typeId))
    override val typeName: String get() = "NBTRef<${valueType.typeName}>"
    override val simpleName: String get() = typeName
    override val instanceData by lazy { ReferenceData.members(this) }
    override fun replaceGenericParam(type: Map<String, MCFPPType>): MCFPPType =
        MCFPPNBTRefType((valueType as? MCFPPTypeWithGeneric)?.replaceGenericParam(type) ?: valueType)
}
