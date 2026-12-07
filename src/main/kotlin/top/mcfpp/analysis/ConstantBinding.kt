package top.mcfpp.analysis

import top.mcfpp.core.lang.Var
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPLiteralType
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPNBTType
import top.mcfpp.type.MCFPPEnumType
import top.mcfpp.type.TypeCompositions
import top.mcfpp.util.LogProcessor

/** Language-level constant rules are independent of optional backend folding. */
internal object ConstantBinding {
    fun semanticSnapshot(value: Var<*>): CompilerValue? {
        return StorageAccess.snapshot(value)
    }

    fun literalSnapshot(value: Var<*>): CompilerValue? =
        if (hasLiteralIdentity(value)) StorageAccess.snapshot(value) else null

    fun hasLiteralIdentity(value: Var<*>): Boolean {
        val binding = value.storageBinding
        val declaration = value.symbol ?: binding?.data?.declarations?.get(binding.place)
            ?: binding?.data?.declarations?.get(binding.data.root)
        return value.isConst || declaration?.let { !it.mutable && !it.foldedRuntimeValue } == true
    }

    fun preserveLiteralIdentity(result: Var<*>, source: Var<*>): Var<*> {
        if (result === source || hasLiteralIdentity(source)) return result
        val declaration = result.symbol?.takeIf { it.isLiteral && !it.foldedRuntimeValue } ?: return result
        val folded = declaration.copy(foldedRuntimeValue = true)
        result.symbol = folded
        result.storageBinding?.let { it.data.declarations[it.place] = folded }
        return result
    }
    fun requireValue(name: String, value: CompilerValue?): Boolean {
        if (value != null) return true
        LogProcessor.error("Constant '$name' requires a complete compile-time initializer")
        return false
    }

    fun restore(field: Var<*>): Var<*>? = field.declarationConstant?.let {
        StorageAccess.restore(field.type, it, field.identifier, StorageAccess.boundTypes(field))
    }

    fun bindDeclaration(field: Var<*>, value: CompilerValue, types: Map<top.mcfpp.type.TypeId, MCFPPType>) {
        val literal = literalType(field.type, value)
        if (literal != null) field.type = literal
        val closed = literal?.let { CompilerValue.Typed(it.typeId, it.value) } ?: value
        field.declarationConstant = closed
        val binding = field.storageBinding ?: StorageAccess.ensure(field)
        binding.data.types.putAll(types)
        literal?.let { binding.data.types[it.primitive.typeId] = it.primitive }
        binding.data.types[field.type.typeId] = field.type
        field.symbol?.let { old ->
            field.symbol = old.copy(declaredType = field.type.typeId)
            binding.data.declarations[binding.place] = field.symbol!!
        }
        MCFPPType.registerSnapshotTypes(closed, binding.data.types)
        binding.data.facts.refine(binding.place, ValueFacts(TypeKnowledge.Exact(field.type.typeId), ValueKnowledge.Constant(closed),
            reference = binding.data.facts.read(binding.place)?.reference))
    }

    fun literalType(type: MCFPPType, value: CompilerValue): MCFPPLiteralType? {
        if (type is MCFPPLiteralType) return type.takeIf { it.matches(value) }
        val primitive = type
        if (primitive !in setOf(MCFPPBaseType.Int, MCFPPBaseType.Float, MCFPPBaseType.Bool, MCFPPBaseType.String,
                MCFPPNBTType.Byte, MCFPPNBTType.Short, MCFPPNBTType.Long, MCFPPNBTType.Double) && primitive !is MCFPPEnumType) return null
        return TypeCompositions.literalOrNull(primitive, value)
    }

    fun protected(declaration: Symbol, place: Place, facts: FlowFacts): Boolean =
        declaration.readonly || !declaration.mutable && !declaration.isLiteral &&
            facts.read(place)?.state != ValueState.UNINITIALIZED
}
