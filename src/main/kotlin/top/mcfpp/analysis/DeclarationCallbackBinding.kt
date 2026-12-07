package top.mcfpp.analysis

import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.library.syntax.lookupName
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.antlr.BranchNarrowing
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.core.lang.context.ContextCallbacks
import top.mcfpp.core.lang.context.ContextTypes
import top.mcfpp.library.syntax.DeclarationId
import top.mcfpp.library.syntax.Expression
import top.mcfpp.model.function.*
import top.mcfpp.type.*
import top.mcfpp.analysis.DeclarationBinding.Bound
import top.mcfpp.analysis.DeclarationBinding.Failure

/**
 * Declaration-time binding for a lambda literal. The runtime function-value lowering is a
 * later compiler boundary; this path only proves parameters/returns against a target type.
 */
private fun DeclarationBinding.bindLambda(syntax: Parser.InlineLambdaContext, expected: MCFPPType?): Bound {
    if (expected != null && expected !is MCFPPFunctionType)
        throw Failure("A lambda initializer requires a function type, not '${expected.typeName}'")
    val targets = if (expected == null) lambdaTargetCandidates(syntax) else emptyList()
    val binding = if (targets.isEmpty()) top.mcfpp.analysis.lambda.LambdaBinding.bind(
        syntax, expected as? MCFPPFunctionType, lambdaEnvironment())
    else top.mcfpp.analysis.lambda.LambdaBinding.bind(syntax, targets, lambdaEnvironment())
    return when (val bound = binding) {
        is top.mcfpp.analysis.lambda.LambdaBinding.Result.Bound ->
            Bound(bound.value.signature, declaredTypeText = bound.value.signature.typeName)
        is top.mcfpp.analysis.lambda.LambdaBinding.Result.Rejected ->
            throw Failure(bound.diagnostic.render())
    }
}

internal fun DeclarationBinding.bindInlineLambda(syntax: Parser.InlineLambdaContext, expected: MCFPPType?): Bound =
    if (expected !is MCFPPFunctionType && TemplateLiteralSupport.ambiguousObjectEntries(syntax) != null)
        ambiguousObjectLiteral(syntax, expected) else bindLambda(syntax, expected)

internal fun DeclarationBinding.lambdaEnvironmentImpl(): top.mcfpp.analysis.lambda.LambdaBinding.Environment {
    val scope = declarationScope
    val symbols = LinkedHashMap<String, MCFPPType>()
    declarationFunction?.scope?.let { lexical -> StorageAccess.visibleValues(lexical).forEach { symbols[it.identifier] = it.type } }
    var lexical: top.mcfpp.model.scope.FunctionScope? = declarationFunction?.scope
    while (lexical != null) {
        if (lexical is top.mcfpp.analysis.lambda.LambdaCaptureScope) {
            symbols.putAll(lexical.lexicalTypes())
            StorageAccess.visibleValues(declarationFunction!!.scope).asReversed()
                .forEach { symbols[it.identifier] = it.type }
            break
        }
        lexical = lexical.parent.firstOrNull() as? top.mcfpp.model.scope.FunctionScope
    }
    fields.forEach { (name, type) -> symbols[name] = type }
    values.forEach { (name, value) -> symbols[name] = value.type }
    declarationFunction?.normalParams?.forEach { symbols[it.identifier] = it.type }
    return top.mcfpp.analysis.lambda.LambdaBinding.Environment(
        caller = declarationFunction,
        scope = scope,
        resolveType = { syntax -> type(syntax) },
        functions = { name -> functionCandidates(name) },
        symbolTypes = symbols,
        // Named call tails reuse the same declaration lookup as every other call.
        callReturnType = { syntax ->
            try {
                call(syntax).type
            } catch (_: Failure) {
                null
            } catch (_: PreparationFactFailure) {
                null
            } catch (_: TypeSyntaxFailure) {
                null
            }
        },
        lambdaTargets = ::lambdaTargetCandidates,
        callReturnTypeWithArguments = { syntax, argumentTypes ->
            try {
                // The lambda owns these normal argument bindings. Reuse the same call
                // binder for overloads/readonly/generics without looking them up in
                // the creator's scope or evaluating their source expressions.
                call(syntax, argumentTypes = argumentTypes.takeIf { types -> types.all { it != null } }
                    ?.filterNotNull()).type
            } catch (_: Failure) {
                null
            } catch (_: PreparationFactFailure) {
                null
            } catch (_: TypeSyntaxFailure) {
                null
            }
        }
    )
}

internal fun DeclarationBinding.collectionPlanImpl(receiver: MCFPPType, call: top.mcfpp.analysis.lambda.LambdaCollections.Call) =
    top.mcfpp.analysis.lambda.LambdaCollections.plan(receiver, call, lambdaEnvironment()) { node, expected -> bind(node, expected).type }

internal fun DeclarationBinding.entityReadPlanImpl(reference: MCFPPType, call: top.mcfpp.core.lang.entity.EntityReadCallbacks.Call): top.mcfpp.analysis.lambda.LambdaBinding.BoundLambda {
    val receiver = (reference as? MCFPPReferenceType)?.valueType ?: reference
    val callback = call.signature
    val syntax = call.lambda()
    val explicit = syntax.lambdaParameterList()?.lambdaParameter().orEmpty()
    if (explicit.isNotEmpty() && explicit.size != 1) throw Failure("tryRead callback expects one parameter")
    val parameters = if (explicit.isEmpty()) mapOf("it" to Bound(receiver)) else {
        val parameter = explicit.single()
        val declared = parameter.type()?.let(::type)
        if (declared != null && TypeRelations.resolveImplicitConversion(receiver, declared) == null)
            throw Failure("tryRead passes '$receiver', incompatible with callback parameter '$declared'")
        mapOf(parameter.Identifier().canonicalName to Bound(declared ?: receiver))
    }
    val nested = arrayListOf<ContextCallbacks.Plan>()
    val lexical = withContextValues(parameters, nested,
        declarations = callbackDeclarations(syntax, parameters.values.single())).bindContextBody(syntax)
    val environment = ContextCallbacks.environment(lexical.lambdaEnvironment(), nested)
    return when (val result = top.mcfpp.analysis.lambda.LambdaBinding.bind(syntax, callback, environment)) {
        is top.mcfpp.analysis.lambda.LambdaBinding.Result.Bound -> result.value
        is top.mcfpp.analysis.lambda.LambdaBinding.Result.Rejected -> throw Failure(result.diagnostic.render())
    }
}

internal fun DeclarationBinding.contextPlanImpl(receiver: MCFPPType, call: ContextCallbacks.Call,
                         receiverFacts: top.mcfpp.lib.EntityFacts? = null): ContextCallbacks.Plan {
    val callback = ContextCallbacks.target(receiver, call, ambientExecutorFacts != null, ambientContextType)
    val operands = call.operands().map { expression(it) }
    val executorFacts = when (ContextCallbacks.operation(call)) {
        ContextCallbacks.Operation.ENTITY, ContextCallbacks.Operation.ENTITY_AT ->
            top.mcfpp.core.lang.entity.EntityMembers.facts(receiver, receiverFacts) ?: top.mcfpp.lib.EntityFacts.SINGLE
        ContextCallbacks.Operation.RELATION -> top.mcfpp.lib.EntityFacts.SINGLE
        ContextCallbacks.Operation.SUMMON -> top.mcfpp.core.lang.context.ContextEntryOperations.summonedFacts(
            top.mcfpp.core.lang.context.ContextEntryOperations.knownResourceId(operands.singleOrNull()?.constant))
        else -> ambientExecutorFacts
    }
    val nested = arrayListOf<ContextCallbacks.Plan>()
    val binding = bindContextCallback(call.name, call.lambda(), callback, executorFacts, nested)
    val predicate = call.predicate()?.let { syntax ->
        val signature = MCFPPFunctionType(callback.parameters, MCFPPBaseType.Bool)
        ContextCallbacks.Predicate(syntax, bindContextCallback(call.name, syntax, signature, executorFacts, nested))
    }
    return ContextCallbacks.Plan(call, receiver, ContextCallbacks.operation(call), ContextCallbacks.relation(call),
        callback, binding, nested, predicate).also { contextPlans += it }
}

private fun DeclarationBinding.bindContextCallback(name: String, syntax: Parser.InlineLambdaContext,
                                                  callback: MCFPPFunctionType, executorFacts: top.mcfpp.lib.EntityFacts?,
                                                  nested: MutableList<ContextCallbacks.Plan>): top.mcfpp.analysis.lambda.LambdaBinding.BoundLambda {
    val explicit = syntax.lambdaParameterList()?.lambdaParameter().orEmpty()
    if (explicit.isNotEmpty() && explicit.size != 1)
        throw Failure("Context '$name' callback expects one parameter, found ${explicit.size}")
    val parameters = if (explicit.isEmpty()) mapOf("it" to Bound(callback.parameters.single(), entityFacts = executorFacts)) else {
        val parameter = explicit.single()
        val declared = parameter.type()?.let { ContextTypes.named(it.text) ?: type(it) }
        if (declared != null && !TypeRelations.isSubtype(callback.parameters.single(), declared))
            throw Failure("Context '$name' passes '${callback.parameters.single()}', incompatible with callback parameter '$declared'")
        mapOf(parameter.Identifier().canonicalName to Bound(declared ?: callback.parameters.single(), entityFacts = executorFacts))
    }
    val lexical = withContextValues(parameters, nested, executorFacts,
        callbackDeclarations(syntax, parameters.values.single()), callback.parameters.single())
    val body = lexical.bindContextBody(syntax)
    val environment = ContextCallbacks.environment(body.lambdaEnvironment(), nested)
    return when (val result = top.mcfpp.analysis.lambda.LambdaBinding.bind(syntax, callback, environment)) {
        is top.mcfpp.analysis.lambda.LambdaBinding.Result.Bound -> result.value
        is top.mcfpp.analysis.lambda.LambdaBinding.Result.Rejected -> throw Failure(result.diagnostic.render())
    }
}

/** Callback preparation owns facts for these exact parameter declarations before runtime adapters exist. */
private fun DeclarationBinding.callbackDeclarations(syntax: Parser.InlineLambdaContext, parameter: Bound): Map<DeclarationId, Bound> =
    (StructuredBodyContexts.origin(syntax)?.node as? Expression.Lambda)?.parameters.orEmpty().associateWith { parameter }

internal fun DeclarationBinding.poolCallback(receiver: MCFPPType, call: top.mcfpp.core.lang.pool.PoolCallbacks.Call): top.mcfpp.analysis.lambda.LambdaBinding.BoundLambda {
    val syntax = call.lambda()
    val handle = call.handle
    if (call.operation == top.mcfpp.core.lang.pool.PoolCallbacks.Operation.ENTRY &&
        (handle == null || expression(handle).type != top.mcfpp.core.lang.pool.PoolTypes.handleType()))
        throw Failure("withEntry expects a PoolHandle and a synchronous inline callback")
    val parameter = top.mcfpp.core.lang.pool.PoolCallbacks.parameter(receiver, call)
    val name = syntax.lambdaParameterList()?.lambdaParameter()?.singleOrNull()?.Identifier()?.canonicalName ?: "it"
    val nested = arrayListOf<ContextCallbacks.Plan>()
    val bound = Bound(parameter)
    val lexical = withContextValues(mapOf(name to bound), nested, top.mcfpp.lib.EntityFacts.SINGLE,
        callbackDeclarations(syntax, bound), ContextTypes.EntityExecutionContext).bindContextBody(syntax)
    val environment = ContextCallbacks.environment(lexical.lambdaEnvironment(), nested)
    val binding = if (call.operation == top.mcfpp.core.lang.pool.PoolCallbacks.Operation.QUERY)
        top.mcfpp.analysis.lambda.LambdaBinding.bindWithParameterTypes(syntax, listOf(parameter), environment)
    else top.mcfpp.analysis.lambda.LambdaBinding.bind(syntax, MCFPPFunctionType(listOf(parameter), MCFPPPrivateType.Void), environment)
    return when (binding) {
        is top.mcfpp.analysis.lambda.LambdaBinding.Result.Bound -> binding.value
        is top.mcfpp.analysis.lambda.LambdaBinding.Result.Rejected -> throw Failure(binding.diagnostic.render())
    }
}

/** Source order and block scopes matter for local aliases and shadowed context names. */
private fun DeclarationBinding.bindContextBody(syntax: Parser.InlineLambdaContext): DeclarationBinding {
    data class Refinement(val name: String, val declaration: DeclarationId?)
    fun refinements(lexical: DeclarationBinding, condition: Parser.ConditionExpressionContext) =
        BranchNarrowing.condition<Refinement>(condition, predicate@{ call ->
            val original = call.parent as? Parser.VarContext
            if (original?.parent is Parser.SelectorContext) return@predicate ControlFlowNarrowing.Facts()
            val target = (StructuredBindings.functions(call.namespaceID(), lexical.declarationFunction)
                ?: lexical.functionCandidates(call.namespaceID().lookupName)).singleOrNull()?.typePredicate
                ?: return@predicate ControlFlowNarrowing.Facts()
            val subject = BranchNarrowing.predicateSubject(call, target.parameter)
                ?: return@predicate ControlFlowNarrowing.Facts()
            val name = subject.Identifier().canonicalName
            val frame = StructuredBindings.name(subject, lexical.declarationFunction) as? StructuredNameBinding.Frame
            val value = frame?.let { lexical.contextDeclarations[it.declaration] } ?: lexical.values[name]
                ?: return@predicate ControlFlowNarrowing.Facts()
            ControlFlowNarrowing.typePredicate(Refinement(name, frame?.declaration), value.type, target.target)
        }, { _, _, _ -> ControlFlowNarrowing.Facts() }).representable()

    fun narrowed(lexical: DeclarationBinding, facts: Map<Refinement, MCFPPType>): DeclarationBinding {
        val names = linkedMapOf<String, Bound>()
        val declarations = linkedMapOf<DeclarationId, Bound>()
        for ((subject, type) in facts) {
            val original = subject.declaration?.let(lexical.contextDeclarations::get) ?: lexical.values[subject.name] ?: continue
            val refined = original.copy(type = type, declaredTypeText = null)
            names[subject.name] = refined
            subject.declaration?.let { declarations[it] = refined }
        }
        return lexical.withContextValues(names, declarations = declarations)
    }

    fun sequence(nodes: List<ParseTree>, initial: DeclarationBinding,
                 initialFacts: Map<Refinement, MCFPPType> = emptyMap()): DeclarationBinding {
        var lexical = initial
        var facts = initialFacts
        fun block(node: Parser.BlockContext, active: DeclarationBinding, assumptions: Map<Refinement, MCFPPType>) {
            sequence(node.curlBlock()?.statement() ?: listOfNotNull(node.statement()), active, assumptions)
        }
        fun check(node: ParseTree, active: DeclarationBinding) {
            when (node) {
                is Parser.ExpressionContext -> active.bind(node)
                is Parser.ConditionExpressionContext -> active.bind(node)
                is Parser.VarWithSelectorContext -> active.bind(node)
                is Parser.InlineLambdaContext -> Unit
                is Parser.IfStatementContext -> {
                    var remaining = active
                    val branches = listOf(node.conditionExpression() to node.block()) +
                        node.elseIfStatement().map { it.conditionExpression() to it.block() }
                    for ((condition, body) in branches) {
                        remaining.bind(condition)
                        val branch = refinements(remaining, condition)
                        block(body, remaining, branch.whenTrue)
                        remaining = narrowed(remaining, branch.whenFalse)
                    }
                    node.elseStatement()?.let { block(it.block(), remaining, emptyMap()) }
                }
                is Parser.CurlBlockContext -> sequence(node.statement(), active)
                is Parser.BlockContext -> node.curlBlock()?.let { sequence(it.statement(), active) }
                    ?: node.statement()?.let { sequence(listOf(it), active) }
                else -> for (index in 0 until node.childCount) check(node.getChild(index), active)
            }
        }
        for (node in nodes) {
            val active = narrowed(lexical, facts)
            val commandBlock = (node as? Parser.StatementContext)?.commandBlock()
            if (commandBlock != null) {
                lexical = sequence(commandBlock.statement(), lexical)
                continue
            }
            val declaration = (node as? Parser.StatementContext)?.fieldDeclaration()
            if (declaration != null) {
                val declared = declaration.type()?.let { ContextTypes.named(it.text) ?: active.type(it) }
                val initializer = declaration.expression()?.let { active.bind(it, declared) }
                if (declared != null && initializer != null &&
                    TypeRelations.resolveImplicitConversion(initializer.type, declared) == null)
                    throw Failure("Context callback local '${declaration.Identifier().canonicalName}' cannot assign '${initializer.type}' to '$declared'")
                val bound = initializer?.let { if (declared != null) lexical.constrain(it, declared) else it }
                    ?: declared?.let { Bound(it) }
                    ?: throw Failure("Context callback local '${declaration.Identifier().canonicalName}' requires a type or initializer")
                val fact = bound
                val identities = StructuredBodyContexts.declaration(declaration)?.let { mapOf(it to fact) }.orEmpty()
                val name = declaration.Identifier().canonicalName
                lexical = lexical.withContextValues(mapOf(name to fact), declarations = identities)
                facts = facts.filterKeys { it.name != name }
            } else {
                check(node, active)
                val changed = BranchNarrowing.mutations(node, facts.keys.mapTo(hashSetOf()) { it.name })
                facts = facts.filterKeys { it.name !in changed }
            }
        }
        return lexical
    }
    val body = syntax.lambdaBody()
    return sequence(top.mcfpp.syntax.LambdaBodySyntax.statements(body) + listOfNotNull(top.mcfpp.syntax.LambdaBodySyntax.tail(body)), this)
}
