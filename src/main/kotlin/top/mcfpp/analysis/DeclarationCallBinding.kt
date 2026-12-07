package top.mcfpp.analysis

import top.mcfpp.library.syntax.lookupName
import top.mcfpp.library.syntax.canonicalName
import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.antlr.mcfppLexer
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.core.lang.context.ContextCallbacks
import top.mcfpp.core.lang.context.ContextTypes
import top.mcfpp.model.Generic
import top.mcfpp.model.Member
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.TypeDataTemplate
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.*
import top.mcfpp.util.StringHelper.splitNamespaceID
import top.mcfpp.analysis.DeclarationBinding.Bound
import top.mcfpp.analysis.DeclarationBinding.Failure
import top.mcfpp.syntax.DeclaredTypeSyntax.substituteReadonlyArguments

/** Literal, union and dotted type spellings can parse as value expressions in argument lists. */
internal fun DeclarationBinding.readonlyLiteralType(context: Parser.ExpressionContext, expected: MCFPPType?): Bound? {
    if (expected != MCFPPConcreteType.Type) return null
    val syntax = TypeSyntaxResolver.parseSyntax(context.text) ?: return null
    val body = syntax.typeBody()
    if (body.literalType() == null && body.unionType() == null && body.className()?.nestedClassName().isNullOrEmpty())
        return null
    val type = type(syntax)
    return Bound(MCFPPConcreteType.Type, CompilerValue.Typed(MCFPPConcreteType.Type.typeId,
        CompilerValue.TypeValue(type.typeId)), descriptors = mapOf(type.typeId to type))
}

/** Braces in a readonly type actual can denote an object type without changing value expressions. */
internal fun DeclarationBinding.readonlyObjectType(context: Parser.ExpressionContext, expected: MCFPPType?): Bound? {
    TemplateLiteralSupport.unwrapAmbiguousObject(context)?.let { syntax ->
        if (expected != MCFPPConcreteType.Type || TemplateLiteralSupport.ambiguousObjectEntries(syntax)?.isEmpty() != true)
            return null
        val type = MCFPPObjectType(emptyList())
        return Bound(MCFPPConcreteType.Type, CompilerValue.Typed(MCFPPConcreteType.Type.typeId,
            CompilerValue.TypeValue(type.typeId)), descriptors = mapOf(type.typeId to type))
    }
    val compound = TemplateLiteralSupport.unwrapNbtLiteral(context)?.nbtCompound() ?: return null
    val entries = TemplateLiteralSupport.compoundEntries(compound)
    if (entries.isEmpty() && expected != MCFPPConcreteType.Type) return null
    if (entries.any { (_, entry) -> entry.key.type != mcfppLexer.Identifier || entry.expression() == null }) return null
    val descriptors = linkedMapOf<TypeId, MCFPPType>()
    val dependencies = linkedSetOf<String>()
    val fields = arrayListOf<ObjectFieldContract>()
    for ((name, entry) in entries) {
        val syntax = checkNotNull(entry.expression())
        val nestedExpected = MCFPPConcreteType.Type.takeIf { expected == MCFPPConcreteType.Type }
        val bound = readonlyLiteralType(syntax, nestedExpected) ?: readonlyObjectType(syntax, nestedExpected) ?: bind(syntax)
        if (bound.type != MCFPPConcreteType.Type) return null
        val constant = (bound.constant as? CompilerValue.Typed)?.payload ?: bound.constant
        val identity = (constant as? CompilerValue.TypeValue)?.id ?: return null
        val type = (bound.descriptors[identity] ?: if (preparation == null) MCFPPType.resolveTypeId(identity) else null)
            ?: return null
        fields.add(ObjectFieldContract(name, type))
        descriptors.putAll(bound.descriptors)
        descriptors[type.typeId] = type
        dependencies.addAll(bound.dependencies)
    }
    val type = MCFPPObjectType(fields)
    descriptors[type.typeId] = type
    return Bound(MCFPPConcreteType.Type, CompilerValue.Typed(MCFPPConcreteType.Type.typeId,
        CompilerValue.TypeValue(type.typeId)), dependencies, descriptors = descriptors)
}

/**
 * Binds a direct call whose final argument is a trailing lambda. This is the declaration
 * fact SYNC_CALL consumes; no command or runtime function value is constructed here.
 */
internal fun DeclarationBinding.bindLambdaCall(syntax: Parser.LambdaCallExpressionContext, expected: MCFPPType? = null): Bound {
    if (syntax.jvmAccessExpression() != null) {
        var receiver = bind(syntax.jvmAccessExpression().propertyOperator().primary())
        val before = syntax.selector().filter { it.start.tokenIndex < syntax.inlineLambda().start.tokenIndex }
        for (selector in before.dropLast(1)) receiver = bindSelector(receiver, selector)
        val expectedResult = expected.takeIf { before.size == syntax.selector().size }
        before.lastOrNull()?.let { memberMacroType(receiver.type, it, syntax.inlineLambda(), expectedResult) }?.let { type ->
            return syntax.selector().drop(before.size).fold(Bound(type), ::bindSelector)
        }
        before.lastOrNull()?.let { top.mcfpp.core.lang.entity.EntityReadCallbacks.selector(receiver.type, it, syntax.inlineLambda()) }?.let {
            entityReadPlan(receiver.type, it)
            receiver = Bound(MCFPPBaseType.Bool, dependencies = receiver.dependencies)
            for (selector in syntax.selector().drop(before.size)) receiver = bindSelector(receiver, selector)
            return receiver
        }
        before.lastOrNull()?.let { top.mcfpp.core.lang.pool.PoolCallbacks.selector(receiver.type, it, syntax.inlineLambda()) }?.let {
            val binding = poolCallback(receiver.type, it)
            return syntax.selector().drop(before.size).fold(Bound(
                top.mcfpp.core.lang.pool.PoolCallbacks.result(it, binding), dependencies = receiver.dependencies), ::bindSelector)
        }
        val context = before.lastOrNull()?.let { ContextCallbacks.selector(it, syntax.inlineLambda(), receiver.type) }
        if (context != null) {
            val plan = contextPlan(receiver.type, context, receiver.entityFacts)
            if (plan.result == MCFPPPrivateType.Void && syntax.selector().size != before.size)
                throw Failure("Context '${context.name}' returns void; its callback result cannot be selected")
            return syntax.selector().drop(before.size).fold(Bound(plan.result, dependencies = receiver.dependencies), ::bindSelector)
        }
        val collection = before.lastOrNull()?.let {
            top.mcfpp.analysis.lambda.LambdaCollections.selector(it, syntax.inlineLambda())?.copy(expectedResult = expectedResult)
        } ?: throw Failure("Trailing lambdas on this receiver have no collection target")
        if (!top.mcfpp.analysis.lambda.LambdaCollections.supports(receiver.type, collection.name))
            throw Failure("Collection '${collection.name}' requires a list receiver")
        receiver = Bound(collectionPlan(receiver.type, collection).result)
        for (selector in syntax.selector().drop(before.size)) receiver = bindSelector(receiver, selector)
        return receiver
    }
    val call = syntax.functionCall()
    if (preparation == null && call != null && syntax.selector().isEmpty())
        top.mcfpp.mni.expand.MacroCallPipeline.declaredResultType(call, function, values, contextDeclarations,
            syntax.inlineLambda())?.let { return Bound(it) }
    top.mcfpp.analysis.lambda.LambdaCollections.global(call, syntax.inlineLambda(), syntax.varWithSuffix())?.let {
        var result = Bound(collectionPlan(MCFPPPrivateType.Void, it).result)
        for (selector in syntax.selector()) result = bindSelector(result, selector)
        return result
    }
    ContextCallbacks.global(call, syntax.inlineLambda(), syntax.varWithSuffix())?.let {
        return Bound(contextPlan(MCFPPPrivateType.Void, it).result)
    }
    val name = call?.namespaceID()?.lookupName
        ?: syntax.varWithSuffix()?.takeIf { it.identifierSuffix().isEmpty() }?.Identifier()?.canonicalName
        ?: throw Failure("Trailing lambdas on receivers require the function-value call boundary")
    if (syntax.selector().isNotEmpty())
        throw Failure("Selecting from a trailing-lambda call result requires the function-value call boundary")
    val candidates = (call?.namespaceID() ?: syntax.varWithSuffix())?.let { StructuredBindings.functions(it, declarationFunction) }
        ?: functionCandidates(name)
    if (candidates.isEmpty()) throw Failure("Cannot resolve function '$name'")
    val normalSyntax = call?.arguments()?.normalArgs()
    if (normalSyntax?.callArgumentList() != null)
        throw Failure("Mixed call arguments with a trailing lambda require the function-value call boundary")
    val normal = normalSyntax?.expressionList()?.expression().orEmpty().map(::bind)
    val readonly = call?.arguments()?.readOnlyArgs()?.expressionList()?.expression().orEmpty().mapIndexed { index, syntax ->
        readonly(syntax, readonlyArgumentType(candidates, index))
    }
    val lambdaIndex = normal.size
    val matches = arrayListOf<Pair<Function, Map<String, MCFPPType>>>()
    var firstFailure: top.mcfpp.analysis.lambda.LambdaBinding.Diagnostic? = null
    for (function in candidates) {
        val bindings = readonlyTypeBindings(function, readonly) ?: continue
        val parameterTypes = top.mcfpp.analysis.lambda.LambdaBinding.parameterTypes(function, bindings) ?: continue
        if (normal.size + 1 > parameterTypes.size) continue
        if (function.normalParams.drop(normal.size + 1).any { !it.hasDefault }) continue
        val lambdaTarget = parameterTypes[lambdaIndex] as? MCFPPFunctionType ?: continue
        when (val result = top.mcfpp.analysis.lambda.LambdaBinding.bind(
            syntax.inlineLambda(), lambdaTarget, lambdaEnvironment())) {
            is top.mcfpp.analysis.lambda.LambdaBinding.Result.Bound -> Unit
            is top.mcfpp.analysis.lambda.LambdaBinding.Result.Rejected -> {
                if (firstFailure == null) firstFailure = result.diagnostic
                continue
            }
        }
        if (normal.indices.any {
                TypeRelations.resolveImplicitConversion(normal[it].type, parameterTypes[it]) == null
            }) continue
        // The selected declaration and its readonly substitutions own the call result;
        // the lambda's own signature is only used to prove the callback binding.
        matches += function to bindings
    }
    if (matches.isEmpty()) throw Failure(firstFailure?.render()
        ?: "Cannot bind trailing-lambda call '$name' to a declared target signature")
    if (matches.size > 1) throw Failure(ParameterMatcher.ambiguity(name, matches.map { it.first }))
    val selected = matches.single()
    val result = top.mcfpp.analysis.lambda.LambdaBinding.returnType(selected.first, selected.second)
        ?: throw Failure("Cannot bind return type '$name'")
    return Bound(result, dependencies = readonly.flatMap { it.dependencies }.toSet() +
        normal.flatMap { it.dependencies }.toSet())
}

private fun DeclarationBinding.readonlyTypeBindings(function: Function, readonly: List<Bound>): Map<String, MCFPPType>? {
    val parameters = (function as? Generic<*>)?.readOnlyParams
        ?: (function as? NativeFunction)?.readOnlyParams.orEmpty()
    if (readonly.size > parameters.size) return null
    if (parameters.drop(readonly.size).any { !it.hasDefault }) return null
    val bindings = linkedMapOf<String, MCFPPType>()
    for ((index, parameter) in parameters.take(readonly.size).withIndex()) {
        val value = readonly[index]
        val payload = (value.constant as? CompilerValue.Typed)?.payload as? CompilerValue.TypeValue
        if (payload == null) {
            if (parameter.type == MCFPPConcreteType.Type) return null
            continue
        }
        bindings[parameter.identifier] = value.descriptors[payload.id]
            ?: MCFPPType.resolveTypeId(payload.id) ?: return null
    }
    return bindings
}

/** Resolves a bare ordinary function name as a function value under the target signature. */
internal fun DeclarationBinding.bindFunctionReference(variable: Parser.VarContext, target: MCFPPFunctionType): Bound {
    val suffix = variable.varWithSuffix()
        ?: throw Failure("A function value reference must be a bare function name")
    if (suffix.identifierSuffix().isNotEmpty())
        throw Failure("A function value reference cannot be indexed")
    val name = suffix.Identifier().canonicalName
    val boundCandidates = StructuredBindings.functions(suffix, declarationFunction)
    val binding = StructuredBindings.name(suffix, declarationFunction)
    if (binding is StructuredNameBinding.Frame || binding is StructuredNameBinding.Value)
        return this.variable(name, suffix)
    if (preparation == null && boundCandidates == null && (name in fields || name in values || lookupVariable(name) != null))
        return this.variable(name, variable)
    val candidates = boundCandidates ?: functionCandidates(name)
    if (candidates.isEmpty()) throw Failure("Cannot resolve function reference '$name'")
    return when (val bound = top.mcfpp.analysis.lambda.LambdaBinding.resolveReference(
        name, target, candidates, variable
    )) {
        is top.mcfpp.analysis.lambda.LambdaBinding.Result.Bound ->
            Bound(target, declaredTypeText = bound.value.signature.typeName)
        is top.mcfpp.analysis.lambda.LambdaBinding.Result.Rejected ->
            throw Failure(bound.diagnostic.render())
    }
}

/**
 * Target signatures for a nested lambda, resolved from the enclosing call or declared
 * type before lexical `it` scanning. Overloads stay a list so LambdaBinding can report
 * ambiguity instead of guessing one candidate.
 */
internal fun DeclarationBinding.lambdaTargetCandidates(lambda: Parser.InlineLambdaContext): List<MCFPPFunctionType> {
    return try {
        var node: ParseTree = lambda
        var parent: ParseTree? = lambda.parent
        while (parent != null) {
            when (val context = parent) {
                is Parser.LambdaCallExpressionContext -> {
                    if (context.jvmAccessExpression() != null) {
                        var receiver = bind(context.jvmAccessExpression().propertyOperator().primary())
                        val before = context.selector().filter { it.start.tokenIndex < context.inlineLambda().start.tokenIndex }
                        for (selector in before.dropLast(1)) receiver = bindSelector(receiver, selector)
                        before.lastOrNull()?.let { top.mcfpp.core.lang.entity.EntityReadCallbacks.selector(receiver.type, it, context.inlineLambda()) }?.let {
                            return listOf(it.signature)
                        }
                        before.lastOrNull()?.let { top.mcfpp.core.lang.pool.PoolCallbacks.selector(receiver.type, it, context.inlineLambda()) }?.let {
                            return listOf(poolCallback(receiver.type, it).signature)
                        }
                        before.lastOrNull()?.let { ContextCallbacks.selector(it, context.inlineLambda(), receiver.type) }?.let {
                            return listOf(ContextCallbacks.target(receiver.type, it))
                        }
                        return emptyList()
                    }
                    val call = context.functionCall()
                    if (call == null) {
                        val name = context.varWithSuffix()?.takeIf { it.identifierSuffix().isEmpty() }
                            ?.Identifier()?.canonicalName ?: return emptyList()
                        return callLambdaTargets(name, emptyList(), 0, emptyList(), 0)
                    }
                    val normalSyntax = call.arguments().normalArgs()
                    if (normalSyntax.callArgumentList() != null) return emptyList()
                    val normal = normalSyntax.expressionList()?.expression().orEmpty().map(::bind)
                    return callLambdaTargets(call, normal.size, normal, 0)
                }
                is Parser.CallArgumentContext -> {
                    val call = generateSequence(context.parent) { it.parent }
                        .filterIsInstance<Parser.FunctionCallContext>().firstOrNull() ?: return emptyList()
                    val arguments = call.arguments().normalArgs().callArgumentList()?.callArgument().orEmpty()
                    val index = arguments.indexOfFirst { it.inlineLambda() === lambda }
                    if (index < 0) return emptyList()
                    val normal = arguments.take(index).mapNotNull { it.expression()?.let(::bind) }
                    return callLambdaTargets(call, index, normal, arguments.size - index - 1)
                }
                is Parser.ExpressionListContext -> {
                    val args = context.parent as? Parser.NormalArgsContext ?: return emptyList()
                    val call = generateSequence(args.parent) { it.parent }
                        .filterIsInstance<Parser.FunctionCallContext>().firstOrNull() ?: return emptyList()
                    val index = context.expression().indexOfFirst { it === node }
                    if (index < 0) return emptyList()
                    val normal = context.expression().take(index).map(::bind)
                    return callLambdaTargets(call, index, normal, context.expression().size - index - 1)
                }
                is Parser.FieldDeclarationContext -> {
                    val declared = context.type()?.let { type(it) } as? MCFPPFunctionType
                        ?: return emptyList()
                    return listOf(declared)
                }
                is Parser.ExpressionContext, is Parser.PrimaryContext,
                is Parser.UnaryExpressionContext, is Parser.CastExpressionContext,
                is Parser.RightVarExpressionContext, is Parser.VarWithSelectorContext,
                is Parser.VarContext, is Parser.BucketExpressionContext,
                is Parser.JvmAccessExpressionContext, is Parser.PropertyOperatorContext -> {
                    node = context
                    parent = context.parent
                }
                else -> return emptyList()
            }
        }
        emptyList()
    } catch (_: Failure) {
        emptyList()
    } catch (_: PreparationFactFailure) {
        emptyList()
    } catch (_: TypeSyntaxFailure) {
        emptyList()
    }
}

private fun DeclarationBinding.callLambdaTargets(
    call: Parser.FunctionCallContext,
    lambdaIndex: Int,
    normal: List<Bound>,
    remainingArguments: Int
): List<MCFPPFunctionType> {
    val candidates = StructuredBindings.functions(call.namespaceID(), declarationFunction) ?: functionCandidates(call.namespaceID().lookupName)
    val readonly = call.arguments().readOnlyArgs()?.expressionList()?.expression().orEmpty().mapIndexed { index, syntax ->
        readonly(syntax, readonlyArgumentType(candidates, index))
    }
    return callLambdaTargets(call.namespaceID().lookupName, readonly, lambdaIndex, normal, remainingArguments,
        StructuredBindings.functions(call.namespaceID(), declarationFunction))
}

private fun DeclarationBinding.callLambdaTargets(
    name: String,
    readonly: List<Bound>,
    lambdaIndex: Int,
    normal: List<Bound>,
    remainingArguments: Int,
    boundCandidates: List<Function>? = null
): List<MCFPPFunctionType> {
    val targets = LinkedHashSet<MCFPPFunctionType>()
    for (function in boundCandidates ?: functionCandidates(name)) {
        val bindings = readonlyTypeBindings(function, readonly) ?: continue
        val parameterTypes = top.mcfpp.analysis.lambda.LambdaBinding.parameterTypes(function, bindings) ?: continue
        if (lambdaIndex + remainingArguments >= parameterTypes.size) continue
        if (function.normalParams.drop(lambdaIndex + remainingArguments + 1).any { !it.hasDefault }) continue
        if (normal.indices.any { index ->
                index >= parameterTypes.size ||
                    !ParameterMatcher.accepts(normal[index].type, parameterTypes[index], normal[index].literalConstant)
            }) continue
        (parameterTypes[lambdaIndex] as? MCFPPFunctionType)?.let { targets += it }
    }
    return targets.toList()
}

internal fun DeclarationBinding.functionCandidates(name: String): List<Function> {
    val (namespace, identifier) = name.splitNamespaceID()
    preparation?.let { return it.lexical.functions(namespace, identifier) }
    val caller = declarationFunction ?: return emptyList()
    return GlobalScope.getFunctionCandidates(namespace, identifier,
        caller.restoreDeclarationEnvironment()?.field ?: top.mcfpp.io.MCFPPFile.currFile?.field)
}

internal fun DeclarationBinding.call(context: Parser.FunctionCallContext, sourceReceiver: Bound? = null,
                 argumentTypes: List<MCFPPType>? = null, expectedResult: MCFPPType? = null): Bound {
    val receiver = sourceReceiver?.let { bound ->
        val base = TypeCompositions.runtimeBase(bound.type)
        if (base == null || base == bound.type) bound else bound.copy(type = base)
    }
    bindVectorCall(context, receiver)?.let { return it }
    if (preparation != null) return preparedCall(context, receiver)
    if (receiver != null && context.namespaceID().lookupName == "dat" &&
        top.mcfpp.core.lang.ref.NbtHostAddresses.supports(receiver.type))
        return nbtDatCall(receiver, context, expectedResult)
    if (receiver != null) nbtAddressCall(receiver, context)?.let { return it }
    val macroType = if (receiver == null)
        top.mcfpp.mni.expand.MacroCallPipeline.declaredResultType(context, function, values, contextDeclarations)
    else top.mcfpp.mni.expand.MacroCallPipeline.declaredMemberResultType(context, receiver.type, function, values, contextDeclarations)
    if (macroType != null) return Bound(macroType)
    val (namespace, name) = context.namespaceID().text.splitNamespaceID()
    if (receiver != null && top.mcfpp.core.lang.context.ContextPositions.recognizes(receiver.type, name)) {
        val arguments = context.arguments().normalArgs().expressionList()?.expression().orEmpty()
        if (arguments.size != 3 || context.arguments().readOnlyArgs() != null)
            throw Failure("Context position offsets require three numeric arguments")
        arguments.forEach { bind(it) }
        return Bound(ContextTypes.Position, dependencies = receiver.dependencies)
    }
    if (receiver == null) ContextCallbacks.global(context)?.let { return Bound(contextPlan(MCFPPPrivateType.Void, it).result) }
    if (receiver == null) top.mcfpp.analysis.lambda.LambdaCollections.global(context)?.let {
        return Bound(collectionPlan(MCFPPPrivateType.Void, it).result)
    }
    val receiverMeta = ((receiver?.constant as? CompilerValue.Typed)?.payload as? CompilerValue.TypeValue)?.id?.let {
        receiver.descriptors[it] ?: MCFPPType.resolveTypeId(it)
    }
    if (context.namespaceID().text == "new" && receiver != null && receiverMeta == null)
        throw Failure("Call a factory through its type namespace")
    val explicitFactory = (receiverMeta as? MCFPPDataTemplateType)?.template?.takeIf {
        context.namespaceID().text == "new" && it !is TypeDataTemplate
    }
    val boundCandidates = if (explicitFactory != null) null
        else if (receiver == null) StructuredBindings.functions(context.namespaceID(), declarationFunction)
        else if (receiver.superOwner == null) StructuredBindings.memberFunctions(context.namespaceID(), receiverMeta ?: receiver.type, function) else null
    val boundName = if (receiver == null) StructuredBindings.name(context.namespaceID(), declarationFunction) else null
    if (boundName is StructuredNameBinding.Macros)
        throw Failure("A bound macro expression requires the formal macro preparation pipeline")
    val memberCallable = if (receiver != null && namespace == null && receiverMeta == null && receiver.superOwner == null &&
        boundCandidates.isNullOrEmpty()) {
        val owner = receiver.type.instanceData.scope
        if (owner.getFunctionCandidates(name, declarationFunction).isNotEmpty()) null
        else if (receiver.type is MCFPPEnumType && name == "data") receiver.type.enum.dataType.callableSignature()
        else owner.getVar(name)?.takeIf { field ->
            val template = field.declaredParentTemplate ?: (receiver.type as? MCFPPDataTemplateType)?.template
            !field.isEntityMember && (template?.let(function::accessTo) ?: Member.AccessModifier.PUBLIC) >= field.accessModifier
        }
            ?.type?.callableSignature()
    } else null
    val callable = if (receiver == null && boundName != null && boundName !is StructuredNameBinding.Functions &&
        boundName !is StructuredNameBinding.Type) StructuredBindings.variable(context.namespaceID(), function)?.type?.callableSignature()
        else if (receiver == null && namespace == null && boundCandidates == null) lookupVariable(name)?.type?.callableSignature()
        else memberCallable
    val normal = context.arguments().normalArgs()
    val nodes: List<ParseTree> = normal.callArgumentList()?.callArgument()?.filter { it.ASSIGNMENT() == null }?.map { argument ->
        argument.inlineLambda() ?: argument.expression() ?: throw Failure("REF arguments require a reference-capable call target")
    } ?: normal.expressionList()?.expression().orEmpty()
    val owner = (receiverMeta as? MCFPPDataTemplateType)?.template?.let {
        if (it is top.mcfpp.model.compound.ObjectCompoundData) it else it.companionObject
    } ?: (receiver?.type as? MCFPPDataTemplateType)?.template
    val declaration = when {
        explicitFactory != null -> explicitFactory
        receiver != null -> (receiverMeta as? MCFPPDataTemplateType)?.template?.let { NestedTemplates.child(it, name) }
        boundName is StructuredNameBinding.Type && boundName.type is MCFPPDataTemplateType -> boundName.type.template
        boundCandidates == null -> GlobalScope.getTemplate(namespace, name)
        else -> null
    }
    val readonlyCandidates = boundCandidates ?: if (receiver == null) functionCandidates(context.namespaceID().lookupName)
        else owner?.scope?.getFunctionCandidates(name, declarationFunction).orEmpty()
    val readonlyArguments = context.arguments().readOnlyArgs()?.expressionList()?.expression().orEmpty().mapIndexed { index, syntax ->
        val target = (declaration as? top.mcfpp.model.compound.GenericDataTemplate)?.readOnlyParams?.getOrNull(index)?.type
            ?: readonlyArgumentType(readonlyCandidates, index)
        readonly(syntax, target)
    }
    val factoryCandidates: List<Function> = if (declaration != null && readonlyArguments.all { it.constant != null }) {
        try {
            val values = readonlyArguments.map(::closedValue)
            val actual = if (declaration is top.mcfpp.model.compound.GenericDataTemplate) declaration.compile(values)
            else if (values.isEmpty()) declaration else null
            when {
                actual is TypeDataTemplate -> actual.constructors
                actual != null && actual.isEntityTemplate && explicitFactory == null -> actual.constructors
                else -> actual?.factories.orEmpty()
            }
        } catch (_: Failure) { emptyList() }
    } else emptyList()
    val candidateFunctions: List<Function> = when {
        callable != null -> emptyList()
        declaration != null -> factoryCandidates
        boundCandidates != null -> boundCandidates
        receiver != null -> run {
            val receiverData = (receiver.type as? MCFPPEntityType)?.let { top.mcfpp.core.lang.entity.SelectorVar.declarationData(it) }
            (owner?.scope ?: receiverMeta?.objectData?.scope ?: receiverData?.scope ?: receiver.type.instanceData.scope)
                .getFunctionCandidates(name, declarationFunction).filter {
                    if (receiver.type is MCFPPEntityRefType) it.isEntityMember
                    else if (receiver.type is MCFPPDataTemplateType) !it.isEntityMember else true
                } + (receiver.type as? MCFPPDataTemplateType)?.takeIf { receiverMeta == null }
                    ?.compoundNbtMembers(name).orEmpty()
        }
        else -> functionCandidates(context.namespaceID().lookupName).ifEmpty { factoryCandidates }
    }
    val earlyReceiverTypes = (receiver?.type as? MCFPPTypeWithGeneric)?.generic?.firstOrNull()?.let { mapOf("E" to it) }.orEmpty()
    val signatures = candidateFunctions.mapNotNull { candidate ->
        val readonly = (candidate as? Generic<*>)?.readOnlyParams ?: (candidate as? NativeFunction)?.readOnlyParams.orEmpty()
        val signature = SpecializationPolicy.resolveDeclaredSignature(candidate, readonly, readonlyArguments,
            earlyReceiverTypes, expectedResult = expectedResult) ?: return@mapNotNull null
        val count = nodes.size
        if (count > signature.normalTypes.size || candidate.normalParams.drop(count).any { !it.hasDefault }) null
            else signature.normalTypes
    }
    val arguments = arrayListOf<Bound>()
    for ((index, node) in nodes.withIndex()) {
        val parameterIndex = arguments.size
        val targets = if (callable != null) listOfNotNull(callable.parameters.getOrNull(parameterIndex))
            else signatures.filter { types -> arguments.indices.all {
                ParameterMatcher.accepts(arguments[it].type, types[it], arguments[it].literalConstant)
            } }.mapNotNull { it.getOrNull(parameterIndex) }.distinctBy { it.typeId }
        if (targets.size > 1 && top.mcfpp.syntax.ExpressionShape.inlineLambda(node) != null &&
            (TemplateLiteralSupport.unwrapAmbiguousObject(node as? ParserRuleContext) == null ||
                targets.any { it is MCFPPFunctionType }))
            throw Failure("Cannot infer lambda target: overloaded targets are ambiguous")
        val expectedTarget = TemplateLiteralSupport.selectExpectedLiteralType(node as? ParserRuleContext, targets) { candidate ->
            val literal = node as? ParserRuleContext ?: return@selectExpectedLiteralType false
            try { compoundLiteral(literal, candidate); true } catch (_: Failure) { false }
        }
        arguments += argumentTypes?.getOrNull(index)?.let { Bound(it) } ?: bind(node, expectedTarget)
    }
    arguments.firstNotNullOfOrNull { TypeUsage.ordinaryDiagnostic(it.type, it.constant) }?.let { throw Failure(it) }
    if (callable != null) {
        if (readonlyArguments.isNotEmpty() || arguments.size != callable.parameters.size || arguments.indices.any {
                !ParameterMatcher.accepts(arguments[it].type, callable.parameters[it], arguments[it].literalConstant) })
            throw Failure("Arguments do not match function value '$name'")
        return Bound(callable.result)
    }
    if (declaration != null) {
        val values = readonlyArguments.map(::closedValue)
        val actual = if (declaration is top.mcfpp.model.compound.GenericDataTemplate) declaration.compile(values)
            ?: throw Failure("Cannot bind readonly arguments for '$name'") else {
            if (values.isNotEmpty()) throw Failure("Ordinary template '$name' has no readonly parameters")
            declaration
        }
        val delegated = actual is TypeDataTemplate || actual.isEntityTemplate && explicitFactory == null
        val constructorKind = if (actual is TypeDataTemplate) "delegated conversion" else "constructor"
        val selected = ParameterMatcher.selectDeclaredTypes(if (delegated) actual.constructors else actual.factories,
            if (delegated) "" else "new", emptyList(), arguments.map { it.type },
            normalConstants = arguments.map { it.literalConstant })
        val factory = when (selected) {
            is ParameterMatcher.TypeSelection.Selected -> selected.function
            is ParameterMatcher.TypeSelection.Ambiguous -> throw Failure(ParameterMatcher.ambiguity(
                if (delegated) actual.identifier else "${actual.identifier}.new", selected.functions))
            ParameterMatcher.TypeSelection.Missing -> throw Failure(if (delegated)
                "Cannot bind $constructorKind '${actual.identifier}' to its declared argument types"
                else "Cannot bind factory '${actual.identifier}.new' to its declared argument types")
        }
        if (function.accessTo(actual) < factory.accessModifier)
            throw Failure(if (delegated) "Cannot access $constructorKind '${actual.identifier}'"
                else "Cannot access factory '${actual.identifier}.new'")
        val typeText = if (explicitFactory != null) actual.getType().typeName
            else if (readonlyArguments.isEmpty()) context.namespaceID().lookupName else
            context.namespaceID().lookupName + "<" + context.arguments().readOnlyArgs().expressionList().expression().joinToString(",") { it.text } + ">"
        val resultType = actual.getType()
        val emptyImplicit = factory is TemplateFactory && factory.isImplicit &&
            TypeCompositions.objectShape(resultType)?.fields?.isEmpty() == true &&
            actual.preInit.none { (name, _) -> actual.scope.getVar(name)?.declaredParentTemplate === actual }
        val constant = if (emptyImplicit) CompilerValue.Typed(resultType.typeId, CompilerValue.Record(emptyMap())) else null
        return Bound(resultType, constant, dependencies = readonlyArguments.flatMap { it.dependencies }.toSet() +
            arguments.flatMap { it.dependencies }, declaredTypeText = typeText,
            descriptors = if (emptyImplicit) mapOf(resultType.typeId to resultType) else emptyMap())
    }
    val receiverData = (receiver?.type as? MCFPPEntityType)?.let {
        top.mcfpp.core.lang.entity.SelectorVar.declarationData(it)
    }
    val receiverTypes = (receiver?.type as? MCFPPTypeWithGeneric)?.generic?.firstOrNull()
        ?.let { mapOf("E" to it) }.orEmpty()
    val superTarget = receiver?.superOwner?.let { anchor ->
        superBinding { function.selectSuper(anchor, name, readonlyArguments, arguments.map { it.type }, arguments.map { it.literalConstant }) }
    }
    val candidates = (if (receiver == null) boundCandidates ?: GlobalScope.getFunctionCandidates(namespace, name,
        function.restoreDeclarationEnvironment()?.field ?: top.mcfpp.io.MCFPPFile.currFile?.field)
        else candidateFunctions).filter {
                if (receiver?.type is MCFPPEntityRefType) it.isEntityMember
                else if (receiver?.type is MCFPPDataTemplateType) !it.isEntityMember else true
            }.ifEmpty {
                if (receiver?.type is MCFPPEntityRefType)
                    top.mcfpp.core.lang.entity.SelectorVar.declarationData(MCFPPEntityType.NormalSelector)
                        .scope.getFunctionCandidates(name, declarationFunction)
                else emptyList()
            }
    val selected = superTarget?.let { ParameterMatcher.TypeSelection.Selected(it) }
        ?: ParameterMatcher.selectDeclaredTypes(candidates, name.takeIf { receiver != null },
            readonlyArguments, arguments.map { it.type }, receiverTypes, receiver?.type,
            arguments.map { it.literalConstant }, expectedResult)
    val target = when (selected) {
        is ParameterMatcher.TypeSelection.Selected -> selected.function
        is ParameterMatcher.TypeSelection.Ambiguous -> throw Failure(ParameterMatcher.ambiguity(name, selected.functions))
        ParameterMatcher.TypeSelection.Missing -> throw Failure("Cannot bind function '$name' to its declared argument types")
    }
    val declarationOwner = target.owner as? DataTemplate
    if (declarationOwner != null && function.accessTo(declarationOwner) < target.accessModifier)
        throw Failure("Cannot access declaration method '$name'")
    val params = (target as? Generic<*>)?.readOnlyParams ?: (target as? NativeFunction)?.readOnlyParams.orEmpty()
    val result = if (target is top.mcfpp.core.lang.entity.EntityTemplates.SummonFunction && receiver != null)
        MCFPPEntityRefType(receiver.type)
    else SpecializationPolicy.resolveDeclaredSignature(target, params, readonlyArguments, receiverTypes,
        normalTypes = arguments.map { it.type }, expectedResult = expectedResult)?.returnType
        ?: throw Failure("Cannot bind return type '$name'")
    // Ordinary actual argument knowledge never changes the declared result type.
    val functionDeclaration = generateSequence(target.ast?.parent) { it.parent }.filterIsInstance<Parser.FunctionDeclarationPartContext>().firstOrNull()
    val original = (target.returnType as? UnresolvedType)?.originalTypeString
    val syntax = functionDeclaration?.functionReturnType()?.type()
    val actuals = params.zip(context.arguments().readOnlyArgs()?.expressionList()?.expression().orEmpty())
        .associate { (param, expression) -> param.identifier to expression.text }
    val text = when {
        actuals.isEmpty() -> original ?: syntax?.text
        syntax != null -> substituteReadonlyArguments(syntax, actuals)
        else -> original?.let { text -> sourceTypeBody(text)?.let { substituteReadonlyArguments(it, actuals) } ?: text }
    }
    return Bound(result, dependencies = receiver?.dependencies.orEmpty() + readonlyArguments.flatMap { it.dependencies }, declaredTypeText = text)
}

private fun DeclarationBinding.nbtDatCall(receiver: Bound, call: Parser.FunctionCallContext, expected: MCFPPType?): Bound {
    val args = call.arguments()
    if (args.normalArgs().callArgumentList() != null || !args.normalArgs().expressionList()?.expression().isNullOrEmpty())
        throw Failure("dat takes no value arguments")
    val argument = args.readOnlyArgs()?.let {
        val syntax = it.expressionList()?.expression()?.singleOrNull() ?: throw Failure("dat requires one schema type argument")
        readonly(syntax, MCFPPConcreteType.Type)
    }
    val schema = argument?.let {
        val payload = (it.constant as? CompilerValue.Typed)?.payload ?: it.constant
        val type = (payload as? CompilerValue.TypeValue)?.id ?: throw Failure("dat requires a schema type")
        it.descriptors[type] ?: MCFPPType.resolveTypeId(type) ?: throw Failure("Cannot resolve dat schema")
    }
    return try {
        Bound(top.mcfpp.core.lang.ref.NbtHostAddresses.viewType(receiver.type, receiver.entityFacts, schema, expected),
            dependencies = receiver.dependencies + argument?.dependencies.orEmpty())
    } catch (error: top.mcfpp.core.lang.context.ContextAccessException) {
        throw Failure(error.message.orEmpty())
    } catch (error: IllegalArgumentException) {
        throw Failure(error.message.orEmpty())
    }
}

private fun DeclarationBinding.nbtAddressCall(receiver: Bound, context: Parser.FunctionCallContext): Bound? {
    val schema = top.mcfpp.core.lang.ref.NbtSchemaResolver
    val name = context.namespaceID().lookupName
    if (!schema.isAddress(receiver.type) || name !in setOf("path", "view")) return null
    val typeSyntax = context.arguments().readOnlyArgs()?.expressionList()?.expression()?.singleOrNull()
        ?: throw Failure("$name requires one type argument")
    val argument = readonly(typeSyntax, MCFPPConcreteType.Type)
    val payload = (argument.constant as? CompilerValue.Typed)?.payload ?: argument.constant
    val id = (payload as? CompilerValue.TypeValue)?.id ?: throw Failure("$name requires a type argument")
    val type = argument.descriptors[id] ?: MCFPPType.resolveTypeId(id)
        ?: throw Failure("Cannot resolve $name type argument")
    val args = context.arguments().normalArgs()
    val inputs = args.expressionList()?.expression().orEmpty()
    if (name == "view") {
        if (args.callArgumentList() != null || inputs.isNotEmpty()) throw Failure("view takes no value arguments")
        schema.viewConflict(receiver.type, type)?.let { throw Failure(it) }
        return Bound(MCFPPNBTViewType(type), dependencies = receiver.dependencies + argument.dependencies)
    }
    val input = inputs.singleOrNull()?.let { bind(it, MCFPPBaseType.String) }
        ?: throw Failure("path requires one string argument")
    if (input.type != MCFPPBaseType.String) throw Failure("path requires one string argument")
    if (type !is MCFPPGenericParamType && !type.hasRuntimeRepresentation)
        throw Failure("NBT path requires a type with a runtime storage layout")
    return Bound(MCFPPNBTRefType(type), dependencies = receiver.dependencies + argument.dependencies + input.dependencies)
}

private fun DeclarationBinding.preparedCall(context: Parser.FunctionCallContext, receiver: Bound?): Bound {
    if (receiver != null) unsupported(context, "Member call requires prepared receiver facts")
    val lexical = checkNotNull(preparation).lexical
    val (namespace, name) = context.namespaceID().text.splitNamespaceID()
    val prepared = preparedCalls[context] ?: unsupported(context, "Call '$name' has no prepared declaration batch")
    val candidates = lexical.functions(namespace, name)
    val cached = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Function, Boolean>())
    candidates.forEach { cached.addAll(it.compiledFunctions.values) }
    val declarations = candidates.filter { it !in cached }.map { CallableDeclarationId(it.declarationId) }.toSet()
    val preparedIdentities = prepared.declarations.candidates.map { it.declaration }.toSet()
    if (!preparedIdentities.containsAll(declarations))
        unsupported(context, "Call '$name' does not have all original declaration candidates prepared")
    val readonly = context.arguments().readOnlyArgs()?.expressionList()?.expression().orEmpty().mapIndexed { index, syntax ->
        PreparedExpressionFact.fromBound(this.readonly(syntax, readonlyArgumentType(candidates, index)), bindingSpan(syntax), this)
    }
    val normalSyntax = context.arguments().normalArgs()
    val arguments = normalSyntax.callArgumentList()?.callArgument()?.map { argument ->
        if (argument.inlineLambda() != null)
            unsupported(argument, "Reference and inline arguments require prepared source call binding")
        bind(argument.expression())
    } ?: normalSyntax.expressionList()?.expression().orEmpty().map(::bind)
    arguments.firstNotNullOfOrNull { TypeUsage.ordinaryDiagnostic(it.type, it.constant) }?.let { unsupported(context, it) }
    val selected = ParameterMatcher.selectPreparedTypes(prepared, name, readonly, arguments.map { it.type }, declarations,
        arguments.map { it.literalConstant })
    val signature = when (selected) {
        is ParameterMatcher.PreparedTypeSelection.Selected -> selected.signature
        is ParameterMatcher.PreparedTypeSelection.Ambiguous -> unsupported(context,
            ParameterMatcher.ambiguity(name, selected.signatures.map { it.function }))
        ParameterMatcher.PreparedTypeSelection.Missing -> unsupported(context, "No prepared signature matches call '$name'")
    }
    checkNotNull(preparation).requirePreparedSignature(signature, context)
    // The body is never interpreted, including functions whose implementation returns a literal.
    return Bound(signature.returnType, dependencies = arguments.flatMap { it.dependencies }.toSet() +
        readonly.flatMap { it.bound.dependencies }, descriptors = prepared.declarations.types)
}

internal inline fun <T> DeclarationBinding.superBinding(action: () -> T): T = try { action() }
    catch (failure: Function.SuperFailure) { throw Failure(failure.message ?: "Cannot bind super member") }
