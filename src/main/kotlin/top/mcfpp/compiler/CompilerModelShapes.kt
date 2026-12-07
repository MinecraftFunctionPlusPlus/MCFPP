package top.mcfpp.compiler

import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.entity.SelectorVar
import top.mcfpp.core.lang.nbt.*
import top.mcfpp.core.lang.obj.*
import top.mcfpp.doc.*
import top.mcfpp.model.compound.*
import top.mcfpp.model.compound.Enum
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.*
import top.mcfpp.type.*

/** Canonical compiler-owned model shapes. Admission precedes access to overridable extension state. */
internal object CompilerModelShapes {
    val compounds = setOf<Class<*>>(
        CompoundData::class.java, DataTemplate::class.java,
        ObjectDataTemplate::class.java, GenericDataTemplate::class.java, GenericObjectDataTemplate::class.java,
        CompiledGenericDataTemplate::class.java, CompiledGenericObjectDataTemplate::class.java,
        TypeDataTemplate::class.java, UnionDataTemplate::class.java, UnknownTemplate::class.java,
        UnsolvedTemplate::class.java, UnsolvedObjectTemplate::class.java,
        UnsolvedGenericTemplate::class.java, UnsolvedGenericObjectTemplate::class.java, Enum::class.java
    )
    val functions = setOf<Class<*>>(
        top.mcfpp.core.lang.entity.EntityTemplates.SummonFunction::class.java,
        Function::class.java, NativeFunction::class.java,
        GenericFunction::class.java, ExtensionFunction::class.java, GenericExtensionFunction::class.java,
        InlineFunction::class.java, InternalFunction::class.java, NoStackFunction::class.java, MCFunction::class.java,
        DataTemplateConstructor::class.java, TypeDataTemplateConstructor::class.java, UnknownFunction::class.java,
        top.mcfpp.model.function.TemplateFactory::class.java,
        UnresolvedFunction::class.java, UnresolvedNativeFunction::class.java
    )
    val values = setOf<Class<*>>(
        top.mcfpp.core.lang.entity.EntityRefVar::class.java,
        top.mcfpp.type.UUIDVar::class.java, top.mcfpp.core.lang.entity.EntityPropertyView::class.java,
        top.mcfpp.core.lang.ref.ReferenceVar::class.java,
        MCInt::class.java, MCFloat::class.java, MCAny::class.java, MCObject::class.java, top.mcfpp.core.lang.FunctionValue::class.java,
        ScoreBool::class.java, DataTemplateObject::class.java, TypeDataTemplateObject::class.java,
        StaticMemberView::class.java, EnumVar::class.java, PropertyVar::class.java, MCFPPTypeVar::class.java,
        UnknownVar::class.java, UnresolvedVar::class.java, RangeVar::class.java, VectorVar::class.java,
        Pos3Var::class.java, Pos2Var::class.java, PosDimension::class.java, SelectorVar::class.java,
        JsonText::class.java, ImmutableList::class.java, NBTBasedData::class.java, NBTList::class.java,
        NBTDictionary::class.java, NBTMap::class.java, MCString::class.java, MCByte::class.java,
        MCShort::class.java, MCLong::class.java, MCDouble::class.java, NBTByteArray::class.java,
        NBTIntArray::class.java, NBTLongArray::class.java, EntityUUIDVar::class.java, UnionTypeVar::class.java,
        Null::class.java, top.mcfpp.core.lang.Void::class.java,
        top.mcfpp.core.lang.context.ExecutionContextVar::class.java,
        top.mcfpp.core.lang.context.BoundExecutorVar::class.java,
        top.mcfpp.core.lang.context.BoundPositionVar::class.java,
        top.mcfpp.core.lang.pool.PoolEntryValue::class.java,
        top.mcfpp.core.lang.pool.PoolStateValue::class.java,
        top.mcfpp.core.lang.pool.PoolTargetValue::class.java,
        top.mcfpp.core.lang.pool.PoolInteger::class.java
    )
    val types = setOf<Class<*>>(
        MCFPPEntityRefType::class.java,
        MCFPPUUIDType::class.java,
        MCFPPReferenceType::class.java, MCFPPScoreRefType::class.java, MCFPPBlockRefType::class.java,
        MCFPPNBTRefType::class.java, MCFPPNBTViewType::class.java,
        MCFPPType::class.java, MCFPPConcreteType::class.java, MCFPPFunctionType::class.java,
        MCFPPObjectType::class.java, MCFPPLiteralType::class.java, MCFPPIntersectionType::class.java, MCFPPNeverType::class.java,
        MCFPPGenericParamType::class.java, UnresolvedType::class.java, MCFPPTypeAliasType::class.java,
        MCFPPNotCompiledGenericType::class.java, MCFPPDataTemplateType::class.java, MCFPPTypeDataTemplateType::class.java,
        MCFPPObjectDataTemplateType::class.java, MCFPPEnumType::class.java,
        MCFPPGenericDataTemplateType::class.java, MCFPPGenericObjectDataTemplateType::class.java,
        MCFPPUnionType::class.java, MCFPPVectorType::class.java,
        MCFPPEntityType::class.java, MCFPPEntityType.Player::class.java, MCFPPListType::class.java,
        MCFPPImmutableListType::class.java, MCFPPCompoundType::class.java, MCFPPDictType::class.java, MCFPPMapType::class.java,
        MCFPPBaseType.Object::class.java, MCFPPBaseType.Any::class.java, MCFPPBaseType.Int::class.java,
        MCFPPBaseType.String::class.java, MCFPPBaseType.Float::class.java, MCFPPBaseType.Bool::class.java,
        MCFPPBaseType.JsonText::class.java, MCFPPBaseType.Range::class.java, MCFPPBaseType.Pos2::class.java,
        MCFPPBaseType.Pos3::class.java, MCFPPConcreteType.Type::class.java, MCFPPConcreteType.JavaVar::class.java,
        MCFPPPrivateType.StaticMemberViewType::class.java, MCFPPPrivateType.MCFPPCoordinateDimension::class.java,
        MCFPPPrivateType.Void::class.java, MCFPPPrivateType.Null::class.java, MCFPPPrivateType.Wildcard::class.java,
        MCFPPNBTType.NBT::class.java, MCFPPNBTType.Byte::class.java, MCFPPNBTType.Short::class.java,
        MCFPPNBTType.Long::class.java, MCFPPNBTType.Double::class.java, MCFPPNBTType.ByteArray::class.java,
        MCFPPNBTType.IntArray::class.java, MCFPPNBTType.LongArray::class.java,
        top.mcfpp.core.lang.context.MCFPPExecutionContextType::class.java,
        top.mcfpp.core.lang.context.MCFPPBoundPositionType::class.java,
        top.mcfpp.core.lang.context.MCFPPBoundComponentType::class.java
    )
    val documentTags = setOf<Class<*>>(
        SinceTag::class.java, DeprecatedTag::class.java, SeeTag::class.java,
        VersionTag::class.java, AuthorTag::class.java, BaseTag::class.java, ParamTag::class.java,
        ReturnTag::class.java, ThrowsTag::class.java, ContextTag::class.java,
        ReceiverTag::class.java, PropertyTag::class.java, ConstructorTag::class.java, SampleTag::class.java, UnknownTag::class.java
    )
    val functionScopes = setOf<Class<*>>(
        FunctionScope::class.java, top.mcfpp.analysis.lambda.LambdaCaptureScope::class.java,
        InternalFunctionScope::class.java,
        NoStackFunctionScope::class.java
    )
    // Pure declaration facts do not admit runtime-only entity adapters.
    val declarationValues = values - setOf(top.mcfpp.core.lang.entity.EntityRefVar::class.java, top.mcfpp.core.lang.entity.EntityPropertyView::class.java)
    val declarationCompounds = compounds - setOf(UnionDataTemplate::class.java, UnknownTemplate::class.java,
        UnsolvedGenericTemplate::class.java, UnsolvedGenericObjectTemplate::class.java)
    val declarationTypes = types - MCFPPPrivateType.StaticMemberViewType::class.java
}
