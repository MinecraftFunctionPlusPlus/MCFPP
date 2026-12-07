package top.mcfpp.type

import top.mcfpp.model.compound.DeclarationVariance
import top.mcfpp.type.ReinterpretationCompatibility.Result

/** Query-local recursion state makes structural comparisons safe for recursive declarations. */
internal class TypeRelationQuery<T : Any>(private val model: TypeRelationModel<T>) {
    private fun id(type: T) = model.id(type)
    private fun kind(type: T) = model.kind(type)

    fun isSubtype(source: T, target: T): Boolean = subtype(source, target, hashSetOf())

    private fun subtype(source: T, target: T, visited: MutableSet<Pair<TypeId, TypeId>>): Boolean {
        val from = id(source)
        val to = id(target)
        if (from == to) return true
        val sourceKind = kind(source)
        val targetKind = kind(target)
        if (sourceKind == RelationKind.NEVER) return model.valueType(target)
        if (targetKind == RelationKind.NEVER) return false
        if (!visited.add(from to to)) return true
        fun compare(left: T, right: T) = subtype(left, right, HashSet(visited))
        if (targetKind == RelationKind.INTERSECTION) return model.components(target).all { compare(source, it) }
        if (sourceKind == RelationKind.INTERSECTION) return model.intersectionShape(source)?.let { compare(it, target) }
            ?: model.components(source).any { compare(it, target) }
        if (sourceKind == RelationKind.UNION) return model.components(source).all { compare(it, target) }
        if (targetKind == RelationKind.UNION) return model.components(target).any { compare(source, it) }
        if (targetKind == RelationKind.LITERAL) return false
        if (sourceKind == RelationKind.LITERAL) return compare(requireNotNull(model.argument(source)), target)
        if (sourceKind == RelationKind.ENTITY_REF && targetKind == RelationKind.ENTITY_REF)
            return subtype(requireNotNull(model.argument(source)), requireNotNull(model.argument(target)), visited)
        if (sourceKind == RelationKind.CONTEXT || targetKind == RelationKind.CONTEXT)
            return model.parents(source).any { compare(it, target) }
        if (sourceKind == RelationKind.FUNCTION || targetKind == RelationKind.FUNCTION) {
            val left = model.function(source) ?: return false
            val right = model.function(target) ?: return false
            return left.category == right.category && left.contexts == right.contexts &&
                left.parameters.size == right.parameters.size && left.parameters.indices.all { compare(right.parameters[it], left.parameters[it]) } &&
                compare(left.result, right.result)
        }
        if (!model.valueType(source) || !model.valueType(target)) return false
        if (to == MCFPPBaseType.Object.typeId) return true
        val templates = sourceKind == RelationKind.TEMPLATE && targetKind == RelationKind.TEMPLATE
        if (templates && to == model.baseTemplate) return true
        val left = model.specialization(source)
        val right = model.specialization(target)
        if (left != null && right != null && !left.objectOrigin && left.origin == right.origin) {
            return left.arguments.indices.all { index ->
                val actual = left.arguments[index]
                val expected = right.arguments[index]
                when (actual.variance) {
                    DeclarationVariance.INVARIANT -> actual.value == expected.value
                    DeclarationVariance.OUT -> actual.type != null && expected.type != null && compare(actual.type, expected.type)
                    DeclarationVariance.IN -> actual.type != null && expected.type != null && compare(expected.type, actual.type)
                }
            }
        }
        if (model.generic(source) && model.generic(target)) return false
        if (templates) {
            val supplied = model.shape(source)
            return model.shape(target).values.all { field ->
                val actual = supplied[field.name]
                when {
                    actual == null -> field.optional
                    actual.optional && !field.optional -> false
                    actual.optional && kind(actual.type) == RelationKind.NEVER -> field.optional
                    id(field.type) == MCFPPBaseType.Any.typeId -> implicit(actual.type, field.type) != null
                    else -> compare(actual.type, field.type)
                }
            }
        }
        return model.parents(source).any { compare(it, target) }
    }

    fun implicit(source: T, target: T): TypeRelations.Conversion? {
        val from = id(source)
        val to = id(target)
        val sourceKind = kind(source)
        val targetKind = kind(target)
        if (from == to) return TypeRelations.Conversion.EXACT
        if (sourceKind == RelationKind.LITERAL && targetKind != RelationKind.LITERAL) {
            if (targetKind == RelationKind.UNION && isSubtype(source, target)) return TypeRelations.Conversion.NOMINAL
            return implicit(requireNotNull(model.argument(source)), target)?.let {
                if (it == TypeRelations.Conversion.EXACT) TypeRelations.Conversion.NOMINAL else it
            }
        }
        if (sourceKind == RelationKind.ENTITY_REF && targetKind == RelationKind.ENTITY) {
            val supplied = model.entityKinds(source)
            val required = model.entityKinds(target)
            return TypeRelations.Conversion.NOMINAL.takeIf { required == null || supplied != null && required.containsAll(supplied) }
        }
        if (sourceKind == RelationKind.CONTEXT || targetKind == RelationKind.CONTEXT ||
            sourceKind == RelationKind.FUNCTION || targetKind == RelationKind.FUNCTION)
            return TypeRelations.Conversion.NOMINAL.takeIf { isSubtype(source, target) }
        if (!model.valueType(source) || !model.valueType(target)) return null
        if (to == MCFPPBaseType.Object.typeId) return TypeRelations.Conversion.OBJECT
        if (to == MCFPPBaseType.Any.typeId) return TypeRelations.Conversion.ANY
        if (to == MCFPPNBTType.NBT.typeId && model.nbtEncodable(source))
            return if (isSubtype(source, target)) TypeRelations.Conversion.NOMINAL else TypeRelations.Conversion.NBT_ENCODING
        if (from == MCFPPBaseType.Int.typeId && to == MCFPPBaseType.Float.typeId) return TypeRelations.Conversion.INT_TO_FLOAT
        return TypeRelations.Conversion.NOMINAL.takeIf { isSubtype(source, target) }
    }

    fun reinterpretation(source: T, target: T): Result = reinterpretation(source, target, hashSetOf())

    private fun reinterpretation(source: T, target: T, visited: MutableSet<Pair<TypeId, TypeId>>): Result {
        val from = id(source)
        val to = id(target)
        if (model.alias(source)?.let(::id) == to || model.alias(target)?.let(::id) == from) return Result.Compatible
        if (from == MCFPPBaseType.Any.typeId || isSubtype(source, target)) return Result.Compatible
        if (!visited.add(from to to)) return Result.Compatible
        if (kind(source) != RelationKind.TEMPLATE || kind(target) != RelationKind.TEMPLATE)
            return Result.Unproven("${model.name(source)} and ${model.name(target)} have no proven common representation")
        if (isSubtype(target, source)) return Result.Unproven("nominal downcast has no proof of the actual source type")
        val required = requireNotNull(model.representation(target))
        if (required.abstract) return Result.Unproven("target template requires an abstract implementation")
        val supplied = requireNotNull(model.representation(source)).fields.associateBy { it.name }
        for (field in required.fields) {
            val actual = supplied[field.name]
            if (actual == null) {
                if (field.optional) continue
                return Result.Unproven("missing field '${field.name}'")
            }
            if (!actual.public) return Result.Unproven("source field '${field.name}' is not public")
            if (actual.optional && !field.optional) return Result.Unproven("field '${field.name}' may be absent")
            if (!field.constant) {
                if (actual.constant || id(actual.type) != id(field.type))
                    return Result.Unproven("writable field '${field.name}' requires the same type and writability")
            } else {
                val compatible = reinterpretation(actual.type, field.type, visited)
                if (compatible is Result.Unproven) return Result.Unproven("field '${field.name}': ${compatible.reason}")
            }
        }
        return Result.Compatible
    }
}
