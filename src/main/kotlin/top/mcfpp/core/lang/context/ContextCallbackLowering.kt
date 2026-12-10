package top.mcfpp.core.lang.context

import top.mcfpp.Project
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.EffectAnalysis
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.lambda.LambdaCaptureScope
import top.mcfpp.analysis.lambda.LambdaBinding
import top.mcfpp.analysis.lambda.LambdaLowering
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.backend.EntityContextCommandOperations
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.FunctionValue
import top.mcfpp.core.lang.LambdaCaptureResult
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.Void
import top.mcfpp.core.lang.entity.EntityTargetAccess
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.FunctionScope
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.lib.NBTPath
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool

/** Compiler intrinsics: these source entry points remain available across fresh library imports. */
internal object ContextCallbackLowering {
    fun invoke(receiver: Var<*>, call: ContextCallbacks.Call, cache: ArrayList<Var<*>>): Var<*> {
        return invoke(receiver, call, cache) {
            call.operands().map { syntax ->
                StorageAccess.capture(top.mcfpp.antlr.MCFPPExprVisitor(processVarCache = cache).visitExpression(syntax))
            }
        }
    }

    internal fun invokePrepared(receiver: Var<*>, call: ContextCallbacks.Call, operands: List<Var<*>>): Var<*> =
        invoke(receiver, call, arrayListOf()) { operands }

    private fun invoke(receiver: Var<*>, call: ContextCallbacks.Call, cache: ArrayList<Var<*>>,
                       prepareOperands: () -> List<Var<*>>): Var<*> {
        val creator = Function.currFunction
        val spills = StorageAccess.spill(cache)
        var ownSession: ContextSession? = null
        return withRegistrationScope {
            try {
                val facts = (receiver as? EntityTargetAccess)?.entityFacts ?: (receiver as? ExecutionContextVar)?.context?.executorFacts
                val plan = DeclarationBinding(creator, emptyMap()).contextPlan(receiver.type, call, facts)
                val relation = plan.relation
                if (relation != null && relation.commandName !in
                    top.mcfpp.command.TargetCapabilities.forVersion(Project.config.version)?.executeRelations.orEmpty())
                    return@withRegistrationScope fail("Target '${Project.config.version}' does not support execute on ${relation.commandName}")
                if ((call.first || containsReturn(call.lambda().lambdaBody())) &&
                    top.mcfpp.command.TargetCapabilities.forVersion(Project.config.version)?.functionReturnRun != true)
                    return@withRegistrationScope fail(if (call.first) "${call.name} requires a target with function return support"
                        else "Context callback return requires a target with function return support")
                val captured = if (receiver === Void) Void else StorageAccess.capture(receiver)
                if (captured.isError) return@withRegistrationScope captured
                val parent = ContextBorrowing.currentContext ?: ContextSession().also { ownSession = it }.root()
                val entity = captured as? EntityTargetAccess
                val origin = (captured as? ExecutionContextVar)?.requireContext()
                val operands = prepareOperands()
                if (operands.any { it.isError }) return@withRegistrationScope fail("Invalid context operand")
                // Freeze/validate target operands at the call site, before entering a child frame.
                val transition = if (relation == null) ContextEntryOperations.prepare(plan.operation, entity, operands, parent) else null
                val prefix = if (relation != null) {
                    if (origin == null) return@withRegistrationScope fail("Context '${call.name}' requires a bound ExecutionContext receiver")
                    origin.executor.requireUsableIn(parent.scope)
                    if (origin.executor.provenance == parent.components.executor) Command("execute on ${relation.commandName}")
                    else Command("execute as").build(ContextRuntime.executor(origin.executor)).build("on ${relation.commandName}")
                } else requireNotNull(transition).prefix
                val scope = parent.session.openScope(parent.scope)
                val child = when (plan.operation) {
                    ContextCallbacks.Operation.RELATION -> requireNotNull(origin).onRelation(requireNotNull(relation), scope, parent)
                    else -> parent.derive(scope, requireNotNull(transition).change)
                }
                val observed = StorageAccess.visibleValues(creator.scope)
                StorageAccess.flush(observed)
                val errors = Project.errorCount
                ContextRuntime.withRegion(parent, child) { region ->
                    ContextBorrowing.withContext(child) {
                        val action = callback(creator, parent, child, call.lambda(), plan.binding)
                            ?: return@withContext invalidCallback()
                        val guard = plan.predicate?.let { ContextFirstMatch.directCondition(it, creator, child) }
                        val predicate = if (plan.predicate != null && guard == null) {
                            callback(creator, parent, child, plan.predicate.syntax, plan.predicate.binding,
                                ContextFirstMatch.predicateValue) ?: return@withContext invalidCallback()
                        } else null
                        if (Project.errorCount != errors) return@withContext invalidCallback()
                        Function.addCommands(transition?.before.orEmpty().toTypedArray())
                        Function.addCommands(region.before().toTypedArray())
                        val result = if (call.first) ContextFirstMatch.emit(creator, prefix, action.entry, predicate?.entry, guard)
                        else {
                            val invocation = if (transition?.direct == true) Commands.function(action.entry)
                                else prefix.build("run").build(Commands.function(action.entry))
                            Function.addCommands(invocation.buildMacroFunction())
                            Void
                        }
                        Function.addCommands(region.after().toTypedArray())
                        Function.addCommands(transition?.after.orEmpty().toTypedArray())
                        for (compiled in listOfNotNull(action, predicate)) {
                            StorageAccess.applyEffect(observed, EffectAnalysis.recordCall(compiled.body))
                        }
                        result
                    }
                }
            } catch (failure: DeclarationBinding.Failure) {
                fail(failure.message.orEmpty())
            } catch (failure: ContextAccessException) {
                fail(failure.message.orEmpty())
            } finally {
                ownSession?.close()
                StorageAccess.restore(spills)
            }
        }
    }

    internal data class CompiledCallback(val body: Function, val entry: Function)

    internal fun callback(creator: Function, parent: ExecutionContext, child: ExecutionContext,
                         syntax: P.InlineLambdaContext, binding: LambdaBinding.BoundLambda,
                         destination: NBTPath? = null,
                         parameterAdapter: ((LambdaBinding.Parameter) -> Var<*>)? = null,
                         result: ((Var<*>) -> Unit)? = null): CompiledCallback? {
        val errors = Project.errorCount
        val signature = binding.signature
        val returnTail = signature.result != MCFPPPrivateType.Void
        val structured = top.mcfpp.analysis.lambda.StructuredLambdaBodies.handle(syntax, creator, returnTail)
        val body = if (structured == null) LambdaLowering.sourceBody(syntax, binding, returnTail) else null
        val target = top.mcfpp.model.function.OwnedFunction(TempPool.getFunctionIdentify("context_body"), creator, body).apply {
            bodyHandle = structured
            returnType = signature.result
            actualCallBody = true
            contextGenerated = true
            declarationFile = creator.declarationFile
            declarationEnvironment = creator.declarationEnvironment
        }
        val optimization = Project.config.optimization
        val environment = if (!Project.config.debugInfo &&
            optimization.enabled(top.mcfpp.optimization.PassIds.CONTEXTS) &&
            optimization.enabled(top.mcfpp.optimization.PassIds.FRAMES)) {
            top.mcfpp.core.lang.nbt.NBTBasedData(TempPool.getVarIdentify()).apply {
                nbtPath = NBTPath.stack.intIndex(0).memberIndex(identifier)
            }
        } else null
        val captures = LambdaCaptureScope(target, creator.scope, controlledContext = true, parentEnvironment = environment)
        target.scope = captures
        val parameter = binding.parameters.single()
        target.appendNormalParam(parameter.type, parameter.name)
        val argument = parameterAdapter?.invoke(parameter) ?: ExecutionContextVar(parameter.name, child,
            parameter.type as MCFPPExecutionContextType, EntityContextCommandOperations.encoder())
        captures.putVar(parameter.name, argument, true)
        target.callbackContextArguments = listOfNotNull(argument as? ExecutionContextVar)
        target.callbackFrameType = ContextTypes.of(child)
        val namespace = GlobalScope.getOrCreateNamespace(creator.namespace)
        namespace.scope.addFunction(target, false)
        target.compileBody()
        if (Project.errorCount != errors) return null
        val ordinary = captures.captures().map { result -> when (result) {
            is LambdaCaptureResult.Captured -> result.capture
            is LambdaCaptureResult.Rejected -> {
                LogProcessor.error(result.diagnostic.message)
                return null
            }
        } }
        val callable = FunctionValue(TempPool.getVarIdentify(), signature, target)
        if (environment == null) callable.initializeEnvironment(ordinary, synchronous = true)
        else if (ordinary.isNotEmpty()) {
            Function.addCommand(Commands.dataSetValue(environment.nbtPath, top.mcfpp.nbt.tags.CompoundTag()))
            val storage = StorageAccess.ensure(StorageAccess.publishNbt(environment))
            if (!FunctionValue.writeEnvironment(storage, ordinary, synchronous = true)) return null
        }
        val entry = top.mcfpp.model.function.OwnedFunction(TempPool.getFunctionIdentify("context_entry"), creator, null).apply {
            actualCallBody = true
            returnType = MCFPPPrivateType.Void
            declarationFile = creator.declarationFile
            bodyCompiled = true
            contextGenerated = true
            // Predicate entries transfer a boolean to the invocation's workspace.
            if (destination == null && result == null) contextRegion = top.mcfpp.optimization.mir.ContextRegionInfo(
                target.namespaceID.toString(), parent.components, child.components,
                ordinary.isNotEmpty(), containsReturn(syntax.lambdaBody()))
        }
        namespace.scope.addFunction(entry, false)
        entry.runInFunction {
            val frameNeeded = ContextRuntime.needsFrame()
            if (frameNeeded) Function.addCommands(ContextRuntime.pushFrame().toTypedArray())
            val returned = LambdaLowering.invokeKnown(callable, listOf(argument), target, destination)
            result?.invoke(returned)
            if (frameNeeded) Function.addCommand(ContextRuntime.popFrame())
        }
        creator.child.add(entry)
        entry.parent.add(creator)
        return CompiledCallback(target, entry)
    }

    private fun invalidCallback() = UnknownVar("context_callback")

    private fun containsReturn(node: org.antlr.v4.runtime.tree.ParseTree): Boolean {
        if (node is P.ReturnStatementContext) return true
        if (node is P.InlineLambdaContext) return false
        return (0 until node.childCount).any { containsReturn(node.getChild(it)) }
    }

    /** Tracks only functions newly registered while the callback scope is active and seals them on exit. */
    internal inline fun <T> withRegistrationScope(action: () -> T): T {
        val state = top.mcfpp.compiler.CompilationSession.currentState
        val registered = ArrayList<Function>()
        state.callbackRegistrationScopes.addLast(registered)
        try {
            return action()
        } finally {
            state.callbackRegistrationScopes.removeLast()
            registered.forEach(::seal)
        }
    }

    /** Only newly registered completed bodies may release their lexical capabilities. */
    internal fun seal(function: Function) {
        if (function.actualCallBody && function.bodyCompiled && !function.bodyBeingCompiled) {
            function.ast = null
            function.scope = FunctionScope(function.declarationFile?.field)
            function.staticRefValue.clear()
        }
    }

    private fun fail(message: String): Var<*> {
        LogProcessor.error(message)
        return UnknownVar("context_callback")
    }
}
