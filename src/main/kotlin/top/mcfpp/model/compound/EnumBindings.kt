package top.mcfpp.model.compound

import top.mcfpp.backend.NbtEncoding
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.*
import java.math.BigDecimal

/** A numeric binding denotes the exact value of its NBT number, including inside containers. */
object EnumBindings {
    private fun number(tag: Tag<*>): BigDecimal? = when (tag) {
        is ByteTag -> BigDecimal.valueOf(tag.value.toLong())
        is ShortTag -> BigDecimal.valueOf(tag.value.toLong())
        is IntTag -> BigDecimal.valueOf(tag.value.toLong())
        is LongTag -> BigDecimal.valueOf(tag.value)
        is FloatTag -> tag.value.takeIf { it.isFinite() }?.let { BigDecimal(it.toDouble()) }
        is DoubleTag -> tag.value.takeIf { it.isFinite() }?.let { BigDecimal(it) }
        else -> null
    }

    fun equivalent(left: Tag<*>, right: Tag<*>): Boolean {
        number(left)?.let { return number(right)?.compareTo(it) == 0 }
        return when (left) {
            is CompoundTag -> right is CompoundTag && left.value.keys == right.value.keys &&
                left.value.all { (key, child) -> equivalent(child, right.value.getValue(key)) }
            is ListTag -> right is ListTag && left.size == right.size && left.indices.all { equivalent(left[it], right[it]) }
            else -> NbtEncoding.snbt(left) == NbtEncoding.snbt(right)
        }
    }

    internal fun representations(tag: Tag<*>): List<Tag<*>> {
        val exact = number(tag) ?: return listOf(tag)
        return buildList {
            val integer = try { exact.longValueExact() } catch (_: ArithmeticException) { null }
            if (integer != null) {
                if (integer in Byte.MIN_VALUE..Byte.MAX_VALUE) add(ByteTag(integer.toByte()))
                if (integer in Short.MIN_VALUE..Short.MAX_VALUE) add(ShortTag(integer.toShort()))
                if (integer in Int.MIN_VALUE..Int.MAX_VALUE) add(IntTag(integer.toInt()))
                add(LongTag(integer))
            }
            val f = FloatTag(exact.toFloat())
            val d = DoubleTag(exact.toDouble())
            if (number(f)?.compareTo(exact) == 0) add(f)
            if (number(d)?.compareTo(exact) == 0) add(d)
            if (exact.signum() == 0) { add(FloatTag(-0.0f)); add(DoubleTag(-0.0)) }
        }
    }
}
