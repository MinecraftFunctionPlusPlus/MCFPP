package top.mcfpp.analysis

import top.mcfpp.library.syntax.lookupName
import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.antlr.fieldName
import top.mcfpp.core.lang.entity.EntityMembers
import top.mcfpp.core.lang.ref.NbtSchemaResolver
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.core.lang.context.ContextCallbacks
import top.mcfpp.core.lang.context.ContextTypes
import top.mcfpp.core.lang.context.MCFPPExecutionContextType
import top.mcfpp.model.function.*
import top.mcfpp.type.*
import top.mcfpp.analysis.DeclarationBinding.Bound
import top.mcfpp.analysis.DeclarationBinding.Failure
import top.mcfpp.syntax.DeclaredTypeSyntax.substituteReadonlyArguments

internal fun DeclarationBinding.bindSelector(receiver: Bound, selector: Parser.SelectorContext): Bound {
    top.mcfpp.core.lang.pool.PoolCallbacks.selector(receiver.type, selector)?.let {
        val callbacks = top.mcfpp.core.lang.pool.PoolCallbacks
        val binding = if (it.operation == top.mcfpp.core.lang.pool.PoolCallbacks.Operation.REMOVE) null
            else poolCallback(receiver.type, it)
        return Bound(callbacks.result(it, binding), dependencies = receiver.dependencies)
    }
    val addressCall = selector.`var`()?.functionCall()?.takeIf {
        NbtSchemaResolver.isAddress(receiver.type) && it.namespaceID().lookupName in setOf("path", "view")
    }
    if (addressCall != null) return call(addressCall, receiver)
    if (receiver.superOwner == null) memberMacroType(receiver.type, selector)?.let { return Bound(it) }
    top.mcfpp.antlr.KeywordMemberCalls.field(selector)?.let { return member(receiver, it) }
    if (selector.memberKeyword()?.text == "set" && receiver.type is MCFPPReferenceType) {
        val reference = receiver.type
        if (reference is MCFPPNBTViewType) throw Failure("Use a field or path to write through an NBT view")
        val arguments = selector.arguments() ?: throw Failure("set expects one value argument")
        if (arguments.readOnlyArgs() != null) throw Failure("set does not accept readonly arguments")
        val normal = arguments.normalArgs()
        val values: List<ParseTree> = normal.callArgumentList()?.callArgument()?.map {
            it.inlineLambda() ?: it.expression()
        }?.filterNotNull() ?: normal.expressionList()?.expression().orEmpty()
        if (values.size != 1) throw Failure("set expects one value argument")
        val input = bind(values.single(), reference.valueType)
        val scoreCopy = reference == MCFPPScoreRefType && input.type == MCFPPScoreRefType
        if (!scoreCopy && TypeRelations.resolveImplicitConversion(input.type, reference.valueType) == null)
            throw Failure("Cannot assign '${input.type}' to '${reference.valueType}' reference target")
        return Bound(MCFPPPrivateType.Void, dependencies = receiver.dependencies + input.dependencies)
    }
    top.mcfpp.core.lang.entity.EntityReadCallbacks.selector(receiver.type, selector)?.let {
        entityReadPlan(receiver.type, it)
        return Bound(MCFPPBaseType.Bool)
    }
    ContextCallbacks.selector(selector, receiver = receiver.type)?.let { return Bound(contextPlan(receiver.type, it, receiver.entityFacts).result) }
    val collection = top.mcfpp.analysis.lambda.LambdaCollections.selector(selector)
    if (collection != null && top.mcfpp.analysis.lambda.LambdaCollections.supports(receiver.type, collection.name))
        return Bound(collectionPlan(receiver.type, collection).result)
    top.mcfpp.antlr.KeywordMemberCalls.call(selector)?.let { return call(it, receiver) }
    return member(receiver, selector.`var`() ?: throw Failure("Cannot bind receiver member '${selector.text}'"))
}

internal fun DeclarationBinding.member(receiver: Bound, node: Parser.VarContext, expectedResult: MCFPPType? = null): Bound {
    val base = TypeCompositions.runtimeBase(receiver.type) ?: receiver.type
    val instanceEnum = base as? MCFPPEnumType
    val instanceMember = node.varWithSuffix()
    if (instanceEnum != null && instanceMember != null) {
        val name = instanceMember.Identifier().canonicalName
        val field = EnumField.entries.firstOrNull { it.sourceName == name }
        if (field != null) {
            val member = instanceEnum.member(receiver.constant)
            val type = field.type(instanceEnum, member.takeUnless { receiver.type is MCFPPUnionType })
            val constant = receiver.constant?.let { field.constant(instanceEnum, it, type) }
                ?.let { CompilerValue.Typed(type.typeId, it) }
            val descriptors = if (field == EnumField.DATA) member?.dataValueTypes.orEmpty() else emptyMap()
            return suffix(Bound(type, constant, receiver.dependencies,
                descriptors = receiver.descriptors + descriptors + (type.typeId to type)), instanceMember)
        }
    }
    preparation?.let { context ->
        if (node.functionCall() != null || node.bucketExpression() != null)
            unsupported(node, "Owned header member requires a field declaration")
        val field = context.ownedMember(receiver, node.varWithSuffix().Identifier().canonicalName, node)
        return suffix(field, node.varWithSuffix())
    }
    receiver.superOwner?.let { owner ->
        if (node.functionCall() != null) return call(node.functionCall(), receiver, expectedResult = expectedResult)
        if (node.bucketExpression() != null) throw Failure("An expression cannot name a super member")
        val field = superBinding { function.superField(owner, node.varWithSuffix().Identifier().canonicalName) }
        return suffix(Bound(field.field.type), node.varWithSuffix())
    }
    val meta = ((receiver.constant as? CompilerValue.Typed)?.payload as? CompilerValue.TypeValue)?.id?.let {
        receiver.descriptors[it] ?: MCFPPType.resolveTypeId(it)
    }
    (meta as? MCFPPDataTemplateType)?.let { outer ->
        node.varWithSuffix()?.Identifier()?.canonicalName?.let { name -> NestedTemplates.child(outer.template, name) }?.let { child ->
            val type = child.getType()
            return Bound(MCFPPConcreteType.Type, CompilerValue.Typed(MCFPPConcreteType.Type.typeId,
                CompilerValue.TypeValue(type.typeId)), descriptors = mapOf(type.typeId to type))
        }
    }
    val owner = (meta as? MCFPPDataTemplateType)?.template?.let { if (it is top.mcfpp.model.compound.ObjectCompoundData) it else it.companionObject }
        ?: (receiver.type as? MCFPPDataTemplateType)?.template
    node.functionCall()?.takeIf { it.namespaceID().lookupName == "copyFrom" &&
        receiver.type !is MCFPPReferenceType &&
        receiver.type.instanceData.scope.getFunctionCandidates("copyFrom").isEmpty() }?.let { invocation ->
        val arguments = invocation.arguments()
        val argument = arguments.normalArgs().expressionList()?.expression()?.singleOrNull()
            ?: arguments.normalArgs().callArgumentList()?.callArgument()?.singleOrNull()?.expression()
        if (arguments.readOnlyArgs() != null || argument == null)
            throw Failure("copyFrom expects one NBTRef<T> argument")
        val source = bind(argument)
        val type = source.type as? MCFPPNBTRefType ?: throw Failure("copyFrom expects an NBTRef<T> argument")
        if (receiver.type != MCFPPBaseType.Any && receiver.type != MCFPPNBTType.NBT && !type.valueType.isSubOf(receiver.type))
            throw Failure("Cannot copy raw '${type.valueType}' NBT into '${receiver.type}'")
        return Bound(MCFPPPrivateType.Void, dependencies = receiver.dependencies + source.dependencies)
    }
    node.functionCall()?.takeIf { invocation ->
        invocation.namespaceID().lookupName == "toString" && invocation.arguments().readOnlyArgs() == null &&
            invocation.arguments().normalArgs().let { args ->
                args.expressionList()?.expression().isNullOrEmpty() && args.callArgumentList()?.callArgument().isNullOrEmpty()
            }
    }?.let { return Bound(MCFPPBaseType.String, dependencies = receiver.dependencies) }
    if (node.functionCall() != null) return call(node.functionCall(), receiver, expectedResult = expectedResult)
    if (node.bucketExpression() != null) throw Failure("An expression cannot name a member")
    val name = node.varWithSuffix().Identifier().canonicalName
    if (NbtSchemaResolver.isAddress(receiver.type)) {
        val field = NbtSchemaResolver.field(receiver.type, name)
            ?: throw Failure("No writable NBT field '$name' on '${receiver.type}'")
        val owner = field.declaredParentTemplate ?: NbtSchemaResolver.schema(receiver.type)?.template
        if (owner != null && function.accessTo(owner) < field.accessModifier)
            throw Failure("Cannot access NBT field '$name'")
        return suffix(Bound(MCFPPNBTRefType(field.type), dependencies = receiver.dependencies), node.varWithSuffix())
    }
    val structuralField = objectField(receiver.type, name)
    if (meta == null && structuralField != null &&
        (receiver.type is MCFPPObjectType || receiver.type !is MCFPPDataTemplateType)) {
        val payload = (receiver.constant as? CompilerValue.Typed)?.payload as? CompilerValue.Record
        return suffix(Bound(structuralField, payload?.fields?.get(name), receiver.dependencies,
            descriptors = receiver.descriptors, literalIdentity = receiver.literalIdentity), node.varWithSuffix())
    }
    val entityTemplate = top.mcfpp.core.lang.entity.EntityMembers.template(receiver.type)
    if (entityTemplate != null) {
        val field = entityTemplate.scope.getVar(name)
        if (field?.isEntityMember == true)
            return suffix(Bound(field.type, dependencies = receiver.dependencies), node.varWithSuffix())
        if (field != null && receiver.type is MCFPPEntityRefType)
            throw Failure("Template field '$name' is not available on an entity reference")
    }
    if (receiver.type is MCFPPEntityType || receiver.type is MCFPPEntityRefType) {
        if (name == "score") return suffix(Bound(MCFPPDictType(MCFPPScoreRefType), dependencies = receiver.dependencies), node.varWithSuffix())
    }
    if (receiver.type is MCFPPExecutionContextType || receiver.type == ContextTypes.Position) {
        val member = ContextTypes.memberType(receiver.type, name)
            ?: throw Failure("Member '$name' is not defined on execution context '${receiver.type}'")
        return suffix(Bound(member, dependencies = receiver.dependencies,
            entityFacts = receiver.entityFacts.takeIf { name == "executor" }), node.varWithSuffix())
    }
    if (receiver.type is MCFPPMapType) {
        val memberType = when (name) {
            "keys" -> MCFPPListType(MCFPPBaseType.String)
            "keyValueSet" -> MCFPPDictType(receiver.type.generic.single())
            else -> null
        }
        if (memberType != null)
            return suffix(Bound(memberType, dependencies = receiver.dependencies), node.varWithSuffix())
    }
    val property = owner?.scope?.getProperty(name)
    if (property != null && property.accessor == null)
        throw Failure("Member '$name' is not readable on '${receiver.type.typeName}'")
    if (owner === template && (meta == null || owner is top.mcfpp.model.compound.ObjectCompoundData)) {
        values[name]?.let { return suffix(it, node.varWithSuffix()) }
        fields[name]?.let { return suffix(Bound(it, declaredTypeText = fieldDeclarationText(name)), node.varWithSuffix()) }
    }
    if (meta is MCFPPEnumType) {
        if (top.mcfpp.antlr.EnumEvaluation.current.isDeferredMember(meta.enum, name))
            throw DeclarationBinding.DeferredEnumMember(name)
        val member = meta.enum.getMember(name) ?: throw Failure("Unknown enum member '$name'")
        return Bound(meta, meta.snapshot(member))
    }
    val field = (owner?.scope ?: meta?.objectData?.scope ?: base.instanceData.scope).getVar(name)
    if (field != null) {
        if (field.isEntityMember && receiver.type is MCFPPDataTemplateType)
            throw Failure("Entity field '$name' requires an EntityRef receiver")
        val access = property?.accessModifier ?: field.accessModifier
        if (owner != null && function.accessTo(owner) < access) throw Failure("Cannot access declaration member '$name'")
        val origin = (owner as? top.mcfpp.model.compound.CompiledGenericDataTemplate)?.originTemplate
        val declared = origin?.let { template ->
            val fieldSyntax = template.ctx.templateMemberDeclaration().firstNotNullOfOrNull {
                it.templateMember().templateFieldDeclaration()?.takeIf { field -> field.fieldName == name }?.templateType()
            } ?: return@let null
            val actuals = receiver.declaredTypeText?.let(::sourceTypeBody)?.readOnlyArgs()?.expressionList()?.expression().orEmpty()
            substituteReadonlyArguments(fieldSyntax, template.readOnlyParams.zip(actuals).associate { (formal, actual) ->
                formal.identifier to actual.text
            })
        }
        val payload = (receiver.constant as? CompilerValue.Typed)?.payload as? CompilerValue.Record
        val constant = if (property?.accessor is top.mcfpp.model.property.FunctionAccessor || property?.accessor is top.mcfpp.model.property.NativeAccessor) null
            else payload?.fields?.get(name) ?: if (field.isStatic) ConstantBinding.semanticSnapshot(field) else null
        return suffix(Bound(field.type, constant, receiver.dependencies, declared, receiver.descriptors,
            literalIdentity = field.isConst || receiver.literalIdentity, optionalField = field.nullable), node.varWithSuffix())
    }
    throw Failure("Member '$name' is not defined on '${receiver.type}'")
}

/** Union reads require a field in every branch and preserve every possible read type. */
private fun DeclarationBinding.objectField(type: MCFPPType, name: String): MCFPPType? {
    if (type is MCFPPUnionType) {
        val fields = type.types.map { objectField(it, name) ?: return null }
        return TypeCompositions.union(*fields.toTypedArray())
    }
    val field = TypeCompositions.objectShape(type)?.fieldsByName?.get(name) ?: return null
    if (!field.readable) throw Failure("Member '$name' is not readable on '${type.typeName}'")
    return field.type
}
