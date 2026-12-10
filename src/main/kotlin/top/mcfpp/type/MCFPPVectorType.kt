package top.mcfpp.type

import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.VectorVar
import top.mcfpp.model.FieldContainer
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.collection.ListTag

class MCFPPVectorType(val dimension: Int, val floating: Boolean = false): MCFPPType(arrayListOf(MCFPPBaseType.Object)) {

    init { require(dimension > 0) { "Vector dimension must be positive" } }

    val componentType: MCFPPType get() = if (floating) MCFPPBaseType.Float else MCFPPBaseType.Int
    internal val libraryKey: String get() = if (floating) "fvec$dimension" else "vec$dimension"
    override val typeId: TypeId get() = TypeId.Applied(
        TypeId.Builtin(if (floating) "float_vector" else "vector"), listOf(TypeId.Builtin(dimension.toString())))

    override val instanceData by lazy {
        top.mcfpp.mni.VectorData.members(this)
    }

    override val typeName: String
        get() = if (floating) "fvec$dimension" else "ivec$dimension"

    override val nbtType: java.lang.Class<out Tag<*>>
        get() = ListTag::class.java

    override fun defaultValue(): Any? = null

    companion object {
        internal fun fromSpelling(name: String): MCFPPVectorType? {
            val digits = when {
                name.startsWith("vec") -> name.drop(3)
                name.startsWith("ivec") || name.startsWith("fvec") -> name.drop(4)
                else -> return null
            }
            if (digits.any { it !in '0'..'9' }) return null
            return digits.toIntOrNull()?.takeIf { it > 0 }?.let { MCFPPVectorType(it, name.startsWith("fvec")) }
        }

        internal fun fromIdentity(id: TypeId): MCFPPVectorType? {
            val applied = id as? TypeId.Applied ?: return null
            val prefix = when ((applied.constructor as? TypeId.Builtin)?.key) {
                "vector" -> "vec"
                "float_vector" -> "fvec"
                else -> return null
            }
            val dimension = (applied.arguments.singleOrNull() as? TypeId.Builtin)?.key ?: return null
            return fromSpelling(prefix + dimension)?.takeIf { it.typeId == id }
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun build(identifier: String, container: FieldContainer, value: Any?): Var<*> = VectorVar(this, identifier).also {
        top.mcfpp.analysis.StorageAccess.initializeLiteral(it, value as top.mcfpp.analysis.CompilerValue)
    }
    @Suppress("UNCHECKED_CAST")
    override fun build(identifier: String, value: Any?): Var<*> = top.mcfpp.analysis.StorageAccess.literal(this, value as top.mcfpp.analysis.CompilerValue, identifier)
    override fun buildUnConcrete(identifier: String, container: FieldContainer): Var<*> = VectorVar(this, identifier)
    override fun buildUnConcrete(identifier: String): Var<*> = VectorVar(this, identifier)

}
