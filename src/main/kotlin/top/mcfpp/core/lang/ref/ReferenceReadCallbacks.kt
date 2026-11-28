package top.mcfpp.core.lang.ref

import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.misc.Interval
import top.mcfpp.Project
import top.mcfpp.analysis.*
import top.mcfpp.analysis.lambda.*
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.command.Command
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.core.lang.context.ContextCallbackLowering
import top.mcfpp.core.lang.entity.EntityReadCallbacks
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.optimization.mir.ScoreReadCallback
import top.mcfpp.optimization.mir.NbtReadCallback
import top.mcfpp.optimization.mir.MirLocation
import top.mcfpp.optimization.mir.NbtPath
import top.mcfpp.optimization.mir.NbtSegment
import top.mcfpp.optimization.mir.StorageId
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool

/** Synchronous source binding; helper dispatch completes before entering user code. */
internal object ReferenceReadCallbacks {
    fun selector(selector: P.SelectorContext, trailing: P.InlineLambdaContext? = null): EntityReadCallbacks.Call? =
        EntityReadCallbacks.selector(selector, trailing)

    fun signature(type: MCFPPType) = MCFPPFunctionType(listOf(type), MCFPPPrivateType.Void)

    internal fun sourceBody(call: EntityReadCallbacks.Call, binding: LambdaBinding.BoundLambda): P.CurlBlockContext {
        fun text(node: ParserRuleContext) = node.start.inputStream.getText(Interval(node.start.startIndex, node.stop.stopIndex))
        val source = buildString {
            append("{\n")
            call.lambda().lambdaBody().statement().forEach { append(text(it)); append("\n;\n") }
            binding.tailExpression?.let { append(text(it)); append(";\n") }
            append("}")
        }
        val parser = P(CommonTokenStream(mcfppLexer(CharStreams.fromString(source, "reference tryRead callback"))))
        return parser.curlBlock().also {
            if (parser.numberOfSyntaxErrors != 0) throw DeclarationBinding.Failure("Cannot lower tryRead callback")
        }
    }

    fun tryRead(receiver: Var<*>, call: EntityReadCallbacks.Call, cache: ArrayList<Var<*>>): Var<*> {
        val type = (receiver.type as? MCFPPReferenceType)?.valueType
            ?: return fail("tryRead requires ScoreRef or NBTRef<T>")
        val creator = Function.currFunction
        val preceding = ContextCallbackLowering.registeredFunctions()
        val spills = StorageAccess.spill(cache)
        try {
            ReferenceAccess.requireReadable(receiver)
            val binding = DeclarationBinding(creator, emptyMap()).entityReadPlan(type, call)
            val structured = StructuredLambdaBodies.handle(call.lambda(), creator, returnTail = false)
            val syntax = if (structured != null) null else sourceBody(call, binding)
            val errors = Project.errorCount
            val target = Function(TempPool.getFunctionIdentify("reference_read_body"), creator.namespace, syntax).apply {
                bodyHandle = structured
                isDerivedImplementation = true
                returnType = MCFPPPrivateType.Void
                actualCallBody = true
                declarationFile = creator.declarationFile
                declarationEnvironment = creator.declarationEnvironment
            }
            val captures = LambdaCaptureScope(target, creator.scope, controlledContext = true)
            target.scope = captures
            binding.parameters.forEach { target.appendNormalParam(it.type, it.name) }
            target.buildParamVar()
            GlobalScope.getOrCreateNamespace(creator.namespace).scope.addFunction(target, false)
            target.compileBody()
            if (Project.errorCount != errors) return fail("Cannot compile tryRead callback")
            val ordinary = captures.captures().map { result -> when (result) {
                is LambdaCaptureResult.Captured -> result.capture
                is LambdaCaptureResult.Rejected -> return fail(result.diagnostic.message)
            } }
            val callable = FunctionValue(TempPool.getVarIdentify(), signature(type), target)
            callable.initializeEnvironment(ordinary)
            return emit(receiver, target, type, true, isDiscardedResult(call)) { value -> LambdaLowering.invokeKnown(callable, listOf(value), target) }
        } catch (failure: DeclarationBinding.Failure) { return fail(failure.message.orEmpty())
        } catch (failure: ContextAccessException) { return fail(failure.message.orEmpty())
        } finally {
            ContextCallbackLowering.registeredFunctions().filter { it !in preceding }.forEach(ContextCallbackLowering::seal)
            StorageAccess.restore(spills)
        }
    }

    internal fun emitOwned(receiver: Var<*>, target: Function, captures: List<Var<*>>,
                           discardResult: Boolean = false): ScoreBool = try {
        val type = (receiver.type as MCFPPReferenceType).valueType
        emit(receiver, target, type, captures.isEmpty(), discardResult) { value ->
            Function.currFunction.recordCall(target)
            target.invoke(listOf(value) + captures, null)
        }
    } catch (failure: ContextAccessException) {
        LogProcessor.error(failure.message.orEmpty())
        ScoreBool("reference_read_error").apply { isError = true }
    }

    private fun isDiscardedResult(call: EntityReadCallbacks.Call): Boolean {
        val argument = call.arguments.singleOrNull() ?: return false
        val lambdaParent = (argument as? P.InlineLambdaContext)?.parent as? P.LambdaCallExpressionContext
        if (lambdaParent != null) {
            if (lambdaParent.selector().any { it.start.tokenIndex > argument.start.tokenIndex }) return false
            val expr = lambdaParent.parent as? P.ExpressionContext ?: return false
            val stmt = expr.parent as? P.StatementExpressionContext ?: return false
            return stmt.varWithSelector() == null
        }
        var current: ParserRuleContext? = argument
        while (current != null && current !is P.SelectorContext) current = current.parent as? ParserRuleContext
        val selector = current as? P.SelectorContext ?: return false
        val chain = selector.parent as? P.VarWithSelectorContext ?: return false
        if (chain.selector().lastOrNull() !== selector) return false
        var node: ParserRuleContext? = chain
        while (node != null) {
            val parent = node.parent as? ParserRuleContext ?: return false
            if (parent is P.StatementExpressionContext) return parent.varWithSelector() == null
            if (parent.childCount != 1) return false
            node = parent
        }
        return false
    }

    private fun emit(receiver: Var<*>, target: Function, type: MCFPPType, canInlineRead: Boolean,
                     discardResult: Boolean = false, invoke: (Var<*>) -> Unit): ScoreBool {
        val creator = Function.currFunction
        val parameter = StorageAccess.quotedKey(target.normalParams.first().identifier)
        val observed = StorageAccess.visibleValues(creator.scope)
        val directStorage = if (type !is MCFPPEnumType && !top.mcfpp.core.lang.entity.DisplayProperties.recognizes(receiver))
            ReferenceValues.fixedStorageMembers(receiver)?.takeIf { it.first != "mcfpp:system" } else null
        val fixedScore = ReferenceValues.fixedScore(receiver)
        val presenceOnly = fixedScore != null && ignoresReadValue(target)
        if (directStorage != null || presenceOnly) {
            ReferenceAccess.requireReadable(receiver)
            ReferenceAccess.flushAliased(observed, ReferenceValues.descriptor(receiver))
            val sourcePath = directStorage?.let { (storage, fields) ->
                fields.fold(top.mcfpp.lib.NBTPath(top.mcfpp.lib.StorageSource(storage))) { path, field ->
                    path.memberIndex(StorageAccess.quotedKey(field))
                }
            }
            val value = if (sourcePath == null) {
                StorageAccess.literal(MCFPPBaseType.Int, CompilerValue.Integral(0))
            } else type.buildUnConcrete(TempPool.getVarIdentify()).apply {
                isTemp = true
                nbtPath = sourcePath.clone()
                StorageAccess.publishNbt(this)
            }
            val entry = Function(TempPool.getFunctionIdentify("reference_read_entry"), creator.namespace, null).apply {
                actualCallBody = true
                isDerivedImplementation = true
                returnType = MCFPPPrivateType.Void
                bodyCompiled = true
                declarationFile = creator.declarationFile
            }
            GlobalScope.getOrCreateNamespace(creator.namespace).scope.addFunction(entry, false)
            entry.runInFunction { invoke(value) }
            val condition = if (sourcePath != null) Command("if data").build(sourcePath.toCommandPart())
                else requireNotNull(fixedScore).let {
                    Command("if score ${it.player} ${it.objective} matches ${Int.MIN_VALUE}..${Int.MAX_VALUE}")
                }
            val success = ScoreBool(TempPool.getVarIdentify()).apply { isTemp = true }
            if (discardResult) {
                Function.addCommand(Command("execute").build(condition).build("run function ${entry.namespaceID}"))
            } else {
                Function.addCommand(Command("execute store success score ${success.name} ${success.boolObject}").build(condition))
                Function.addCommand("execute if score ${success.name} ${success.boolObject} matches 1 run function ${entry.namespaceID}")
                StorageAccess.publishBoolean(success, StorageLayout.Scoreboard(success.name, success.boolObject.toString()))
            }
            creator.child.add(entry)
            entry.parent.add(creator)
            EffectAnalysis.recordEffect(Effect.ReadsRuntime)
            StorageAccess.applyEffect(observed, EffectAnalysis.recordCall(target))
            return success
        }
        val value = type.buildUnConcrete(TempPool.getVarIdentify()).apply { isTemp = true }
        val success = ScoreBool(TempPool.getVarIdentify()).apply { isTemp = true }
        ReferenceAccess.readInto(receiver, value, success)
        val entry = Function(TempPool.getFunctionIdentify("reference_read_entry"), creator.namespace, null).apply {
            actualCallBody = true
            isDerivedImplementation = true
            returnType = MCFPPPrivateType.Void
            bodyCompiled = true
            declarationFile = creator.declarationFile
            if (canInlineRead && fixedScore != null) scoreReadCallback = ScoreReadCallback(target.namespaceID.toString(),
                parameter, value.identifier)
            if (canInlineRead && type !is MCFPPEnumType) ReferenceValues.fixedStorageMembers(receiver)?.let { (storage, fields) ->
                if (storage != "mcfpp:system") nbtReadCallback = NbtReadCallback(target.namespaceID.toString(),
                    parameter, value.identifier,
                    MirLocation.Nbt(MirLocation.NbtTarget.Storage(StorageId.normalize(storage)),
                        NbtPath(segments = fields.map(NbtSegment::Field))))
            }
        }
        GlobalScope.getOrCreateNamespace(creator.namespace).scope.addFunction(entry, false)
        entry.runInFunction { invoke(value) }
        Function.addCommand("execute if score ${success.name} ${success.boolObject} matches 1 run function ${entry.namespaceID}")
        creator.child.add(entry)
        entry.parent.add(creator)
        StorageAccess.applyEffect(observed, EffectAnalysis.recordCall(target))
        return success
    }

    /** Only a typed callback that cannot inspect a physical caller slot may receive a dummy value. */
    private fun ignoresReadValue(target: Function): Boolean {
        val ir = target.typedIR ?: return false
        val parameter = ir.parameters.firstOrNull() ?: return false
        return ir.blocks.none { block ->
            block.terminator is Terminator.ScoreBranch || block.instructions.any {
                when (it) {
                    is Instruction.Read -> it.place.root == parameter
                    is Instruction.RawCommand -> it.effect == Effect.Unknown
                    is Instruction.Call, is Instruction.ReferenceRead, is Instruction.ReferenceWrite,
                    is ContextRegion, is BorrowedContextCall -> true
                    else -> false
                }
            }
        }
    }

    private fun fail(message: String): Var<*> {
        LogProcessor.error(message)
        return UnknownVar("reference_read").apply { isError = true }
    }
}
