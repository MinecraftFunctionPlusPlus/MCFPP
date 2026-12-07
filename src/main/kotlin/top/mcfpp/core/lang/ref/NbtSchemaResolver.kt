package top.mcfpp.core.lang.ref

import top.mcfpp.core.lang.Var
import top.mcfpp.model.Member
import top.mcfpp.type.*

/** Language types determine the legal projections, independently of the address payload. */
internal object NbtSchemaResolver {
    data class Index(val keyType: MCFPPType, val valueType: MCFPPType)

    fun storedType(type: MCFPPType): MCFPPType = when (type) {
        is MCFPPNBTRefType -> type.valueType
        is MCFPPNBTViewType -> type.valueType
        else -> type
    }

    fun isAddress(type: MCFPPType?) = type is MCFPPNBTRefType || type is MCFPPNBTViewType

    fun schema(type: MCFPPType): MCFPPDataTemplateType? =
        (storedType(type) as? MCFPPDataTemplateType)?.also { it.tryResolve() }

    private fun layouts(type: MCFPPType): List<List<MCFPPDataTemplateType>> {
        val stored = storedType(type)
        val alternatives = if (stored is MCFPPUnionType) stored.types.toList() else listOf(stored)
        return alternatives.map { alternative ->
            val components = if (alternative is MCFPPIntersectionType) alternative.components else listOf(alternative)
            components.map { schema(it) ?: return emptyList() }
        }
    }

    fun declaration(type: MCFPPType, key: String): Var<*>? =
        layouts(type).flatten().mapNotNull { it.instanceData.scope.getVar(key) }.maxByOrNull { it.accessModifier }

    fun field(type: MCFPPType, key: String): Var<*>? {
        val layouts = layouts(type)
        val fields = layouts.map { layout ->
            val owners = layout.filter { it.instanceData.scope.getVar(key) != null }
            val declarations = owners.map { writableField(it, key) ?: return null }
            val field = declarations.maxByOrNull { it.accessModifier } ?: return null
            if (declarations.any { it.type.typeId != field.type.typeId }) return null
            field
        }
        val first = fields.firstOrNull() ?: return null
        if (fields.size > 1 && fields.any { it.type.typeId != first.type.typeId ||
                it.accessModifier != Member.AccessModifier.PUBLIC }) return null
        return first
    }

    private fun writableField(schema: MCFPPDataTemplateType, key: String): Var<*>? {
        val scope = schema.instanceData.scope
        val declaration = scope.getVar(key) ?: return null
        if (declaration.isStatic || declaration.isEntityMember || declaration.isConst) return null
        val parameters = (schema.template as? top.mcfpp.model.compound.CompiledGenericDataTemplate)
            ?.originTemplate?.readOnlyParams.orEmpty()
        if (parameters.any { it.identifier == key }) return null
        val property = scope.getProperty(key)
        if (property != null && (property.accessor !is top.mcfpp.model.property.SimpleAccessor ||
                property.mutator !is top.mcfpp.model.property.SimpleMutator)) return null
        return declaration
    }

    fun index(type: MCFPPType): Index? = when (val stored = storedType(type)) {
        is MCFPPListType -> Index(MCFPPBaseType.Int, stored.generic.single())
        is MCFPPDictType -> Index(MCFPPBaseType.String, stored.generic.single())
        else -> TypeRelations.arrayElementType(stored.typeId)?.let { Index(MCFPPBaseType.Int, it) }
    }

    fun viewConflict(type: MCFPPType, viewSchema: MCFPPType): String? {
        if (viewSchema == MCFPPNBTType.NBT || viewSchema is MCFPPGenericParamType) return null
        val requestedLayouts = layouts(viewSchema).flatten()
        if (requestedLayouts.isEmpty()) return "NBT view requires a compound schema"
        for (known in layouts(type).flatten()) {
            for (requested in requestedLayouts) for (field in requested.instanceFields) {
                val original = known.instanceData.scope.getVar(field.identifier) ?: continue
                if (original.type.typeId != field.type.typeId)
                    return "NBT view field '${field.identifier}' has type '${field.type}', expected '${original.type}'"
                if (writableField(requested, field.identifier) == null) continue
                if (writableField(known, field.identifier) == null)
                    return "NBT view field '${field.identifier}' would make a read-only field writable"
                if (field.accessModifier < original.accessModifier ||
                    original.accessModifier != Member.AccessModifier.PUBLIC &&
                    field.declaredParentTemplate?.nominalIdentity != original.declaredParentTemplate?.nominalIdentity)
                    return "NBT view field '${field.identifier}' would widen access to a restricted field"
            }
        }
        return null
    }
}
