package top.mcfpp.antlr

import top.mcfpp.model.function.compoundNbtMembers

import top.mcfpp.library.syntax.lookupName
import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.Project
import top.mcfpp.analysis.TypeUsage
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.callableSignature
import top.mcfpp.analysis.lambda.LambdaLowering


import top.mcfpp.Project.withCompilationContext
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.nbt.*
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.core.lang.obj.StaticMemberView
import top.mcfpp.model.Generic
import top.mcfpp.model.MemberLookup
import top.mcfpp.model.compound.GenericDataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.FunctionParam
import top.mcfpp.model.function.ParameterMatcher
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.mni.expand.MacroCallPipeline
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.model.scope.MCFPPFuncGetter
import top.mcfpp.type.MCFPPFunctionType
import top.mcfpp.type.MCFPPScoreRefType
import top.mcfpp.type.MCFPPType
import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.StringHelper.splitNamespaceID
import top.mcfpp.util.TempPool
import top.mcfpp.util.TextTranslator
import top.mcfpp.util.TextTranslator.translate
import java.util.*

internal fun MCFPPExprVisitor.evaluateFunctionCall(ctx: mcfppParser.FunctionCallContext): Var<*> = withCompilationContext(ctx) {
    val expectedResult = expectedResultType.takeIf { expectedResultCall === ctx }
    currSelector = currSelector?.let(StorageAccess::primitiveView)
    if (ctx.namespaceID().VecType() != null && currSelector == null && superSelector == null)
        return@withCompilationContext evaluateVectorConstructor(ctx, processVarCache)
    if (ctx.namespaceID().text == "new" && currSelector != null && currSelector !is StaticMemberView) {
        LogProcessor.error("Call a factory through its type namespace")
        return@withCompilationContext UnknownVar("factory")
    }
    val staticFactory = if (ctx.namespaceID().text == "new")
        ((currSelector as? StaticMemberView)?.declaration as? top.mcfpp.type.MCFPPDataTemplateType)?.template
            ?.takeUnless { it is top.mcfpp.model.compound.TypeDataTemplate } else null
    val contextReceiver = currSelector
    if (contextReceiver != null && top.mcfpp.core.lang.ref.NbtAddressCallSyntax.isDatCall(contextReceiver.type, ctx)) {
        return@withCompilationContext evaluateDatCall(contextReceiver, ctx, expectedResult)
    }
    if (contextReceiver != null && top.mcfpp.core.lang.ref.NbtAddressCallSyntax.isAddressCall(contextReceiver.type, ctx)) {
        try { return@withCompilationContext evaluateNbtAddressCall(contextReceiver, ctx) }
        catch (failure: top.mcfpp.core.lang.context.ContextAccessException) {
            LogProcessor.error(failure.message.orEmpty())
            return@withCompilationContext UnknownVar("nbt_address")
        }
    }
    if (contextReceiver != null && top.mcfpp.core.lang.context.ContextPositions.recognizes(contextReceiver.type, ctx.namespaceID().lookupName)) {
        try { return@withCompilationContext top.mcfpp.core.lang.context.ContextPositions.invoke(contextReceiver, ctx, processVarCache) }
        catch (failure: top.mcfpp.core.lang.context.ContextAccessException) {
            LogProcessor.error(failure.message.orEmpty()); return@withCompilationContext UnknownVar("context_position")
        }
    }
    val boundName = if (currSelector == null && superSelector == null)
        top.mcfpp.analysis.StructuredBindings.name(ctx.namespaceID(), Function.currFunction) else null
    if (boundName is top.mcfpp.analysis.StructuredNameBinding.Macros)
        return@withCompilationContext MacroCallPipeline.visitFunctionCall(ctx, Function.currFunction,
            frozenCandidates = boundName.candidates) ?: UnknownVar("error_macro")
    val memberCandidates = if (superSelector == null) currSelector?.let {
        top.mcfpp.analysis.StructuredBindings.memberFunctions(ctx.namespaceID(), it, Function.currFunction)
    } else null
    val boundCandidates = if (currSelector == null && superSelector == null)
        top.mcfpp.analysis.StructuredBindings.functions(ctx.namespaceID(), Function.currFunction) else memberCandidates
    if (currSelector == null && superSelector == null && boundCandidates != null && (ctx.arguments().normalArgs().callArgumentList() != null ||
            boundCandidates.any { candidate -> candidate.normalParams.any { it.type is MCFPPFunctionType } } ||
            boundName is top.mcfpp.analysis.StructuredNameBinding.Frame || boundName is top.mcfpp.analysis.StructuredNameBinding.Value))
        return@withCompilationContext top.mcfpp.analysis.lambda.LambdaLowering.call(ctx.namespaceID().lookupName,
            ctx.arguments(), null, processVarCache, ctx.namespaceID())
    if (currSelector == null && superSelector == null && boundCandidates == null) {
        val (namespace, identifier) = ctx.namespaceID().text.splitNamespaceID()
        val localVar = if (namespace == null) Function.currFunction.scope.getVar(identifier) else null
        val callable = localVar?.type?.callableSignature()
        if (callable != null) {
            if (!top.mcfpp.analysis.NullableStorage.canRead(localVar)) return@withCompilationContext UnknownVar(identifier, callable.result)
            return@withCompilationContext top.mcfpp.analysis.lambda.LambdaLowering.call(
                ctx.namespaceID().lookupName, ctx.arguments(), null, processVarCache, ctx.namespaceID())
        }
    }
    val memberReceiver = currSelector
    if (memberReceiver != null && superSelector == null && ctx.namespaceID().namespacePath() == null &&
        memberCandidates.isNullOrEmpty()) {
        val name = ctx.namespaceID().lookupName
        val scope = memberReceiver.type.instanceData.scope
        val fieldType = if (memberReceiver is top.mcfpp.core.lang.obj.EnumVar && name == "data") memberReceiver.enum.dataType
            else scope.getVar(name)?.takeUnless { it.isEntityMember }?.type
        if (fieldType?.callableSignature() != null && scope.getFunctionCandidates(name, Function.currFunction).isEmpty()) {
            val lookup = memberReceiver.getMemberVar(name, Function.currFunction)
            if (lookup is MemberLookup.Found) {
                val value = selectedMember(lookup.candidate)
                val callable = LambdaLowering.callableValue(value)
                if (callable != null) return@withCompilationContext LambdaLowering.call(name, ctx.arguments(), null,
                    processVarCache, member = callable)
            }
        }
    }
    if (currSelector == null && superSelector == null && boundCandidates == null) {
        val macro = MacroCallPipeline.visitFunctionCall(ctx, Function.currFunction)
        if (macro != null) return@withCompilationContext macro
        top.mcfpp.analysis.InlineCallbackDispatch.invokeGlobal(ctx, cache = processVarCache)?.let {
            return@withCompilationContext it
        }
        if (ctx.arguments().normalArgs().callArgumentList() != null)
            return@withCompilationContext top.mcfpp.analysis.lambda.LambdaLowering.call(
                ctx.namespaceID().lookupName, ctx.arguments(), null, processVarCache, ctx.namespaceID())
        if (top.mcfpp.analysis.lambda.LambdaLowering.hasCallbackTarget(ctx.namespaceID().lookupName))
            return@withCompilationContext top.mcfpp.analysis.lambda.LambdaLowering.call(
                ctx.namespaceID().lookupName, ctx.arguments(), null, processVarCache, ctx.namespaceID())
    }
    // ScoreRef 成员使用调用开始时选中的地址，右侧求值可以给原变量重新赋值。
    val scoreReceiver = currSelector?.takeIf { it.type == MCFPPScoreRefType }?.let(top.mcfpp.core.lang.ref.ReferenceAccess::captureScoreOperand)?.also { currSelector = it }
    val spills = top.mcfpp.analysis.StorageAccess.spill(processVarCache)
    Function.addComment(ctx.text)
    val normalArgs: ArrayList<Var<*>> = ArrayList()
    val readOnlyArgs: ArrayList<Var<*>> = ArrayList()
    val explicitContexts = linkedMapOf<String, Var<*>>()
    val exprVisitor = MCFPPExprVisitor().also { if (scoreReceiver != null) it.processVarCache.add(scoreReceiver) }
    val p = ctx.namespaceID().text.splitNamespaceID()
    val declaration = ((boundName as? top.mcfpp.analysis.StructuredNameBinding.Type)?.type as? top.mcfpp.type.MCFPPDataTemplateType)?.template
        ?: if (currSelector == null && superSelector == null && boundCandidates == null) GlobalScope.getTemplate(p.first, p.second) else null
        ?: (((currSelector as? StaticMemberView)?.declaration as? top.mcfpp.type.MCFPPDataTemplateType)?.template
            ?.let { top.mcfpp.analysis.NestedTemplates.child(it, p.second) })
    val readonlyCandidates = boundCandidates ?: when {
        staticFactory != null -> staticFactory.factories
        superSelector != null -> superSelector!!.scope.getFunctionCandidates(p.second, Function.currFunction)
        currSelector == null -> GlobalScope.getFunctionCandidates(p.first, p.second, top.mcfpp.io.MCFPPFile.currFile?.field)
        currSelector is DataTemplateObject -> (currSelector as DataTemplateObject).templateType.scope
            .getFunctionCandidates(p.second, Function.currFunction).filterNot { it.isEntityMember } +
                (currSelector?.type as? top.mcfpp.type.MCFPPDataTemplateType)?.compoundNbtMembers(p.second).orEmpty()
        currSelector is StaticMemberView -> ((currSelector as StaticMemberView).declaration as? MCFPPType)
            ?.objectData?.scope?.getFunctionCandidates(p.second).orEmpty()
        else -> currSelector!!.type.instanceData.scope.getFunctionCandidates(p.second)
    }
    for ((index, expr) in ctx.arguments().readOnlyArgs()?.expressionList()?.expression().orEmpty().withIndex()) {
        val expectedReadonly = (declaration as? GenericDataTemplate)?.readOnlyParams?.getOrNull(index)?.type
            ?: top.mcfpp.model.function.readonlyArgumentType(readonlyCandidates, index)
        val arg = MCFPPReadonlyExprVisitor(expectedType = expectedReadonly).visit(expr)
        if(arg is UnknownVar){
            top.mcfpp.analysis.StorageAccess.restore(spills)
            return UnknownVar("error_" + ctx.text)
        }else if(arg == null){
            LogProcessor.error("ReadOnly argument should be concrete: ${expr.text}")
            top.mcfpp.analysis.StorageAccess.restore(spills)
            return UnknownVar("error_" + ctx.text)
        }
        readOnlyArgs.add(arg)
    }
    val mixedArguments = ctx.arguments().normalArgs().callArgumentList()?.callArgument()
    val orderedExpressions: List<Pair<String?, ParserRuleContext>> = mixedArguments?.map {
        (if (it.ASSIGNMENT() != null) it.Identifier().canonicalName else null) to (it.inlineLambda() ?: it.expression())
    }
        ?: ctx.arguments().normalArgs().expressionList()?.expression().orEmpty().map { null to it }
    val earlyFunctions: List<Function> = when {
        staticFactory != null -> staticFactory.factories
        declaration != null && currSelector != null -> if (declaration is top.mcfpp.model.compound.TypeDataTemplate)
            declaration.constructors else declaration.factories
        currSelector?.isError == true -> emptyList()
        superSelector != null -> superSelector!!.scope.getFunctionCandidates(p.second, Function.currFunction)
        currSelector == null -> (boundCandidates ?: GlobalScope.getFunctionCandidates(p.first, p.second, top.mcfpp.io.MCFPPFile.currFile?.field)).ifEmpty {
            if (declaration != null) {
                val specialized = if (declaration is GenericDataTemplate) declaration.compile(readOnlyArgs) else if (readOnlyArgs.isEmpty()) declaration else null
                if (specialized == null) emptyList() else if (specialized.isEntityTemplate || specialized is top.mcfpp.model.compound.TypeDataTemplate)
                    specialized.constructors else specialized.factories
            } else emptyList()
        }
        memberCandidates != null -> memberCandidates
        currSelector is DataTemplateObject -> readonlyCandidates
        currSelector is StaticMemberView -> ((currSelector as StaticMemberView).declaration as? MCFPPType)?.objectData?.scope?.getFunctionCandidates(p.second).orEmpty()
        else -> currSelector!!.type.instanceData.scope.getFunctionCandidates(p.second)
    }
    val readonlyBounds = readOnlyArgs.map {
        top.mcfpp.analysis.DeclarationBinding.Bound(ParameterMatcher.argumentType(it), StorageAccess.snapshot(it), descriptors = StorageAccess.boundTypes(it))
    }
    val receiverTypeMap = (currSelector?.type as? top.mcfpp.type.MCFPPTypeWithGeneric)?.generic?.firstOrNull()?.let { mapOf("E" to it) }.orEmpty()
    val positionalCount = orderedExpressions.count { it.first == null } + normalArgs.size
    val candidateSignatures: List<List<MCFPPType>> = earlyFunctions.mapNotNull { candidate ->
        val readonlyParams = (candidate as? Generic<*>)?.readOnlyParams ?: (candidate as? NativeFunction)?.readOnlyParams.orEmpty()
        val sig = top.mcfpp.model.function.SpecializationPolicy.resolveDeclaredSignature(candidate, readonlyParams,
            readonlyBounds, receiverTypeMap, expectedResult = expectedResult) ?: return@mapNotNull null
        if (positionalCount > sig.normalTypes.size || candidate.normalParams.drop(positionalCount).any { !it.hasDefault }) null else sig.normalTypes
    }
    val contextTargetByName = earlyFunctions.flatMap { it.contextParams }.groupBy { it.identifier }.mapValues { (_, list) ->
        list.map { it.type }.distinctBy { it.typeId }.singleOrNull()
    }
    for ((contextName, expr) in orderedExpressions) {
        if (contextName != null && contextName in explicitContexts) {
            LogProcessor.error("Duplicate context argument '$contextName'")
            top.mcfpp.analysis.StorageAccess.restore(spills)
            return UnknownVar(contextName)
        }
        val argIndex = normalArgs.size
        val allowsNullableArg = contextName == null && (earlyFunctions.any { candidate ->
            candidate.normalParams.getOrNull(argIndex)?.nullable == true
        } || staticFactory?.scope?.functions?.get("new")?.any { candidate ->
            candidate.normalParams.getOrNull(argIndex)?.nullable == true
        } == true || declaration?.scope?.functions?.get("new")?.any { candidate ->
            candidate.normalParams.getOrNull(argIndex)?.nullable == true
        } == true)
        val expectedArgType = if (contextName != null) contextTargetByName[contextName] else {
            val targets = candidateSignatures.filter { sig ->
                normalArgs.indices.all { i ->
                    normalArgs[i] === top.mcfpp.core.lang.Null || ParameterMatcher.accepts(normalArgs[i], sig[i])
                }
            }.mapNotNull { it.getOrNull(argIndex) }.distinctBy { it.typeId }
            top.mcfpp.analysis.TemplateLiteralSupport.selectExpectedLiteralType(expr, targets) { candidate ->
                try { top.mcfpp.analysis.DeclarationBinding(Function.currFunction, emptyMap()).compoundLiteral(expr, candidate); true }
                catch (_: top.mcfpp.analysis.DeclarationBinding.Failure) { false }
            }
        }
        val arg = when (expr) {
            is mcfppParser.InlineLambdaContext -> {
                if (expectedArgType !is MCFPPFunctionType &&
                    top.mcfpp.analysis.TemplateLiteralSupport.ambiguousObjectEntries(expr) != null)
                    exprVisitor.visitAmbiguousObject(expr, expectedArgType)
                else top.mcfpp.analysis.lambda.LambdaLowering.literal(expr, expectedArgType as? MCFPPFunctionType)
            }
            is mcfppParser.ExpressionContext -> {
                if (allowsNullableArg && expr.text == "null") top.mcfpp.core.lang.Null
                else if (allowsNullableArg) {
                    val prevOptional = exprVisitor.preserveOptionalOperand
                    exprVisitor.preserveOptionalOperand = true
                    try { exprVisitor.visitExpression(expr, expectedArgType) }
                    finally { exprVisitor.preserveOptionalOperand = prevOptional }
                } else exprVisitor.visitExpression(expr, expectedArgType)
            }
            else -> error("Unexpected argument syntax")
        }
        if (arg.isError) {
            top.mcfpp.analysis.StorageAccess.restore(spills)
            return arg
        }
        if (!allowsNullableArg || arg !== top.mcfpp.core.lang.Null) {
            TypeUsage.ordinaryDiagnostic(arg.type, top.mcfpp.analysis.StorageAccess.snapshot(arg))?.let {
                LogProcessor.error(it)
                top.mcfpp.analysis.StorageAccess.restore(spills)
                return UnknownVar("error_" + ctx.text)
            }
        }
        if(arg is UnknownVar){
            LogProcessor.error(TextTranslator.SYMBOL_NOT_DEFINED.translate(arg.identifier))
            top.mcfpp.analysis.StorageAccess.restore(spills)
            return UnknownVar("error_" + ctx.text)
        }
        val captured = if (scoreReceiver != null) top.mcfpp.core.lang.ref.ReferenceAccess.captureScoreOperand(arg) else StorageAccess.capture(arg)
        if (captured.isError) {
            top.mcfpp.analysis.StorageAccess.restore(spills)
            return captured
        }
        if (contextName == null) normalArgs.add(captured) else explicitContexts[contextName] = captured
        exprVisitor.processVarCache.add(captured)
    }
    val contextualSelection = if (expectedResult != null && declaration == null && superSelector == null &&
        earlyFunctions.any { it is Generic<*> && it.readOnlyParams.size > readOnlyArgs.size ||
            it is NativeFunction && it.readOnlyParams.size > readOnlyArgs.size })
        ParameterMatcher.selectValues(earlyFunctions, boundCandidates?.firstOrNull()?.identifier ?: p.second,
            readOnlyArgs, normalArgs, currSelector?.type, expectedResult)
    else null
    val lookup: MemberLookup<Function> = if (contextualSelection != null && contextualSelection != ParameterMatcher.TypeSelection.Missing) {
        ParameterMatcher.memberResult(p.second, contextualSelection) { candidate ->
            candidate.parentTemplate()?.let { Function.currFunction.accessTo(it) >= candidate.accessModifier } ?: true
        }
    } else if (staticFactory != null) {
        ParameterMatcher.memberResult("new", staticFactory.resolveFactory(normalArgs))
    } else if (declaration != null && currSelector != null) MemberLookup.Missing else if (superSelector != null) {
        try {
            MemberLookup.Found(Function.currFunction.selectSuper(superSelector!!, p.second, readOnlyArgs.map {
                top.mcfpp.analysis.DeclarationBinding.Bound(ParameterMatcher.argumentType(it),
                    StorageAccess.snapshot(it), descriptors = StorageAccess.boundTypes(it))
            }, normalArgs.map(ParameterMatcher::argumentType), normalArgs.map(top.mcfpp.analysis.ConstantBinding::literalSnapshot)))
        } catch (failure: Function.SuperFailure) {
            LogProcessor.error(failure.message ?: "Cannot bind super member")
            StorageAccess.restore(spills)
            return UnknownVar(p.second)
        }
    } else if (currSelector?.isError == true) {
        StorageAccess.restore(spills)
        return currSelector!!
    } else if(currSelector == null){
        if (boundCandidates != null) ParameterMatcher.memberResult(p.second, ParameterMatcher.selectValues(boundCandidates,
            boundCandidates.firstOrNull()?.identifier ?: p.second, readOnlyArgs, normalArgs))
        else GlobalScope.getFunction(p.first, p.second, readOnlyArgs, normalArgs)
    }else{
        if(p.first != null){
            LogProcessor.warn("Invalid namespace usage ${p.first} in function call ")
        }
        if (memberCandidates != null) ParameterMatcher.memberResult(p.second, ParameterMatcher.selectValues(memberCandidates,
            memberCandidates.firstOrNull()?.identifier ?: p.second, readOnlyArgs, normalArgs, currSelector?.type))
        else MCFPPFuncGetter.getFunction(currSelector!!,p.second, readOnlyArgs, normalArgs)
    }
    if (lookup !is MemberLookup.Found && lookup != MemberLookup.Missing) {
        StorageAccess.restore(spills)
        return UnknownVar(p.second)
    }
    if (lookup is MemberLookup.Found) {
        val func = lookup.candidate
        val parameters = (func as? Generic<*>)?.readOnlyParams ?: (func as? NativeFunction)?.readOnlyParams.orEmpty()
        val selectedSignature = (contextualSelection as? ParameterMatcher.TypeSelection.Selected)
            ?.takeIf { it.function === func }?.signature
        val completedReadonly = if (parameters.size > readOnlyArgs.size)
            (selectedSignature ?: top.mcfpp.model.function.SpecializationPolicy.resolveDeclaredSignature(func, parameters,
                readonlyBounds, receiverTypeMap, normalArgs.map(ParameterMatcher::argumentType), expectedResult))
                ?.readonlyValues?.mapNotNull { bound ->
                    bound.constant?.let { StorageAccess.restore(bound.type, it, TempPool.getVarIdentify(), bound.descriptors) }
                }?.takeIf { it.size == parameters.size } ?: readOnlyArgs
        else readOnlyArgs
        if (func is top.mcfpp.model.function.TemplateFactory && Function.currFunction.accessTo(func.template) < func.accessModifier) {
            LogProcessor.error("Cannot access factory '${func.template.identifier}.new'")
            StorageAccess.restore(spills)
            return UnknownVar("factory")
        }
        if (!validateOptionalCallArgs(func, normalArgs)) {
            StorageAccess.restore(spills)
            return UnknownVar("error_" + ctx.text)
        }
        top.mcfpp.analysis.ResourceArguments.check(func, normalArgs, ctx.arguments())
        top.mcfpp.mni.ReferenceData.sourceFactory(func, completedReadonly, normalArgs)?.let {
            StorageAccess.restore(spills)
            return it
        }
        val returnVar = top.mcfpp.core.lang.context.ContextParameters.withExplicit(explicitContexts) {
            invokeResolvedFunction(func, currSelector, completedReadonly, normalArgs,
                discardResult = discardsResult(ctx), ownedArguments = true)
        }
        top.mcfpp.analysis.StorageAccess.restore(spills)
        if (!returnVar.isError && BranchNarrowing.recordsPredicates && func.typePredicate != null) {
            val predicate = if (parameters.isEmpty()) func.typePredicate
                else top.mcfpp.model.function.SpecializationPolicy.resolveBoundSignature(func, parameters, completedReadonly)?.typePredicate
            predicate?.let { BranchNarrowing.recordPredicate(ctx, it) }
        }
        return if (returnVar.isError || returnVar.type == top.mcfpp.type.MCFPPPrivateType.Void) returnVar
            else top.mcfpp.analysis.StorageAccess.capture(returnVar)
    }
    if (staticFactory != null) {
        LogProcessor.error(top.mcfpp.model.function.TemplateFactories.mismatch(staticFactory,
            FunctionParam.getArgTypeNames(normalArgs).joinToString(), Function.currFunction))
        StorageAccess.restore(spills)
        return UnknownVar("factory")
    }
    if(declaration != null) {
        fun failedTemplate(message: String? = null): UnknownVar {
            if (message != null) LogProcessor.error(message)
            Function.addComment("[Failed to compile]${ctx.text}")
            top.mcfpp.analysis.StorageAccess.restore(spills)
            return UnknownVar("error_${ctx.text}")
        }
        val declarationErrors = Project.errorCount
        val template = if (declaration is GenericDataTemplate) {
            declaration.compile(readOnlyArgs) ?: return failedTemplate()
        } else {
            if (ctx.arguments().readOnlyArgs() != null)
                return failedTemplate("Ordinary template '${declaration.identifier}' does not accept readonly arguments")
            declaration
        }
        if (Project.errorCount != declarationErrors) return failedTemplate()
        if (!template.isEntityTemplate && template !is top.mcfpp.model.compound.TypeDataTemplate) {
            val selection = template.resolveFactory(normalArgs)
            if (selection !is ParameterMatcher.TypeSelection.Selected)
                return failedTemplate(if (selection is ParameterMatcher.TypeSelection.Ambiguous)
                    "Ambiguous factory '${ctx.namespaceID().lookupName}': ${selection.functions.joinToString()}"
                else top.mcfpp.model.function.TemplateFactories.mismatch(template,
                    FunctionParam.getArgTypeNames(normalArgs).joinToString(), Function.currFunction))
            if (Function.currFunction.accessTo(template) < selection.function.accessModifier)
                return failedTemplate("Cannot access factory '${template.identifier}.new'")
            if (!validateOptionalCallArgs(selection.function, normalArgs)) return failedTemplate()
            top.mcfpp.analysis.ResourceArguments.check(selection.function, normalArgs, ctx.arguments())
            val result = selection.function.invoke(normalArgs, null)
            EnumEvaluation.recordRuntimeCall(Function.currFunction, selection.function)
            StorageAccess.restore(spills)
            return if (result.isError) result else StorageAccess.capture(result)
        }
        val selection = template.resolveConstructor(normalArgs)
        if (selection !is ParameterMatcher.TypeSelection.Selected) {
            when (selection) {
                is ParameterMatcher.TypeSelection.Ambiguous -> LogProcessor.error("Ambiguous constructor '${ctx.namespaceID().lookupName}': ${selection.functions.joinToString()}")
                else -> LogProcessor.error("No constructor like: " + FunctionParam.getArgTypeNames(normalArgs) + " defined in class " + ctx.namespaceID().lookupName)
            }
            Function.addComment("[Failed to compile]${ctx.text}")
            top.mcfpp.analysis.StorageAccess.restore(spills)
            return UnknownVar("error_${ctx.text}")
        }
        val init = if (template is top.mcfpp.model.compound.TypeDataTemplate) {
            template.getType().buildUnConcrete(TempPool.getVarIdentify())
        } else {
            val receiver = template.getType().buildUnConcrete(TempPool.getVarIdentify()) as? DataTemplateObject
            if (receiver == null) {
                top.mcfpp.analysis.StorageAccess.restore(spills)
                return UnknownVar("error_${ctx.text}")
            }
            top.mcfpp.analysis.StorageAccess.initializeTemplateReceiver(receiver)
            receiver
        }
        top.mcfpp.analysis.ResourceArguments.check(selection.function, normalArgs, ctx.arguments())
        selection.function.invoke(normalArgs, init)
        top.mcfpp.analysis.StorageAccess.restore(spills)
        //可能会对init进行替换
        return Function.currFunction.scope.getVar(init.identifier) ?: init
    }
    //没有找到函数
    LogProcessor.error("Function ${p.second}<${readOnlyArgs.joinToString(",") { it.type.typeName }}>(${normalArgs.map { it.type.typeName }.joinToString(",")}) not defined")
    Function.addComment("[Failed to Compile]${ctx.text}")
    top.mcfpp.analysis.StorageAccess.restore(spills)
    return UnknownVar("return")
}

private fun evaluateDatCall(receiver: Var<*>, ctx: mcfppParser.FunctionCallContext, expected: MCFPPType?): Var<*> = try {
    val calls = top.mcfpp.core.lang.ref.NbtAddressCallSyntax
    val facts = (receiver as? top.mcfpp.core.lang.entity.EntityTargetAccess)?.entityFacts
    val viewType = calls.parseDat(receiver.type, facts, ctx, expected) { syntax ->
        MCFPPReadonlyExprVisitor(expectedType = top.mcfpp.type.MCFPPConcreteType.Type).visit(syntax)
            ?.let(StorageAccess::resolveTypeValue)
            ?: throw top.mcfpp.core.lang.context.ContextAccessException("dat requires a schema type")
    }
    top.mcfpp.core.lang.ref.NbtHostAddresses.view(receiver, viewType.valueType, expected)
} catch (error: top.mcfpp.core.lang.context.ContextAccessException) {
    LogProcessor.error(error.message.orEmpty())
    UnknownVar("dat")
} catch (error: IllegalArgumentException) {
    LogProcessor.error(error.message.orEmpty())
    UnknownVar("dat")
}

internal fun MCFPPExprVisitor.evaluateImmediateNbtWrite(
    receiver: Var<*>, projection: mcfppParser.SelectorContext, setter: mcfppParser.SelectorContext,
): Var<*>? {
    val path = projection.`var`()?.functionCall() ?: return null
    val set = setter.arguments()?.takeIf { setter.memberKeyword()?.text == "set" && it.readOnlyArgs() == null }
        ?: return null
    if (path.namespaceID().text != "path") return null
    val typeSyntax = path.arguments().readOnlyArgs()?.expressionList()?.expression()?.singleOrNull() ?: return null
    val pathSyntax = path.arguments().normalArgs().expressionList()?.expression()?.singleOrNull() ?: return null
    val valueSyntax = set.normalArgs().expressionList()?.expression()?.singleOrNull() ?: return null
    val access = top.mcfpp.core.lang.ref.NbtAddressProjection
    val descriptor = access.immediateEntityRoot(receiver) ?: return null
    return withCompilationContext(projection) {
        val type = MCFPPReadonlyExprVisitor(expectedType = top.mcfpp.type.MCFPPConcreteType.Type).visit(typeSyntax)
            ?.let(StorageAccess::resolveTypeValue)
        if (type == null) {
            LogProcessor.error("path requires a type argument")
            return@withCompilationContext UnknownVar("path")
        }
        val visitor = MCFPPExprVisitor(processVarCache = processVarCache)
        val fragment = visitor.visitExpression(pathSyntax, top.mcfpp.type.MCFPPBaseType.String)
        access.writeImmediateEntityRoot(receiver, descriptor, type, fragment) { stablePath ->
            val pending = processVarCache.size
            processVarCache.add(stablePath)
            try {
                withCompilationContext(setter) { visitor.visitExpression(valueSyntax, type) }
            } finally {
                while (processVarCache.size > pending) processVarCache.removeLast()
            }
        }
    }
}

private fun MCFPPExprVisitor.evaluateNbtAddressCall(receiver: Var<*>, ctx: mcfppParser.FunctionCallContext): Var<*> {
    val calls = top.mcfpp.core.lang.ref.NbtAddressCallSyntax
    val parsed = calls.parseAddressCall(receiver.type, ctx) { typeSyntax, name ->
        MCFPPReadonlyExprVisitor(expectedType = top.mcfpp.type.MCFPPConcreteType.Type).visit(typeSyntax)
            ?.let(StorageAccess::resolveTypeValue)
            ?: throw top.mcfpp.core.lang.context.ContextAccessException("$name requires a type argument")
    }
    return when (parsed) {
        is top.mcfpp.core.lang.ref.NbtAddressCallSyntax.AddressCall.View ->
            top.mcfpp.core.lang.ref.NbtAddressProjection.view(receiver, parsed.type.valueType)
        is top.mcfpp.core.lang.ref.NbtAddressCallSyntax.AddressCall.Path -> {
            val captured = StorageAccess.capture(selectedReference(receiver))
            if (captured.isError) return captured
            val pending = processVarCache.size
            processVarCache.add(captured)
            try {
                val path = MCFPPExprVisitor(processVarCache = processVarCache).visitExpression(
                    parsed.fragment, top.mcfpp.type.MCFPPBaseType.String)
                top.mcfpp.core.lang.ref.NbtAddressProjection.path(captured, parsed.valueType, path)
            } finally { processVarCache.removeAt(pending) }
        }
    }
}

internal fun MCFPPExprVisitor.invokeResolvedFunction(
    function: Function,
    receiver: Var<*>?,
    readOnlyArgs: List<Var<*>>,
    normalArgs: List<Var<*>>,
    discardResult: Boolean = false,
    ownedArguments: Boolean = false,
): Var<*> {
    EnumEvaluation.checkRuntimeCall(function)?.let { return it }
    val result = when {
        normalArgs.any { it is UnknownVar } -> UnknownVar("re")
        function is Generic<*> -> if (readOnlyArgs.any { it is UnknownVar }) UnknownVar("re")
            else function.invoke(readOnlyArgs, normalArgs, receiver)
        function is NativeFunction -> if (readOnlyArgs.any { it is UnknownVar }) UnknownVar("re")
            else function.invoke(readOnlyArgs, normalArgs, receiver, discardResult, ownedArguments)
        else -> function.invoke(normalArgs, if (function is top.mcfpp.model.function.TemplateFactory) null else receiver)
    }
    EnumEvaluation.recordRuntimeCall(Function.currFunction, function)
    return result
}

internal fun validateOptionalCallArgs(func: Function, normalArgs: MutableList<Var<*>>): Boolean {
    for (i in normalArgs.indices) {
        val param = func.normalParams.getOrNull(i) ?: continue
        val arg = normalArgs[i]
        if (!param.nullable) {
            if (arg === top.mcfpp.core.lang.Null || arg.type == top.mcfpp.type.MCFPPPrivateType.Null) {
                TypeUsage.ordinaryDiagnostic(arg.type)?.let(LogProcessor::error)
                return false
            }
            if (top.mcfpp.analysis.NullableStorage.isOptional(arg)) {
                if (!top.mcfpp.analysis.NullableStorage.canRead(arg)) return false
                normalArgs[i] = top.mcfpp.analysis.OptionalExpressions.read(arg)
            }
        }
    }
    return true
}
