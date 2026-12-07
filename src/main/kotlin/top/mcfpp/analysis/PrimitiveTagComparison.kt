package top.mcfpp.analysis

import top.mcfpp.type.TypeCompositions
import top.mcfpp.type.TypeId

private val numericScoreOperands = setOf(PrimitiveTypes.int, PrimitiveTypes.bool, PrimitiveTypes.float, PrimitiveTypes.any)

internal fun comparesNbtTags(operation: String, left: TypeId, right: TypeId): Boolean {
    if (operation != "==" && operation != "!=") return false
    val leftBase = TypeCompositions.runtimeBase(left)
    val rightBase = TypeCompositions.runtimeBase(right)
    return leftBase == null || rightBase == null || leftBase == rightBase && leftBase !in numericScoreOperands
}

internal fun Instruction.Binary.comparesNbtTags(): Boolean = comparesNbtTags(operation, left.type, right.type)
