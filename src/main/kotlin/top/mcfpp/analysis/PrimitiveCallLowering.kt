package top.mcfpp.analysis

import top.mcfpp.library.syntax.lookupName

import top.mcfpp.antlr.positionalArguments
import top.mcfpp.antlr.mixedArguments
import top.mcfpp.library.syntax.canonicalName
import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.analysis.PrimitiveTypes.any
import top.mcfpp.analysis.PrimitiveTypes.erased
import top.mcfpp.analysis.PrimitiveTypes.supportedType
import top.mcfpp.analysis.PrimitiveTypes.types
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.antlr.BranchNarrowing
import top.mcfpp.antlr.singleExpression
import top.mcfpp.core.lang.context.ContextCallbacks
import top.mcfpp.mni.annotation.NoInstance
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.function.GenericFunction
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.function.ParameterMatcher
import top.mcfpp.model.function.SpecializationPolicy
import top.mcfpp.model.function.readonlyArgumentType
import top.mcfpp.model.function.TemplateFactory
import top.mcfpp.model.scope.FileScope
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.*
import top.mcfpp.util.StringHelper.splitNamespaceID

private fun PrimitiveLowering.writableReceiver(receiver: ValueRef): Place? {
    val result = (receiver as? ValueRef.Result)?.instruction ?: return null
    val source = locations[result] ?: return null
    val declaration = accessDeclarations[result] ?: return null
    val place = source.place
    return place.takeIf {
        it.path.isEmpty() && source == Location(it) && declaration.id == it.root &&
            declaration.mutable && declaration.declaredType == receiver.type
    }
}

internal fun PrimitiveLowering.closedCommandLiteral(argument: Parser.ExpressionContext): ValueRef.Constant? {
    val syntax = singleExpression<Parser.ValueContext>(argument) ?: return null
    if (syntax.TargetSelector() == null && syntax.coordinate() == null) return null
    return commandLiteral(syntax)
}

internal fun PrimitiveLowering.commandLiteral(syntax: Parser.ValueContext): ValueRef.Constant? {
    val bound = DeclarationBinding(function, emptyMap()).value(syntax)
    val constant = bound.constant as? CompilerValue.Typed ?: return null
    types[bound.type.typeId] = bound.type
    return ValueRef.Constant(constant.type, constant.payload)
}

internal fun PrimitiveLowering.call(context: Parser.FunctionCallContext, explicitFactory: DataTemplate? = null, receiver: ValueRef? = null,
                 staticOwner: DataTemplate? = null): ValueRef {
    val expectedResult = expectedCallResult?.takeIf { it.first === context }?.second
    if (receiver == null && explicitFactory == null && staticOwner == null) collectionCallback(context)?.let { return it }
    val receiverType = receiver?.let { types.getValue(it.type) }
    if (receiver == null && explicitFactory == null && staticOwner == null && context.namespaceID().VecType() != null)
        return vectorConstructor(context)
    val receiverMembers = when (receiverType) {
        is MCFPPDataTemplateType -> receiverType.template.scope
        is MCFPPEntityType -> receiverType.instanceData.scope
        is MCFPPReferenceType, is MCFPPVectorType, MCFPPBaseType.JsonText, MCFPPBaseType.String -> receiverType.instanceData.scope
        else -> null
    }
    val name = context.namespaceID().text.splitNamespaceID()
    if (receiverType == null && explicitFactory == null && staticOwner == null && name.first == null &&
        name.second in referenceCaptures && name.second !in visible) unsupported(Fallback.LAMBDA_CALL, context)
    val callbackName = if (receiverType == null && staticOwner == null && explicitFactory == null &&
        name.first == null && callbacks.isNotEmpty()) {
        when (val binding = StructuredBindings.name(context.namespaceID(), function)) {
            is StructuredNameBinding.Frame -> binding.identifier.takeIf { binding.declaration !in semanticLocals }
            null -> name.second
            else -> null
        }
    } else null
    val callback = callbackName?.takeIf { visible[it] == null || visible[it] === callbackSlots[it] }?.let(callbacks::get)
    val boundCandidates = when {
        callback != null -> listOf(callback.target)
        staticOwner != null -> StructuredBindings.staticMemberFunctions(context.namespaceID(), staticOwner, function)
        receiverType == null -> StructuredBindings.functions(context.namespaceID(), function)
        else -> StructuredBindings.memberFunctions(context.namespaceID(), receiverType, function)
    }
    if (explicitFactory == null && receiverType == null && staticOwner == null && boundCandidates == null)
        namespaceMacro(context)?.let { return it }
    if (explicitFactory == null && receiverType == null && staticOwner == null && boundCandidates == null &&
        ContextCallbacks.recognizesGlobal(context.namespaceID().lookupName)) {
        if (name.second in visible ||
            function.scope.vars[name.second]?.type is MCFPPFunctionType)
            unsupported(Fallback.LAMBDA_CALL, context)
        ContextCallbacks.global(context)?.let { return contextRegion(null, it) }
    }
    val file = function.scope.parent.filterIsInstance<FileScope>().firstOrNull() ?: initializerFields?.file
    val functions = boundCandidates ?: staticOwner?.scope?.getFunctionCandidates(name.second, function)?.filter(::staticRoutine)
        ?: receiverMembers?.getFunctionCandidates(name.second)
        ?: GlobalScope.getFunctionCandidates(name.first, name.second, file)
    val readonlyArgs = context.arguments().readOnlyArgs()?.let { syntax ->
        if (callback != null) unsupported(Fallback.LAMBDA_CALL, syntax)
        if (initializerFields != null || receiver != null || explicitFactory != null || staticOwner != null)
            unsupported(Fallback.GENERIC_CALL, syntax)
        syntax.expressionList()?.expression().orEmpty().mapIndexed { index, argument ->
            readonlyArgument(argument, readonlyArgumentType(functions, index))
        }
            .takeIf { it.isNotEmpty() } ?: unsupported(Fallback.GENERIC_CALL, syntax)
    }
    val factoryOwner = if (receiverType != null || staticOwner != null) null else explicitFactory ?: (StructuredBindings.name(context.namespaceID(), function) as? StructuredNameBinding.Type)
        ?.type?.let { it as? MCFPPDataTemplateType }?.template
        ?: if (boundCandidates == null && functions.isEmpty()) GlobalScope.getTemplate(name.first, name.second) else null
    val factoryCandidates = factoryOwner?.takeIf { template ->
        !template.isAbstract && template.annotations.none { it is NoInstance } &&
            nominalShape(template.getType()) != null
    }?.scope?.functions?.get("new")?.filterIsInstance<TemplateFactory>()?.takeIf { it.isNotEmpty() }
    if (explicitFactory != null && factoryCandidates == null) unsupported(Fallback.UNSUPPORTED_CALL, context)
    if ((factoryCandidates != null || receiverType != null || staticOwner != null) &&
        context.arguments().normalArgs().mixedArguments() != null)
        unsupported(Fallback.CONTEXT_PARAMETER, context)
    val candidateFunctions = factoryCandidates ?: functions
    if (readonlyArgs.orEmpty().any { argument -> argument.descriptors.values.any(TypeCompositions::hasLiteralConstraint) } &&
        candidateFunctions.none(::storageReferenceFactory))
        unsupported(Fallback.UNSUPPORTED_CALL, context)
    if (receiver == null && readonlyArgs == null && explicitFactory == null && staticOwner == null) {
        scopedCall(context, candidateFunctions)?.let { return it }
    }
    val rawArgs = context.arguments().normalArgs().positionalArguments().orEmpty()
    val normalCount = rawArgs.size + if (callback?.hasEnvironment == true) 1 else 0
    if (callback != null && (normalCount != callback.target.normalParams.size ||
            context.arguments().normalArgs().mixedArguments() != null)) unsupported(Fallback.LAMBDA_CALL, context)
    val environment = if (callback?.hasEnvironment == true) {
        val slot = callbackSlots.getValue(requireNotNull(callbackName))
        read(location(slot).child(PathSegment.Field("environment")), MCFPPNBTType.NBT.typeId, null)
    } else null
    if (rawArgs.any { literalToken(it) != null } && candidateFunctions.any { candidate ->
            candidate.normalParams.any { TemplateLiteralSupport.containsTemplateLiteralTarget(it.type) || it.type is MCFPPUnionType }
        }) unsupported(Fallback.UNSUPPORTED_CALL, context)
    val hasPositionCandidate = rawArgs.size == 2 && candidateFunctions.any { literalTeleport(it) || blockFactory(it) }
    val args = rawArgs.mapIndexed { index, argument ->
        if (hasPositionCandidate && index == 1)
            closedCommandLiteral(argument)?.let { return@mapIndexed it }
        val targets = candidateFunctions.filter { candidate ->
            normalCount <= candidate.normalParams.size && candidate.normalParams.drop(normalCount).all { it.hasDefault }
        }.mapNotNull { it.normalParams.getOrNull(index)?.type }.distinctBy { it.typeId }
        boundValue(contextualExpression(argument, targets.singleOrNull()))
    }.toMutableList()
    if (environment != null) args.add(environment)
    if (receiverType is MCFPPNBTRefType && name.second == "set" && args.size == 1 &&
        candidateFunctions.any(::referenceWrite)) {
        val target = register(receiverType.valueType)
        val input = args.single()
        val actual = types[input.type]
        if (!(exploratory && input.type == any) && actual != null &&
            TypeRelations.resolveImplicitConversion(actual, target) == null && matchingLiteral(input, target) == null)
            invalid("Cannot assign '${actual.typeName}' to '${target.typeName}' reference target")
    }
    fun argumentType(value: ValueRef): MCFPPType {
        val actual = if (exploratory && value.type == any) (value as? ValueRef.Result)?.let { origins[it.instruction] }
            ?.let { (knowledge[it.root] as? TypeKnowledge.Exact)?.type } else null
        return types[actual ?: value.type] ?: unsupported(Fallback.UNSUPPORTED_TYPE, context)
    }
    var provisional = false
    var provisionalType: TypeId? = null
    val argumentTypes = args.map(::argumentType)
    val normalConstants = if (candidateFunctions.any { candidate -> candidate.normalParams.any { TypeCompositions.hasLiteralConstraint(it.type) } })
        args.map(::literalEvidence) else emptyList()
    val selected = when {
        readonlyArgs != null -> ParameterMatcher.selectDeclaredTypes(candidateFunctions,
            name.second.takeIf { boundCandidates == null }, readonlyArgs, argumentTypes,
            normalConstants = normalConstants, expectedResult = expectedResult)
        receiverType != null -> ParameterMatcher.selectDeclaredTypes(candidateFunctions,
            name.second.takeIf { boundCandidates == null }, emptyList(),
            argumentTypes, receiver = receiverType, normalConstants = normalConstants, expectedResult = expectedResult)
        factoryCandidates != null -> ParameterMatcher.selectDeclaredTypes(candidateFunctions,
            candidateFunctions.firstOrNull()?.identifier ?: name.second, emptyList(), argumentTypes, normalConstants = normalConstants)
        staticOwner != null -> ParameterMatcher.selectDeclaredTypes(candidateFunctions,
            name.second.takeIf { boundCandidates == null }, emptyList(), argumentTypes,
            normalConstants = normalConstants, expectedResult = expectedResult)
        else -> ParameterMatcher.selectDeclaredTypes(candidateFunctions, name.second.takeIf { boundCandidates == null },
            emptyList(), argumentTypes, normalConstants = normalConstants, expectedResult = expectedResult)
    }
    val target = when (selected) {
        is ParameterMatcher.TypeSelection.Selected -> when (val declaration = selected.function) {
            is GenericFunction -> {
                if (receiver != null || staticOwner != null) unsupported(Fallback.GENERIC_CALL, context)
                val bound = selected.signature?.readonlyValues ?: unsupported(Fallback.GENERIC_CALL, context)
                preparedBodies.bind(declaration, bound) ?: unsupported(Fallback.GENERIC_CALL, context)
            }
            is NativeFunction -> declaration
            else -> declaration.also { if (readonlyArgs != null) unsupported(Fallback.GENERIC_CALL, context) }
        }
        is ParameterMatcher.TypeSelection.Ambiguous -> invalid(ParameterMatcher.ambiguity(name.second, selected.functions))
        ParameterMatcher.TypeSelection.Missing -> {
            if (readonlyArgs != null) unsupported(Fallback.GENERIC_CALL, context)
            if (!args.any { it.type == any }) unsupported(Fallback.UNSUPPORTED_CALL, context)
            if (!exploratory) invalid("Actual type of any is unknown; use 'as' before binding '${name.second}'")
            // A draft records possibilities; only the fixed-point binding may select a concrete overload.
            val candidates = candidateFunctions.filter {
                (callSignatureFallback(it, receiver != null) == null || conversion(it)) && args.size <= it.normalParams.size &&
                    it.normalParams.drop(args.size).all { parameter -> parameter.hasDefault }
            }.distinctBy { it.declarationId }
            if (candidates.isEmpty()) unsupported(Fallback.UNSUPPORTED_CALL, context)
            candidates.filterNot(::conversion).forEach { calls[it.declarationId] = it }
            provisional = true
            provisionalType = candidates.map { it.returnType.typeId }.distinct().singleOrNull() ?: any
            candidates.first()
        }
    }
    if (target is TemplateFactory && function.accessTo(target.template) < target.accessModifier)
        invalid("Cannot access factory '${target.template.identifier}.new'")
    if (staticOwner != null) {
        val owner = target.owner as? DataTemplate ?: unsupported(Fallback.MEMBER_ACCESS, context)
        if (function.accessTo(owner) < target.accessModifier) invalid("Cannot access member '${target.identifier}'")
        staticTargets[target.declarationId] = staticOwner
    }
    val receiverDestination = if (target is NativeFunction) null else receiver?.let(::writableReceiver)
    val receiverEffect = if (receiverType != null && target !is NativeFunction) {
        val templateType = receiverType as? MCFPPDataTemplateType ?: unsupported(Fallback.MEMBER_ACCESS, context)
        val owner = target.owner as? DataTemplate ?: unsupported(Fallback.MEMBER_ACCESS, context)
        if (owner !== templateType.template || target.isStatic || target.isEntityMember || target.returnType.typeId in erased ||
            target.bodyCompiled && target.typedIR?.externalRoots?.size != 1
        ) unsupported(Fallback.MEMBER_ACCESS, context)
        if (function.accessTo(owner) < target.accessModifier) invalid("Cannot access member '${target.identifier}'")
        val effect = callEffects[target.declarationId] ?: target.runtimeEffect
        if ((!exploratory || target.bodyCompiled) &&
            (effect == Effect.Unknown || effect is Effect.Writes && receiverDestination == null))
            unsupported(Fallback.MEMBER_ACCESS, context)
        callReceivers[target.declarationId] = templateType
        effect
    } else null
    if (initializerFields != null && target is NativeFunction) unsupported(Fallback.NATIVE_FUNCTION, context)
    if (!provisional) recordResourceArguments(target, args, rawArgs)
    if (blockFactory(target)) return nbtAddress(MCFPPBlockRefType, NbtAddressOperation.BLOCK_AT, args)
    directEntityFactory(target)?.let { return directEntity(target, it, args, context) }
    if (conversion(target)) {
        val value = runtimeOperand(args.single())
        val type = register(target.returnType).typeId
        if (!(exploratory && value.type == any) && !NumericConversion.supported(value.type, type))
            invalid("${target.identifier}(${types.getValue(value.type).typeName}) has no runtime implementation for this target")
        val result = nextResult++
        val place = memberResult(context, result, type, runtime(value))
        instructions += Instruction.Convert(result, value, type, place)
        return ValueRef.Result(type, result)
    }
    val nativeArguments = if (target is NativeFunction && target.readOnlyParams.isNotEmpty())
        (selected as? ParameterMatcher.TypeSelection.Selected)?.signature?.readonlyValues
            ?: unsupported(Fallback.GENERIC_CALL, context)
    else emptyList()
    val nativeReadonly = if (target is NativeFunction) {
        target.readOnlyParams.zip(nativeArguments).map { (parameter, argument) ->
            val constant = argument.constant as CompilerValue.Typed
            if (constant.type != parameter.type.typeId) unsupported(Fallback.GENERIC_CALL, context)
            if (storageReferenceFactory(target) && parameter.type == MCFPPConcreteType.Type)
                types[parameter.type.typeId] = parameter.type
            else register(parameter.type)
            ValueRef.Constant(constant.type, constant.payload)
        }
    } else emptyList()
    if (receiverType is MCFPPEntityType && (receiver !is ValueRef.Constant || !literalEntityInspection(target)))
        unsupported(Fallback.NATIVE_FUNCTION, context)
    if (receiver != null && target is NativeFunction && receiver.type != MCFPPBaseType.JsonText.typeId &&
        !referenceWrite(target) && !literalEntityInspection(target) && !runtimeStringMember(target) &&
        !vectorLengthMember(target))
        unsupported(Fallback.NATIVE_FUNCTION, context)
    callSignatureFallback(target, receiver != null, nativeReadonly.size, staticOwner != null)?.let { unsupported(it, context) }
    if (vectorLengthMember(target)) return vectorOperation("length", listOf(requireNotNull(receiver)))
    if (scoreboardObjectiveCommand(target) && !exploratory) for ((index, argument) in args.withIndex()) {
        if (argument is ValueRef.Constant) continue
        val known = (argument as? ValueRef.Result)?.takeUnless { runtime(it) }?.let { provenConstants[it.instruction] }
            ?: unsupported(Fallback.NATIVE_FUNCTION, rawArgs[index])
        args[index] = ValueRef.Constant(argument.type, known)
    }
    val returnType = if (storageReferenceFactory(target)) {
        val argument = nativeArguments.singleOrNull() ?: unsupported(Fallback.GENERIC_CALL, context)
        val value = (argument.constant as? CompilerValue.Typed)?.payload as? CompilerValue.TypeValue
            ?: unsupported(Fallback.GENERIC_CALL, context)
        val stored = argument.descriptors[value.id] ?: unsupported(Fallback.GENERIC_CALL, context)
        if (!supportedType(stored) || !stored.hasRuntimeRepresentation) unsupported(Fallback.GENERIC_CALL, context)
        MCFPPNBTRefType(stored)
    } else if (target is NativeFunction) {
        (selected as? ParameterMatcher.TypeSelection.Selected)?.signature?.returnType ?: target.returnType
    } else target.returnType
    val predicate = if (target is NativeFunction)
        (selected as? ParameterMatcher.TypeSelection.Selected)?.signature?.typePredicate ?: target.typePredicate
    else target.typePredicate
    if (!provisional) recordTypePredicate(context, predicate, args)
    if (literalTeleport(target)) {
        if (args.size != 2 || args.any { it !is ValueRef.Constant } ||
            types[args[0].type] !is MCFPPEntityType || args[1].type != MCFPPBaseType.Pos3.typeId)
            unsupported(Fallback.NATIVE_FUNCTION, context)
    } else target.normalParams.forEach { register(it.type) }
    if (returnType !== MCFPPPrivateType.Void) register(returnType)
    for (parameter in target.normalParams.drop(args.size)) {
        val constant = parameter.defaultValue as? CompilerValue.Typed
            ?: unsupported(Fallback.DEFAULT_ARGUMENT, context)
        if (!PrimitiveTypes.commandArgument(constant.type)) unsupported(Fallback.DEFAULT_ARGUMENT, context)
        args += ValueRef.Constant(constant.type, constant.payload)
    }
    target.normalParams.forEachIndexed { index, parameter ->
        args[index] = promote(args[index], parameter.type.typeId)
    }
    if (referenceWrite(target)) {
        instructions += Instruction.ReferenceWrite(requireNotNull(receiver), args.single())
        knowledge.replaceAll { _, _ -> TypeKnowledge.Unknown }
        return ValueRef.Result(MCFPPPrivateType.Void.typeId, -1)
    }
    val type = provisionalType ?: returnType.typeId
    val effect = receiverEffect ?: if (target is NativeFunction) EffectAnalysis.previewCall(target) else target.runtimeEffect
    val writeback = receiverDestination?.takeIf { exploratory || receiverEffect is Effect.Writes }
    if (writeback != null && receiverEffect is Effect.Writes) runtimeSymbols.add(writeback.root)
    return emitCall(context, target, args, types[type] ?: returnType, effect, provisional, receiver, writeback, nativeReadonly)
}

internal fun PrimitiveLowering.recordTypePredicate(
    site: Parser.FunctionCallContext, predicate: top.mcfpp.model.function.FunctionTypePredicate?, args: List<ValueRef>,
) {
    val predicates = typePredicateFacts ?: return
    if (predicate == null || BranchNarrowing.predicateSubject(site, predicate.parameter) == null) return
    val read = args.getOrNull(predicate.parameter) as? ValueRef.Result ?: return
    val subject = accessDeclarations[read.instruction] ?: return
    if (origins[read.instruction] == place(subject))
        predicates[site] = ControlFlowNarrowing.typePredicate(subject.id, types.getValue(read.type), predicate.target)
}

internal fun PrimitiveLowering.emitCall(
    context: ParserRuleContext, target: top.mcfpp.model.function.Function, args: List<ValueRef>,
    returnType: MCFPPType, effect: Effect, provisional: Boolean = false, receiver: ValueRef? = null,
    writeback: Place? = null, nativeReadonly: List<ValueRef.Constant> = emptyList(),
    borrowedArguments: Map<Int, Int> = emptyMap(),
    resultSymbol: ((TypeId, Boolean) -> Symbol)? = null,
): ValueRef {
    calls[target.declarationId] = target
    val type = returnType.typeId
    if (returnType != MCFPPPrivateType.Void) register(returnType)
    val result = if (type == MCFPPPrivateType.Void.typeId) null else nextResult++
    result?.let(runtimeResults::add)
    val resultPlace = result?.let {
        val symbol = resultSymbol?.invoke(type, true) ?: run {
            valueSites[context.start.tokenIndex] = current.id to it
            val name = "\$call_${context.start.tokenIndex}"
            Symbol(declarationIds.getOrPut(-context.start.tokenIndex - 1, SymbolId::fresh), name, type,
                mutable = false, forceRuntime = true, compilerTemporary = true).also { symbols[name] = it }
        }
        sourceTypes[it] = type
        Place(symbol.id).also { place -> origins[it] = place; locations[it] = Location(place) }
    }
    val dispatch = when (referenceFactory(target)) {
        ReferenceFactory.SCORE -> CallDispatch.ScoreReference
        ReferenceFactory.NBT_STORAGE -> CallDispatch.StorageReference(nativeReadonly.single())
        ReferenceFactory.NBT_BLOCK -> CallDispatch.BlockReference(nativeReadonly.single())
        null -> when {
            receiver != null -> CallDispatch.Instance(receiver, writeback)
            target is NativeFunction -> CallDispatch.Native(nativeReadonly, borrowedArguments)
            else -> CallDispatch.Function
        }
    }
    val output = result?.let { CallOutput.Value(it, type, resultPlace) } ?: CallOutput.Discarded(type)
    instructions += Instruction.Call(output, target.declarationId, args, effect,
        provisional, dispatch)
    writeback?.let { invalidateNarrowing(it.root) }
    if (effect is Effect.Writes) (effect.places + effect.contents).forEach { invalidateNarrowing(it.root) }
    if (effect == Effect.Unknown) knowledge.replaceAll { _, _ -> TypeKnowledge.Unknown }
    val actual = if (type == any && !exploratory && resultSymbol == null)
        (valueTypes[context.start.tokenIndex] as? TypeKnowledge.Exact)?.type else null
    if (actual != null && result != null) { register(actual); provenResults[result] = actual }
    return ValueRef.Result(type, result ?: -1)
}

internal fun PrimitiveLowering.readonlyArgument(argument: Parser.ExpressionContext, expected: MCFPPType?): DeclarationBinding.Bound {
    if (expected == MCFPPConcreteType.Type) {
        try {
            DeclarationBinding(function, emptyMap()).readonlyLiteralType(argument, expected)?.let { return it }
        } catch (_: DeclarationBinding.Failure) {
            unsupported(Fallback.GENERIC_CALL, argument)
        }
    }
    val atom = singleExpression<Parser.PrimaryContext>(argument)
    val descriptor = atom?.type()?.let(::type) ?: atom?.`var`()?.varWithSuffix()
        ?.takeIf { it.identifierSuffix().isEmpty() }?.let(::readonlyTypeName)
    if (descriptor != null) {
        val type = MCFPPConcreteType.Type
        val value = CompilerValue.Typed(type.typeId, CompilerValue.TypeValue(descriptor.typeId))
        return DeclarationBinding.Bound(type, value, descriptors = mapOf(descriptor.typeId to descriptor))
    }
    val locals = linkedMapOf<String, DeclarationBinding.Bound>()
    fun collect(node: org.antlr.v4.runtime.tree.ParseTree) {
        if (node is Parser.VarWithSuffixContext) {
            val name = node.Identifier().canonicalName
            val frame = StructuredBindings.name(node, function) as? StructuredNameBinding.Frame
            val symbol = if (frame == null) visible[name] else semanticLocals[frame.declaration]
            if (symbol != null) {
                val type = types[symbol.declaredType] ?: unsupported(Fallback.GENERIC_CALL, argument)
                val value = macroConstants[symbol.id]?.takeUnless { symbol.mutable || symbol.forceRuntime }
                val bound = DeclarationBinding.Bound(type, value?.let { CompilerValue.Typed(type.typeId, it) },
                    descriptors = mapOf(type.typeId to type))
                locals[name] = bound
            }
        }
        for (index in 0 until node.childCount) collect(node.getChild(index))
    }
    collect(argument)
    return try {
        DeclarationBinding(function, emptyMap(), locals, declarationConstantsOnly = true).readonly(argument, expected)
    } catch (_: DeclarationBinding.Failure) {
        unsupported(Fallback.GENERIC_CALL, argument)
    } catch (_: PreparationFactFailure) {
        unsupported(Fallback.GENERIC_CALL, argument)
    }
}

private fun PrimitiveLowering.readonlyTypeName(site: Parser.VarWithSuffixContext): MCFPPType? {
    val name = site.Identifier().canonicalName
    fun readonly(name: String): MCFPPType? =
        if (name in function.boundReadonlyNames) function.scope.vars[name]?.let(StorageAccess::resolveTypeValue)
        else null
    return when (val binding = StructuredBindings.name(site, function)) {
        is StructuredNameBinding.Type -> binding.type
        is StructuredNameBinding.Frame -> if (binding.declaration in semanticLocals) null else readonly(binding.identifier)
        null -> if (name in visible) null else readonly(name) ?:
            function.scope.getType(name)?.takeIf { function.scope.getVar(name) == null }
        else -> null
    }
}
