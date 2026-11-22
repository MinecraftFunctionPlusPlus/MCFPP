package top.mcfpp.analysis

import org.antlr.v4.runtime.tree.ParseTree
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
    val callback = top.mcfpp.core.lang.entity.EntityReadCallbacks.signature(receiver)
    val syntax = call.lambda()
    val explicit = syntax.lambdaParameterList()?.lambdaParameter().orEmpty()
    if (explicit.isNotEmpty() && explicit.size != 1) throw Failure("tryRead callback expects one parameter")
    val parameters = if (explicit.isEmpty()) mapOf("it" to Bound(receiver)) else {
        val parameter = explicit.single()
        val declared = parameter.type()?.let(::type)
        if (declared != null && TypeRelations.resolveImplicitConversion(receiver, declared) == null)
            throw Failure("tryRead passes '$receiver', incompatible with callback parameter '$declared'")
        mapOf(parameter.Identifier().text to Bound(declared ?: receiver))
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
    val executorFacts = when (ContextCallbacks.operation(call)) {
        ContextCallbacks.Operation.ENTITY, ContextCallbacks.Operation.ENTITY_AT -> receiverFacts ?: top.mcfpp.lib.EntityFacts.SINGLE
        ContextCallbacks.Operation.RELATION -> top.mcfpp.lib.EntityFacts.SINGLE
        ContextCallbacks.Operation.SUMMON -> top.mcfpp.lib.EntityFacts.SINGLE
        else -> ambientExecutorFacts
    }
    call.operands().forEach { expression(it) }
    val syntax = call.lambda()
    val explicit = syntax.lambdaParameterList()?.lambdaParameter().orEmpty()
    if (explicit.isNotEmpty() && explicit.size != 1)
        throw Failure("Context '${call.name}' callback expects one parameter, found ${explicit.size}")
    val parameters = if (explicit.isEmpty()) mapOf("it" to Bound(callback.parameters.single(), entityFacts = executorFacts)) else {
        val parameter = explicit.single()
        val declared = parameter.type()?.let { ContextTypes.named(it.text) ?: type(it) }
        if (declared != null && !TypeRelations.isSubtype(callback.parameters.single(), declared))
            throw Failure("Context '${call.name}' passes '${callback.parameters.single()}', incompatible with callback parameter '$declared'")
        mapOf(parameter.Identifier().text to Bound(declared ?: callback.parameters.single(), entityFacts = executorFacts))
    }
    val nested = arrayListOf<ContextCallbacks.Plan>()
    val lexical = withContextValues(parameters, nested, executorFacts,
        callbackDeclarations(syntax, parameters.values.single()), callback.parameters.single())
    val body = lexical.bindContextBody(syntax)
    val environment = ContextCallbacks.environment(body.lambdaEnvironment(), nested)
    val binding = when (val result = top.mcfpp.analysis.lambda.LambdaBinding.bind(syntax, callback, environment)) {
        is top.mcfpp.analysis.lambda.LambdaBinding.Result.Bound -> result.value
        is top.mcfpp.analysis.lambda.LambdaBinding.Result.Rejected -> throw Failure(result.diagnostic.render())
    }
    return ContextCallbacks.Plan(call, receiver, ContextCallbacks.operation(call), ContextCallbacks.relation(call),
        callback, binding, nested).also { contextPlans += it }
}

/** Callback preparation owns facts for these exact parameter declarations before runtime adapters exist. */
private fun DeclarationBinding.callbackDeclarations(syntax: Parser.InlineLambdaContext, parameter: Bound): Map<DeclarationId, Bound> =
    (StructuredBodyContexts.origin(syntax)?.node as? Expression.Lambda)?.parameters.orEmpty().associateWith { parameter }

/** Source order and block scopes matter for local aliases and shadowed context names. */
private fun DeclarationBinding.bindContextBody(syntax: Parser.InlineLambdaContext): DeclarationBinding {
    fun sequence(nodes: List<ParseTree>, initial: DeclarationBinding): DeclarationBinding {
        var lexical = initial
        fun check(node: ParseTree, active: DeclarationBinding) {
            when (node) {
                is Parser.ExpressionContext -> active.bind(node)
                is Parser.ConditionExpressionContext -> active.bind(node)
                is Parser.VarWithSelectorContext -> active.bind(node)
                is Parser.InlineLambdaContext -> Unit
                is Parser.CurlBlockContext -> sequence(node.statement(), active)
                is Parser.BlockContext -> node.curlBlock()?.let { sequence(it.statement(), active) }
                    ?: node.statement()?.let { sequence(listOf(it), active) }
                else -> for (index in 0 until node.childCount) check(node.getChild(index), active)
            }
        }
        for (node in nodes) {
            val commandBlock = (node as? Parser.StatementContext)?.commandBlock()
            if (commandBlock != null) {
                lexical = sequence(commandBlock.statement(), lexical)
                continue
            }
            val declaration = (node as? Parser.StatementContext)?.fieldDeclaration()
            if (declaration != null) {
                val declared = declaration.type()?.let { ContextTypes.named(it.text) ?: lexical.type(it) }
                val initializer = declaration.expression()?.let { lexical.bind(it, declared) }
                if (declared != null && initializer != null &&
                    TypeRelations.resolveImplicitConversion(initializer.type, declared) == null)
                    throw Failure("Context callback local '${declaration.Identifier().text}' cannot assign '${initializer.type}' to '$declared'")
                val bound = initializer?.let { if (declared != null) lexical.constrain(it, declared) else it }
                    ?: declared?.let { Bound(it) }
                    ?: throw Failure("Context callback local '${declaration.Identifier().text}' requires a type or initializer")
                val fact = bound.copy(entityAddress = false)
                val identities = StructuredBodyContexts.declaration(declaration)?.let { mapOf(it to fact) }.orEmpty()
                lexical = lexical.withContextValues(mapOf(declaration.Identifier().text to fact), declarations = identities)
            } else check(node, lexical)
        }
        return lexical
    }
    val body = syntax.lambdaBody()
    return sequence(body.statement() + listOfNotNull(body.lambdaTailExpression()?.expression()), this)
}
