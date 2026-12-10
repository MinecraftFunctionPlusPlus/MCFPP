package top.mcfpp.analysis

import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.analysis.PrimitiveTypes.supportedType
import top.mcfpp.analysis.PrimitiveTypes.types
import top.mcfpp.analysis.lambda.LambdaCaptureScope
import top.mcfpp.analysis.lambda.LambdaLowering
import top.mcfpp.core.lang.FunctionValue
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.model.Generic
import top.mcfpp.model.function.DataTemplateConstructor
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.Function.Companion.OwnerType
import top.mcfpp.model.function.FunctionParam
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.function.TemplateFactory
import top.mcfpp.type.*

internal fun signatureFallback(function: Function, acceptsReceiver: Boolean = false): Fallback? = when {
    function.contextParams.isNotEmpty() && !function.hasBoundContexts() -> Fallback.CONTEXT_PARAMETER
    function.actualCallBody && function.normalParams.any {
        function.scope.vars[it.identifier] is top.mcfpp.core.lang.pool.PoolEntryValue ||
            function.scope.vars[it.identifier] is top.mcfpp.core.lang.pool.PoolTargetValue
    } -> Fallback.CONTEXT_PARAMETER
    function.actualCallBody && function.normalParams.any { parameter ->
        !boundContextParameter(function, parameter.identifier) && function.scope.vars[parameter.identifier]?.let { value ->
            top.mcfpp.core.lang.context.ContextBorrowing.provenance(value).isNotEmpty()
        } == true
    } -> Fallback.CONTEXT_PARAMETER
    function.ownerType != OwnerType.NONE && !acceptsReceiver && function !is TemplateFactory &&
        !staticRoutine(function) && !emptyObjectInitializer(function) -> Fallback.MEMBER_FUNCTION
    function is NativeFunction -> Fallback.NATIVE_FUNCTION
    function is Generic<*> -> Fallback.GENERIC_FUNCTION
    function.normalParams.any { !boundContextParameter(function, it.identifier) &&
        !supportedType(it.type) && boundCallback(function, it) == null } ||
        function.returnType !== MCFPPPrivateType.Void && !supportedType(function.returnType) -> Fallback.UNSUPPORTED_SIGNATURE
    else -> null
}

// The execution region supplies its borrow before the body runs. It has no NBT parameter slot.
internal fun boundContextParameter(function: Function, name: String): Boolean =
    function.contextGenerated && function.callbackContextArguments.any {
        it.identifier == name && function.scope.vars[name] === it
    } || function.actualCallBody && top.mcfpp.core.lang.context.ContextBorrowing.currentContext != null &&
        function.scope.vars[name]?.let(top.mcfpp.core.lang.context.ContextBorrowing::payload) != null

internal fun Function.hasBoundContexts(): Boolean = actualCallBody &&
    top.mcfpp.core.lang.context.ContextBorrowing.currentContext != null &&
    contextParams.all { it.identifier in boundContextArguments }

internal data class BoundCallback(val target: Function, val hasEnvironment: Boolean)

internal fun boundCallback(function: Function, parameter: FunctionParam): BoundCallback? {
    // Collection traversal owns the element slot and the callback's return destination.
    if (!function.actualCallBody || function.isCollectionHelper) return null
    val signature = parameter.type as? MCFPPFunctionType ?: return null
    if (signature.executionCategory != MCFPPFunctionType.ExecutionCategory.NORMAL || signature.contexts.isNotEmpty()) return null
    val callable = function.scope.vars[parameter.identifier] as? FunctionValue ?: return null
    val target = LambdaLowering.singleTarget(callable) ?: return null
    if (target.ownerType != OwnerType.NONE || target.contextParams.isNotEmpty() || target.returnType != signature.result ||
        target.normalParams.take(signature.parameters.size).map { it.type } != signature.parameters) return null
    val extras = target.normalParams.drop(signature.parameters.size)
    if (extras.isEmpty()) return BoundCallback(target, hasEnvironment = false)
    val environment = extras.singleOrNull()?.takeIf { it.type == MCFPPNBTType.NBT } ?: return null
    val scope = target.scope as? LambdaCaptureScope ?: return null
    return BoundCallback(target, hasEnvironment = true).takeIf {
        scope.isEnvironmentParameter(environment.identifier)
    }
}

internal fun staticRoutine(function: Function): Boolean =
    function.isStatic && function.owner is top.mcfpp.model.compound.ObjectDataTemplate &&
        function !is DataTemplateConstructor && !function.initializesReceiver

private fun emptyObjectInitializer(function: Function): Boolean =
    function is DataTemplateConstructor && function.data is top.mcfpp.model.compound.ObjectCompoundData &&
        function.data.preInit.isEmpty() && function.data.scope.allVars.isEmpty() &&
        function.bodyContext()?.statement()?.isEmpty() == true

internal fun nominalShape(type: MCFPPType): MCFPPObjectType? {
    if (!TemplateLiteralSupport.isTemplateLiteralType(type) || !supportedType(type)) return null
    return TypeCompositions.objectShape(type)?.takeIf { shape -> shape.fields.all { it.kind == ObjectMemberKind.VAR } }
}

internal fun incomingTemplateReceiver(function: Function): Var<*>? {
    if (function.ownerType != OwnerType.TEMPLATE || function.isStatic || function.isEntityMember ||
        function is DataTemplateConstructor || function.initializesReceiver
    ) return null
    return function.scope.vars["this"]?.takeIf {
        (it is DataTemplateObject || it is top.mcfpp.core.lang.obj.TypeDataTemplateObject) &&
            it !== function.constructedReceiver && it.storageBinding != null && StorageAccess.hasRuntimeRepresentation(it)
    }
}

internal fun incomingAccessorField(function: Function, receiver: Var<*>): Var<*>? {
    val name = function.accessorField ?: return null
    val field = function.scope.vars["field"] ?: return null
    val owner = receiver.storageBinding ?: return null
    val binding = field.storageBinding ?: return null
    return field.takeIf {
        binding.data === owner.data && binding.place == owner.place.field(name) && !field.nullable &&
            supportedType(field.type) && StorageAccess.hasRuntimeRepresentation(field)
    }
}

internal fun callSignatureFallback(function: Function, acceptsReceiver: Boolean = false, readonlyCount: Int = 0,
                                  explicitStatic: Boolean = false): Fallback? {
    if (function !is NativeFunction) return signatureFallback(function, acceptsReceiver)
    if (referenceWrite(function) && acceptsReceiver && readonlyCount == 0 &&
        supportedType((function.caller as MCFPPReferenceType).valueType)) return null
    if (literalEntityInspection(function) && acceptsReceiver && readonlyCount == 0 &&
        function.contextParams.isEmpty() && supportedType(function.returnType) &&
        EffectAnalysis.previewCall(function) == Effect.ReadsRuntime) return null
    if (literalTeleport(function) && !acceptsReceiver && readonlyCount == 0 &&
        function.contextParams.isEmpty() && supportedType(function.returnType)) return null
    if (scoreboardObjectiveCommand(function) && !acceptsReceiver && explicitStatic && readonlyCount == 0 &&
        function.caller == MCFPPPrivateType.Void && function.contextParams.isEmpty() &&
        supportedType(function.returnType)) return null
    if (storageReferenceFactory(function) && !acceptsReceiver && readonlyCount == 1) return null
    if (runtimeStringMember(function) && acceptsReceiver && readonlyCount == 0) return null
    if (vectorLengthMember(function) && acceptsReceiver && readonlyCount == 0) return null
    val scalarTypes = PrimitiveTypes.scalarFrameArguments
    val caller = if (acceptsReceiver) MCFPPBaseType.JsonText else MCFPPPrivateType.Void
    val types = scalarTypes + MCFPPBaseType.JsonText
    val textFactory = function.javaMethod.declaringClass == top.mcfpp.mni.TextData::class.java
    if (function.caller != caller ||
        function.ownerType != OwnerType.NONE && !acceptsReceiver && !(explicitStatic && staticRoutine(function)) ||
        function.contextParams.isNotEmpty() || function.readOnlyParams.size != readonlyCount ||
        function.readOnlyParams.any { it.type !in scalarTypes } ||
        function.normalParams.any {
            it.type !in types && !(textFactory && (it.type as? MCFPPListType)?.generic?.single() == MCFPPBaseType.JsonText)
        } ||
        function.returnType !== MCFPPPrivateType.Void && function.returnType !in types && referenceFactory(function) != ReferenceFactory.SCORE ||
        EffectAnalysis.previewCall(function) != Effect.ReadsRuntime
    ) return Fallback.NATIVE_FUNCTION
    return null
}

internal fun runtimeStringMember(function: NativeFunction): Boolean =
    function.javaMethod.declaringClass == top.mcfpp.mni.MCStringData::class.java &&
        function.javaMethod.name in setOf("length", "isEmpty", "isNotEmpty", "substring", "contact", "toText")

internal fun vectorLengthMember(function: Function): Boolean = function is NativeFunction &&
    function.javaMethod.declaringClass == top.mcfpp.mni.VectorData::class.java &&
    function.javaMethod.name == "length"

internal fun conversion(function: Function) = function is NativeFunction &&
    function.javaMethod.declaringClass == top.mcfpp.mni.ConversionData::class.java

internal fun referenceWrite(function: Function) = function is NativeFunction &&
    function.caller is MCFPPReferenceType && function.javaMethod.declaringClass == top.mcfpp.mni.ReferenceData::class.java &&
    function.identifier == "set"

internal fun referenceFactory(function: Function): ReferenceFactory? {
    if (function !is NativeFunction ||
        function.javaMethod.declaringClass != top.mcfpp.mni.ReferenceData::class.java) return null
    return when (function.javaMethod.name) {
        "scoreRef" -> ReferenceFactory.SCORE.takeIf { function.returnType == MCFPPScoreRefType }
        "nbtStorageRef" -> ReferenceFactory.NBT_STORAGE
        "nbtBlockRef" -> ReferenceFactory.NBT_BLOCK
        else -> null
    }
}

internal fun literalTeleport(function: Function) = function is NativeFunction &&
    function.javaMethod.declaringClass == top.mcfpp.mni.minecraft.EntityTeleportData::class.java &&
    function.javaMethod.name == "teleportEntitiesToPosition"

internal val entityInspectionNames = setOf("count", "exists", "hasTag")

internal fun literalEntityInspection(function: Function) = function is NativeFunction &&
    function.caller is MCFPPEntityType &&
    function.javaMethod.declaringClass == top.mcfpp.mni.EntityInspectionData::class.java &&
    function.javaMethod.name in entityInspectionNames

internal fun scoreboardObjectiveCommand(function: Function) = function is NativeFunction &&
    function.javaMethod.declaringClass == top.mcfpp.mni.minecraft.ScoreboardData::class.java &&
    function.normalParams.isNotEmpty() && function.normalParams.all { it.type == MCFPPBaseType.String }

internal fun storageReferenceFactory(function: Function) = function is NativeFunction &&
    function.javaMethod.declaringClass == top.mcfpp.mni.ReferenceData::class.java &&
    function.javaMethod.name in setOf("nbtStorageRef", "nbtBlockRef")
