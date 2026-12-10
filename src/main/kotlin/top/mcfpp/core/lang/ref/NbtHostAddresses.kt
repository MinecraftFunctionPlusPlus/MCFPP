package top.mcfpp.core.lang.ref

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageLayout
import top.mcfpp.api.resources.MinecraftNames
import top.mcfpp.core.lang.Pos3Var
import top.mcfpp.core.lang.PropertyVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.context.BoundPositionVar
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.core.lang.context.ContextBorrowPayload
import top.mcfpp.core.lang.entity.EntityMembers
import top.mcfpp.core.lang.entity.EntityTargetAccess
import top.mcfpp.core.lang.nbt.MCString
import top.mcfpp.lib.EntityFacts
import top.mcfpp.model.function.inferResultTypeArguments
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.type.*
import kotlin.math.floor

/** Root NBT views over the address layouts used by the explicit reference factories. */
internal object NbtHostAddresses {
    val catalogOwners = listOf("entity", "BlockRef", "mcfpp.minecraft.resource:Storage")
    private val schemaParameter = MCFPPGenericParamType("S", arrayListOf())
    private val resultPattern = MCFPPNBTViewType(schemaParameter)

    fun supports(type: MCFPPType): Boolean =
        type is MCFPPEntityType || type is MCFPPEntityRefType || type == MCFPPBlockRefType || storage(type)

    fun isStorageType(type: MCFPPType?): Boolean = type != null && storage(type)

    private fun storage(type: MCFPPType): Boolean =
        (type as? MCFPPDataTemplateType)?.template?.let {
            it.identifier == "Storage" && it.namespace == "mcfpp.minecraft.resource"
        } == true

    fun viewType(host: MCFPPType, facts: EntityFacts?, selected: MCFPPType?, expected: MCFPPType?): MCFPPNBTViewType {
        val default = if (host is MCFPPEntityType || host is MCFPPEntityRefType)
            EntityMembers.schemaForFacts(EntityMembers.facts(host, facts)) else MCFPPNBTType.NBT
        val inferred = expected?.let { inferResultTypeArguments(resultPattern, it, setOf(schemaParameter.identifier)) }
            ?.get(schemaParameter.identifier)
        val schema = selected ?: inferred ?: default
        if (schema != default)
            NbtSchemaResolver.viewConflict(default, schema)?.let { throw ContextAccessException(it) }
        return MCFPPNBTViewType(schema)
    }

    fun view(host: Var<*>, schema: MCFPPType?, expected: MCFPPType?): Var<*> {
        val type = viewType(host.type, (host as? EntityTargetAccess)?.entityFacts, schema, expected)
        return when {
            host is EntityTargetAccess -> ReferenceValues.create(type, ReferenceKind.NBT_ENTITY, root(), host)
            host.type == MCFPPBlockRefType -> NbtAddressProjection.blockView(host, type)
            storage(host.type) -> {
                val member = host.getMemberVar("id", top.mcfpp.model.Member.AccessModifier.PUBLIC).candidate
                    ?: throw ContextAccessException("Storage requires a resource id")
                val id = if (member is PropertyVar) member.get() else StorageAccess.read(member)
                requireResource(id)
                val operand = if (StorageAccess.hasActualPayload(id)) id else {
                    val projected = id.storageBinding
                    if (id.isError || projected == null || !StorageAccess.hasActualPayload(host) ||
                        projected.data.layoutAt(projected.place) !is StorageLayout.Nbt)
                        throw ContextAccessException("Storage requires an initialized resource id")
                    // A runtime Storage record always supplies its required id field.
                    MCString().apply { nbtPath = projected.path; StorageAccess.publishNbt(this) }
                }
                ReferenceValues.create(type, ReferenceKind.NBT_STORAGE, mapOf("storage" to operand) + root())
            }
            else -> throw ContextAccessException("'${host.type}' has no dat method")
        }
    }

    fun block(position: BoundPositionVar): ReferenceVar =
        ReferenceValues.create(MCFPPBlockRefType, ReferenceKind.NBT_BLOCK, root(),
            position = ContextBorrowPayload.Position(position.requireBinding(), position.encoder))

    fun blockAt(arguments: List<Var<*>>): ReferenceVar {
        val dimension = arguments.first()
        requireResource(dimension)
        val coordinates = if (arguments.size == 4) arguments.drop(1) else {
            val position = arguments.getOrNull(1) as? Pos3Var
                ?: throw ContextAccessException("blockAt requires an absolute pos3 or three integer coordinates")
            position.value.map { coordinate ->
                if (coordinate.prefix != "")
                    throw ContextAccessException("blockAt requires absolute coordinates; use ContextPosition.block for a bound position")
                val grid = floor(coordinate.number.toDouble())
                if (grid !in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble())
                    throw ContextAccessException("Block coordinate is outside the int range")
                StorageAccess.literal(MCFPPBaseType.Int, CompilerValue.Integral(grid.toLong()))
            }
        }
        return ReferenceValues.create(MCFPPBlockRefType, ReferenceKind.NBT_BLOCK,
            linkedMapOf("dimension" to dimension, "x" to coordinates[0], "y" to coordinates[1], "z" to coordinates[2]) + root())
    }

    private fun requireResource(id: Var<*>) {
        val snapshot = StorageAccess.snapshot(id) as? CompilerValue.Typed ?: return
        val known = snapshot.payload as? CompilerValue.Text ?: return
        if (!MinecraftNames.isResource(known.value)) throw ContextAccessException("Invalid resource identifier '${known.value}'")
    }

    private fun root() = mapOf("path" to MCString(StringTag("")))
}
