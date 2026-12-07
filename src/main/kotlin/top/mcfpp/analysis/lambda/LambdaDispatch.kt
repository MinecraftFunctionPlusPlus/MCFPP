package top.mcfpp.analysis.lambda

import top.mcfpp.Project
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.TargetCapabilities
import top.mcfpp.core.lang.FunctionValue
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NoStackFunction
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.optimization.PassIds
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPFunctionType
import top.mcfpp.type.MCFPPNBTType
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool
import java.security.MessageDigest
import java.util.HexFormat

/** Dynamic calls are constrained to the adapters emitted for their finite set of targets. */
internal object LambdaDispatch {
    private val sharedArgumentTypes = setOf(MCFPPBaseType.Int, MCFPPBaseType.Bool, MCFPPBaseType.Float, MCFPPBaseType.String)

    fun invoke(value: FunctionValue, arguments: List<Var<*>>, targets: List<Function>): Var<*> {
        val signature = value.type as MCFPPFunctionType
        val caller = Function.currFunction
        val namespace = GlobalScope.getOrCreateNamespace(caller.namespace).scope
        val sharedName = sharedName(signature, arguments, targets)
        val matches = sharedName?.let(namespace::getFunctionCandidates).orEmpty()
        val existing = matches.singleOrNull()?.takeIf { it.isDerivedImplementation && it.bodyCompiled }
        if (existing != null) return call(caller, existing, value, arguments)
        val dispatcher = if (sharedName != null && matches.isEmpty()) Function(sharedName, caller.namespace, null)
            else top.mcfpp.model.function.OwnedFunction(TempPool.getFunctionIdentify("lambda_dispatch"), caller, null)
        dispatcher.isDerivedImplementation = true
        dispatcher.returnType = signature.result
        signature.parameters.forEachIndexed { index, type -> dispatcher.appendNormalParam(type, "argument_$index") }
        val payloadName = TempPool.getVarIdentify()
        dispatcher.appendNormalParam(MCFPPNBTType.NBT, payloadName)
        namespace.addFunction(dispatcher, false)
        val errors = Project.errorCount
        dispatcher.runInFunction {
            dispatcher.buildParamVar()
            dispatcher.bindIncomingParameters()
            if (signature.result != MCFPPPrivateType.Void) {
                dispatcher.returnVar.nbtPath = NBTPath.stack.intIndex(0).memberIndex("return")
                StorageAccess.declareReturnSlot(dispatcher.returnVar)
            }
            val parameters = signature.parameters.indices.map { dispatcher.scope.getVar("argument_$it")!! }
            for (index in parameters.indices) StorageAccess.copyRuntimeEvidence(
                StorageAccess.ensure(arguments[index]), StorageAccess.ensure(parameters[index]), includeRoot = false)
            val payload = dispatcher.scope.getVar(payloadName)!!
            StorageAccess.copyRuntimeEvidence(StorageAccess.ensure(value), StorageAccess.ensure(payload), includeRoot = false)
            val callable = StorageAccess.adapter(signature, "callable", StorageAccess.ensure(payload)) as FunctionValue
            val payloadPath = StorageAccess.ensure(payload).path
            val targetPath = payloadPath.memberIndex("target")
            val family = macroFamily(targets)
            val macro = family?.let {
                NoStackFunction("${family}_invoke", dispatcher).apply {
                    this.namespace = dispatcher.namespace
                    isDerivedImplementation = true
                    namespace.addFunction(this, false)
                    dispatcher.recordCall(this)
                }
            }
            val macroTargets = linkedSetOf<String>()
            for (target in targets) {
                val entryName = family?.let { "${it}_${FunctionValue.entryKey(target.namespaceID.toString())}" }
                    ?: TempPool.getFunctionIdentify("lambda_target")
                val branch = NoStackFunction(entryName, dispatcher)
                branch.namespace = dispatcher.namespace
                branch.isDerivedImplementation = true
                namespace.addFunction(branch, false)
                dispatcher.child.add(branch)
                branch.runInFunction {
                    val returned = LambdaLowering.invokeKnown(callable, parameters, target)
                    if (!returned.isError && signature.result != MCFPPPrivateType.Void) dispatcher.assignReturnVar(returned)
                    Function.addCommand("return 1")
                }
                branch.bodyCompiled = true
                if (macro != null) {
                    macro.recordCall(branch)
                    macroTargets += branch.namespaceID.toString()
                    continue
                }
                val probe = NBTPath.stack.intIndex(0).memberIndex(TempPool.getVarIdentify())
                val different = MCInt()
                Function.addCommand(Commands.dataSetFrom(probe, targetPath))
                Function.addCommand(Command("execute store success score ${different.name} ${different.sbObject} run")
                    .build(Commands.dataSetValue(probe, StringTag(target.namespaceID.toString()))))
                Function.addCommand("execute if score ${different.name} ${different.sbObject} matches 0 run return run function ${branch.namespaceID}")
            }
            if (macro == null) Function.addCommand("return fail")
            else {
                val prefix = macro.namespaceID.toString().removeSuffix("invoke")
                val invoke = top.mcfpp.optimization.mir.MirInstruction.Call(
                    "${prefix}\$(entryKey)", returning = true, macroTargets = macroTargets)
                macro.commands.add(Command(invoke))
                macro.bodyCompiled = true
                Function.addCommand(Command("return run function ${macro.namespaceID} with").build(payloadPath.toCommandPart()))
            }
            if (signature.result != MCFPPPrivateType.Void &&
                !dispatcher.finishRuntimeReturns())
                LogProcessor.error("Finite callable dispatch has no initialized return on every target")
            dispatcher.hasReturnStatement = true
            dispatcher.bodyCompiled = true
        }
        if (Project.errorCount != errors) return UnknownVar("dispatch")
        return call(caller, dispatcher, value, arguments)
    }

    private fun call(caller: Function, dispatcher: Function, value: FunctionValue, arguments: List<Var<*>>): Var<*> {
        caller.recordCall(dispatcher)
        // Arguments and callable were already evaluated/captured once by the call boundary.
        return dispatcher.invoke(arguments + value.toNBTVar(), null)
    }

    private fun sharedName(signature: MCFPPFunctionType, arguments: List<Var<*>>, targets: List<Function>): String? {
        if (signature.parameters.any { it !in sharedArgumentTypes } ||
            signature.result !in sharedArgumentTypes && signature.result != MCFPPPrivateType.Void ||
            arguments.map { it.type } != signature.parameters ||
            targets.any { it.normalParams.size != signature.parameters.size || it.contextParams.isNotEmpty() }) return null
        val key = (listOf(signature.typeName) + targets.map { it.namespaceID.toString() }).joinToString("\u0000")
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        return "__mcfpp_lambda_dispatch_" + HexFormat.of().formatHex(hash, 0, 12)
    }

    private fun macroFamily(targets: List<Function>): String? {
        val capability = TargetCapabilities.forVersion(Project.config.version)
        if (capability?.functionMacros != true || !capability.functionReturnRun || Project.config.debugInfo ||
            !Project.config.optimization.enabled(PassIds.COMMANDS)) return null
        val keys = targets.mapTo(hashSetOf()) { FunctionValue.entryKey(it.namespaceID.toString()) }
        return if (keys.size == targets.size) TempPool.getFunctionIdentify("lambda_entries") else null
    }
}
