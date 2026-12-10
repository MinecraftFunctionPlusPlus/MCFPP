package top.mcfpp.model.function

import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.GenerationOptions
import top.mcfpp.analysis.SpecializationArgument
import top.mcfpp.analysis.SpecializationKey
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.lambda.LambdaCollections
import top.mcfpp.analysis.lambda.LambdaLowering
import top.mcfpp.command.*
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.core.lang.FunctionValue
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.model.*
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.ObjectCompoundData
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool
import top.mcfpp.model.function.Function.Companion.currFunction
import top.mcfpp.model.function.Function.SuperFailure

/** Compiler recursion entries live for one actual-body compilation. */
private val activeActualCalls get() = CompilationSession.currentState.functions.activeActualCalls

internal fun Function.needsCallSiteBindings(): Boolean = !actualCallBody &&
    (contextParams.isNotEmpty() || normalParams.any { !it.type.hasRuntimeRepresentation || it.type is MCFPPFunctionType ||
        containsReferenceType(it.type) || top.mcfpp.core.lang.pool.PoolTypes.entry(it.type) != null } ||
        compilerOnlyOwner() || this is DataTemplateConstructor &&
        (owner as? DataTemplate)?.scope?.allVars?.any {
            it.type in setOf(MCFPPBaseType.Any, MCFPPBaseType.Object)
        } == true)

internal fun Function.compilerOnlyOwner(): Boolean {
    val template = owner as? DataTemplate ?: return false
    return if (template is ObjectCompoundData) template.scope.allVars.any {
        it.declaredParentTemplate === template && !top.mcfpp.analysis.StorageAccess.hasRuntimeRepresentation(it)
    } else !template.getType().hasRuntimeRepresentation
}

private fun Function.enclosingFrame(): Function {
    var frame = this
    while (frame is NoStackFunction || frame is InternalFunction)
        frame = frame.parent.singleOrNull() ?: break
    return frame
}

internal fun Function.sharesParentReceiver(receiver: DataTemplateObject): Boolean {
    val frame = currFunction.enclosingFrame()
    val current = (frame.constructedReceiver ?: frame.scope.getVar("this") as? DataTemplateObject)?.storageBinding
    val actual = receiver.storageBinding
    if (current == null || actual == null || current.data !== actual.data || current.place != actual.place) return false
    val callerOwner = try { frame.superDeclarationOwner() } catch (_: SuperFailure) { return false }
    val targetOwner = owner as? DataTemplate ?: return false
    return callerOwner.inheritanceIdentity != targetOwner.inheritanceIdentity &&
        callerOwner.isSubOf(targetOwner) && !targetOwner.isSubOf(callerOwner)
}

internal fun Function.untrustedRuntimeObjectArgument(parameter: FunctionParam, value: Var<*>): Boolean =
    parameter.type is MCFPPDataTemplateType && value.storageBinding?.trustConstants == false &&
        StorageAccess.hasRuntimeRepresentation(value)

private fun Function.callbackReentryKey(arguments: Map<String, Var<*>>, receiver: DataTemplateObject?): SpecializationKey? {
    if (this is DataTemplateConstructor || compilerOnlyOwner() ||
        normalParams.none { it.type is MCFPPFunctionType } &&
        normalParams.none { untrustedRuntimeObjectArgument(it, arguments.getValue(it.identifier)) } &&
        arguments.values.none { top.mcfpp.core.lang.context.ContextBorrowing.provenance(it).isNotEmpty() ||
            hasReferenceEvidence(it) }) return null
    // Ordinary complete runtime receivers are copied into incoming `this`; their data
    // is never baked into this body. Shared/partial/compiler-only receivers retain the
    // existing exact binding path and cannot borrow a generic active body.
    if (receiver != null && (!StorageAccess.hasRuntimeRepresentation(receiver) ||
            !StorageAccess.hasActualPayload(receiver) || sharesParentReceiver(receiver))) return null
    val bindings = arrayListOf<SpecializationArgument>(SpecializationArgument.Constant(
        CompilerValue.Record(mapOf("returnType" to CompilerValue.TypeValue(returnType.typeId)))))
    top.mcfpp.core.lang.context.ContextBorrowing.currentContext?.let { current ->
        if (arguments.values.any { top.mcfpp.core.lang.context.ContextBorrowing.provenance(it).isNotEmpty() })
            bindings += SpecializationArgument.Constant(top.mcfpp.core.lang.context.ContextBorrowPayload.Context(current, null).identity)
    }
    if (receiver != null) bindings += SpecializationArgument.Constant(CompilerValue.Record(mapOf(
        "runtimeReceiver" to CompilerValue.TypeValue(receiver.type.typeId),
        "actualType" to CompilerValue.TypeValue(StorageAccess.actualType(receiver).typeId))))
    for (parameter in normalParams + contextParams) {
        val value = arguments.getValue(parameter.identifier)
        val facts = linkedMapOf<String, CompilerValue>(
            "declaredType" to CompilerValue.TypeValue(parameter.type.typeId),
            "actualType" to CompilerValue.TypeValue(StorageAccess.actualType(value).typeId),
            "trustedConstants" to CompilerValue.Bool(value.storageBinding?.trustConstants != false))
        if (parameter.nullable) {
            facts["presence"] = CompilerValue.Text(top.mcfpp.analysis.NullableStorage.knownPresence(value).name)
        }
        if (parameter.type is MCFPPFunctionType) {
            if (parameter.nullable && top.mcfpp.analysis.NullableStorage.knownPresence(value) == top.mcfpp.analysis.Presence.Absent) {
                facts["targets"] = CompilerValue.Sequence(emptyList())
                facts["closedPayload"] = CompilerValue.NullValue
            } else {
                val targets = (value as? top.mcfpp.core.lang.FunctionValue)?.knownTargets().orEmpty()
                if (targets.isEmpty()) return null
                facts["targets"] = CompilerValue.Sequence(targets.map { CompilerValue.Text(it.namespaceID.toString()) })
                // A closed callback binding can contain a compile-time environment. Never
                // equate it with another value merely because their code target is equal.
                facts["closedPayload"] = StorageAccess.snapshot(value) ?: CompilerValue.NullValue
            }
        } else if (!StorageAccess.hasRuntimeRepresentation(value) &&
            !(parameter.nullable && top.mcfpp.analysis.NullableStorage.knownPresence(value) == top.mcfpp.analysis.Presence.Absent)) {
            facts["compilerPayload"] = top.mcfpp.core.lang.context.ContextBorrowing.payload(value)?.identity
                ?: StorageAccess.snapshot(value) ?: return null
        }
        val borrows = top.mcfpp.core.lang.context.ContextBorrowing.provenance(value)
        if (borrows.isNotEmpty()) facts["borrowProvenance"] = CompilerValue.Sequence(borrows.map { it.identity })
        referenceEvidenceKey(value)?.let { facts["referenceEvidence"] = it }
        bindings += SpecializationArgument.Constant(CompilerValue.Record(facts))
    }
    val readonly = boundReadonlyNames + (this as? Generic<*>)?.readOnlyParams?.map { it.identifier }.orEmpty()
    for (name in readonly.sorted()) {
        val value = scope.getVar(name)
        val closed = if (value != null) StorageAccess.snapshot(value)
            else scope.getType(name)?.let { CompilerValue.TypeValue(it.typeId) }
        bindings += SpecializationArgument.Constant(CompilerValue.Record(mapOf(
            "readonlyName" to CompilerValue.Text(name), "value" to (closed ?: return null))))
    }
    return SpecializationKey(declarationId, bindings,
        GenerationOptions(Project.config.version, CompileSettings.maxWhileInline, CompileSettings.foldIRConstants))
}

internal fun Function.bindCallSiteBody(
    arguments: Map<String, Var<*>>,
    receiver: DataTemplateObject?,
    setReceiver: (Function, DataTemplateObject) -> Unit,
): Function? {
    val reentryKey = callbackReentryKey(arguments, receiver)
    val reentrant = reentryKey?.let { activeActualCalls[this]?.get(it) }
    if (reentrant?.bodyBeingCompiled == true) {
        // Reuse code, not invocation data. invokeComplete still creates a fresh runtime
        // frame and copies this call's arguments/environments and return payload.
        currFunction.recordCall(reentrant)
        return reentrant
    }
    val body = OwnedFunction(this)
    do {
        body.identifier = TempPool.getFunctionIdentify(identifier + "-call-")
    } while ((owner?.scope ?: GlobalScope.getOrCreateNamespace(namespace).scope).getFunctionCandidates(body.identifier).isNotEmpty())
    body.commands.clear()
    body.actualCallBody = true
    body.initializesReceiver = this is DataTemplateConstructor || initializesReceiver
    body.accessorField = accessorField
    body.scope = scope.clone().apply { clearVar() }
    // Preserve only lexical readonly bindings, never the prototype's ordinary values.
    val lexicalReadonly = boundReadonlyNames + (this as? Generic<*>)?.readOnlyParams?.map { it.identifier }.orEmpty()
    scope.forEachVar { value ->
        if (value.identifier in lexicalReadonly)
            body.scope.putVar(value.identifier, value.clone(), true)
    }
    fun bind(type: MCFPPType, name: String, value: Var<*>): Var<*>? {
        if (!top.mcfpp.analysis.StorageAccess.hasActualPayload(value)) {
            LogProcessor.error("Compiler-only argument '$name' requires a complete actual payload")
            return null
        }
        return body.runInFunction {
            top.mcfpp.analysis.StorageAccess.capturePayload(type, value, name, sourceFrameOffset = 1, targetFrame = 0)
        }?.takeUnless { it.isError } ?: run { LogProcessor.error("Cannot bind compiler-only argument '$name'"); null }
    }
    body.normalParams = ArrayList(normalParams.map { original ->
        FunctionParam(original.type, original.identifier, body, original.hasDefault, original.isReadOnly, original.nullable).apply {
            resourceKind = original.resourceKind
            defaultValue = original.defaultValue
            defaultTypes = original.defaultTypes
            defaultContext = original.defaultContext
            defaultBodyHandle = original.defaultBodyHandle
            typeName = original.typeName
        }
    })
    body.boundContextArguments = contextParams.associate { parameter ->
        parameter.identifier to (bind(parameter.type, parameter.identifier, arguments.getValue(parameter.identifier)) ?: return null)
    }
    body.boundContextArguments.forEach { (name, value) -> body.scope.putVar(name, value, true) }
    val runtimeObjectLayout = body.normalParams.any {
        untrustedRuntimeObjectArgument(it, arguments.getValue(it.identifier))
    }
    for (parameter in body.normalParams) {
        val incoming = arguments.getValue(parameter.identifier)
        val incomingPresence = if (parameter.nullable) top.mcfpp.analysis.NullableStorage.knownPresence(incoming) else top.mcfpp.analysis.Presence.Present
        val value = if (parameter.nullable && incomingPresence == top.mcfpp.analysis.Presence.Absent) {
            parameter.buildVar().also { v ->
                top.mcfpp.analysis.StorageAccess.bindIncomingParameter(v)
                top.mcfpp.analysis.NullableStorage.initializeAbsent(v, emitRemove = false)
            }
        } else if (parameter.type is MCFPPFunctionType) {
            val closed = if (incomingPresence == top.mcfpp.analysis.Presence.Unknown) null else top.mcfpp.analysis.StorageAccess.snapshot(incoming)
            val callable = top.mcfpp.analysis.NullableStorage.backingVar(incoming) as? FunctionValue
            if (callable == null || callable.knownTargets().isEmpty()) {
                LogProcessor.error("Callback '${parameter.identifier}' requires finite compiler-known callable targets")
                return null
            }
            if (closed == null) parameter.buildVar().also { value ->
                val binding = top.mcfpp.analysis.StorageAccess.bindIncomingParameter(value)
                callable.storageBinding?.let {
                    if (incomingPresence == top.mcfpp.analysis.Presence.Unknown)
                        top.mcfpp.analysis.NullableStorage.copyOptionalEvidence(it, binding, parameter.type)
                    else
                        top.mcfpp.analysis.StorageAccess.copyRuntimeEvidence(it, binding, includeRoot = false)
                }
            } else top.mcfpp.analysis.StorageAccess.initializeLiteral(parameter.buildVar(),
                (closed as? top.mcfpp.analysis.CompilerValue.Typed)?.payload ?: closed,
                top.mcfpp.analysis.StorageAccess.boundTypes(incoming)).also { value ->
                val binding = StorageAccess.ensure(value)
                val declaration = value.symbol!!.copy(mutable = true, isLiteral = false)
                value.symbol = declaration
                binding.data.declarations[binding.place] = declaration
                if (body.isCollectionHelper && parameter.identifier in LambdaCollections.callbackParameters &&
                    LambdaLowering.targetWithoutEnvironment(callable) != null)
                    binding.data.retainCompilerValue()
            }
        } else if (parameter.type.hasRuntimeRepresentation && top.mcfpp.analysis.StorageAccess.hasRuntimeRepresentation(incoming))
            parameter.buildVar().also { value ->
                val binding = top.mcfpp.analysis.StorageAccess.bindIncomingParameter(value)
                val untrusted = untrustedRuntimeObjectArgument(parameter, incoming)
                incoming.storageBinding?.let {
                    if (parameter.nullable && incomingPresence == top.mcfpp.analysis.Presence.Unknown)
                        top.mcfpp.analysis.NullableStorage.copyOptionalEvidence(it, binding, parameter.type)
                    else
                        top.mcfpp.analysis.StorageAccess.copyRuntimeEvidence(it, binding, preserveShape = !runtimeObjectLayout)
                }
                if (untrusted) {
                    value.storageBinding = binding.copy(trustConstants = false,
                        view = top.mcfpp.analysis.ValueRef.TypedView(parameter.type.typeId,
                            top.mcfpp.analysis.ValueRef.Read(StorageAccess.actualType(incoming).typeId, binding.place),
                            binding.location))
                }
            }
            else bind(parameter.type, parameter.identifier, incoming) ?: return null
        if (parameter.nullable && incomingPresence == top.mcfpp.analysis.Presence.Present) {
            value.storageBinding?.let { b ->
                b.data.facts.read(b.place)?.let { fact ->
                    if (fact.presence != top.mcfpp.analysis.Presence.Present)
                        b.data.facts.refine(b.place, fact.copy(presence = top.mcfpp.analysis.Presence.Present))
                }
            }
        }
        body.scope.putVar(parameter.identifier, value, true)
    }
    if (receiver != null && this !is DataTemplateConstructor &&
        (!top.mcfpp.analysis.StorageAccess.hasRuntimeRepresentation(receiver) || sharesParentReceiver(receiver))) {
        val callerFrame = currFunction.enclosingFrame()
        val currentReceiver = callerFrame.constructedReceiver
            ?: callerFrame.scope.getVar("this") as? DataTemplateObject
        val constructing = currentReceiver?.storageBinding
        val actual = receiver.storageBinding
        val sameReceiver = constructing != null && actual != null &&
            constructing.data === actual.data && constructing.place == actual.place
        val partialConstruction = sameReceiver &&
            !top.mcfpp.analysis.StorageAccess.hasActualPayload(receiver)
        // An ancestor body is another view of the current this. Copying its payload
        // would create a new producer even when a later copy-back happens to agree.
        val parentBody = sharesParentReceiver(receiver)
        val boundReceiver = if (partialConstruction || parentBody)
            top.mcfpp.analysis.StorageAccess.callerValue(receiver) as DataTemplateObject
        else bind(receiver.type, "this", receiver) as? DataTemplateObject ?: return null
        setReceiver(body, boundReceiver)
    }
    body.returnVar = body.buildReturnVar(body.returnType)
    currFunction.recordCall(body)
    val owner = body.owner
    if (owner != null) owner.scope.addFunction(body, false)
    else GlobalScope.getOrCreateNamespace(namespace).scope.addFunction(body, false)
    val errors = Project.errorCount
    val active = reentryKey?.let { activeActualCalls.getOrPut(this) { hashMapOf() } }
    val previous = if (reentryKey != null) active?.put(reentryKey, body) else null
    try {
        compileBody(body, ast)
        // MNI can bind a new body in a projected block of an already emitted frame.
        if (body.pendingBackend != null && currFunction.enclosingFrame().mirBody != null)
            top.mcfpp.optimization.OptimizationPipeline.emitPendingBodies()
    } finally {
        if (reentryKey != null && active != null) {
            if (previous == null) active.remove(reentryKey) else active[reentryKey] = previous
            if (active.isEmpty()) activeActualCalls.remove(this)
        }
    }
    if (this is DataTemplateConstructor &&
        (Project.errorCount != errors || body.constructedReceiver?.isError == true)) return null
    return body
}

internal fun Function.hasReferenceEvidence(value: Var<*>): Boolean = value.storageBinding?.let { binding ->
    binding.data.facts.entries().any { (place, fact) ->
        place.root == binding.place.root && place.path.take(binding.place.path.size) == binding.place.path &&
            fact.reference != null
    }
} == true

private fun Function.containsReferenceType(type: MCFPPType, seen: Set<top.mcfpp.type.TypeId> = emptySet()): Boolean {
    if (type is top.mcfpp.type.MCFPPReferenceType) return true
    if (type.typeId in seen) return false
    val nested = seen + type.typeId
    return when (type) {
        is MCFPPDataTemplateType -> type.instanceFields.any { containsReferenceType(it.type, nested) }
        is top.mcfpp.type.MCFPPTypeWithGeneric -> type.generic.any { containsReferenceType(it, nested) }
        is top.mcfpp.type.MCFPPUnionType -> type.types.any { containsReferenceType(it, nested) }
        else -> false
    }
}


private fun Function.referenceEvidenceKey(value: Var<*>): CompilerValue? {
    val binding = value.storageBinding ?: return null
    val entries = binding.data.facts.entries().mapNotNull { (place, fact) ->
        if (place.root != binding.place.root || place.path.take(binding.place.path.size) != binding.place.path) return@mapNotNull null
        val metadata = fact.reference ?: return@mapNotNull null
        val descriptors = metadata.descriptors.map { descriptor ->
            val shape = when (val target = descriptor.targetShape) {
                is top.mcfpp.core.lang.ref.ReferenceTargetShape.Selector -> CompilerValue.Record(mapOf(
                    "selector" to CompilerValue.Text(target.kind.name),
                    "filters" to CompilerValue.Sequence(target.filters.map { filter -> CompilerValue.Record(mapOf(
                        "name" to CompilerValue.Text(filter.name), "reverse" to CompilerValue.Bool(filter.reverse),
                        "type" to CompilerValue.TypeValue(filter.type))) })))
                top.mcfpp.core.lang.ref.ReferenceTargetShape.PlayerName -> CompilerValue.Text("player_name")
                top.mcfpp.core.lang.ref.ReferenceTargetShape.UUIDText -> CompilerValue.Text("uuid_text")
                top.mcfpp.core.lang.ref.ReferenceTargetShape.UUIDValue -> CompilerValue.Text("uuid_value")
                top.mcfpp.core.lang.ref.ReferenceTargetShape.BoundExecutor -> CompilerValue.Text("bound_executor")
                top.mcfpp.core.lang.ref.ReferenceTargetShape.BoundPosition -> CompilerValue.Text("bound_position")
                null -> CompilerValue.NullValue
            }
            CompilerValue.Record(mapOf("kind" to CompilerValue.Text(descriptor.kind.key),
                "fields" to descriptor.fields, "shape" to shape,
                "complete" to CompilerValue.Bool(descriptor.complete)))
        }
        CompilerValue.Record(mapOf("path" to CompilerValue.Text(place.path.drop(binding.place.path.size).toString()),
            "descriptors" to CompilerValue.Sequence(descriptors),
            "upperBound" to (metadata.targetFacts.upperBound?.let { CompilerValue.Integral(it.toLong()) } ?: CompilerValue.NullValue),
            "playersOnly" to CompilerValue.Bool(metadata.targetFacts.playersOnly),
            "kinds" to (metadata.targetFacts.knownKinds?.let { CompilerValue.Sequence(it.sorted().map { kind -> CompilerValue.Text(kind) }) } ?: CompilerValue.NullValue)))
    }
    return entries.takeIf { it.isNotEmpty() }?.let { CompilerValue.Sequence(it) }
}
