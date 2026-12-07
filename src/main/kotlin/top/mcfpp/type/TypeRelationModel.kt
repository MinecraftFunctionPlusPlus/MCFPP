package top.mcfpp.type

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.core.lang.MCFPPTypeVar
import top.mcfpp.core.lang.context.MCFPPBoundComponentType
import top.mcfpp.core.lang.context.MCFPPBoundPositionType
import top.mcfpp.core.lang.context.MCFPPExecutionContextType
import top.mcfpp.core.lang.entity.EntityTemplates
import top.mcfpp.model.Member
import top.mcfpp.model.compound.CompiledGenericDataTemplate
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.DeclarationVariance
import top.mcfpp.model.compound.ObjectCompoundData

internal enum class RelationKind { NEVER, INTERSECTION, UNION, LITERAL, ENTITY_REF, ENTITY, CONTEXT, FUNCTION, TEMPLATE, DICTIONARY, OTHER }

internal data class RelationField<T>(val name: String, val type: T, val optional: Boolean)
internal data class RepresentationField<T>(val name: String, val type: T, val optional: Boolean, val public: Boolean, val constant: Boolean)
internal data class Representation<T>(val abstract: Boolean, val fields: List<RepresentationField<T>>)
internal data class RelationFunction<T>(val category: MCFPPFunctionType.ExecutionCategory, val contexts: List<TypeId>, val parameters: List<T>, val result: T)
internal data class RelationArgument<T>(val variance: DeclarationVariance, val value: CompilerValue, val type: T?)
internal data class RelationSpecialization<T>(val origin: TypeId, val objectOrigin: Boolean, val arguments: List<RelationArgument<T>>)

/** The relation engine reads only language facts. A live descriptor and a frozen record use the same rules. */
internal interface TypeRelationModel<T : Any> {
    val baseTemplate: TypeId
    fun id(type: T): TypeId
    fun name(type: T): String
    fun kind(type: T): RelationKind
    fun valueType(type: T): Boolean
    fun nbtEncodable(type: T): Boolean
    fun generic(type: T): Boolean
    fun parents(type: T): List<T>
    fun components(type: T): List<T>
    fun intersectionShape(type: T): T?
    fun argument(type: T): T?
    fun entityKinds(type: T): Set<String>?
    fun function(type: T): RelationFunction<T>?
    fun specialization(type: T): RelationSpecialization<T>?
    fun shape(type: T): Map<String, RelationField<T>>
    fun alias(type: T): T?
    fun representation(type: T): Representation<T>?
}

internal object LiveTypeRelationModel : TypeRelationModel<MCFPPType> {
    override val baseTemplate get() = DataTemplate.baseDataTemplate.getType().typeId
    override fun id(type: MCFPPType) = type.typeId
    override fun name(type: MCFPPType) = type.typeName
    override fun kind(type: MCFPPType) = when (type) {
        MCFPPNeverType -> RelationKind.NEVER
        is MCFPPIntersectionType -> RelationKind.INTERSECTION
        is MCFPPUnionType -> RelationKind.UNION
        is MCFPPLiteralType -> RelationKind.LITERAL
        is MCFPPEntityRefType -> RelationKind.ENTITY_REF
        is MCFPPEntityType -> RelationKind.ENTITY
        is MCFPPExecutionContextType, is MCFPPBoundPositionType, is MCFPPBoundComponentType -> RelationKind.CONTEXT
        is MCFPPFunctionType -> RelationKind.FUNCTION
        is MCFPPDataTemplateType -> RelationKind.TEMPLATE
        is MCFPPDictType -> RelationKind.DICTIONARY
        else -> RelationKind.OTHER
    }
    override fun valueType(type: MCFPPType) = type.isValueType
    override fun nbtEncodable(type: MCFPPType): Boolean = when (type) {
        MCFPPBaseType.Any, MCFPPBaseType.Object, MCFPPPrivateType.Null -> false
        MCFPPBaseType.Pos2, MCFPPBaseType.Pos3 -> true
        is MCFPPUnionType -> type.types.all(::nbtEncodable)
        is MCFPPLiteralType -> nbtEncodable(type.primitive)
        else -> type.hasRuntimeRepresentation
    }
    override fun generic(type: MCFPPType) = type is MCFPPTypeWithGeneric
    override fun parents(type: MCFPPType): List<MCFPPType> = type.parentType
    override fun components(type: MCFPPType): List<MCFPPType> = when (type) {
        is MCFPPIntersectionType -> type.components
        is MCFPPUnionType -> type.types.toList()
        else -> emptyList()
    }
    override fun intersectionShape(type: MCFPPType) = TypeCompositions.objectShape(type)
    override fun argument(type: MCFPPType) = when (type) {
        is MCFPPLiteralType -> type.primitive
        is MCFPPEntityRefType -> type.templateArgument
        else -> null
    }
    override fun entityKinds(type: MCFPPType): Set<String>? = when (type) {
        is MCFPPEntityType -> type.entityKinds
        is MCFPPEntityRefType -> (type.templateArgument as? MCFPPDataTemplateType)?.template?.let(EntityTemplates::kinds)
        else -> null
    }
    override fun function(type: MCFPPType) = (type as? MCFPPFunctionType)?.let {
        RelationFunction(it.executionCategory, it.contexts.map(MCFPPType::typeId), it.parameters, it.result)
    }
    override fun specialization(type: MCFPPType): RelationSpecialization<MCFPPType>? {
        val declaration = (type as? MCFPPDataTemplateType)?.template as? CompiledGenericDataTemplate ?: return null
        val origin = declaration.originTemplate
        val arguments = (type.typeId as TypeId.Specialized).arguments
        return RelationSpecialization(origin.getType().typeId, origin is ObjectCompoundData,
            origin.readOnlyParams.mapIndexed { index, parameter ->
                RelationArgument(parameter.variance, arguments[index], (declaration.args[index] as? MCFPPTypeVar)?.value)
            })
    }
    override fun shape(type: MCFPPType) = TypeCompositions.objectShape(type)!!.fields.associate { field ->
        field.name to RelationField(field.name, field.type, field.optional)
    }
    override fun alias(type: MCFPPType) = (type as? MCFPPTypeDataTemplateType)?.typeAs
    override fun representation(type: MCFPPType): Representation<MCFPPType>? {
        val template = (type as? MCFPPDataTemplateType)?.template ?: return null
        return Representation(template.scope.functions.values.any { overloads -> overloads.any { it.isAbstract && !it.isStatic } },
            template.scope.allVars.filterNot { it.isStatic }.map {
                RepresentationField(it.identifier, it.type, it.nullable, it.accessModifier == Member.AccessModifier.PUBLIC, it.isConst)
            })
    }
}
