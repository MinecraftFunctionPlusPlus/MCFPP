package top.mcfpp.mni.expand

import top.mcfpp.mni.api.*
import java.util.IdentityHashMap

/** Owns allocation and hygiene, independently of compiler globals and expansion transactions. */
internal class CodeArena private constructor(
    val sessionId: SessionId,
    val rootScope: ScopeId,
    private val accountNodes: (Int, Origin) -> Unit,
    private val family: Family,
    private val parentArena: CodeArena?
) : AutoCloseable {
    constructor(sessionId: SessionId, rootScope: ScopeId, accountNodes: (Int, Origin) -> Unit) :
        this(sessionId, rootScope, accountNodes, Family(), null)

    private class Family {
        val arenas = linkedMapOf<SessionId, CodeArena>()
        var open = true
    }

    private val scopes = linkedMapOf<ScopeId, ScopeId?>(rootScope to null)
    private val symbolScopes = linkedMapOf<SymbolId, ScopeId>()
    private val addressScopes = linkedMapOf<AddressId, ScopeId>()
    private val allocatedAddresses = hashSetOf<AddressId>()
    private val contextFrames = linkedMapOf<ExecutionContextId, ExecutionContextFrame>()
    private val contextScopes = linkedMapOf<ExecutionContextId, ScopeId>()
    private val allocatedHandles = java.util.Collections.newSetFromMap(IdentityHashMap<Code, Boolean>())
    internal fun ownsHandle(code: Code): Boolean = code in allocatedHandles
    internal fun relatedArena(id: SessionId, site: SourceSpan): CodeArena =
        family.arenas[id] ?: throw CodeModelException(site, "Foreign root session")

    private val checkedDependencies = java.util.Collections.newSetFromMap(IdentityHashMap<Code, Boolean>())
    private val checkingDependencies = java.util.Collections.newSetFromMap(IdentityHashMap<Code, Boolean>())
    private var scopeSequence = rootScope.value
    private var symbolSequence = 0L
    private var regionSequence = 0L
    private var contextSequence = 0L
    private var addressSequence = 0L
    private var open = true

    init {
        require(rootScope.session == sessionId) { "Root scope belongs to another session" }
        require(sessionId !in family.arenas) { "An arena already owns this session" }
        family.arenas[sessionId] = this
    }

    internal fun checkOpen(source: SourceSpan = SourceSpan.unknown()) {
        var ancestor: CodeArena? = this
        while (ancestor != null) {
            if (!ancestor.open || !family.open) throw CodeModelException(source, "Code arena is closed")
            ancestor = ancestor.parentArena
        }
    }

    private fun useReadonly(arguments: List<TypedConstant>) = arguments.forEach {
        useType(it.type, it.source)
        useConstant(it.value, it.source)
    }

    internal fun requireScope(scope: ScopeId) {
        checkOpen()
        require(scope in scopes) { "Scope belongs to another code arena" }
    }

    fun containsScope(scope: ScopeId): Boolean = scope in scopes
    fun scopeParent(scope: ScopeId): ScopeId? {
        requireScope(scope)
        return scopes[scope]
    }
    fun childScope(parent: ScopeId): ScopeId {
        requireScope(parent)
        return ScopeId(sessionId, ++scopeSequence).also { scopes[it] = parent }
    }

    fun isVisible(declaration: ScopeId, use: ScopeId): Boolean {
        requireScope(use)
        var current: ScopeId? = use
        while (current != null) {
            if (current == declaration) return true
            current = scopes[current]
        }
        return false
    }

    fun freshSymbol(): SymbolId {
        checkOpen()
        return SymbolId(sessionId, ++symbolSequence)
    }
    fun freshRegion(): RegionId {
        checkOpen()
        return RegionId(sessionId, ++regionSequence)
    }
    fun freshExecutionContext(): ExecutionContextId {
        checkOpen()
        return ExecutionContextId(sessionId, ++contextSequence)
    }
    fun rootContext(scope: ScopeId): ExecutionContextFrame {
        requireScope(scope)
        return registerContext(ExecutionContextFrame.root(freshExecutionContext()), scope)
    }

    /** Registration and lexical visibility are separate facts; this query does not grant use. */
    fun hasContextFrame(id: ExecutionContextId, source: SourceSpan): Boolean {
        checkOpen(source)
        if (id.session != sessionId) throw CodeModelException(source, "Execution context belongs to another session")
        return id in contextFrames
    }

    /** A frame is an arena-owned capability; an existing ID never implies root components. */
    fun contextFrame(id: ExecutionContextId, scope: ScopeId, source: SourceSpan): ExecutionContextFrame {
        checkOpen(source)
        requireScope(scope)
        if (id.session != sessionId) throw CodeModelException(source, "Execution context belongs to another session")
        useContext(id, scope, source)
        return contextFrames.getValue(id)
    }

    fun executorContext(parent: ExecutionContextFrame, scope: ScopeId): ExecutionContextFrame = childContext(parent, scope) { parent.withExecutor(it) }
    fun positionContext(parent: ExecutionContextFrame, scope: ScopeId): ExecutionContextFrame = childContext(parent, scope) { parent.withPosition(it) }
    fun rotationContext(parent: ExecutionContextFrame, scope: ScopeId): ExecutionContextFrame = childContext(parent, scope) { parent.withRotation(it) }

    private fun childContext(
        parent: ExecutionContextFrame,
        scope: ScopeId,
        create: (ExecutionContextId) -> ExecutionContextFrame
    ): ExecutionContextFrame {
        useContext(parent.id, scope, SourceSpan.unknown())
        require(contextFrames[parent.id] == parent) { "Execution frame was not allocated by this arena" }
        require(contextScopes[parent.id] != scope) { "A context requires its own child scope" }
        return registerContext(create(freshExecutionContext()), scope)
    }

    internal fun registerContext(frame: ExecutionContextFrame, scope: ScopeId): ExecutionContextFrame {
        requireScope(scope)
        require(frame.id.session == sessionId && frame.id !in contextFrames) { "Duplicate or foreign execution context" }
        contextFrames[frame.id] = frame
        contextScopes[frame.id] = scope
        return frame
    }

    private fun useContext(id: ExecutionContextId, scope: ScopeId, source: SourceSpan): ScopeId {
        val declaration = contextScopes[id]
            ?: throw CodeModelException(source, "Execution context was not allocated by this arena")
        if (!isVisible(declaration, scope)) throw CodeModelException(source, "Execution context is outside its lexical scope")
        return declaration
    }

    internal fun contextDeclarationScope(id: ExecutionContextId, scope: ScopeId, source: SourceSpan): ScopeId =
        useContext(id, scope, source)

    internal fun useFrame(frame: ExecutionContextFrame, scope: ScopeId, source: SourceSpan) {
        useContext(frame.id, scope, source)
        if (contextFrames[frame.id] != frame) throw CodeModelException(source, "Execution frame differs from its allocated components")
    }

    private fun useScore(target: MinecraftScoreTarget, scope: ScopeId) {
        if (target is MinecraftScoreTarget.Entity) use(target.entity, scope)
    }

    private fun usePosition(node: PositionNode, scope: ScopeId, source: SourceSpan) {
        when (node) {
            is PositionNode.Absolute -> Unit
            is PositionNode.Current -> useContext(node.context, scope, source)
            is PositionNode.Entity -> use(node.entity, scope)
            is PositionNode.Offset -> use(node.base, scope)
            is PositionNode.LocalOffset -> {
                use(node.base, scope)
                use(node.rotation, scope)
            }
        }
    }

    private fun useRotation(node: RotationNode, scope: ScopeId, source: SourceSpan) {
        when (node) {
            is RotationNode.Absolute -> Unit
            is RotationNode.Current -> useContext(node.context, scope, source)
            is RotationNode.Entity -> use(node.entity, scope)
        }
    }

    private fun useContextBody(
        metadata: CodeMetadata,
        parent: ExecutionContextFrame,
        context: ExecutionContextFrame,
        body: Block
    ) {
        val source = metadata.origin.generatedFrom ?: metadata.origin.callSite
        useFrame(parent, metadata.scopeId, source)
        if (metadata.executionContextId != parent.id) throw CodeModelException(source, "Context statement requires its parent execution context")
        val bodyScope = (body as OwnedCode).metadata.scopeId
        useFrame(context, bodyScope, source)
        if (bodyScope == metadata.scopeId || contextScopes[context.id] != bodyScope)
            throw CodeModelException(source, "Context body requires its own declared scope")
        if (body.statements().any { (it as OwnedCode).metadata.executionContextId != context.id })
            throw CodeModelException(source, "Context body statement belongs to another execution context")
        use(body, metadata.scopeId, true)
    }

    internal fun <C : OwnedCode> handle(code: C): C {
        own(code.metadata)
        useProjectionFields(code, code.metadata.scopeId)
        accountNodes(1, code.metadata.origin)
        allocatedHandles.add(code)
        return code
    }

    fun entitySet(metadata: CodeMetadata, query: EntityQuery): ImmutableEntitySet = handle(ImmutableEntitySet(metadata, query))
    fun entityHandle(metadata: CodeMetadata, frame: ExecutionContextFrame): ImmutableEntityHandle {
        useFrame(frame, metadata.scopeId, metadata.origin.callSite)
        require(metadata.executionContextId == frame.id) { "Entity metadata requires its execution frame" }
        return handle(ImmutableEntityHandle(metadata, frame.executor))
    }
    fun position(metadata: CodeMetadata, node: PositionNode): ImmutablePositionHandle = handle(ImmutablePositionHandle(metadata, node))
    fun rotation(metadata: CodeMetadata, node: RotationNode): ImmutableRotationHandle = handle(ImmutableRotationHandle(metadata, node))
    fun blockHandle(metadata: CodeMetadata, position: PositionHandle): ImmutableBlockHandle = handle(ImmutableBlockHandle(metadata, position))
    fun scoreRef(
        metadata: CodeMetadata,
        type: TypeRef<IntT>,
        target: MinecraftScoreTarget,
        objective: String
    ): ImmutableMinecraftScoreRef = handle(ImmutableMinecraftScoreRef(metadata, type, target, objective))
    fun freshAddress(): AddressId {
        checkOpen()
        return AddressId(sessionId, ++addressSequence).also { allocatedAddresses.add(it) }
    }

    /** Same-root child sessions share budget accounting, but never allocation sequences. */
    fun childArena(session: SessionId, scope: ScopeId): CodeArena {
        checkOpen()
        return CodeArena(session, scope, accountNodes, family, this)
    }

    fun metadata(scope: ScopeId, origin: Origin, executionContextId: ExecutionContextId? = null): CodeMetadata {
        requireScope(scope)
        return CodeMetadata(sessionId, scope, origin, executionContextId)
    }

    private fun own(metadata: CodeMetadata) {
        checkOpen(metadata.origin.callSite)
        require(metadata.sessionId == sessionId) { "Node belongs to another expansion session" }
        requireScope(metadata.scopeId)
    }

    internal fun use(code: Code, scope: ScopeId, nestedBlock: Boolean = false) {
        val owned = code as OwnedCode
        own(owned.metadata)
        val visible = if (nestedBlock) isVisible(scope, owned.metadata.scopeId) else isVisible(owned.metadata.scopeId, scope)
        if (!visible) throw CodeModelException(code.source(), "Code is outside its lexical scope")
        if (code !in checkedDependencies) {
            if (!checkingDependencies.add(code)) throw CodeModelException(code.source(), "Cyclic code dependency")
            try {
                useProjectionFields(code, owned.metadata.scopeId)
                checkedDependencies.add(code)
            } finally {
                checkingDependencies.remove(code)
            }
        }
    }

    internal fun use(location: NodeLocation, scope: ScopeId, source: SourceSpan = SourceSpan.unknown()) {
        require(location.root.session == sessionId) { "Location belongs to another expansion session" }
        location.capturedBase?.let { address ->
            val declaration = addressScopes[address]
                ?: throw CodeModelException(source, "Captured address has no declaration in this arena")
            if (!isVisible(declaration, scope)) throw CodeModelException(source, "Captured address is outside its lexical scope")
        }
        val symbols = listOf(location.root) + location.steps.mapNotNull {
            when (it) {
                is LocationStep.CapturedIndex -> it.symbol
                is LocationStep.CapturedKey -> it.symbol
                else -> null
            }
        }
        symbols.forEach { symbol ->
            symbolScopes[symbol]?.let { declaration ->
                if (!isVisible(declaration, scope)) throw CodeModelException(source, "Location is outside its lexical scope")
            }
        }
    }

    internal fun useProjectionFields(code: Code, scope: ScopeId) {
        val source = code.source()
        if (code is Expr<*>) useType(code.type(), source)
        if (code is Ref<*>) useType(code.type(), source)
        if (code is Value<*>) useType(code.type(), source)
        if (code is EntitySet ||
            code is EntityHandle ||
            code is PositionHandle ||
            code is RotationHandle ||
            code is BlockHandle ||
            code is ImmutableMinecraftScoreRef
        ) {
            (code as OwnedCode).metadata.executionContextId?.let { useContext(it, scope, source) }
        }
        when (code) {
            is ImmutableExpr<*> -> when (val node = code.node) {
                is ExprNode.Read -> use(node.location, scope, source)
                is ExprNode.ScoreRead -> {
                    code.metadata.executionContextId?.let { useContext(it, scope, source) }
                    useScore(node.target, scope)
                }
                is ExprNode.BlockMatches -> {
                    code.metadata.executionContextId?.let { useContext(it, scope, source) }
                    use(node.block, scope)
                }
                is ExprNode.Literal -> useConstant(node.value, source)
                is ExprNode.Index -> {
                    use(node.receiver, scope)
                    use(node.index, scope)
                }
                is ExprNode.Unary -> use(node.operand, scope)
                is ExprNode.Binary -> {
                    use(node.left, scope)
                    use(node.right, scope)
                }
                is ExprNode.Convert -> {
                    use(node.value, scope)
                    useType(node.target, source)
                }
                is ExprNode.Field -> use(node.receiver, scope)
                is ExprNode.Call -> {
                    node.receiver?.let { use(it, scope) }
                    use(node.function, source)
                    useReadonly(node.readonlyArguments)
                    node.arguments.forEach { use(it.payload, scope) }
                }
                is ExprNode.MacroCall -> {
                    use(node.function, source)
                    node.arguments.forEach { use(it.payload, scope) }
                }
                is ExprNode.ExprBlock -> use(node.block, scope, true)
                is ExprNode.InlineCall -> {
                    use(node.callback, scope)
                    node.arguments.forEach { use(it.payload, scope) }
                }
            }
            is ImmutableRef<*> -> use(code.location, scope, source)
            is ImmutableLocal<*> -> use(code.location, scope, source)
            is ImmutableMinecraftScoreRef -> useScore(code.target, scope)
            is ImmutableEntitySet -> Unit
            is ImmutableEntityHandle -> {
                val context = requireNotNull(code.metadata.executionContextId)
                useContext(context, scope, source)
                if (contextFrames.getValue(context).executor != code.executor)
                    throw CodeModelException(source, "Entity executor differs from its execution frame")
            }
            is ImmutablePositionHandle -> usePosition(code.node, scope, source)
            is ImmutableRotationHandle -> useRotation(code.node, scope, source)
            is ImmutableBlockHandle -> use(code.position, scope)
            is ImmutableConst<*> -> {
                useConstant(code.value(), source)
                use(code.expr(), scope)
            }
            is ImmutableValue<*> -> use(code.expr(), scope)
            is ImmutableBlock -> code.statements().forEach { use(it, scope) }
            is ImmutableInlineFn<*> -> (code.target as? InlineTarget.Body)?.let { body ->
                use(body.block, scope, true)
                body.captureReferences.values.forEach { capture -> use(capture, scope) }
                body.deferredCaptures.values.forEach { capture -> use(capture, scope) }
            }
            is ImmutableStmt -> when (val node = code.node) {
                is StmtNode.ExecuteAs -> {
                    use(node.targets, scope)
                    useContextBody(code.metadata, node.parentContext, node.context, node.body)
                    use(node.self, (node.body as OwnedCode).metadata.scopeId)
                }
                is StmtNode.At -> {
                    use(node.position, scope)
                    useContextBody(code.metadata, node.parentContext, node.context, node.body)
                }
                is StmtNode.Rotated -> {
                    use(node.rotation, scope)
                    useContextBody(code.metadata, node.parentContext, node.context, node.body)
                }
                is StmtNode.CaptureAddress -> {
                    if (addressScopes[node.address] != code.metadata.scopeId)
                        throw CodeModelException(source, "Captured address has no declaration in this arena")
                    use(node.location, scope, source)
                    useType(node.type, source)
                }
                is StmtNode.LocalDecl -> {
                    use(node.local, scope)
                    use(node.initialValue, scope)
                }
                is StmtNode.Assign -> {
                    use(node.destination, scope)
                    use(node.expression, scope)
                }
                is StmtNode.Eval -> use(node.expression, scope)
                is StmtNode.If -> {
                    use(node.condition, scope)
                    use(node.thenBlock, scope, true)
                    node.elseBlock?.let { use(it, scope, true) }
                }
                is StmtNode.While -> {
                    use(node.condition, scope)
                    use(node.body, scope, true)
                }
                is StmtNode.ForEachList -> {
                    use(node.head, scope)
                    use(node.body, scope, true)
                }
                is StmtNode.ScopeBlock -> use(node.block, scope, true)
                is StmtNode.CallbackReturn -> node.value?.let { use(it, scope) }
                is StmtNode.Yield -> use(node.value, scope)
                is StmtNode.Break, is StmtNode.Continue -> Unit
            }
        }
    }

    internal fun locationOf(reference: Ref<*>): NodeLocation =
        reference.symbolLocationOrNull() ?: throw CodeModelException(reference.source(), "An inline capture must be an addressable local or reference")
    private fun use(function: FunctionRef<*>, source: SourceSpan = SourceSpan.unknown()) {
        val owner = (function as ImmutableFunctionRef<*>).sessionId
        require(owner == null || owner == sessionId) { "Function belongs to another expansion session" }
        val seen = java.util.Collections.newSetFromMap(IdentityHashMap<InlineSignature<*>, Boolean>())
        fun signature(value: InlineSignature<*>) {
            if (!seen.add(value)) return
            useType(value.returnType(), source)
            value.parameters().forEach { parameter ->
                useType(parameter.type(), source)
                parameter.inlineSignature()?.let(::signature)
            }
        }
        signature(function.signature)
        function.readonlyParameters().forEach { parameter ->
            useType(parameter.type(), source)
            parameter.inlineSignature()?.let(::signature)
        }
    }

    private fun use(payload: ArgumentPayload, scope: ScopeId) = use(payload.code, scope)

    fun <T> expr(metadata: CodeMetadata, type: TypeRef<T>, node: ExprNode): ImmutableExpr<T> {
        own(metadata)
        useType(type, metadata.origin.callSite)
        val scope = metadata.scopeId
        when (node) {
            is ExprNode.Literal -> useConstant(node.value, metadata.origin.callSite)
            is ExprNode.Read -> use(node.location, scope, metadata.origin.callSite)
            is ExprNode.ScoreRead -> {
                metadata.executionContextId?.let { useContext(it, scope, metadata.origin.callSite) }
                useScore(node.target, scope)
            }
            is ExprNode.BlockMatches -> {
                metadata.executionContextId?.let { useContext(it, scope, metadata.origin.callSite) }
                use(node.block, scope)
            }
            is ExprNode.Unary -> use(node.operand, scope)
            is ExprNode.Binary -> {
                use(node.left, scope)
                use(node.right, scope)
            }
            is ExprNode.Convert -> {
                use(node.value, scope)
                useType(node.target, metadata.origin.callSite)
            }
            is ExprNode.Field -> use(node.receiver, scope)
            is ExprNode.Index -> {
                use(node.receiver, scope)
                use(node.index, scope)
            }
            is ExprNode.Call -> {
                node.receiver?.let { use(it, scope) }
                useReadonly(node.readonlyArguments)
                use(node.function, metadata.origin.callSite)
                node.arguments.forEach { use(it.payload, scope) }
            }
            is ExprNode.MacroCall -> {
                use(node.function, metadata.origin.callSite)
                node.arguments.forEach { use(it.payload, scope) }
            }
            is ExprNode.ExprBlock -> {
                use(node.block, scope, true)
                require(node.region.session == sessionId)
            }
            is ExprNode.InlineCall -> {
                use(node.callback, scope)
                node.arguments.forEach { use(it.payload, scope) }
            }
        }
        accountNodes(1, metadata.origin)
        return ImmutableExpr(metadata, type, node)
    }

    fun stmt(metadata: CodeMetadata, node: StmtNode): ImmutableStmt {
        own(metadata)
        val scope = metadata.scopeId
        when (node) {
            is StmtNode.ExecuteAs -> {
                use(node.targets, scope)
                useContextBody(metadata, node.parentContext, node.context, node.body)
                use(node.self, (node.body as OwnedCode).metadata.scopeId)
            }
            is StmtNode.At -> {
                use(node.position, scope)
                useContextBody(metadata, node.parentContext, node.context, node.body)
            }
            is StmtNode.Rotated -> {
                use(node.rotation, scope)
                useContextBody(metadata, node.parentContext, node.context, node.body)
            }
            is StmtNode.CaptureAddress -> {
                if (node.address.session != sessionId || node.address !in allocatedAddresses)
                    throw CodeModelException(metadata.origin.callSite, "Captured address was not allocated by this arena")
                if (node.address in addressScopes) throw CodeModelException(metadata.origin.callSite, "Duplicate captured address declaration")
                use(node.location, scope, metadata.origin.callSite)
                useType(node.type, metadata.origin.callSite)
            }
            is StmtNode.LocalDecl -> {
                use(node.local, scope)
                use(node.initialValue, scope)
            }
            is StmtNode.Assign -> {
                use(node.destination, scope)
                use(node.expression, scope)
            }
            is StmtNode.Eval -> use(node.expression, scope)
            is StmtNode.If -> {
                use(node.condition, scope)
                use(node.thenBlock, scope, true)
                node.elseBlock?.let { use(it, scope, true) }
            }
            is StmtNode.While -> {
                use(node.condition, scope)
                use(node.body, scope, true)
                require(node.region.session == sessionId)
            }
            is StmtNode.ForEachList -> {
                use(node.head, scope)
                use(node.body, scope, true)
            }
            is StmtNode.ScopeBlock -> use(node.block, scope, true)
            is StmtNode.CallbackReturn -> {
                require(node.region.session == sessionId)
                node.value?.let { use(it, scope) }
            }
            is StmtNode.Yield -> {
                require(node.region.session == sessionId)
                use(node.value, scope)
            }
            is StmtNode.Break -> require(node.region.session == sessionId)
            is StmtNode.Continue -> require(node.region.session == sessionId)
        }
        accountNodes(1, metadata.origin)
        if (node is StmtNode.CaptureAddress) addressScopes[node.address] = scope
        return ImmutableStmt(metadata, node)
    }

    fun block(metadata: CodeMetadata, statements: List<Stmt>): ImmutableBlock {
        own(metadata)
        statements.forEach {
            use(it, metadata.scopeId)
            require((it as OwnedCode).metadata.scopeId == metadata.scopeId) { "Statement requires its own lexical block" }
        }
        accountNodes(1, metadata.origin)
        return ImmutableBlock(metadata, statements)
    }

    fun <T> local(metadata: CodeMetadata, type: TypeRef<T>, hint: String, symbol: SymbolId = freshSymbol()): ImmutableLocal<T> {
        own(metadata)
        useType(type, metadata.origin.callSite)
        require(symbol.session == sessionId) { "Local belongs to another expansion session" }
        require(symbol !in symbolScopes) { "Symbol already has a storage binding" }
        accountNodes(1, metadata.origin) // ImmutableLocal creates one cached Read.
        symbolScopes[symbol] = metadata.scopeId
        return ImmutableLocal(metadata, type, symbol, hint)
    }

    fun <T> ref(metadata: CodeMetadata, type: TypeRef<T>, location: NodeLocation): ImmutableRef<T> {
        own(metadata)
        useType(type, metadata.origin.callSite)
        use(location, metadata.scopeId, metadata.origin.callSite)
        accountNodes(1, metadata.origin) // ImmutableRef creates one cached Read.
        if (location.capturedBase == null) symbolScopes.putIfAbsent(location.root, metadata.scopeId)
        return ImmutableRef(metadata, type, location)
    }

    fun <T> value(expression: Expr<T>): ImmutableValue<T> {
        own((expression as OwnedCode).metadata)
        return ImmutableValue(expression)
    }

    fun <T> constant(expression: Expr<T>, constant: ConstantValue): ImmutableConst<T> {
        own((expression as OwnedCode).metadata)
        useConstant(constant, expression.source())
        return ImmutableConst(expression, constant)
    }

    fun <S> inline(metadata: CodeMetadata, signature: InlineSignature<*>, id: CallbackId, target: InlineTarget): ImmutableInlineFn<S> {
        own(metadata)
        if (target is InlineTarget.Body) {
            use(target.block, metadata.scopeId, true)
            require(target.returnRegion.session == sessionId)
            require((target.parameters + target.captures).all { it.session == sessionId })
            require(target.parameters.size == signature.parameters().size && target.parameters.distinct().size == target.parameters.size) {
                "Callback parameters do not match its signature"
            }
            require(target.parameters.none { it in target.captures }) { "Callback parameter cannot also be a capture" }
            target.captures.forEach { use(NodeLocation(it), metadata.scopeId) }
            target.captureReferences.forEach { (root, reference) ->
                val owned = reference as? OwnedCode
                    ?: throw CodeModelException(reference.source(), "Inline capture has no expansion-session owner")
                require(owned.metadata.sessionId == sessionId) {
                    "Inline capture belongs to another expansion session"
                }
                require(locationOf(reference).root == root) {
                    "Inline capture metadata root differs from its declared capture"
                }
                use(reference, metadata.scopeId)
            }
            if (target.deferredCaptures.isNotEmpty()) {
                require(target.deferred != null) { "Inline deferred captures require a deferred body" }
                target.deferredCaptures.forEach { (_, reference) ->
                    val owned = reference as? OwnedCode
                        ?: throw CodeModelException(reference.source(), "Inline deferred capture has no expansion-session owner")
                    require(owned.metadata.sessionId == sessionId) {
                        "Inline deferred capture belongs to another expansion session"
                    }
                    require(locationOf(reference).root in target.captures) {
                        "Inline deferred capture is not declared by the preview body"
                    }
                    use(reference, metadata.scopeId)
                }
            }
            val bodyScope = (target.block as OwnedCode).metadata.scopeId
            target.parameters.forEach { parameter ->
                require(symbolScopes[parameter] == null || symbolScopes[parameter] == bodyScope) { "Callback parameter belongs to another scope" }
            }
            target.parameters.forEach { symbolScopes.putIfAbsent(it, bodyScope) }
        }
        return ImmutableInlineFn(metadata, signature, id, target)
    }

    internal fun <C : Code> importOwnedChildTree(
        sourceArena: CodeArena,
        code: C,
        targetScope: ScopeId,
        origin: Origin?,
        externalBindings: Map<SymbolId, Ref<*>>,
        contextBindings: Map<ExecutionContextId, ExecutionContextFrame>,
        allowCapturedExternalBindings: Boolean
    ): C {
        requireScope(targetScope)
        if (sourceArena.family !== family)
            throw CodeModelException(code.source(), "Cannot import code from another root session")
        require((code as OwnedCode).metadata.sessionId == sourceArena.sessionId) { "Source arena does not own this tree" }
        return importFrom(
            sourceArena,
            code,
            targetScope,
            origin,
            externalBindings,
            contextBindings,
            allowCapturedExternalBindings
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun <C : Code> importFrom(
        sourceArena: CodeArena,
        code: C,
        targetScope: ScopeId,
        origin: Origin?,
        externalBindings: Map<SymbolId, Ref<*>>,
        contextBindings: Map<ExecutionContextId, ExecutionContextFrame>,
        allowCapturedExternalBindings: Boolean
    ): C {
        sourceArena.checkOpen(code.source())
        require(externalBindings.keys.all { it.session == sourceArena.sessionId }) { "Binding key belongs to another session" }
        if (!allowCapturedExternalBindings) {
            externalBindings.values.forEach { binding ->
                val captured = (binding is ImmutableRef<*> && binding.location.capturedBase != null) ||
                    (binding is ImmutableLocal<*> && binding.location.capturedBase != null)
                if (captured)
                    throw CodeModelException(binding.source(), "External binding cannot export a captured address")
            }
        }
        // An external binding may already denote an address frozen by an enclosing expansion. It is
        // an alias capability, not a declaration: use() proves the address is declared and visible
        // here, and location() preserves that address (and its relative steps) instead of recapturing.
        externalBindings.values.forEach { use(it, targetScope) }
        return CodeImporter(this, sourceArena, (code as OwnedCode).metadata.scopeId, targetScope, origin, externalBindings, contextBindings).copy(code) as C
    }

    override fun close() {
        open = false
        if (parentArena == null) family.open = false
    }
}
