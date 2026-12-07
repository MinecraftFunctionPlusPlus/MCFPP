package top.mcfpp.analysis

import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.primitive.ByteTag
import top.mcfpp.nbt.tags.primitive.DoubleTag
import top.mcfpp.nbt.tags.primitive.FloatTag
import top.mcfpp.nbt.tags.primitive.LongTag
import top.mcfpp.nbt.tags.primitive.ShortTag
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPEnumType
import top.mcfpp.type.MCFPPLiteralType
import top.mcfpp.type.MCFPPNBTType
import top.mcfpp.type.MCFPPNeverType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPUnionType
import top.mcfpp.type.TypeCompositions
import top.mcfpp.type.TypeRelations

internal object ControlFlowNarrowing {
    fun narrowEqual(currentType: MCFPPType, targetLiteralType: MCFPPLiteralType): MCFPPType =
        TypeCompositions.intersection(currentType, targetLiteralType)

    fun narrowNotEqual(currentType: MCFPPType, excludedLiteralType: MCFPPLiteralType): MCFPPType {
        if (currentType == excludedLiteralType) return MCFPPNeverType
        if (currentType is MCFPPUnionType)
            return TypeCompositions.union(currentType.types.map { narrowNotEqual(it, excludedLiteralType) })
        if (currentType != excludedLiteralType.primitive) return currentType
        return when (currentType) {
            MCFPPBaseType.Bool -> MCFPPLiteralType(currentType, CompilerValue.Bool(!(excludedLiteralType.value as CompilerValue.Bool).value))
            is MCFPPEnumType -> if (currentType.enum.members.isEmpty()) currentType else TypeCompositions.union(
                currentType.enum.members.keys.mapNotNull { name ->
                    MCFPPLiteralType(currentType, CompilerValue.Text(name)).takeUnless { it == excludedLiteralType }
                }
            )
            else -> currentType
        }
    }

    data class Facts<K>(val whenTrue: Map<K, MCFPPType> = emptyMap(), val whenFalse: Map<K, MCFPPType> = emptyMap()) {
        fun negated(): Facts<K> = Facts(whenFalse, whenTrue)

        fun and(other: Facts<K>): Facts<K> = Facts(intersect(whenTrue, other.whenTrue), union(whenFalse, other.whenFalse))

        fun or(other: Facts<K>): Facts<K> = Facts(union(whenTrue, other.whenTrue), intersect(whenFalse, other.whenFalse))

        // Keep impossible constraints during composition. A runtime read still needs a concrete layout.
        fun representable(): Facts<K> = Facts(whenTrue.filterValues { it != MCFPPNeverType }, whenFalse.filterValues { it != MCFPPNeverType })

        private fun intersect(left: Map<K, MCFPPType>, right: Map<K, MCFPPType>): Map<K, MCFPPType> =
            (left + right).mapValues { (key, type) -> left[key]?.let { TypeCompositions.intersection(it, type) } ?: type }

        private fun union(left: Map<K, MCFPPType>, right: Map<K, MCFPPType>): Map<K, MCFPPType> =
            (left.keys intersect right.keys).associateWith { TypeCompositions.union(left.getValue(it), right.getValue(it)) }
    }

    fun <K> comparison(key: K, currentType: MCFPPType, targetLiteralType: MCFPPLiteralType, equality: Boolean,
                       nativeFloat: Boolean? = null): Facts<K> {
        if (!provesLiteralIdentity(currentType, targetLiteralType, nativeFloat)) return Facts()
        fun changed(type: MCFPPType): Map<K, MCFPPType> = if (type == currentType) emptyMap() else mapOf(key to type)
        val facts = Facts(changed(narrowEqual(currentType, targetLiteralType)), changed(narrowNotEqual(currentType, targetLiteralType)))
        return if (equality) facts else facts.negated()
    }

    fun <K> typePredicate(key: K, current: MCFPPType, target: MCFPPType): Facts<K> {
        fun changed(type: MCFPPType): Map<K, MCFPPType> = if (type == current) emptyMap() else mapOf(key to type)
        fun exclude(type: MCFPPType): MCFPPType = when {
            TypeRelations.isSubtype(type, target) -> MCFPPNeverType
            type is MCFPPUnionType -> TypeCompositions.union(type.types.map(::exclude))
            target is MCFPPLiteralType -> narrowNotEqual(type, target)
            else -> type
        }
        val matched = intersectPredicate(current, target)
        return Facts(changed(matched), changed(exclude(current)))
    }

    fun intersectPredicate(current: MCFPPType, target: MCFPPType): MCFPPType =
        if (current == MCFPPBaseType.Any) target else TypeCompositions.intersection(current, target)

    fun provesLiteralIdentity(currentType: MCFPPType, target: MCFPPLiteralType, nativeFloat: Boolean?): Boolean {
        val base = TypeCompositions.runtimeBase(currentType)
        if (target.primitive == MCFPPBaseType.Float) {
            // The legacy representation rounds values. Numeric equality also equates both signed zeros.
            if (nativeFloat != true || Float.fromBits((target.value as CompilerValue.FloatBits).bits) == 0f) return false
        }
        if (target.primitive == MCFPPNBTType.Double && Double.fromBits((target.value as CompilerValue.DoubleBits).bits) == 0.0)
            return false
        if (base != null) return base == target.primitive
        if (currentType !is MCFPPUnionType) return false

        // Heterogeneous unions compare raw tags. An alternative with the same tag kind may
        // compare equal to a value of a different type, such as `true` and `1b`.
        val targetKinds = tagKinds(target.primitive, nativeFloat) ?: return false
        return currentType.types.all { alternative ->
            val alternativeBase = TypeCompositions.runtimeBase(alternative) ?: return@all false
            alternativeBase == target.primitive || tagKinds(alternativeBase, nativeFloat)?.none { it in targetKinds } == true
        }
    }

    private fun tagKinds(type: MCFPPType, nativeFloat: Boolean?): Set<Class<out Tag<*>>>? = when (type) {
        is MCFPPEnumType -> type.enum.members.values.map { it.data.javaClass }.toSet().takeIf { it.isNotEmpty() }
        MCFPPBaseType.Float -> when (nativeFloat) {
            true -> setOf(FloatTag::class.java)
            false -> setOf(CompoundTag::class.java)
            null -> setOf(FloatTag::class.java, CompoundTag::class.java)
        }
        MCFPPBaseType.Int, MCFPPBaseType.Bool, MCFPPBaseType.String -> setOf(type.nbtType)
        MCFPPNBTType.Byte -> setOf(ByteTag::class.java)
        MCFPPNBTType.Short -> setOf(ShortTag::class.java)
        MCFPPNBTType.Long -> setOf(LongTag::class.java)
        MCFPPNBTType.Double -> setOf(DoubleTag::class.java)
        else -> null
    }
}
