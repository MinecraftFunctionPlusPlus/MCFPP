package top.mcfpp.core.lang.pool

import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.EffectAnalysis
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.TemplateLiteralSupport
import top.mcfpp.analysis.lambda.LambdaBinding
import top.mcfpp.analysis.poolCallback
import top.mcfpp.antlr.MCFPPExprVisitor
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.Void
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.core.lang.context.ContextBorrowPayload
import top.mcfpp.core.lang.context.ContextBorrowing
import top.mcfpp.core.lang.context.ContextCallbackLowering
import top.mcfpp.core.lang.context.ContextRuntime
import top.mcfpp.core.lang.context.ContextSession
import top.mcfpp.core.lang.context.ExecutionContext
import top.mcfpp.core.lang.entity.EntityMembers
import top.mcfpp.lib.EntityFacts
import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.library.syntax.lookupName
import top.mcfpp.mni.EntityPoolData
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPEntityRefType
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.type.MCFPPType
import top.mcfpp.util.LogProcessor

internal object PoolCallbacks {
    enum class Operation(val sourceName: String, val entryReceiver: Boolean, val documentation: String) {
        EACH("forEach", false, "Visits the active entries in this pool."),
        ENTRY("withEntry", false, "Visits the entry identified by a live handle."),
        TARGET("withTarget", true, "Runs the callback as the target if available."),
        QUERY("queryTarget", true, "Returns the callback result if the target is available."),
        REMOVE("remove", true, "Cancels this entry.");

        val owner get() = PoolTypes.namespace + if (entryReceiver) ":PoolEntry" else ":EntityPool"
        val resultType get() = when (this) {
            REMOVE -> "void"
            QUERY -> "${PoolTypes.namespace}:PoolQuery<R>"
            else -> "bool"
        }
        val parameters get() = buildList {
            if (this@Operation == ENTRY) add("handle" to "${PoolTypes.namespace}:PoolHandle")
            if (this@Operation != REMOVE) {
                val input = if (entryReceiver) "EntityRef<T>" else "${PoolTypes.namespace}:PoolEntry<T, S>"
                add("callback" to "($input) -> ${if (this@Operation == QUERY) "R" else "void"}")
            }
        }
    }

    private val operations = Operation.entries.associateBy { it.sourceName }

    class Call(val operation: Operation, val syntax: P.InlineLambdaContext?, val handle: P.ExpressionContext?,
               private val argumentError: String?) {
        fun lambda(): P.InlineLambdaContext {
            validateArguments()
            return syntax ?: throw DeclarationBinding.Failure("${operation.sourceName} expects a synchronous inline callback")
        }

        fun validateArguments() {
            argumentError?.let { throw DeclarationBinding.Failure(it) }
        }
    }

    fun selector(receiver: MCFPPType, selector: P.SelectorContext, tail: P.InlineLambdaContext? = null): Call? {
        val call = selector.`var`()?.functionCall()
        if (call == null && selector.arguments() == null && selector.inlineLambda() == null && tail == null) return null
        val name = call?.namespaceID()?.lookupName ?: selector.`var`()?.varWithSuffix()?.Identifier()?.canonicalName ?: return null
        val op = operations[name]?.takeIf {
            if (it.entryReceiver) PoolTypes.entry(receiver) != null else PoolTypes.pool(receiver) != null
        } ?: return null
        val arguments = call?.arguments() ?: selector.arguments()
        val args = arguments?.normalArgs()
        val named = args?.callArgumentList()?.callArgument()
        val operands = named?.mapNotNull { it.inlineLambda() ?: it.expression() }
            ?: args?.expressionList()?.expression().orEmpty()
        val all: List<ParserRuleContext> = operands + listOfNotNull(tail ?: selector.inlineLambda())
        val syntax = all.lastOrNull()?.let(TemplateLiteralSupport::unwrapInlineLambda)
        val handle = (all.firstOrNull() as? P.ExpressionContext)?.takeIf { op == Operation.ENTRY && all.size == 2 }
        val parameters = op.parameters
        val error = when {
            arguments?.readOnlyArgs() != null -> "$name does not accept read-only arguments"
            all.size != parameters.size -> "$name expects ${parameters.size} arguments, found ${all.size}"
            named.orEmpty().withIndex().any { (i, arg) ->
                arg.ASSIGNMENT() != null && arg.Identifier()?.canonicalName != parameters.getOrNull(i)?.first
            } -> "$name expects arguments in this order: ${parameters.joinToString { it.first }}"
            else -> null
        }
        return Call(op, syntax, handle, error)
    }

    fun parameter(receiver: MCFPPType, call: Call): MCFPPType = when (call.operation) {
        Operation.EACH, Operation.ENTRY -> PoolTypes.generic("PoolEntry", requireNotNull(PoolTypes.pool(receiver)))
        Operation.TARGET, Operation.QUERY -> MCFPPEntityRefType(requireNotNull(PoolTypes.entry(receiver)).first())
        Operation.REMOVE -> MCFPPPrivateType.Void
    }

    fun result(call: Call, binding: LambdaBinding.BoundLambda?): MCFPPType = when (call.operation) {
        Operation.QUERY -> {
            val type = requireNotNull(binding).resultType
            if (type == MCFPPPrivateType.Void || !type.hasRuntimeRepresentation)
                throw DeclarationBinding.Failure("queryTarget must return one storable value")
            PoolTypes.generic("PoolQuery", listOf(type))
        }
        Operation.REMOVE -> MCFPPPrivateType.Void.also { call.validateArguments() }
        else -> MCFPPBaseType.Bool
    }

    fun invoke(receiver: Var<*>, call: Call, cache: ArrayList<Var<*>>, discardResult: Boolean): Var<*> {
        val creator = Function.currFunction
        val spills = StorageAccess.spill(cache)
        var session: ContextSession? = null
        try {
            EntityPoolData.requireTarget()
            val entry = ContextBorrowing.payload(receiver) as? ContextBorrowPayload.PoolEntry
            if (call.operation == Operation.REMOVE) {
                call.validateArguments()
                val slot = entry?.slot ?: throw ContextAccessException("Pool entry requires an active callback")
                slot.inSlot { PoolRuntime(slot.layout).removeCurrent() }
                return Void
            }
            val binding = DeclarationBinding(creator, emptyMap()).poolCallback(receiver.type, call)
            val handle = call.handle?.let {
                StorageAccess.capture(MCFPPExprVisitor(processVarCache = cache).visitExpression(it, PoolTypes.handleType()))
            }
            val target = call.operation in setOf(Operation.TARGET, Operation.QUERY)
            val layout = if (target) entry?.slot?.layout ?: throw ContextAccessException("Pool entry requires an active callback")
                else PoolTypes.descriptor(receiver)
            val parent = ContextBorrowing.currentContext ?: ContextSession().also { session = it }.root()
            val facts = if (target) EntityMembers.facts(layout.targetRef, null) ?: EntityFacts.SINGLE else EntityFacts.SINGLE
            val child = parent.withEntityContext(parent.session.openScope(parent.scope), facts)
            val origin = if (!target || entry!!.slot.direct) Command("execute on origin") else
                Command("execute as").build(ContextRuntime.executor(entry.slot.context.executor)).build("on origin")
            val query = if (call.operation == Operation.QUERY) temporary(result(call, binding)) else null
            if (query != null) Function.addCommand(Commands.dataSetValue(query.nbtPath, CompoundTag()))
            val observed = StorageAccess.visibleValues(creator.scope)
            StorageAccess.flush(observed)
            return ContextRuntime.withRegion(parent, child) { region ->
                ContextBorrowing.withContext(child) {
                    val action = ContextCallbackLowering.callback(creator, parent, child, call.lambda(), binding,
                        parameterAdapter = { parameter -> adapter(target, parameter, child, layout) },
                        result = query?.let { output ->
                            { value -> StorageAccess.encodeTo(output.nbtPath.memberIndex("value"), value) }
                        }) ?: return@withContext UnknownVar("pool_callback")
                    Function.addCommands(region.before().toTypedArray())
                    val command = Command("function ${action.entry.namespaceID}")
                    val result = when (call.operation) {
                        Operation.EACH -> PoolRuntime(layout).each(action.entry, discardResult)
                        Operation.ENTRY -> PoolRuntime(layout).lookup(requireNotNull(handle), discardResult) {
                            Function.addCommand(command)
                            Function.currFunction.recordCall(action.entry)
                        }
                        Operation.TARGET -> {
                            val run = if (discardResult) command else helper("pool_target_action") {
                                Function.addCommand(command)
                                Function.currFunction.recordCall(action.entry)
                                emit("return 1")
                            }
                            if (discardResult) Function.currFunction.recordCall(action.entry)
                            success(origin.build("run").build(run), discardResult)
                        }
                        Operation.QUERY -> {
                            Function.addCommands(origin.build("run").build(command).buildMacroFunction())
                            StorageAccess.publishNbt(requireNotNull(query))
                        }
                        Operation.REMOVE -> error("Handled before callback lowering")
                    }
                    Function.addCommands(region.after().toTypedArray())
                    StorageAccess.applyEffect(observed, EffectAnalysis.recordCall(action.body))
                    ContextCallbackLowering.seal(action.body)
                    result
                }
            }
        } catch (failure: DeclarationBinding.Failure) {
            return fail(failure.message.orEmpty())
        } catch (failure: ContextAccessException) {
            return fail(failure.message.orEmpty())
        } finally {
            session?.close()
            StorageAccess.restore(spills)
        }
    }

    private fun adapter(target: Boolean, parameter: LambdaBinding.Parameter, child: ExecutionContext, layout: PoolLayout): Var<*> =
        if (target) PoolTargetValue(parameter.name, parameter.type as MCFPPEntityRefType, child)
        else PoolEntryValue(parameter.name, parameter.type, PoolSlot(layout, child))

    private fun fail(message: String): Var<*> {
        LogProcessor.error(message)
        return UnknownVar("pool_callback")
    }
}
