package top.mcfpp.model.scope

import top.mcfpp.core.lang.Var
import top.mcfpp.model.Member
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.property.Property
import top.mcfpp.type.*

/** Immutable slot facts shared by real layout and pure header inheritance. */
internal data class FieldContract(val typeId: TypeId, val nullable: Boolean, val isStatic: Boolean,
                                  val isConst: Boolean, val access: Member.AccessModifier, val isFinal: Boolean) {
    fun differences(other: FieldContract): List<String> = buildList {
        if (typeId != other.typeId) add("typeId")
        if (nullable != other.nullable) add("nullable")
        if (isStatic != other.isStatic) add("static")
        if (isConst != other.isConst) add("const")
    }

    fun replacementDifferences(local: FieldContract): List<String> = differences(local) + buildList {
        if (local.access > access) add("access")
        if (isFinal) add("final")
    }
}

internal class FieldCandidate<T>(val owner: TypeId, val ancestors: Set<TypeId>,
                                 val contract: FieldContract, val value: T)
internal class FieldMerge<T>(val origins: List<FieldCandidate<T>>, val effective: List<FieldCandidate<T>>,
                             val conflicts: List<String>, val type: MCFPPType, val nullable: Boolean)

/** Data constraints compose; provenance is retained solely for declaration diagnostics. */
internal object InheritedFields {
    fun <T> merge(paths: List<FieldCandidate<T>>, typeOf: (T) -> MCFPPType): FieldMerge<T> {
        val origins = paths.sortedBy { it.owner.toString() }.distinctBy { it.owner }
        val conflicts = buildList {
            if (origins.any { it.contract.isStatic } && origins.any { !it.contract.isStatic }) add("static")
            if (origins.any { it.contract.isConst } && origins.any { !it.contract.isConst }) add("var/const")
        }
        val effective = origins.filter { base -> origins.none { derived ->
            derived.owner != base.owner && base.owner in derived.ancestors && derived.owner !in base.ancestors
        } }
        val fieldTypes = origins.map { typeOf(it.value) }
        val type = if (fieldTypes.any(TypeCompositions::hasDeferredComposition) ||
            top.mcfpp.Project.shouldDeferTypeCompositions && fieldTypes.any(TypeCompositions::hasUncompletedNominal))
            TypeCompositions.deferIntersection(fieldTypes)
        else TypeCompositions.intersection(fieldTypes)
        val nullable = origins.all { it.contract.nullable }
        return FieldMerge(origins, effective, conflicts +
            if (type.typeId == MCFPPNeverType.typeId && !nullable)
                listOf("required field type is never: ${origins.map { typeOf(it.value).typeName }.distinct().sorted().joinToString(" & ")}")
            else emptyList(),
            type, nullable)
    }

    fun ancestors(owner: CompoundData): Set<TypeId> {
        val result = linkedSetOf<TypeId>()
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<CompoundData, Boolean>())
        val pending = ArrayDeque<CompoundData>()
        pending.addAll(owner.parent)
        while (pending.isNotEmpty()) {
            val parent = pending.removeFirst()
            if (!visited.add(parent)) continue
            result.add(parent.inheritanceIdentity)
            pending.addAll(parent.parent)
        }
        if (owner is DataTemplate) result.add(DataTemplate.baseDataTemplate.inheritanceIdentity)
        return result
    }
}

/** Declaration provenance survives flattening; a copied field is still the same bound slot. */
internal data class FieldOrigin(val owner: CompoundData, val field: Var<*>, val property: Property?) {
    val type = if (field.isConst && field.type !is MCFPPLiteralType && field.declarationConstant != null)
        TypeCompositions.literalOrNull(field.type, field.declarationConstant!!) ?: field.type else field.type
    val typeId = type.typeId
    val nullable = field.nullable
    val isStatic = field.isStatic
    val isConst = field.isConst
    val access = field.accessModifier
    val isFinal = field.isFinal || property?.isFinal == true

    val contract = FieldContract(typeId, nullable, isStatic, isConst, access, isFinal)
    fun differences(other: FieldOrigin): List<String> = contract.differences(other.contract)
}

