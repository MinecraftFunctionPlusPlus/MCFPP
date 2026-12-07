package top.mcfpp.mni.expand

import top.mcfpp.mni.api.*

/**
 * Inserts one already-bound inline callback at its call position.
 *
 * Every insertion allocates fresh parameter/local symbols, control regions, captured addresses and
 * a fresh return region, so the same callback can be inserted repeatedly without sharing any local.
 * Genuinely free captures are not copied: they keep the caller's runtime symbol identity, so writes
 * through the callback remain visible in the caller. Nested inline callback descriptors are cloned
 * with the same symbol remapping while their own bodies stay ready for a later insertion.
 *
 * The active static callback identity chain rejects direct and mutual recursion. The expander adds
 * no independent hard depth limit; every inserted node is accounted by the shared expansion budget.
 */
internal class InlineExpander(private val expander: MacroExpander) {
    private val active = LinkedHashSet<CallbackId>()
    private val cloner = InlineCodeCloner(expander)

    fun expand(session: ExpansionSession, call: ExprNode.InlineCall, expression: Expr<*>): Code {
        val metadata = (expression as OwnedCode).metadata
        val callback = call.callback as? ImmutableInlineFn<*>
            ?: expander.fail(
                session,
                expression.source(),
                "Dynamic inline function values cannot be expanded"
            )
        val container = callback.target as? InlineTarget.Body
            ?: expander.fail(
                session,
                expression.source(),
                "Static inline target '${callback.callbackId.declaration}' has no bound source body"
            )
        val signature = callback.signature()
        if (!signature.returnType().sameType(expression.type()))
            expander.fail(
                session,
                expression.source(),
                "Inline callback result type differs from its call expression"
            )
        val parameters = signature.parameters()
        if (container.parameters.size != parameters.size || call.arguments.size != parameters.size)
            expander.fail(
                session,
                expression.source(),
                "Inline callback argument count differs from its actual signature"
            )
        val target = if (container.deferred == null) container else
            bindDeferred(session, callback, container, call, parameters, expression)
        if (!active.add(callback.callbackId))
            expander.fail(
                session,
                expression.source(),
                "Recursive inline callback identity '${callback.callbackId.declaration}'"
            )
        try {
            return insert(session, target, signature, parameters, call, expression, metadata)
        } finally {
            active.remove(callback.callbackId)
        }
    }

    /**
     * Bind the source body exactly once for this actual insertion. The descriptor's placeholder
     * exists only to carry capture capabilities through copy/import/print; CONST facts always come
     * from the `InlineCall` arguments that are being expanded here.
     */
    private fun bindDeferred(
        session: ExpansionSession,
        callback: ImmutableInlineFn<*>,
        container: InlineTarget.Body,
        call: ExprNode.InlineCall,
        parameters: List<ParameterView>,
        expression: Expr<*>
    ): InlineTarget.Body {
        val deferred = container.deferred
            ?: return container
        val request = (deferred as? DeferredSourceCallback)?.request
            ?: expander.fail(
                session,
                expression.source(),
                "Deferred inline target is not a source callback body"
            )
        val signature = request.syntax.signature
        val constants = LinkedHashMap<Int, TypedConstant>()
        call.arguments.forEachIndexed { index, argument ->
            val parameter = parameters[index]
            if (parameter.mode() == ParamMode.CONST) {
                val payload = argument.payload
                if (payload !is ArgumentPayload.Constant)
                    expander.fail(
                        session,
                        argument.source(),
                        "CONST inline parameter '${parameter.name()}' requires an actual constant argument"
                    )
                if (!parameter.type().sameType(payload.constant.type()))
                    expander.fail(
                        session,
                        argument.source(),
                        "CONST inline argument type differs from its parameter"
                    )
                constants[index] = TypedConstant(parameter.type(), payload.constant.value(), argument.source())
            }
        }
        val metadata = (call.callback as OwnedCode).metadata
        val bound = try {
            InlineBinder(
                session,
                metadata.scopeId,
                container.deferredCaptures,
                metadata.executionContextId,
                request.environment,
                request.declarations
            ).bind(request, constants)
        } catch (failure: SourceBindingFailure) {
            expander.fail(session, failure.source, failure.message ?: "Deferred inline body binding failed")
        }
        if (bound.callbackId != callback.callbackId)
            expander.fail(session, expression.source(), "Deferred inline callback identity changed during binding")
        if (bound.signature().parameters().size != signature.parameters().size)
            expander.fail(session, expression.source(), "Deferred inline callback signature changed during binding")
        return bound.target as? InlineTarget.Body
            ?: expander.fail(session, expression.source(), "Deferred inline callback did not bind a body target")
    }

    private fun insert(
        session: ExpansionSession,
        target: InlineTarget.Body,
        signature: InlineSignature<*>,
        parameters: List<ParameterView>,
        call: ExprNode.InlineCall,
        expression: Expr<*>,
        metadata: CodeMetadata
    ): Code {
        val context = metadata.executionContextId
        val bodyScope = session.arena.childScope(metadata.scopeId)
        val argumentMetadata = session.arena.metadata(bodyScope, metadata.origin, context)
        val prelude = ArrayList<Stmt>()
        val bindings = LinkedHashMap<SymbolId, InlineSymbolBinding>()

        target.captureReferences.forEach { (root, reference) ->
            val owned = reference as? OwnedCode
                ?: expander.fail(
                    session,
                    expression.source(),
                    "INLINE capture reference has no expansion-session owner"
                )
            if (owned.metadata.sessionId != session.id)
                expander.fail(
                    session,
                    expression.source(),
                    "Inline capture reference belongs to another expansion session"
                )
            if (cloner.referenceLocation(reference).root != root)
                expander.fail(
                    session,
                    expression.source(),
                    "Inline capture metadata root differs from its declared capture"
                )
            bindings[root] = InlineSymbolBinding.Reference(reference)
        }
        call.arguments.forEachIndexed { index, argument ->
            val parameter = parameters[index]
            if (argument.mode() != parameter.mode())
                expander.fail(
                    session,
                    argument.source(),
                    "Inline argument mode differs from the actual callback signature"
                )
            val symbol = target.parameters[index]
            bindings[symbol] = when (val payload = argument.payload) {
                is ArgumentPayload.Value -> {
                    val value = expander.expandInlineTree(session, payload.expression) as? Expr<*>
                        ?: expander.fail(
                            session,
                            payload.expression.source(),
                            "A void argument expansion cannot initialize an inline parameter"
                        )
                    val local = session.arena.local(argumentMetadata, parameter.type(), "inlineArgument$index")
                    prelude += session.arena.stmt(
                        argumentMetadata,
                        StmtNode.LocalDecl(local, cloner.convert(session, value, parameter.type(), payload.code.source(), argumentMetadata))
                    )
                    InlineSymbolBinding.Reference(local)
                }
                is ArgumentPayload.Constant -> {
                    val constant = payload.constant
                    if (!parameter.type().sameType(constant.type()))
                        expander.fail(
                            session,
                            payload.code.source(),
                            "Inline CONST argument type differs from its actual parameter"
                        )
                    InlineSymbolBinding.Value(
                        session.arena.expr(
                            argumentMetadata,
                            parameter.type(),
                            ExprNode.Literal(constant.value())
                        )
                    )
                }
                is ArgumentPayload.Reference -> {
                    val reference = payload.reference
                    if (!parameter.type().sameType(reference.type()))
                        expander.fail(
                            session,
                            payload.code.source(),
                            "Inline REF argument type differs from its actual parameter"
                        )
                    InlineSymbolBinding.Reference(reference)
                }
                is ArgumentPayload.Inline -> expander.fail(
                    session,
                    payload.code.source(),
                    "A callback cannot accept another inline callback"
                )
            }
        }
        val returnType = signature.returnType()
        val isVoid = (returnType as? ImmutableTypeRef<*>)?.kind == TypeKind.VOID
        val yieldRegion = session.arena.freshRegion()
        val contexts = linkedMapOf<ExecutionContextId, ExecutionContextId>()
        val contextFrames = linkedMapOf<ExecutionContextId, ExecutionContextFrame>()
        if (context != null) {
            val frame = session.arena.contextFrame(context, metadata.scopeId, expression.source())
            contexts[context] = context
            contextFrames[context] = frame
            // The callback body's template root executes at the insertion context. Remap its
            // original root identity so self/position handles created at bind time follow it.
            (target.block as OwnedCode).metadata.executionContextId?.let { template ->
                if (template != context) {
                    contexts[template] = context
                    contextFrames[template] = frame
                }
            }
        }
        val frame = InlineCloneFrame(
            arena = session.arena,
            scopes = linkedMapOf((target.block as OwnedCode).metadata.scopeId to bodyScope),
            symbols = bindings,
            regions = linkedMapOf(),
            addresses = linkedMapOf(),
            origin = metadata.origin,
            context = context,
            contexts = contexts,
            contextFrames = contextFrames,
            transformReturn = target.returnRegion,
            returnMode = if (isVoid) InlineReturnMode.VoidYield(yieldRegion)
            else InlineReturnMode.Yield(yieldRegion)
        )
        val cloned = cloner.cloneBlock(session, target.block, bodyScope, frame)
        val expanded = expander.expandInlineTree(session, cloned) as? Block
            ?: expander.fail(
                session,
                expression.source(),
                "An inline callback body expansion must remain a block"
            )
        val statements = ArrayList<Stmt>(prelude)
        statements += expanded.statements()
        // The inserted ExprBlock replaces the call expression at its original position, so the
        // wrapper itself must stay visible from the caller's scope. Only the callback body, its
        // locals and the region exit live in the fresh child scope.
        val callSiteMetadata = session.arena.metadata(metadata.scopeId, metadata.origin, context)
        return if (isVoid) {
            // A void callback still needs a real region exit so a return inside one of its own
            // loops can leave the callback without becoming a cross-loop Break. The unused bool
            // result is only an internal region value; inlining remains a statement.
            val bool = session.environment.types.boolType()
            if (normalExit(expanded)) statements += session.arena.stmt(
                cloner.clonedMetadata(session, expanded, frame),
                StmtNode.Yield(
                    yieldRegion,
                    session.arena.expr(
                        cloner.clonedMetadata(session, expanded, frame),
                        bool,
                        ExprNode.Literal(ConstantValue.Bool(false))
                    )
                )
            )
            val body = session.arena.block(cloner.clonedMetadata(session, expanded, frame), statements)
            session.arena.expr(
                callSiteMetadata,
                bool,
                ExprNode.ExprBlock(body, bool, yieldRegion)
            )
        } else {
            if (normalExit(expanded))
                expander.fail(
                    session,
                    expression.source(),
                    "Non-void inline callback body has a normal exit without return"
                )
            val body = session.arena.block(session.arena.metadata(bodyScope, metadata.origin, context), statements)
            session.arena.expr(
                callSiteMetadata,
                returnType,
                ExprNode.ExprBlock(body, returnType, yieldRegion)
            )
        }
    }

}

internal sealed interface InlineSymbolBinding {
    data class Reference(val ref: Ref<*>) : InlineSymbolBinding
    data class Value(val expression: Expr<*>) : InlineSymbolBinding
}

internal sealed interface InlineReturnMode {
    data class Yield(val region: RegionId) : InlineReturnMode
    data class VoidYield(val region: RegionId) : InlineReturnMode
}

internal class InlineCloneFrame(
    val arena: CodeArena,
    val scopes: MutableMap<ScopeId, ScopeId>,
    val symbols: MutableMap<SymbolId, InlineSymbolBinding>,
    val regions: MutableMap<RegionId, RegionId>,
    val addresses: MutableMap<AddressId, AddressId>,
    val origin: Origin,
    var context: ExecutionContextId?,
    val contexts: MutableMap<ExecutionContextId, ExecutionContextId>,
    val contextFrames: MutableMap<ExecutionContextId, ExecutionContextFrame>,
    val transformReturn: RegionId,
    val returnMode: InlineReturnMode
)
