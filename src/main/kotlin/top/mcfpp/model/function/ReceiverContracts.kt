package top.mcfpp.model.function

import top.mcfpp.annotations.CompoundNbtOperands
import top.mcfpp.core.lang.Var
import top.mcfpp.model.CanSelectMember
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.MCFPPDictType
import top.mcfpp.type.MCFPPMapType
import top.mcfpp.type.MCFPPNBTType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPUnionType
import top.mcfpp.type.TypeRelations
import top.mcfpp.util.LogProcessor

/** Structural values retain their field types while exposing operations on their NBT representation. */
internal fun MCFPPDataTemplateType.compoundNbtMembers(name: String): List<Function> {
    if (TypeRelations.resolveImplicitConversion(this, MCFPPNBTType.NBT) == null) return emptyList()
    return MCFPPNBTType.NBT.instanceData.scope.getFunctionCandidates(name)
        .filterIsInstance<NativeFunction>()
        .filter { it.javaMethod.isAnnotationPresent(CompoundNbtOperands::class.java) }
}

internal fun MCFPPType.canHoldCompoundNbt(): Boolean = when (this) {
    MCFPPNBTType.NBT, MCFPPBaseType.Any, MCFPPBaseType.Object -> true
    is MCFPPDataTemplateType, is MCFPPDictType, is MCFPPMapType ->
        TypeRelations.resolveImplicitConversion(this, MCFPPNBTType.NBT) != null
    is MCFPPUnionType -> types.any { it.canHoldCompoundNbt() }
    else -> false
}

/** Check source types before argument conversion erases the NBT tag representation. */
internal fun NativeFunction.acceptsOperandShapes(receiver: CanSelectMember?, arguments: Collection<Var<*>>): Boolean {
    if (!javaMethod.isAnnotationPresent(CompoundNbtOperands::class.java)) return true
    val invalid = ((receiver as? Var<*>)?.let(::listOf).orEmpty() + arguments)
        .firstOrNull { !it.type.canHoldCompoundNbt() } ?: return true
    LogProcessor.error("$identifier requires compound NBT values, found '${invalid.type.typeName}'")
    return false
}
