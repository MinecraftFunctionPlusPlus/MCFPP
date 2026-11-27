package top.mcfpp.type

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.backend.UUIDOrigin
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.entity.EntityRefVar
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.nbt.tags.collection.IntArrayTag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.util.MCUUID
import java.util.UUID

/** A persistent entity identity encoded as UUID text or four UUID words, independent of a template instance. */
class MCFPPEntityRefType(val templateArgument: MCFPPType) : MCFPPType(arrayListOf(MCFPPBaseType.Object)), MCFPPTypeWithGeneric {
    val templateType: MCFPPDataTemplateType get() = templateArgument as MCFPPDataTemplateType
    override val generic: List<MCFPPType> get() = listOf(templateArgument)
    override val typeId: TypeId get() = TypeId.Applied(TypeId.Builtin("EntityRef"), listOf(templateArgument.typeId))
    override val typeName: String get() = "EntityRef<${templateArgument.simpleName}>"
    override val nbtType get() = if (UUIDOrigin.enabled) IntArrayTag::class.java else StringTag::class.java
    override val instanceData: CompoundData get() = templateType.template
    override fun buildUnConcrete(identifier: String): Var<*> = EntityRefVar(this, identifier)
    override fun build(identifier: String, value: Any?): Var<*> =
        StorageAccess.initializeLiteral(EntityRefVar(this, identifier), representation(value))

    private fun representation(value: Any?): CompilerValue = when (value) {
        is CompilerValue.Typed -> value.copy(payload = representation(value.payload))
        is CompilerValue.Text -> representation(StringTag(value.value))
        is StringTag -> if (UUIDOrigin.enabled) representation(
            if (value.value.isEmpty()) IntArrayTag(intArrayOf()) else MCUUID(UUID.fromString(value.value)).uuidNBT,
        ) else CompilerValue.Text(value.value)
        is IntArrayTag -> {
            require(value.value.isEmpty() || value.value.size == 4) { "EntityRef requires four UUID words" }
            if (UUIDOrigin.enabled) CompilerValue.Nbt(NbtEncoding.snbt(value))
            else CompilerValue.Text(if (value.value.isEmpty()) "" else MCUUID(value).uuid.toString())
        }
        is CompilerValue.Nbt -> representation(NbtEncoding.parse(value.snbt))
        else -> error("EntityRef requires UUID text or an integer array")
    }

    override fun defaultValueVar(): Var<*> =
        build("default", if (UUIDOrigin.enabled) IntArrayTag(intArrayOf()) else StringTag(""))
    override fun replaceGenericParam(type: Map<String, MCFPPType>): MCFPPType =
        MCFPPEntityRefType((templateArgument as? MCFPPTypeWithGeneric)?.replaceGenericParam(type) ?: templateArgument)
}
