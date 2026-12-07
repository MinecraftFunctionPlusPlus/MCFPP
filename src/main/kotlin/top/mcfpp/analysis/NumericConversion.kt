package top.mcfpp.analysis

import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPNBTType
import top.mcfpp.type.TypeId
import top.mcfpp.type.TypeCompositions

/** Explicit conversion rules. Long/double reads deliberately have no host-side rounding rule. */
object NumericConversion {
    private val int = MCFPPBaseType.Int.typeId
    private val float = MCFPPBaseType.Float.typeId
    private val byte = MCFPPNBTType.Byte.typeId
    private val short = MCFPPNBTType.Short.typeId
    private val long = MCFPPNBTType.Long.typeId
    private val double = MCFPPNBTType.Double.typeId
    private val integers = setOf(int, byte, short)

    fun supported(source: TypeId, target: TypeId) = source == target || target == MCFPPNBTType.NBT.typeId ||
        source in integers && target in integers + setOf(float, long, double) ||
        source in setOf(float, long, double) && target == int ||
        source == float && target in setOf(byte, short) ||
        top.mcfpp.command.FloatProviders.enabled && source in setOf(long, double) && target == float ||
        source == long && target == double &&
            top.mcfpp.command.TargetCapabilities.forVersion(top.mcfpp.Project.config.version)?.functionMacros == true

    fun floatToIntError(value: Float): String? = when {
        !value.isFinite() -> "Float-to-int conversion requires a finite input"
        value.toDouble() < Int.MIN_VALUE.toDouble() || value.toDouble() >= 2147483648.0 ->
            "Float-to-int conversion is outside the 32-bit integer range"
        else -> null
    }

    fun fold(source: TypeId, target: TypeId, value: CompilerValue): CompilerValue? {
        if (source == target) return value
        if (target == MCFPPNBTType.NBT.typeId) return CompilerValue.Typed(target, CompilerValue.Typed(source, value))
        if (TypeCompositions.runtimeBase(source) == target) {
            var payload = value
            while (payload is CompilerValue.Typed) payload = payload.payload
            return payload
        }
        if (!top.mcfpp.command.FloatProviders.enabled && (source == float || target == float)) return null
        if (value is CompilerValue.Typed) return fold(source, target, value.payload)
        if (source in integers && value is CompilerValue.Integral) return when (target) {
            int, long -> value
            byte -> CompilerValue.Integral(value.value.toByte().toLong())
            short -> CompilerValue.Integral(value.value.toShort().toLong())
            float -> CompilerValue.FloatBits(value.value.toFloat().toRawBits())
            double -> CompilerValue.DoubleBits(value.value.toDouble().toRawBits())
            else -> null
        }
        if (source == float && target in setOf(int, byte, short) && value is CompilerValue.FloatBits) {
            val number = Float.fromBits(value.bits)
            if (floatToIntError(number) != null) return null
            val integer = number.toInt()
            return CompilerValue.Integral(when (target) {
                byte -> integer.toByte().toLong()
                short -> integer.toShort().toLong()
                else -> integer.toLong()
            })
        }
        if (source == long && target == double && value is CompilerValue.Integral && supported(source, target))
            return CompilerValue.DoubleBits(value.value.toDouble().toRawBits())
        if (source in setOf(long, double) && target == float && top.mcfpp.command.FloatProviders.enabled) {
            val result = when (value) {
                is CompilerValue.Integral -> value.value.toFloat()
                is CompilerValue.DoubleBits -> Double.fromBits(value.bits).toFloat()
                else -> return null
            }
            return CompilerValue.FloatBits((if (result.isFinite()) result else 0f).toRawBits())
        }
        return null
    }
}
