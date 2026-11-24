package top.mcfpp.analysis

import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.core.lang.context.ContextCallbacks
import top.mcfpp.core.lang.context.ContextTypes
import top.mcfpp.core.lang.context.MCFPPExecutionContextType
import top.mcfpp.model.function.*
import top.mcfpp.type.*
import top.mcfpp.analysis.DeclarationBinding.Bound
import top.mcfpp.analysis.DeclarationBinding.Failure

internal fun DeclarationBinding.bindSelector(receiver: Bound, selector: Parser.SelectorContext): Bound {
    if (receiver.superOwner == null) memberMacroType(receiver.type, selector)?.let { return Bound(it) }
    if (selector.memberKeyword()?.text == "text" && selector.arguments() == null)
        return Bound(top.mcfpp.core.lang.entity.DisplayProperties.memberType(receiver.type, "text")
            ?: throw Failure("Unknown display property 'text'"), dependencies = receiver.dependencies)
    if (selector.memberKeyword()?.text == "set" && receiver.type is MCFPPReferenceType) {
        val reference = receiver.type as? MCFPPReferenceType ?: throw Failure("set requires ScoreRef or NBTRef<T>")
        val arguments = selector.arguments() ?: throw Failure("set expects one value argument")
        if (arguments.readOnlyArgs() != null) throw Failure("set does not accept readonly arguments")
        val normal = arguments.normalArgs()
        val values: List<ParseTree> = normal.callArgumentList()?.callArgument()?.map {
            if (it.REF() != null) throw Failure(top.mcfpp.antlr.LegacyReferenceSyntax.MESSAGE)
            it.inlineLambda() ?: it.expression()
        }?.filterNotNull() ?: normal.expressionList()?.expression().orEmpty()
        if (values.size != 1) throw Failure("set expects one value argument")
        val input = bind(values.single(), reference.valueType)
        if (TypeRelations.resolveImplicitConversion(input.type, reference.valueType) == null)
            throw Failure("Cannot assign '${input.type}' to '${reference.valueType}' reference target")
        return Bound(MCFPPPrivateType.Void, dependencies = receiver.dependencies + input.dependencies)
    }
    top.mcfpp.core.lang.entity.EntityReadCallbacks.selector(selector)?.let {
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

internal fun DeclarationBinding.member(receiver: Bound, node: Parser.VarContext): Bound {
    val instanceEnum = receiver.type as? MCFPPEnumType
    val instanceMember = node.varWithSuffix()
    if (instanceEnum != null && instanceMember != null) {
        val payload = (receiver.constant as? CompilerValue.Typed)?.payload ?: receiver.constant
        val record = payload as? CompilerValue.Record
        val ordinal = record?.fields?.get("ordinal") as? CompilerValue.Integral
        val name = instanceMember.Identifier().text
        val intrinsic = when (name) {
            "value" -> {
                Bound(MCFPPBaseType.Int, ordinal?.let { CompilerValue.Typed(MCFPPBaseType.Int.typeId, it) },
                    receiver.dependencies)
            }
            "identifier" -> {
                val member = ordinal?.value?.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }
                    ?.let { instanceEnum.enum.getMember(it.toInt()) }
                Bound(MCFPPBaseType.String, member?.let { CompilerValue.Typed(MCFPPBaseType.String.typeId,
                    CompilerValue.Text(it.identifier)) }, receiver.dependencies)
            }
            "data" -> Bound(MCFPPNBTType.NBT, record?.fields?.get("data")?.let {
                CompilerValue.Typed(MCFPPNBTType.NBT.typeId, (it as? CompilerValue.Typed)?.payload ?: it)
            }, receiver.dependencies)
            else -> null
        }
        if (intrinsic != null) return suffix(intrinsic.copy(
            descriptors = receiver.descriptors + (intrinsic.type.typeId to intrinsic.type)), instanceMember)
    }
    preparation?.let { context ->
        if (node.functionCall() != null || node.bucketExpression() != null)
            unsupported(node, "Owned header member requires a field declaration")
        val field = context.ownedMember(receiver, node.varWithSuffix().Identifier().text, node)
        return suffix(field, node.varWithSuffix())
    }
    receiver.superOwner?.let { owner ->
        if (node.functionCall() != null) return call(node.functionCall(), receiver)
        if (node.bucketExpression() != null) throw Failure("An expression cannot name a super member")
        val field = superBinding { function.superField(owner, node.varWithSuffix().Identifier().text) }
        return suffix(Bound(field.field.type), node.varWithSuffix())
    }
    val meta = ((receiver.constant as? CompilerValue.Typed)?.payload as? CompilerValue.TypeValue)?.id?.let {
        receiver.descriptors[it] ?: MCFPPType.resolveTypeId(it)
    }
    (meta as? MCFPPDataTemplateType)?.let { outer ->
        node.varWithSuffix()?.Identifier()?.text?.let { name -> NestedTemplates.child(outer.template, name) }?.let { child ->
            val type = child.getType()
            return Bound(MCFPPConcreteType.Type, CompilerValue.Typed(MCFPPConcreteType.Type.typeId,
                CompilerValue.TypeValue(type.typeId)), descriptors = mapOf(type.typeId to type))
        }
    }
    val owner = (meta as? MCFPPDataTemplateType)?.template?.let { if (it is top.mcfpp.model.compound.ObjectCompoundData) it else it.companionObject }
        ?: (receiver.type as? MCFPPDataTemplateType)?.template
    node.functionCall()?.takeIf { invocation ->
        invocation.namespaceID().text == "toString" && invocation.arguments().readOnlyArgs() == null &&
            invocation.arguments().normalArgs().let { args ->
                args.expressionList()?.expression().isNullOrEmpty() && args.callArgumentList()?.callArgument().isNullOrEmpty()
            }
    }?.let { return Bound(MCFPPBaseType.String, dependencies = receiver.dependencies) }
    if (node.functionCall() != null) return call(node.functionCall(), receiver)
    if (node.bucketExpression() != null) throw Failure("An expression cannot name a member")
    val name = node.varWithSuffix().Identifier().text
    val structuralField = objectField(receiver.type, name)
    if (meta == null && structuralField != null &&
        (receiver.type is MCFPPObjectType || receiver.type !is MCFPPDataTemplateType)) {
        val payload = (receiver.constant as? CompilerValue.Typed)?.payload as? CompilerValue.Record
        return suffix(Bound(structuralField, payload?.fields?.get(name), receiver.dependencies,
            descriptors = receiver.descriptors), node.varWithSuffix())
    }
    if (receiver.type is MCFPPEntityRefType) {
        val field = receiver.type.templateType.template.scope.getVar(name)
        if (field?.isEntityMember == true)
            return suffix(Bound(field.type, dependencies = receiver.dependencies), node.varWithSuffix())
        if (field != null) throw Failure("Template field '$name' is not available on an entity reference")
    }
    top.mcfpp.core.lang.entity.DisplayProperties.memberType(receiver.type, name)?.let {
        return suffix(Bound(it, dependencies = receiver.dependencies), node.varWithSuffix())
    }
    if (receiver.type is MCFPPEntityType) {
        if (name == "dat") return suffix(Bound(top.mcfpp.core.lang.entity.EntityMembers.dataForFacts(receiver.entityFacts).getType(),
            dependencies = receiver.dependencies, entityAddress = true), node.varWithSuffix())
        if (name == "score") return suffix(Bound(MCFPPDictType(MCFPPScoreRefType), dependencies = receiver.dependencies), node.varWithSuffix())
    }
    if (receiver.entityAddress) {
        val stored = (receiver.type as? MCFPPNBTRefType)?.valueType ?: receiver.type
        val schema = stored as? MCFPPDataTemplateType
            ?: throw Failure("NBT address '$stored' has no field '$name'")
        schema.tryResolve()
        val field = schema.template.scope.getVar(name) ?: throw Failure("Unknown entity NBT field '$name'")
        if (function.accessTo(schema.template) < field.accessModifier) throw Failure("Cannot access entity NBT field '$name'")
        return suffix(Bound(MCFPPNBTRefType(field.type), dependencies = receiver.dependencies, entityAddress = true), node.varWithSuffix())
    }
    if (receiver.type is MCFPPExecutionContextType) {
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
        val member = meta.enum.members[name] ?: throw Failure("Unknown enum member '$name'")
        return Bound(meta, meta.snapshot(member))
    }
    val field = (owner?.scope ?: meta?.objectData?.scope ?: receiver.type.instanceData.scope).getVar(name)
    if (field != null) {
        if (field.isEntityMember && receiver.type is MCFPPDataTemplateType)
            throw Failure("Entity field '$name' requires an EntityRef receiver")
        val access = property?.accessModifier ?: field.accessModifier
        if (owner != null && function.accessTo(owner) < access) throw Failure("Cannot access declaration member '$name'")
        val origin = (owner as? top.mcfpp.model.compound.CompiledGenericDataTemplate)?.originTemplate
        var declared = origin?.ctx?.templateMemberDeclaration()?.firstNotNullOfOrNull {
            it.templateMember().templateFieldDeclaration()?.takeIf { field -> field.Identifier().text == name }?.templateType()?.text
        }
        receiver.declaredTypeText?.let(::sourceTypeBody)?.let { syntax ->
            origin?.readOnlyParams?.zip(syntax.readOnlyArgs()?.expressionList()?.expression().orEmpty())?.forEach { (formal, actual) ->
                declared = declared?.replace(Regex("\\b${Regex.escape(formal.identifier)}\\b"), "(${actual.text})")
            }
        }
        val payload = (receiver.constant as? CompilerValue.Typed)?.payload as? CompilerValue.Record
        val constant = if (property?.accessor is top.mcfpp.model.property.FunctionAccessor || property?.accessor is top.mcfpp.model.property.NativeAccessor) null
            else payload?.fields?.get(name) ?: if (field.isStatic) ConstantBinding.semanticSnapshot(field) else null
        return suffix(Bound(field.type, constant, receiver.dependencies, declared, receiver.descriptors), node.varWithSuffix())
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
