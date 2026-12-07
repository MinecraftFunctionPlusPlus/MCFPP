package top.mcfpp.model.function

import top.mcfpp.Project
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.lambda.LambdaCollections
import top.mcfpp.antlr.EnumEvaluation
import top.mcfpp.command.*
import top.mcfpp.compiletime.CompileTimeFunction
import top.mcfpp.compiletime.evaluateCompileTime
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.Void
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.core.lang.obj.StaticMemberView
import top.mcfpp.lib.NBTPath
import top.mcfpp.lib.StorageSource
import top.mcfpp.model.*
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.model.function.Function.Companion.currFunction

internal fun Function.invokeCompleteArguments(
    completed: LinkedHashMap<String, Var<*>>,
    caller: CanSelectMember?,
    invokeReady: (LinkedHashMap<String, Var<*>>, CanSelectMember?) -> Var<*>,
): Var<*> {
    val readonly = (this as? top.mcfpp.model.Generic<*>)?.readOnlyParams.orEmpty()
    val missingReadonly = readonly.filter { it.identifier !in completed }
    val missingNormal = normalParams.filter { it.identifier !in completed }
    require(missingReadonly.isEmpty() && missingNormal.isEmpty()) {
        "Complete call to '$identifier' is missing declared arguments " +
            (missingReadonly + missingNormal).joinToString { it.identifier } +
            "; defaults are never completed by the complete-argument entry"
    }
    // Raw command functions have their own complete invocation protocol and no defaults.
    if (this is MCFunction) return invoke(completed, caller)
    if (this is top.mcfpp.model.Generic<*> && !actualCallBody) {
        val (specialized, arguments) = compile(completed)
        if (specialized is UnknownFunction)
            throw IllegalArgumentException("Generic target '$identifier' has no complete specialization for the supplied readonly arguments")
        if (specialized !== this) return specialized.invokeComplete(arguments, caller)
    }
    return invokeReady(completed, caller)
}

internal fun Function.invokeBoundArguments(
    completed: LinkedHashMap<String, Var<*>>,
    incomingCaller: CanSelectMember?,
    bindActual: (Map<String, Var<*>>, DataTemplateObject?) -> Function?,
    invokeReceiver: (List<Var<*>>, CanSelectMember?) -> Var<*>,
): Var<*> {
    if (EnumEvaluation.inProgress) {
        if (this is CompileTimeFunction || this is TemplateFactory) return evaluateCompileTime(completed)
        if (this !is DataTemplateConstructor) {
            LogProcessor.error("Runtime function '$identifier' cannot be called in a compile-time enum value")
            return UnknownVar(identifier, returnType)
        }
    }
    val invocationErrors = Project.errorCount
    val caller = if (receiverless) null else incomingCaller
    // Entity methods can mutate the selected entity while the caller's UUID binding stays by value.
    val writableReceiver = (caller as? Var<*>)?.takeUnless { isEntityMember }
    if (isAbstract) {
        LogProcessor.error("Cannot call abstract receiver function '$identifier'")
        return UnknownVar("return", returnType)
    }
    val receiverContract = (owner as? DataTemplate)?.getType()
    if (!isStatic && caller is DataTemplateObject && receiverContract != null &&
        !top.mcfpp.type.TypeRelations.isSubtype(caller.type, receiverContract)) {
        LogProcessor.error("Receiver '${caller.type}' does not satisfy '$receiverContract' for '$identifier'")
        return UnknownVar("return", returnType)
    }
    bodyHandle?.requireOpen()
    if (!actualCallBody) {
        try { completed.putAll(top.mcfpp.core.lang.context.ContextParameters.resolve(this)) }
        catch (failure: top.mcfpp.core.lang.context.ContextAccessException) {
            LogProcessor.error(failure.message.orEmpty())
            return UnknownVar("context_call", returnType)
        }
    }
    completed.values.firstNotNullOfOrNull(top.mcfpp.core.lang.context.ContextBorrowing::diagnostic)?.let {
        LogProcessor.error(it)
        return UnknownVar("return", returnType)
    }
    if (this !is DataTemplateConstructor && !initializesReceiver) {
        val writes = top.mcfpp.analysis.EffectAnalysis.previewCall(this, writableReceiver)
        val protected = listOfNotNull(writableReceiver) +
            top.mcfpp.analysis.StorageAccess.callGlobals() +
            top.mcfpp.analysis.StorageAccess.visibleValues(currFunction.scope).filter { it.isStatic }
        if (!top.mcfpp.analysis.StorageAccess.checkCallWrites(identifier, writes, protected, writableReceiver))
            return UnknownVar("return", returnType)
    }
    if (!actualCallBody && (hasBody || this is DataTemplateConstructor) && (normalParams.any {
            !it.type.hasRuntimeRepresentation || completed[it.identifier]?.let { value -> !top.mcfpp.analysis.StorageAccess.hasRuntimeRepresentation(value) } == true } ||
            caller is DataTemplateObject && (!top.mcfpp.analysis.StorageAccess.hasRuntimeRepresentation(caller) || sharesParentReceiver(caller)) ||
            compilerOnlyOwner() || needsActualBinding() || completed.any { (name, value) ->
                normalParams.firstOrNull { it.identifier == name }?.let { untrustedRuntimeObjectArgument(it, value) } == true ||
                hasReferenceEvidence(value) &&
                    (scope as? top.mcfpp.analysis.lambda.LambdaCaptureScope)?.isEnvironmentParameter(name) != true
            })) {
        val bound = bindActual(completed, caller as? DataTemplateObject)
            ?: return UnknownVar("return", returnType)
        return bound.invokeComplete(completed, caller)
    }
    if (!actualCallBody && SpecializationPolicy.needsStaticErasedBindings(this)) {
        LogProcessor.error("Function '$identifier' requires a compiler-only erased payload for specialization; a runtime payload has no such layout")
        return UnknownVar("return", returnType)
    }
    // Imported and forward-declared bodies are lowered once before selecting a call path.
    if (hasBody && !bodyCompiled && !bodyBeingCompiled)
        compileBody(this)
    if (backendValid == false) return UnknownVar("return", returnType)
    val callEffect = LambdaCollections.frameLocalEffect(this, completed)
        ?: top.mcfpp.analysis.EffectAnalysis.previewCall(this, writableReceiver)
    val protectedValues = listOfNotNull(writableReceiver) +
        top.mcfpp.analysis.StorageAccess.callGlobals() +
            top.mcfpp.analysis.StorageAccess.visibleValues(currFunction.scope).filter { it.isStatic }
    if (this !is DataTemplateConstructor && !initializesReceiver && !top.mcfpp.analysis.StorageAccess.checkCallWrites(identifier, callEffect, protectedValues, writableReceiver))
        return UnknownVar("return", returnType)
    top.mcfpp.core.lang.ref.ReferenceAccess.invalidateNarrowedArguments(completed.values)
    if ((usesStandardCallBody || this is TemplateFactory) && (caller == null || caller is DataTemplateObject) &&
        callEffect == top.mcfpp.analysis.Effect.Pure)
        top.mcfpp.analysis.PrimitiveCompiler.constantCall(this, completed, caller as? DataTemplateObject)?.let { return it }
    if (caller == null || caller is DataTemplateObject)
        top.mcfpp.optimization.ClosedCallEvaluator.fold(this, completed, caller)?.let { return it }
    val returnedKnowledge = top.mcfpp.analysis.PrimitiveCompiler.returnKnowledge(this, completed)
    top.mcfpp.analysis.EffectAnalysis.recordEffect(callEffect)
    val observed = if (callEffect != top.mcfpp.analysis.Effect.Pure && callEffect != top.mcfpp.analysis.Effect.ReadsRuntime)
        top.mcfpp.analysis.StorageAccess.visibleValues(currFunction.scope) + top.mcfpp.analysis.StorageAccess.callGlobals() else emptyList()
    top.mcfpp.analysis.StorageAccess.flush(observed)
    // A typed static routine has no receiver slot. Use its selected runtime convention.
    val runtimeReceiver = caller.takeUnless { it is StaticMemberView && isStatic && typedIR != null }
    val result = when (runtimeReceiver) {
        is Var<*>, is MCFPPType, null -> invokeReceiver(normalParams.map { completed.getValue(it.identifier) }, runtimeReceiver)
        else -> returnVar
    }
    top.mcfpp.analysis.StorageAccess.applyEffect(observed, callEffect)
    if (bodyCompiled && !result.isError && Project.errorCount == invocationErrors)
        top.mcfpp.analysis.StorageAccess.applyDefiniteGlobalInitializations(observed,
            top.mcfpp.analysis.SourceEffects.definiteStaticInitializations(this))
    if (result is top.mcfpp.core.lang.MCAny && top.mcfpp.analysis.StorageAccess.hasRuntimeRepresentation(result)) {
        val value = result
        val binding = top.mcfpp.analysis.StorageAccess.ensure(value)
        val place = binding.place
        val data = binding.data
        for (type in listOf(top.mcfpp.type.MCFPPBaseType.Int, top.mcfpp.type.MCFPPBaseType.Bool)) data.types[type.typeId] = type
        data.facts.refine(place, top.mcfpp.analysis.ValueFacts(returnedKnowledge, top.mcfpp.analysis.ValueKnowledge.Unknown))
    }
    return result
}

internal fun Function.invokeBooleanInto(
    arguments: List<Var<*>>,
    destination: NBTPath,
    invokeReady: (LinkedHashMap<String, Var<*>>, CanSelectMember?, NBTPath?) -> Var<*>,
): Boolean {
    if (!usesStandardCallBody || returnType != MCFPPBaseType.Bool ||
        arguments.size != normalParams.size || destination.source !is StorageSource ||
        destination.source.toString() == "mcfpp:system") return false
    val result = invokeReady(mapNormalArgs(arguments), null, destination)
    if (result !== Void && !result.isError) StorageAccess.encodeTo(destination, result)
    return true
}
