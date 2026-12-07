package top.mcfpp.core.lang.context

import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.misc.Interval
import top.mcfpp.Project
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.EffectAnalysis
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.lambda.LambdaCaptureScope
import top.mcfpp.analysis.lambda.LambdaBinding
import top.mcfpp.analysis.lambda.LambdaLowering
import top.mcfpp.antlr.mcfppLexer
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
        val preceding = registeredFunctions()
        val spills = StorageAccess.spill(cache)
        var ownSession: ContextSession? = null
        try {
            val facts = (receiver as? EntityTargetAccess)?.entityFacts ?: (receiver as? ExecutionContextVar)?.context?.executorFacts
            val plan = DeclarationBinding(creator, emptyMap()).contextPlan(receiver.type, call, facts)
            val relation = plan.relation
            if (relation != null && relation.commandName !in
                top.mcfpp.command.TargetCapabilities.forVersion(Project.config.version)?.executeRelations.orEmpty())
                return fail("Target '${Project.config.version}' does not support execute on ${relation.commandName}")
            if ((call.first || containsReturn(call.lambda().lambdaBody())) &&
                top.mcfpp.command.TargetCapabilities.forVersion(Project.config.version)?.functionReturnRun != true)
                return fail(if (call.first) "${call.name} requires a target with function return support"
                    else "Context callback return requires a target with function return support")
            val captured = if (receiver === Void) Void else StorageAccess.capture(receiver)
            if (captured.isError) return captured
            val parent = ContextBorrowing.currentContext ?: ContextSession().also { ownSession = it }.root()
            val entity = captured as? EntityTargetAccess
            val origin = (captured as? ExecutionContextVar)?.requireContext()
            val operands = prepareOperands()
            if (operands.any { it.isError }) return fail("Invalid context operand")
            // Freeze/validate target operands at the call site, before entering a child frame.
            val transition = if (relation == null) ContextEntryOperations.prepare(plan.operation, entity, operands, parent) else null
            val prefix = if (relation != null) {
                if (origin == null) return fail("Context '${call.name}' requires a bound ExecutionContext receiver")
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
            return ContextRuntime.withRegion(parent, child) { region ->
                ContextBorrowing.withContext(child) {
                    val action = callback(creator, parent, child, call.lambda(), plan.binding)
                        ?: return@withContext invalidCallback()
                    val guard = plan.predicate?.let { ContextFirstMatch.directCondition(it, child) }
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
            return fail(failure.message.orEmpty())
        } catch (failure: ContextAccessException) {
            return fail(failure.message.orEmpty())
        } finally {
            registeredFunctions().filter { it !in preceding }.forEach(::seal)
            ownSession?.close()
            StorageAccess.restore(spills)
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
        val body = if (structured == null) body(syntax, binding, returnTail) else null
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

    private fun body(syntax: P.InlineLambdaContext, binding: LambdaBinding.BoundLambda, returnTail: Boolean): P.CurlBlockContext {
        fun text(node: ParserRuleContext) = node.start.inputStream.getText(Interval(node.start.startIndex, node.stop.stopIndex))
        val source = buildString {
            append("{\n")
            top.mcfpp.syntax.LambdaBodySyntax.statements(syntax.lambdaBody()).forEach { append(text(it)); append("\n;\n") }
            binding.tailExpression?.let {
                if (returnTail) append("return ")
                append(text(it)); append(";\n")
            }
            append("}")
        }
        val parser = P(CommonTokenStream(mcfppLexer(CharStreams.fromString(source, "controlled context callback"))))
        val body = parser.curlBlock()
        if (parser.numberOfSyntaxErrors != 0) throw DeclarationBinding.Failure("Cannot lower context callback body")
        return body
    }

    /** Temporary expression wrappers do not publish their child edges, so inspect registrations. */
    internal fun registeredFunctions(): Set<Function> {
        val functions = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Function, Boolean>())
        val compounds = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<top.mcfpp.model.compound.CompoundData, Boolean>())
        fun function(value: Function) {
            if (!functions.add(value)) return
            value.compiledFunctions.values.forEach(::function)
        }
        fun compound(value: top.mcfpp.model.compound.CompoundData) {
            if (!compounds.add(value)) return
            value.scope.forEachFunction(::function)
            if (value is top.mcfpp.model.compound.DataTemplate) {
                value.constructors.forEach(::function)
                value.companionObject?.let(::compound)
            }
            if (value is top.mcfpp.model.compound.GenericDataTemplate)
                value.compiledTemplates.values.forEach(::compound)
        }
        (GlobalScope.localNamespaces.values + GlobalScope.libNamespaces.values + GlobalScope.stdNamespaces.values).forEach { namespace ->
            namespace.scope.forEachFunction(::function)
            namespace.scope.template.values.forEach(::compound)
            namespace.scope.genericTemplate.values.forEach(::compound)
            namespace.scope.objects.forEach(::compound)
        }
        return functions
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
