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
import top.mcfpp.mni.ReferenceData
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

/**
 * 把 tryRead 的 lambda 编译成回调，并生成成功时调用它的命令。
 * 引用后端负责值和成功标志，回调入口负责参数传递以及调用产生的副作用。
 */
internal object ReferenceReadCallbacks {
    /** tryRead 的回调接收一个目标值，正常返回 void。 */
    fun signature(type: MCFPPType) = MCFPPFunctionType(listOf(type), MCFPPPrivateType.Void)

    /** 在结构化 lambda 暂不支持的场景，把原语句转为可交给普通函数编译器的正文。 */
    internal fun sourceBody(call: EntityReadCallbacks.Call, binding: LambdaBinding.BoundLambda): P.CurlBlockContext {
        fun text(node: ParserRuleContext) = node.start.inputStream.getText(Interval(node.start.startIndex, node.stop.stopIndex))
        val source = buildString {
            append("{\n")
            top.mcfpp.syntax.LambdaBodySyntax.statements(call.lambda().lambdaBody()).forEach { append(text(it)); append("\n;\n") }
            binding.tailExpression?.let { append(text(it)); append(";\n") }
            append("}")
        }
        val parser = P(CommonTokenStream(mcfppLexer(CharStreams.fromString(source, "reference tryRead callback"))))
        return parser.curlBlock().also {
            if (parser.numberOfSyntaxErrors != 0) throw DeclarationBinding.Failure("Cannot lower tryRead callback")
        }
    }

    /** 从源码绑定 lambda 的参数和捕获值，再交给 MNI 读入口。 */
    fun tryRead(receiver: Var<*>, call: EntityReadCallbacks.Call, cache: ArrayList<Var<*>>): Var<*> {
        val type = (receiver.type as? MCFPPReferenceType)?.valueType
            ?: return fail("tryRead requires ScoreRef or NBTRef<T>")
        val creator = Function.currFunction
        val preceding = ContextCallbackLowering.registeredFunctions()
        // 当前表达式之后仍可能使用这些临时值，先保存它们以免被回调调用覆盖。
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
            callable.initializeEnvironment(ordinary, synchronous = true)
            return ReferenceData.read(receiver, callable, target, isDiscardedResult(call))
        } catch (failure: DeclarationBinding.Failure) { return fail(failure.message.orEmpty())
        } catch (failure: ContextAccessException) { return fail(failure.message.orEmpty())
        } finally {
            ContextCallbackLowering.registeredFunctions().filter { it !in preceding }.forEach(ContextCallbackLowering::seal)
            StorageAccess.restore(spills)
        }
    }

    /** MNI 调用入口。函数值可以含闭包环境，也可以有已知的唯一目标。 */
    internal fun emitValue(receiver: Var<*>, callback: FunctionValue, inlineTarget: Function?, discardResult: Boolean): ScoreBool {
        val type = (receiver.type as MCFPPReferenceType).valueType
        return emit(receiver, inlineTarget, type, inlineTarget != null, discardResult) { value ->
            if (inlineTarget == null) LambdaLowering.invoke(callback, listOf(value))
            else LambdaLowering.invokeKnown(callback, listOf(value), inlineTarget)
        }
    }

    /** 类型化 IR 调用入口。回调函数和捕获值已经由前端分开提供。 */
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

    /** 判断源码是否把此次调用用作独立语句，以便省略无人读取的布尔值。 */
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

    /** 生成读取、成功判断和受守卫的回调入口。 */
    private fun emit(receiver: Var<*>, target: Function?, type: MCFPPType, canInlineRead: Boolean,
                     discardResult: Boolean = false, invoke: (Var<*>) -> Unit): ScoreBool {
        val creator = Function.currFunction
        val parameter = target?.normalParams?.first()?.identifier?.let(StorageAccess::quotedKey)
        val observed = StorageAccess.visibleValues(creator.scope)
        // 固定 storage 可在存在性检查后直接从源路径传参。需要解码的字段必须先经过读取后端。
        val needsEnumDecode = TypeCompositions.runtimeBase(type) is MCFPPEnumType
        val directStorage = if (!needsEnumDecode && EntityNbtField.from(receiver) == null)
            ReferenceValues.fixedStorageMembers(receiver)?.takeIf { it.first != "mcfpp:system" } else null
        val fixedScore = ReferenceValues.fixedScore(receiver)
        val presenceOnly = fixedScore != null && target != null && ignoresReadValue(target)
        if (directStorage != null || presenceOnly) {
            ReferenceAccess.requireReadable(receiver)
            ReferenceAccess.flushAliased(observed, ReferenceValues.descriptor(receiver))
            val sourcePath = directStorage?.let { (storage, fields) ->
                fields.fold(top.mcfpp.lib.NBTPath(top.mcfpp.lib.StorageSource(storage))) { path, field ->
                    path.memberIndex(StorageAccess.quotedKey(field))
                }
            }
            // 只检查分数存在性的回调不会访问参数，可以传占位值。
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
                // 布尔结果无人使用时，存在性条件可以直接守卫回调调用。
                Function.addCommand(Command("execute").build(condition).build("run function ${entry.namespaceID}"))
            } else {
                Function.addCommand(Command("execute store success score ${success.name} ${success.boolObject}").build(condition))
                Function.addCommand("execute if score ${success.name} ${success.boolObject} matches 1 run function ${entry.namespaceID}")
                StorageAccess.publishBoolean(success, StorageLayout.Scoreboard(success.name, success.boolObject.toString()))
            }
            creator.child.add(entry)
            entry.parent.add(creator)
            EffectAnalysis.recordEffect(Effect.ReadsRuntime)
            StorageAccess.applyEffect(observed, target?.let { EffectAnalysis.recordCall(it) } ?: Effect.Unknown)
            return success
        }
        val value = type.buildUnConcrete(TempPool.getVarIdentify()).apply { isTemp = true }
        val success = ScoreBool(TempPool.getVarIdentify()).apply { isTemp = true }
        // 固定分数的 MIR 前递识别栈帧传递方式，验证参数槽隔离后才省掉中间复制。
        val forwardFixedScore = canInlineRead && target != null && fixedScore != null
        ReferenceAccess.readForCallback(receiver, value, success, forwardFixedScore)
        val entry = Function(TempPool.getFunctionIdentify("reference_read_entry"), creator.namespace, null).apply {
            actualCallBody = true
            isDerivedImplementation = true
            returnType = MCFPPPrivateType.Void
            bodyCompiled = true
            declarationFile = creator.declarationFile
            if (forwardFixedScore) scoreReadCallback = ScoreReadCallback(target.namespaceID.toString(),
                requireNotNull(parameter), value.identifier)
            if (canInlineRead && target != null && !needsEnumDecode) ReferenceValues.fixedStorageMembers(receiver)?.let { (storage, fields) ->
                if (storage != "mcfpp:system") nbtReadCallback = NbtReadCallback(target.namespaceID.toString(),
                    requireNotNull(parameter), value.identifier,
                    MirLocation.Nbt(MirLocation.NbtTarget.Storage(StorageId.normalize(storage)),
                        NbtPath(segments = fields.map(NbtSegment::Field))))
            }
        }
        GlobalScope.getOrCreateNamespace(creator.namespace).scope.addFunction(entry, false)
        entry.runInFunction { invoke(value) }
        // 动态请求已由读取端清理。此时用户回调可以再次访问任意引用。
        Function.addCommand("execute if score ${success.name} ${success.boolObject} matches 1 run function ${entry.namespaceID}")
        creator.child.add(entry)
        entry.parent.add(creator)
        StorageAccess.applyEffect(observed, target?.let { EffectAnalysis.recordCall(it) } ?: Effect.Unknown)
        return success
    }

    /** 仅在 IR 能证明回调不读取参数或物理参数槽时，才允许省略实际取值。 */
    private fun ignoresReadValue(target: Function): Boolean {
        val ir = target.typedIR ?: return false
        val parameter = ir.parameters.firstOrNull() ?: return false
        return ir.blocks.none { block ->
            block.terminator is Terminator.ScoreBranch || block.instructions.any {
                when (it) {
                    is Instruction.Read -> it.place.root == parameter
                    is Instruction.RawCommand -> it.effect == Effect.Unknown
                    is Instruction.Call, is Instruction.ReferenceRead, is Instruction.ReferenceWrite, is top.mcfpp.analysis.NbtCopy,
                    is Instruction.ScoreValue, is top.mcfpp.analysis.ScoreUpdate,
                    is ContextRegion, is BorrowedContextCall -> true
                    else -> false
                }
            }
        }
    }

    /** 报告回调编译错误，并提供供上层继续诊断的占位结果。 */
    private fun fail(message: String): Var<*> {
        LogProcessor.error(message)
        return UnknownVar("reference_read")
    }
}
