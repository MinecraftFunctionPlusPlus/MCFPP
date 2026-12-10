package top.mcfpp.analysis

import top.mcfpp.analysis.DeclarationBinding.Bound
import top.mcfpp.analysis.DeclarationBinding.Failure
import top.mcfpp.analysis.lambda.LambdaCollections
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.Void
import top.mcfpp.core.lang.context.ContextCallbackLowering
import top.mcfpp.core.lang.context.ContextCallbacks
import top.mcfpp.core.lang.entity.EntityReadCallbacks
import top.mcfpp.core.lang.pool.PoolCallbacks
import top.mcfpp.core.lang.ref.ReferenceReadCallbacks
import top.mcfpp.mni.expand.MacroCallPipeline
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPFunctionType
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.type.MCFPPType
import top.mcfpp.util.LogProcessor

/** Canonical recognition, binding, and invocation order for inline selector callbacks. */
internal object InlineCallbackDispatch {
    sealed interface MemberCallback {
        data class Pool(val call: PoolCallbacks.Call) : MemberCallback
        data class EntityRead(val call: EntityReadCallbacks.Call) : MemberCallback
        data class Context(val call: ContextCallbacks.Call) : MemberCallback
        data class Collection(val call: LambdaCollections.Call) : MemberCallback
    }

    sealed interface GlobalCallback {
        data class Context(val call: ContextCallbacks.Call) : GlobalCallback
        data class Collection(val call: LambdaCollections.Call) : GlobalCallback
    }

    fun recognizeMember(
        receiver: MCFPPType,
        selector: Parser.SelectorContext,
        trailing: Parser.InlineLambdaContext? = null,
        expectedResult: MCFPPType? = null,
    ): MemberCallback? {
        PoolCallbacks.selector(receiver, selector, trailing)?.let { return MemberCallback.Pool(it) }
        EntityReadCallbacks.selector(receiver, selector, trailing)?.let { return MemberCallback.EntityRead(it) }
        ContextCallbacks.selector(selector, trailing, receiver)?.let { return MemberCallback.Context(it) }
        val collection = LambdaCollections.selector(selector, trailing)?.copy(expectedResult = expectedResult)
        if (collection != null) {
            if (LambdaCollections.supports(receiver, collection.name)) return MemberCallback.Collection(collection)
            if (trailing != null) throw Failure("Collection '${collection.name}' requires a list receiver")
        }
        return null
    }

    fun bindMember(
        binding: DeclarationBinding,
        receiver: Bound,
        selector: Parser.SelectorContext,
        trailing: Parser.InlineLambdaContext? = null,
        expectedResult: MCFPPType? = null,
        hasRemainingSelectors: Boolean = false,
    ): Bound? = when (val callback = recognizeMember(receiver.type, selector, trailing, expectedResult)) {
        is MemberCallback.Pool -> {
            val lambda = binding.poolCallback(receiver.type, callback.call)
            Bound(PoolCallbacks.result(callback.call, lambda), dependencies = receiver.dependencies)
        }
        is MemberCallback.EntityRead -> {
            binding.entityReadPlan(receiver.type, callback.call)
            Bound(MCFPPBaseType.Bool, dependencies = receiver.dependencies)
        }
        is MemberCallback.Context -> {
            val plan = binding.contextPlan(receiver.type, callback.call, receiver.entityFacts)
            if (hasRemainingSelectors && plan.result == MCFPPPrivateType.Void)
                throw Failure("Context '${callback.call.name}' returns void; its callback result cannot be selected")
            Bound(plan.result, dependencies = receiver.dependencies)
        }
        is MemberCallback.Collection -> Bound(binding.collectionPlan(receiver.type, callback.call).result)
        null -> null
    }

    fun lambdaTarget(
        binding: DeclarationBinding,
        receiver: MCFPPType,
        selector: Parser.SelectorContext,
        trailing: Parser.InlineLambdaContext,
    ): MCFPPFunctionType? = when (val callback = recognizeMember(receiver, selector, trailing)) {
        is MemberCallback.Pool -> binding.poolCallback(receiver, callback.call).signature
        is MemberCallback.EntityRead -> callback.call.signature
        is MemberCallback.Context -> ContextCallbacks.target(receiver, callback.call)
        is MemberCallback.Collection, null -> null
    }

    fun invokeMember(
        receiver: Var<*>,
        selector: Parser.SelectorContext,
        trailing: Parser.InlineLambdaContext? = null,
        expectedResult: MCFPPType? = null,
        allowMacro: Boolean = true,
        discardResult: Boolean,
        hasRemainingSelectors: Boolean = false,
        cache: ArrayList<Var<*>>,
        selectReference: (Var<*>) -> Var<*>,
    ): Var<*>? {
        if (allowMacro) {
            MacroCallPipeline.visitMemberCall(selector, receiver, cache, trailing = trailing, expectedResult = expectedResult)
                ?.let { return it }
        }
        return when (val callback = recognizeMemberWithoutThrow(receiver.type, selector, trailing, expectedResult)) {
            is MemberCallback.Pool -> PoolCallbacks.invoke(receiver, callback.call, cache, discardResult)
            is MemberCallback.EntityRead -> ReferenceReadCallbacks.tryRead(selectReference(receiver), callback.call, cache)
            is MemberCallback.Context -> {
                if (hasRemainingSelectors) {
                    LogProcessor.error("Context '${callback.call.name}' returns void; its callback result cannot be selected")
                    UnknownVar("context_result")
                } else ContextCallbackLowering.invoke(receiver, callback.call, cache)
            }
            is MemberCallback.Collection -> LambdaCollections.invoke(receiver, callback.call, cache)
            null -> null
        }
    }

    fun recognizeGlobal(
        call: Parser.FunctionCallContext?,
        trailing: Parser.InlineLambdaContext? = null,
        target: Parser.VarWithSuffixContext? = null,
    ): GlobalCallback? {
        LambdaCollections.global(call, trailing, target)?.let { return GlobalCallback.Collection(it) }
        ContextCallbacks.global(call, trailing, target)?.let { return GlobalCallback.Context(it) }
        return null
    }

    fun bindGlobal(
        binding: DeclarationBinding,
        call: Parser.FunctionCallContext?,
        trailing: Parser.InlineLambdaContext? = null,
        target: Parser.VarWithSuffixContext? = null,
    ): Pair<GlobalCallback, Bound>? {
        val callback = recognizeGlobal(call, trailing, target) ?: return null
        val bound = when (callback) {
            is GlobalCallback.Collection -> Bound(binding.collectionPlan(MCFPPPrivateType.Void, callback.call).result)
            is GlobalCallback.Context -> Bound(binding.contextPlan(MCFPPPrivateType.Void, callback.call).result)
        }
        return callback to bound
    }

    fun invokeGlobal(
        call: Parser.FunctionCallContext?,
        trailing: Parser.InlineLambdaContext? = null,
        target: Parser.VarWithSuffixContext? = null,
        cache: ArrayList<Var<*>>,
    ): Var<*>? = when (val callback = recognizeGlobal(call, trailing, target)) {
        is GlobalCallback.Collection -> LambdaCollections.invoke(null, callback.call, cache)
        is GlobalCallback.Context -> ContextCallbackLowering.invoke(Void, callback.call, cache)
        null -> null
    }

    private fun recognizeMemberWithoutThrow(
        receiver: MCFPPType,
        selector: Parser.SelectorContext,
        trailing: Parser.InlineLambdaContext?,
        expectedResult: MCFPPType?,
    ): MemberCallback? {
        PoolCallbacks.selector(receiver, selector, trailing)?.let { return MemberCallback.Pool(it) }
        EntityReadCallbacks.selector(receiver, selector, trailing)?.let { return MemberCallback.EntityRead(it) }
        ContextCallbacks.selector(selector, trailing, receiver)?.let { return MemberCallback.Context(it) }
        val collection = LambdaCollections.selector(selector, trailing)?.copy(expectedResult = expectedResult)
        return if (collection != null && LambdaCollections.supports(receiver, collection.name))
            MemberCallback.Collection(collection) else null
    }
}
