package top.mcfpp.mni.expand

import top.mcfpp.mni.api.*
import top.mcfpp.type.*

/** Immutable, declaration-complete inputs consumed by the source binder. No compiler scope is queried here. */
internal class BindingEnvironment(
    val types: SourceTypeCatalog,
    symbols: Collection<SourceSymbol>,
    functions: Collection<SourceFunction>,
    fields: Collection<SourceField> = emptyList(),
    val sourceText: String? = null,
    val scopeId: ScopeId = ScopeId(SessionId(0), 0),
    val executionContextId: ExecutionContextId? = null,
    val sourceFile: String = "<source>",
    functionNames: Map<String, List<SourceFunction>>? = null,
    callCandidates: Map<SourceSpan, List<SourceFunction>>? = null,
    memberDeclarations: Map<Pair<TypeId, String>, List<SourceFunction>> = emptyMap(),
    structuredSymbols: Map<top.mcfpp.library.syntax.NameUse, SourceSymbol> = emptyMap(),
    val sourceTextOffset: Int = 0
) {
    val symbols: Map<String, SourceSymbol> = immutableMap(symbols.associateBy { it.name })
    val structuredSymbols: Map<top.mcfpp.library.syntax.NameUse, SourceSymbol> = immutableMap(structuredSymbols)
    val functions: List<SourceFunction> = immutableList(functions)
    /**
     * Declared members keyed by their actual receiver type identity. Members are kept out of
     * the unqualified global function view so they can only be selected through a receiver.
     */
    private val memberCandidates: Map<Pair<TypeId, String>, List<SourceFunction>> =
        immutableMap(memberDeclarations.mapValues { immutableList(it.value) })
    /** Complete canonical member declaration view for the session bridge and later receiver emission. */
    val memberFunctionDeclarations: List<SourceFunction> = immutableList(memberDeclarations.values.flatten().distinct())
    private val functionNames: Map<String, List<SourceFunction>> = immutableMap(
        (
            functionNames
                ?: functions.flatMap { function -> listOf(function.name, function.function.name()).distinct().map { it to function } }
                    .groupBy({ it.first }, { it.second })
            ).mapValues { immutableList(it.value) }
    )
    private val callCandidates = immutableMap(
        (
            callCandidates ?: functions.flatMap { function ->
                function.preparedCallSites.map { it to function }
            }.groupBy({ it.first }, { it.second })
            ).mapValues { immutableList(it.value) }
    )
    private val multiplePreparedDeclarations = this.functions.groupBy { it.declarationIdentity }.filterValues {
        it.size > 1 && it.any { function -> function.preparedReadonly != null }
    }
    val fields: Map<Pair<TypeKey, String>, SourceField> = immutableMap(
        fields.associateBy {
            ((it.receiver as? ImmutableTypeRef<*>)?.key ?: error("A source field receiver must use the canonical type catalog")) to it.name
        }
    )

    init {
        require(this.symbols.size == symbols.size) { "Duplicate source symbol name" }
        require(scopeId.session.value == 0L || executionContextId == null || executionContextId.session == scopeId.session)
        require(sourceFile.isNotBlank())
        val ownership = SourceSnapshotOwnership(types)
        this.symbols.values.forEach(ownership::symbol)
        this.functions.forEach(ownership::function)
        val memberSet = this.memberFunctionDeclarations
        memberSet.forEach(ownership::function)
        require(this.memberCandidates.keys.all { (id, name) -> name.isNotBlank() && types.owns(id) }) {
            "A member candidate key is outside the environment's canonical type catalog"
        }
        require(this.functionNames.values.flatten().all { named -> this.functions.any { it === named } }) {
            "A function name view refers to a declaration outside the snapshot"
        }
        require(
            this.callCandidates.values.flatten().all { named ->
                this.functions.any { it === named } || memberSet.any { it === named }
            }
        ) {
            "A prepared call view refers to a declaration outside the snapshot"
        }
        multiplePreparedDeclarations.values.forEach { declarations ->
            val bindings = declarations.map {
                it.preparedReadonly?.arguments?.map { argument ->
                    (argument.type as ImmutableTypeRef<*>).key to argument.value
                }
            }
            val sites = this.callCandidates.values
            if (bindings.any { it == null } ||
                bindings.distinct().size != bindings.size ||
                declarations.any { declaration -> sites.none { candidates -> candidates.any { it === declaration } } }
            )
                throw SourceBindingFailure(
                    declarations.firstNotNullOf { it.preparedReadonly }.source,
                    "Multiple prepared signatures require distinct bindings and explicit original call sites"
                )
        }
        this.callCandidates.forEach { (source, candidates) ->
            if (candidates.groupBy { it.declarationIdentity }.values.any { same ->
                    same.size > 1 && same.any { it.preparedReadonly != null }
                }
            ) throw SourceBindingFailure(source, "Multiple prepared signatures for one declaration at the same source call")
        }
        SourceDefaultBinder.validateCycles(this.functions)
        fields.forEach(ownership::field)
        require(this.fields.size == fields.size) { "Duplicate source field view" }
    }

    internal fun withFrozenCalls(additional: Collection<SourceFunction>,
                                 calls: Map<SourceSpan, List<SourceFunction>>,
                                 aliases: Map<String, List<SourceFunction>> = emptyMap()): BindingEnvironment {
        fun key(function: SourceFunction) = (function.function as ImmutableFunctionRef<*>).key
        val merged = functions.toMutableList()
        additional.forEach { candidate ->
            if (merged.none { key(it) == key(candidate) }) merged += candidate
        }
        fun canonical(candidate: SourceFunction): SourceFunction? =
            merged.firstOrNull { it === candidate }
                ?: merged.singleOrNull { key(it) == key(candidate) }
        val selected = calls.mapValues { (source, candidates) -> candidates.map { candidate ->
            canonical(candidate) ?: throw SourceBindingFailure(source, "Frozen call candidate has no unique prepared declaration")
        } }
        val names = functionNames + aliases.mapValues { (name, candidates) ->
            (functionNames[name].orEmpty() + candidates.map { requireNotNull(canonical(it)) }).distinct()
        }
        return BindingEnvironment(types, symbols.values, merged, fields.values, sourceText, scopeId,
            executionContextId, sourceFile, names, callCandidates + selected, memberCandidates,
            structuredSymbols, sourceTextOffset)
    }

    /** Source spans stay absolute while a callback stores only its own source slice. */
    fun sourceSlice(start: Int, end: Int): String? {
        val text = sourceText ?: return null
        if (start < sourceTextOffset || end < start || end.toLong() > sourceTextOffset.toLong() + text.length) return null
        return text.substring(start - sourceTextOffset, end - sourceTextOffset)
    }

    fun symbol(name: String): SourceSymbol? = symbols[name]
    fun type(name: String): TypeRef<*>? = (symbols[name]?.constant as? ConstantValue.TypeValue)?.type ?: types.resolve(name)
    fun functions(name: String): List<SourceFunction> = functionNames[name].orEmpty()
    fun functions(name: String, source: SourceSpan): List<SourceFunction> {
        val visible = functions(name)
        callCandidates[source]?.let { candidates -> return candidates.filter { prepared -> visible.any { it === prepared } } }
        if (visible.any { it.declarationIdentity in multiplePreparedDeclarations })
            throw SourceBindingFailure(source, "Multiple prepared signatures require preparation for this original call site")
        return visible
    }
    /**
     * Declared member candidates for one actual receiver type and original call site. Access is
     * already resolved by the declaration preparation that produced this immutable view.
     */
    fun memberFunctions(receiver: TypeRef<*>, name: String, source: SourceSpan): List<SourceFunction> {
        require(types.owns(receiver)) { "Member receiver is outside the environment's canonical catalog" }
        val all = memberCandidates[types.facts(receiver).id to name].orEmpty()
        val selected = callCandidates[source]?.let { prepared ->
            all.filter { candidate -> prepared.any { it === candidate } }
        } ?: all
        if (selected.groupBy { it.declarationIdentity }.values.any { same ->
                same.size > 1 && same.any { it.preparedReadonly != null }
            }
        ) throw SourceBindingFailure(
            source,
            "Multiple prepared member signatures require preparation for this original call site"
        )
        return selected
    }
    fun field(owner: TypeRef<*>, name: String): SourceField? {
        require(types.owns(owner)) { "Field receiver is outside the environment's canonical catalog" }
        return (owner as? ImmutableTypeRef<*>)?.let { fields[it.key to name] }
    }
}

/** Immutable source declaration snapshots. Binding never reaches Var, FunctionScope, or a getter. */
internal data class SourceSymbol(
    val name: String,
    val type: TypeRef<*>,
    val symbol: SymbolId,
    val writable: Boolean = false,
    val constant: ConstantValue? = null,
    val executionContextId: ExecutionContextId? = null,
    val global: Boolean = false
)

/** Prepared by the declaration phase, before selection; never a request to specialize a body. */
internal class SourcePreparedReadonly(val declaration: FunctionKey, arguments: List<TypedConstant>, val source: SourceSpan) {
    val arguments: List<TypedConstant> = immutableList(arguments)
}

internal class SourceFunction(
    val name: String,
    val function: FunctionRef<*>,
    val effect: BoundEffect = BoundEffect.CALL,
    readonlyParameters: List<SourceParameter> = emptyList(),
    defaultedReadonlyParameters: Set<Int> = emptySet(),
    defaultedNormalParameters: Set<Int> = emptySet(),
    readonlyDefaultExpressions: Map<Int, BoundExpr> = emptyMap(),
    normalDefaultExpressions: Map<Int, BoundExpr> = emptyMap(),
    val sourceBody: SourceFunctionBody? = null,
    readonlySymbols: List<SourceSymbol> = emptyList(),
    normalSymbols: List<SourceSymbol> = emptyList(),
    val preparedReadonly: SourcePreparedReadonly? = null,
    preparedCallSites: Set<SourceSpan> = emptySet(),
    val compilerDeclarationId: Long? = null,
    val declaredReceiver: TypeRef<*>? = null,
    val declaredEntityReceiver: TypeRef<*>? = null
) {
    val readonlyParameters: List<SourceParameter> = immutableList(
        readonlyParameters.map { parameter ->
            val descriptor = ImmutableParameterView("readonly", parameter.type, parameter.mode, parameter.inlineSignature)
            SourceParameter(parameter.type, parameter.mode, descriptor.inlineSignature())
        }
    )
    val defaultedReadonlyParameters: Set<Int> = immutableSet(defaultedReadonlyParameters + readonlyDefaultExpressions.keys)
    val defaultedNormalParameters: Set<Int> = immutableSet(defaultedNormalParameters + normalDefaultExpressions.keys)
    val readonlyDefaultExpressions: Map<Int, BoundExpr>
    val normalDefaultExpressions: Map<Int, BoundExpr>
    init {
        val snapshot = BoundExpressionSnapshot()
        this.readonlyDefaultExpressions = immutableMap(readonlyDefaultExpressions.mapValues { snapshot.expression(it.value) })
        this.normalDefaultExpressions = immutableMap(normalDefaultExpressions.mapValues { snapshot.expression(it.value) })
    }
    val readonlySymbols: List<SourceSymbol> = immutableList(readonlySymbols)
    val normalSymbols: List<SourceSymbol> = immutableList(normalSymbols)
    /** Original complete source spans survive local environment copies with these declarations. */
    val preparedCallSites: Set<SourceSpan> = immutableSet(preparedCallSites)
    val declarationIdentity: FunctionKey get() = preparedReadonly?.declaration ?: (function as ImmutableFunctionRef<*>).key
    init {
        require(name.isNotBlank())
    }

    internal fun validateDefaults(types: SourceTypeCatalog) {
        val prepared = types.declarationsPrepared
        fun formals(symbols: List<SourceSymbol>, parameters: List<TypeRef<*>>, part: String) {
            require(symbols.isEmpty() || symbols.size == parameters.size) { "$part formal identity count differs from signature" }
            symbols.zip(parameters).forEach { (symbol, type) ->
                require(symbol.type.sameType(type)) { "$part formal identity type differs from signature" }
            }
        }
        formals(readonlySymbols, readonlyParameters.map { it.type }, "Readonly")
        formals(normalSymbols, function.parameters().map { it.type() }, "Normal")
        val all = readonlySymbols + normalSymbols
        require(all.map { it.symbol }.distinct().size == all.size) { "Duplicate formal symbol identity" }
        require(all.map { it.name }.distinct().size == all.size) { "Duplicate formal parameter name" }
        require(
            defaultedReadonlyParameters.all { it in readonlyParameters.indices } &&
                defaultedNormalParameters.all { it in function.parameters().indices }
        ) { "Default parameter index is outside the signature" }
        if (prepared) {
            require(
                function.readonlyParameters().size == readonlyParameters.size &&
                    function.readonlyParameters().zip(readonlyParameters).all { (actual, expected) ->
                        actual.type().sameType(expected.type) && actual.mode() == expected.mode
                    }
            ) { "Prepared readonly parameters differ from the canonical function signature" }
            require(
                defaultedReadonlyParameters == readonlyDefaultExpressions.keys &&
                    defaultedNormalParameters == normalDefaultExpressions.keys
            ) { "Prepared defaults require bound expression templates" }
            val hasDefaults = readonlyDefaultExpressions.isNotEmpty() || normalDefaultExpressions.isNotEmpty()
            require(!hasDefaults || readonlySymbols.size == readonlyParameters.size) {
                "Prepared readonly defaults require formal identities"
            }
            require(!hasDefaults || normalSymbols.size == function.parameters().size) {
                "Prepared normal defaults require formal identities"
            }
        }
        val readonlyIds = readonlySymbols.mapIndexed { index, symbol -> symbol.symbol to index }.toMap()
        val normalIds = normalSymbols.mapIndexed { index, symbol -> symbol.symbol to index }.toMap()
        fun check(index: Int, expression: BoundExpr, readonly: Boolean) {
            val expected = if (readonly) readonlyParameters[index].type else function.parameters()[index].type()
            if (types.conversionRank(expression.type, expected) == null)
                throw SourceBindingFailure(expression.source, "Default type differs from the parameter signature")
            SourceExpressionReads.collect(expression).forEach { symbol ->
                val r = readonlyIds[symbol.symbol]
                val n = normalIds[symbol.symbol]
                val formal = r?.let { readonlySymbols[it] } ?: n?.let { normalSymbols[it] }
                if (formal != null && symbol != formal)
                    throw SourceBindingFailure(expression.source, "Default formal identity has inconsistent facts for '${symbol.name}'")
                if ((readonly && (n != null || r != null && r >= index || r == null && symbol.constant == null)) ||
                    (!readonly && n != null && n >= index)
                ) {
                    throw SourceBindingFailure(expression.source, "Default refers to an unavailable or later formal '${symbol.name}'")
                }
            }
        }
        readonlyDefaultExpressions.forEach { (index, expression) -> check(index, expression, true) }
        normalDefaultExpressions.forEach { (index, expression) -> check(index, expression, false) }
        preparedReadonly?.let { prepared ->
            if (prepared.arguments.size != readonlyParameters.size)
                throw SourceBindingFailure(prepared.source, "Prepared readonly arity differs from the concrete signature")
            prepared.arguments.zip(readonlyParameters).forEach { (argument, parameter) ->
                if (types.conversionRank(argument.type, parameter.type) == null)
                    throw SourceBindingFailure(argument.source, "Prepared readonly type differs from the concrete signature")
                SourceConstantFacts.validateClosed(argument.type, argument.value, types, argument.source)
            }
        }
    }
}

internal data class SourceParameter(
    val type: TypeRef<*>,
    val mode: ParamMode = ParamMode.VALUE,
    val inlineSignature: InlineSignature<*>? = null
)

internal data class SourceField(
    val owner: TypeRef<*>,
    val name: String,
    val type: TypeRef<*>,
    val writable: Boolean,
    val source: SourceSpan = SourceSpan.unknown(),
    val declaration: SourceFieldId? = null,
    val canonical: FieldRef<*>? = null,
    val receiver: TypeRef<*> = owner
)

/** Only traverses bound descriptions; neither call targets nor accessors are executed. */
private object SourceExpressionReads {
    fun collect(root: BoundExpr): List<SourceSymbol> {
        val result = arrayListOf<SourceSymbol>()
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<BoundExpr, Boolean>())
        lateinit var visit: (BoundExpr) -> Unit
        fun location(value: BoundLocation) {
            result.add(value.root)
            value.path.forEach { if (it is BoundLocationStep.Index) visit(it.expression) }
        }
        fun argument(value: BoundCallArgument) {
            when (value) {
                is BoundCallArgument.Value -> visit(value.expression)
                is BoundCallArgument.Reference -> location(value.location)
                is BoundCallArgument.Callback -> Unit // Syntax belongs to the later body binder.
            }
        }
        visit = { value ->
            if (seen.add(value)) when (val node = value.node) {
                is BoundExprNode.Read -> location(node.location)
                is BoundExprNode.Unary -> visit(node.operand)
                is BoundExprNode.Binary -> {
                    visit(node.left)
                    visit(node.right)
                }
                is BoundExprNode.Convert -> visit(node.value)
                is BoundExprNode.Field -> visit(node.receiver)
                is BoundExprNode.Index -> {
                    visit(node.receiver)
                    visit(node.index)
                }
                is BoundExprNode.Call -> {
                    node.sourceCall.receiver?.let(::location)
                    node.sourceCall.readonlyArguments.forEach(visit)
                    node.sourceCall.arguments.forEach(::argument)
                    node.sourceCall.evaluationOrder.forEach {
                        when (it) {
                            is SourceEvaluationArgument.Readonly -> visit(it.expression)
                            is SourceEvaluationArgument.Normal -> argument(it.argument)
                        }
                    }
                }
                is BoundExprNode.Literal, is BoundExprNode.Unsupported -> Unit
            }
        }
        visit(root)
        return result
    }
}

/** Validate the entire descriptor graph, including facts hidden inside defaults and callbacks. */
private class SourceSnapshotOwnership(private val types: SourceTypeCatalog) {
    private val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
    private fun type(type: TypeRef<*>) {
        require(types.owns(type)) { "Type '${type.name()}' is outside the source environment's canonical catalog" }
        if (seen.add(type)) type.inlineSignature()?.let(::signature)
    }
    private fun signature(descriptor: InlineSignature<*>) {
        if (!seen.add(descriptor)) return
        type(descriptor.returnType())
        descriptor.parameters().forEach { parameter ->
            type(parameter.type())
            parameter.inlineSignature()?.let(::signature)
        }
    }
    private fun constant(value: ConstantValue?) {
        when (value) {
            is ConstantValue.TypeValue -> type(value.type)
            is ConstantValue.Sequence -> value.elements.forEach(::constant)
            is ConstantValue.Record -> value.fields.values.forEach(::constant)
            else -> Unit
        }
    }
    fun symbol(symbol: SourceSymbol) {
        type(symbol.type)
        constant(symbol.constant)
    }
    fun field(field: SourceField) {
        type(field.owner)
        type(field.type)
        type(field.receiver)
        if (types.declarationsPrepared || field.canonical != null || field.declaration != null) {
            val canonical = types.sourceField(field.receiver, field.name)
            require(canonical != null && field == canonical && field.canonical === canonical.canonical) {
                "Source field is outside the environment's canonical catalog view"
            }
        }
    }
    fun function(function: SourceFunction) {
        if (!seen.add(function)) return
        function.declaredReceiver?.let(::type)
        function.declaredEntityReceiver?.let(::type)
        type(function.function.returnType())
        function.function.parameters().forEach { parameter ->
            type(parameter.type())
            parameter.inlineSignature()?.let(::signature)
        }
        function.function.readonlyParameters().forEach { parameter ->
            type(parameter.type())
            parameter.inlineSignature()?.let(::signature)
        }
        function.readonlyParameters.forEach { parameter ->
            type(parameter.type)
            parameter.inlineSignature?.let(::signature)
        }
        function.readonlyDefaultExpressions.values.forEach(::expression)
        function.normalDefaultExpressions.values.forEach(::expression)
        function.readonlySymbols.forEach(::symbol)
        function.normalSymbols.forEach(::symbol)
        function.preparedReadonly?.arguments?.forEach { argument ->
            type(argument.type)
            constant(argument.value)
        }
        function.validateDefaults(types)
    }
    private fun location(location: BoundLocation) {
        type(location.type)
        symbol(location.root)
        location.path.forEach { step ->
            when (step) {
                is BoundLocationStep.Field -> field(step.declaration)
                is BoundLocationStep.Index -> expression(step.expression)
            }
        }
    }
    private fun argument(argument: BoundCallArgument) {
        when (argument) {
            is BoundCallArgument.Value -> expression(argument.expression)
            is BoundCallArgument.Reference -> location(argument.location)
            is BoundCallArgument.Callback -> {
                signature(argument.callback.signature)
                type(argument.callback.callbackType)
                argument.callback.functionTarget?.let(::function)
            }
        }
    }
    private fun call(call: SourceCall) {
        function(call.target)
        call.receiver?.let(::location)
        call.readonlyArguments.forEach(::expression)
        call.arguments.forEach(::argument)
        call.evaluationOrder.forEach {
            when (it) {
                is SourceEvaluationArgument.Readonly -> expression(it.expression)
                is SourceEvaluationArgument.Normal -> argument(it.argument)
            }
        }
    }
    private fun expression(bound: BoundExpr) {
        if (!seen.add(bound)) return
        type(bound.type)
        constant(bound.constant)
        when (val node = bound.node) {
            is BoundExprNode.Literal -> constant(node.value)
            is BoundExprNode.Read -> location(node.location)
            is BoundExprNode.Unary -> expression(node.operand)
            is BoundExprNode.Binary -> {
                expression(node.left)
                expression(node.right)
            }
            is BoundExprNode.Convert -> {
                expression(node.value)
                type(node.target)
            }
            is BoundExprNode.Field -> {
                expression(node.receiver)
                field(node.field)
            }
            is BoundExprNode.Index -> {
                expression(node.receiver)
                expression(node.index)
            }
            is BoundExprNode.Call -> call(node.sourceCall)
            is BoundExprNode.Unsupported -> Unit
        }
    }
}

/** The binder consumes these frozen facts, never the mutable compiler descriptor returned by source(). */
