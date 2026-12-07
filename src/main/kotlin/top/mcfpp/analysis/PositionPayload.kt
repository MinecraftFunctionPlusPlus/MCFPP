package top.mcfpp.analysis

import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.DoubleTag
import top.mcfpp.nbt.tags.primitive.FloatTag
import top.mcfpp.nbt.tags.primitive.LongTag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.lib.NBTPath
import top.mcfpp.core.lang.Var
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPUnionType
import top.mcfpp.type.TypeId

/** Encode coordinates as a homogeneous list while preserving the prefix and numeric width. */
internal object PositionPayload {
    fun isPosition(type: TypeId): Boolean = type == MCFPPBaseType.Pos2.typeId || type == MCFPPBaseType.Pos3.typeId

    fun supportsProjection(type: MCFPPType): Boolean = isPosition(type.typeId) || type is MCFPPUnionType &&
        type.types.any(::supportsProjection) && type.types.all { it.hasRuntimeRepresentation || supportsProjection(it) }

    fun isStored(value: Var<*>): Boolean {
        val binding = value.storageBinding ?: return false
        if (binding.data.layoutAt(binding.place) !is StorageLayout.Nbt) return false
        val actual = (binding.data.facts.read(binding.place)?.type as? TypeKnowledge.Exact)?.type
            ?.let(binding.data.types::get)
        return supportsProjection(value.type) || actual?.let(::supportsProjection) == true
    }

    fun attach(binding: StorageBinding, path: NBTPath = binding.path): StorageBinding {
        val layout = StorageLayout.Nbt(path.source.toString(), path.toCommandPart().toString())
        if (binding.place == binding.data.root) binding.data.relocate(path, layout, null)
        else binding.data.registerLayout(binding.place, layout)
        return binding.copy(path = path)
    }

    fun encode(value: CompilerValue.Typed): Tag<*>? {
        val parts = (value.payload as? CompilerValue.Sequence)?.elements ?: return null
        val size = if (value.type == MCFPPBaseType.Pos2.typeId) 2 else 3
        if (parts.size != size) return null
        val result = ListTag()
        for (part in parts) result.add(encodeDimension(part) ?: return null)
        return result
    }

    private fun encodeDimension(value: CompilerValue): CompoundTag? {
        if (value !is CompilerValue.Typed || value.type != MCFPPPrivateType.MCFPPCoordinateDimension.typeId) return null
        val parts = (value.payload as? CompilerValue.Sequence)?.elements ?: return null
        if (parts.size != 2) return null
        val prefix = (parts[0] as? CompilerValue.Text)?.value ?: return null
        if (prefix != "" && prefix != "~" && prefix != "^") return null
        val number = when (val numeric = parts[1]) {
            is CompilerValue.Integral -> LongTag(numeric.value)
            is CompilerValue.FloatBits -> FloatTag(Float.fromBits(numeric.bits).takeIf { it.isFinite() } ?: return null)
            is CompilerValue.DoubleBits -> DoubleTag(Double.fromBits(numeric.bits).takeIf { it.isFinite() } ?: return null)
            else -> return null
        }
        return CompoundTag().apply {
            put("prefix", StringTag(prefix))
            put("number", number)
        }
    }
}
