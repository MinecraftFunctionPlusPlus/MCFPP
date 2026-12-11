package top.mcfpp.model.function

import top.mcfpp.antlr.positionalArguments

import top.mcfpp.Project
import top.mcfpp.analysis.PositionPayload
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageLayout
import top.mcfpp.command.*
import top.mcfpp.core.lang.FunctionValue
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.Void
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.*
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool
import top.mcfpp.model.function.Function.Companion.currFunction
import top.mcfpp.model.function.Function.Companion.currField
import top.mcfpp.model.function.Function.Companion.addCommand
import top.mcfpp.model.function.Function.Companion.addCommands
import top.mcfpp.model.function.Function.Companion.addComment
import top.mcfpp.optimization.mir.MirAnalysis
import top.mcfpp.optimization.mir.MirCodec
import top.mcfpp.optimization.mir.MirInstruction
import top.mcfpp.optimization.mir.hasRequiredFrameStorage

internal fun Function.invokeRuntime(normalArgs: List<Var<*>>, returnDestination: NBTPath? = null): Var<*> {
    if (optimizedScalar) return invokeScalar(normalArgs, returnDestination)
    val capturedArgs = captureArguments(normalArgs)
    val staticFrame = top.mcfpp.optimization.OptimizationPipeline.staticFrame(this)
    val preserveCaller = staticFrame == null || !Project.config.optimization.enabled(top.mcfpp.optimization.PassIds.SAVES)
    //变量进栈
    if (preserveCaller) fieldStore()
    //给函数开栈
    if (staticFrame == null) addCommand(Commands.stackIn())
    else addCommand(Commands.dataSetValue(staticFrame, top.mcfpp.nbt.tags.CompoundTag()))
    //参数传递
    argPass(capturedArgs)
    //函数调用的命令
    addCommand("function $namespaceID")
    val returned = captureRuntimeReturn(returnDestination)
    //调用完毕，将子函数的栈销毁
    if (staticFrame == null) addCommand(Commands.stackOut())
    //取出栈内的值
    if (preserveCaller) fieldRestore()
    return if (returned === Void || returnType == MCFPPPrivateType.Void) returned else StorageAccess.read(returned)
}

private fun Function.invokeScalar(arguments: List<Var<*>>, returnDestination: NBTPath? = null): Var<*> {
    val captured = captureArguments(arguments)
    captured.forEachIndexed { index, argument ->
        val parameter = scope.getVar(normalParams[index].identifier)!!
        val destination = top.mcfpp.analysis.StorageAccess.ensure(parameter).data.layoutAt(
            top.mcfpp.analysis.StorageAccess.ensure(parameter).place) as top.mcfpp.analysis.StorageLayout.Scoreboard
        val scalar = if (argument is MCInt || argument is ScoreBool) argument else
            parameter.type.buildUnConcrete(argument.identifier, currFunction).apply {
                storageBinding = top.mcfpp.analysis.StorageAccess.ensure(argument)
            }
        val source = when (scalar) {
            is MCInt -> top.mcfpp.analysis.StorageAccess.intRegister(scalar)
            is ScoreBool -> top.mcfpp.analysis.StorageAccess.booleanRegister(scalar)
            else -> error("Scalar call requires a scalar argument")
        }
        addCommand("scoreboard players operation ${destination.player} ${destination.objective} = ${source.player} ${source.objective}")
    }
    addCommand("function $namespaceID")
    if (returnType == MCFPPPrivateType.Void) return returnVar.clone()
    val objective = if (returnType == MCFPPBaseType.Int) "mcfpp_default" else "mcfpp_boolean"
    val returned = top.mcfpp.optimization.OptimizationPipeline.scoreName(this, "\$return")
    if (returnDestination != null) {
        addCommand(Command("execute store result").build(returnDestination.toCommandPart())
            .build("byte 1 run scoreboard players get $returned $objective"))
        return Void
    }
    val result = returnType.buildUnConcrete(TempPool.getVarIdentify(), currFunction)
    val target = when (result) {
        is MCInt -> top.mcfpp.analysis.StorageLayout.Scoreboard(result.name, result.sbObject.toString())
        is ScoreBool -> top.mcfpp.analysis.StorageLayout.Scoreboard(result.name, result.boolObject.toString())
        else -> error("Scalar call requires a scalar return")
    }
    addCommand("scoreboard players operation ${target.player} ${target.objective} = $returned $objective")
    return when (result) {
        is MCInt -> top.mcfpp.analysis.StorageAccess.publishScore(result, target)
        is ScoreBool -> top.mcfpp.analysis.StorageAccess.publishBoolean(result, target)
        else -> result
    }
}

internal fun Function.invokeVariableMember(normalArgs: List<Var<*>>, caller: Var<*>): Var<*> {
    if (caller is top.mcfpp.core.lang.obj.TypeDataTemplateObject && owner is top.mcfpp.model.compound.TypeDataTemplate)
        return invokeTemplateMember(normalArgs, caller, null)
    if (isEntityMember) {
        val entity = caller as top.mcfpp.core.lang.entity.EntityRefVar
        val receiver = if (top.mcfpp.backend.UUIDOrigin.enabled && entity.isStableCallOperand()) entity
            else StorageAccess.capture(entity) as top.mcfpp.core.lang.entity.EntityRefVar
        StorageAccess.materialize(receiver)
        val arguments = captureArguments(normalArgs)
        fieldStore()
        val framed = !canInvokeEntityWithoutFrame()
        val target = if (framed) {
            addCommand(Commands.stackIn())
            val incoming = StorageAccess.callerValue(receiver) as top.mcfpp.core.lang.entity.EntityRefVar
            if (!top.mcfpp.backend.UUIDOrigin.enabled)
                StorageAccess.encodeTo(NBTPath.stack.intIndex(0).memberIndex("this"), incoming)
            argPass(arguments)
            incoming
        } else receiver
        addCommands(target.access {
            if (it.toString() == "@s") Command("function $namespaceID")
            else Command("execute as").build(it).build("run function $namespaceID")
        }.buildMacroFunction())
        val returned = captureRuntimeReturn()
        if (framed) addCommand(Commands.stackOut())
        fieldRestore()
        return if (returnType == MCFPPPrivateType.Void) returned else top.mcfpp.analysis.StorageAccess.read(returned)
    }
    val capturedArgs = captureArguments(normalArgs)
    //变量进栈
    fieldStore()
    //基本类型
    addComment("[Function ${this.namespaceID}] Function Pushing and argument passing")
    //给函数开栈
    addCommand(Commands.stackIn())
    //传入this参数
    scope.putVar("this", caller, true)
    //参数传递
    argPass(capturedArgs)
    addCommand("function " + this.namespaceID)
    val returned = captureRuntimeReturn()
    //调用完毕，将子函数的栈销毁
    addCommand(Commands.stackOut())
    //取出栈内的值
    fieldRestore()
    return if (returnType == MCFPPPrivateType.Void) returned else top.mcfpp.analysis.StorageAccess.read(returned)
}

private fun Function.canInvokeEntityWithoutFrame(): Boolean {
    if (!top.mcfpp.backend.UUIDOrigin.enabled || !bodyCompiled || normalParams.isNotEmpty() ||
        returnType != MCFPPPrivateType.Void || hasRequiredFrameStorage()) return false
    val body = commands.map { MirCodec.parse(it.toString()) }
    if (body.any { it.op is MirInstruction.Frame }) return false
    // A missing callee is conservatively treated as a frame observer by MIR.
    val id = namespaceID.toString()
    return id in MirAnalysis(mapOf(id to body)).frameIndependentCalls()
}

internal fun Function.invokeTemplateMember(normalArgs: List<Var<*>>, data: Var<*>, boundReceiver: DataTemplateObject?): Var<*> {
    top.mcfpp.analysis.StorageAccess.ensure(data)
    val compilerOnly = !top.mcfpp.analysis.StorageAccess.hasRuntimeRepresentation(data) ||
        constructedReceiver?.let { !top.mcfpp.analysis.StorageAccess.hasRuntimeRepresentation(it) } == true
    if (compilerOnly && constructedReceiver == null) {
        LogProcessor.error("Compiler-only receiver methods require an actual bound receiver")
        data.isError = true
        return UnknownVar("return", returnType)
    }
    val incoming = constructedReceiver ?: scope.getVar("this")
    // Equal producer identities also occur in ordinary this-recursion. Only a
    // body explicitly prepared with a relocated receiver can omit frame copy-in.
    val sharedReceiver = boundReceiver != null && incoming?.storageBinding?.let { produced -> data.storageBinding?.let { actual ->
        produced.data === actual.data && produced.place == actual.place
    } } == true
    val freshReceiver = this is DataTemplateConstructor && !sharedReceiver
    val capturedReceiver = if (compilerOnly || sharedReceiver || freshReceiver) data else top.mcfpp.analysis.StorageAccess.capture(data)
    val capturedArgs = captureArguments(normalArgs)
    //变量进栈
    fieldStore()
    //给函数开栈
    addCommand(Commands.stackIn())
    if (!compilerOnly && !sharedReceiver && !freshReceiver) top.mcfpp.analysis.StorageAccess.encodeTo(NBTPath.stack.intIndex(0).memberIndex("this"),
        top.mcfpp.analysis.StorageAccess.callerValue(capturedReceiver))
    //参数传递
    argPass(capturedArgs)
    //函数调用的命令
    addCommand("function $namespaceID")
    val returned = captureRuntimeReturn()
    if (incoming == null || compilerOnly && !sharedReceiver && !top.mcfpp.analysis.StorageAccess.hasActualPayload(incoming)) {
        LogProcessor.error("Compiler-only receiver requires a complete constructed value")
        data.isError = true
    } else if (!sharedReceiver) {
        top.mcfpp.analysis.StorageAccess.writeReceiver(top.mcfpp.analysis.StorageAccess.callerValue(data), incoming,
            if (this is DataTemplateConstructor || initializesReceiver) null else top.mcfpp.analysis.EffectAnalysis.previewCall(this, data))
    }
    //调用完毕，将子函数的栈销毁
    addCommand(Commands.stackOut())
    //取出栈内的值
    fieldRestore()
    return if (returnType == MCFPPPrivateType.Void) returned else top.mcfpp.analysis.StorageAccess.read(returned)
}

private fun Function.captureRuntimeReturn(destination: NBTPath? = null): Var<*> {
    if (returnType == top.mcfpp.type.MCFPPPrivateType.Void) return returnVar.clone()
    top.mcfpp.core.lang.context.ContextBorrowing.escapeDiagnostic(returnVar, "a function return")?.let {
        LogProcessor.error(it)
        return UnknownVar("return", returnType)
    }
    val producer = top.mcfpp.analysis.StorageAccess.ensure(returnVar)
    val initialized = producer.data.facts.read(producer.place)?.state == top.mcfpp.analysis.ValueState.INITIALIZED
    // A recursive runtime call reads its return only after that invocation completes.
    // Its body-wide exit proof is established when the enclosing compilation finishes.
    val pendingRuntimeReturn = !initialized && bodyBeingCompiled && returnType.hasRuntimeRepresentation &&
        top.mcfpp.analysis.StorageAccess.hasRuntimeRepresentation(returnVar)
    if (!initialized && !pendingRuntimeReturn) {
        LogProcessor.error("Function '$namespaceID' has no initialized return producer")
        return UnknownVar("return", returnType)
    }
    if (!pendingRuntimeReturn && !hasRuntimePayload(returnVar)) return top.mcfpp.analysis.StorageAccess.capturePayload(
        returnType, returnVar, TempPool.getVarIdentify(), sourceFrameOffset = 0, targetFrame = 1)
        ?.let { top.mcfpp.analysis.StorageAccess.rebasePayload(it, -1) }
        ?: UnknownVar("return", returnType)
    val staticFrame = top.mcfpp.optimization.OptimizationPipeline.staticFrame(this)
    val source = (staticFrame ?: NBTPath.stack.intIndex(0)).memberIndex("return")
    if (destination != null) {
        addCommand(Commands.dataSetFrom(destination, source))
        return Void
    }
    val result = returnType.buildUnConcrete(TempPool.getVarIdentify(), currFunction).apply { isTemp = true }
    result.nbtPath = NBTPath.stack.intIndex(0).memberIndex(result.identifier)
    result.bindDeclaration()
    val binding = top.mcfpp.analysis.StorageAccess.ensure(result).let { allocated ->
        if (PositionPayload.supportsProjection(returnType) && PositionPayload.isStored(returnVar))
            PositionPayload.attach(allocated, result.nbtPath).also { result.storageBinding = it }
        else allocated
    }
    // Own the entire returned payload (including any nested closure environments) in
    // the caller before invoke removes the callee frame. This is a value copy, not a
    // pointer into the factory's parameters/locals or its reusable return slot.
    addCommand(Commands.dataSetFrom(if (staticFrame == null) top.mcfpp.analysis.StorageAccess.inFrame(binding, 1).path else binding.path,
        source))
    top.mcfpp.analysis.StorageAccess.publishNbt(result)
    returnVar.storageBinding?.takeIf { initialized }?.let {
        top.mcfpp.analysis.StorageAccess.copyRuntimeEvidence(it, binding)
    }
    return result
}

private fun Function.captureArguments(arguments: List<Var<*>>) = arguments.map(top.mcfpp.analysis.StorageAccess::capture)

internal fun Function.passFrameArguments(normalArgs: List<Var<*>>) {
    for (i in this.normalParams.indices) {
        val p = scope.getVar(this.normalParams[i].identifier)!!
        val binding = p.storageBinding
        if (actualCallBody && (!StorageAccess.hasRuntimeRepresentation(p) ||
            isCollectionHelper && p is FunctionValue && binding != null &&
            binding.data.layoutAt(binding.place) == StorageLayout.CompilerOnly)) continue
        val argument = normalArgs.getOrNull(i) ?: this.normalParams[i].defaultVar!!
        val staticFrame = top.mcfpp.optimization.OptimizationPipeline.staticFrame(this)
        val incoming = if (staticFrame == null) top.mcfpp.analysis.StorageAccess.callerValue(argument) else argument
        //参数传递和子函数的参数进栈
        if (typedIR != null && (p.type === MCFPPBaseType.Int && p is MCInt ||
                p.type === MCFPPBaseType.Bool && p is ScoreBool)) {
            // IR bodies read their fixed parameter registers, as IR callers do.
            val destination = (staticFrame ?: NBTPath.stack.intIndex(0)).fieldIndex(this.normalParams[i].identifier)
            top.mcfpp.analysis.StorageAccess.encodeTo(destination, incoming)
            val score = when (p) {
                is MCInt -> "${p.name} ${p.sbObject}"
                is ScoreBool -> "${p.name} ${p.boolObject}"
                else -> error("Expected an IR score parameter")
            }
            addCommand(Command("execute store result score $score run data get")
                .build(destination.toCommandPart()).build("1"))
            continue
        }
        if (this.normalParams[i].type.hasRuntimeRepresentation) {
            val destination = (staticFrame ?: NBTPath.stack.intIndex(0)).fieldIndex(this.normalParams[i].identifier)
            if (this.normalParams[i].nullable) {
                top.mcfpp.analysis.NullableStorage.encodeOptionalTo(
                    destination,
                    incoming,
                    this.normalParams[i].type,
                    targetAlreadyEmpty = staticFrame == null,
                    localReference = staticFrame == null && actualCallBody && p.type is MCFPPReferenceType
                )
                continue
            }
            top.mcfpp.analysis.StoragePathEncoding.encodeTo(destination, incoming, localReference =
                staticFrame == null && actualCallBody && p.type is MCFPPReferenceType)
            continue
        }
        LogProcessor.error("Compiler-only argument '${this.normalParams[i].identifier}' requires an actual call binding")
    }
}

internal fun Function.storeCallerFields() {
    addComment("[Function ${this.namespaceID}] Store vars into the Stack")
    top.mcfpp.analysis.StorageAccess.flush(top.mcfpp.analysis.StorageAccess.visibleValues(currField))
}

internal fun Function.restoreCallerFields() {
    addComment("[Function ${this.namespaceID}] Take vars out of the Stack")
    top.mcfpp.analysis.StorageAccess.invalidateReads(top.mcfpp.analysis.StorageAccess.visibleValues(currField))
}

private fun Function.hasRuntimePayload(value: Var<*>): Boolean =
    top.mcfpp.analysis.StorageAccess.hasRuntimeRepresentation(value)

internal fun Function.writeFunctionReturn(v: Var<*>, returnExits: MutableList<Map<top.mcfpp.analysis.StoredData, top.mcfpp.analysis.FlowFacts>>) {
    top.mcfpp.core.lang.context.ContextBorrowing.escapeDiagnostic(v, "a function return")?.let {
        LogProcessor.error(it)
        return
    }
    if(returnType == MCFPPPrivateType.Void){
        LogProcessor.error("Function $identifier has no return value but tried to return a ${v.type}")
        return
    }
    val value = if (v.type == returnType) v else v.implicitCast(returnType)
    if (value.isError) return
    val assigned = top.mcfpp.analysis.StorageAccess.write(returnVar, value)
    if (!assigned.isError) returnExits.add(top.mcfpp.analysis.StorageAccess.flowSnapshot(
        top.mcfpp.analysis.StorageAccess.visibleValues(currFunction.scope) + returnVar))
}

internal fun enclosingBaseFunction(): Function {
        var ret = currFunction
        while(ret is InternalFunction || ret is NoStackFunction){
            ret = ret.parent[0]
        }
        return ret
    }

internal fun enclosingStackFunction(): Function {
        var ret = currFunction
        while (ret is NoStackFunction || ret is MCFunction){
            ret = ret.parent[0]
        }
        return ret
    }

internal fun Function.Companion.findFrameWithVariable(v: Var<*>): Function? {
    var ret = currFunction
    do{
        val f = ret.scope.getVar(v.identifier)
        if(f != null){
            return ret
        }
        if(ret.parent.isEmpty()) return null
        ret = ret.parent[0]
    } while (true)
}

internal fun <T> Function.withCurrentFunction(block: () -> T): T {
    val old = currFunction
    currFunction = this
    try{
        return block()
    }finally {
        currFunction = old
    }
}

internal fun Function.recordFunctionFrameExit(fallthrough: Boolean = false) {
    var owner = this
    while (owner is NoStackFunction) owner = owner.parent.first()
    owner.frameExits.add(Function.FrameExit(this, commands.size, fallthrough))
}

internal fun Function.positionalArguments(normalArgs: List<Var<*>>): LinkedHashMap<String, Var<*>> {
    val map = LinkedHashMap<String, Var<*>>()
    for (i in normalArgs.indices){
        map[normalParams[i].identifier] = normalArgs[i]
    }
    return map
}
