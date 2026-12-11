package top.mcfpp.analysis

import top.mcfpp.antlr.positionalArguments
import top.mcfpp.antlr.inlineLambda

import top.mcfpp.library.syntax.lookupName
import top.mcfpp.library.syntax.canonicalName
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.analysis.lambda.LambdaBinding
import top.mcfpp.analysis.lambda.LambdaCollections
import top.mcfpp.analysis.lambda.LambdaLowering
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.GenericFunction
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.scope.FileScope
import top.mcfpp.model.scope.FunctionScope
import top.mcfpp.type.*
import top.mcfpp.util.TempPool

/** Specialize ordinary collection bodies to a statically bound callback before Typed IR lowering. */
internal class PrimitiveCollections {
    data class Callback(val target: Function, val captures: Map<String, String>)
    data class Bound(val traversal: Function, val arguments: List<Int>, val captures: Map<String, String>,
                     val callbacks: Map<String, Callback>, val narrowsFilter: Boolean)

    private data class Site(val owner: SymbolId, val syntax: Parser.SelectorContext, val types: List<TypeId>)
    private val specializations = linkedMapOf<Site, Bound>()
    private val traversals = linkedMapOf<SymbolId, Bound>()
    private val generatedCallbacks = linkedMapOf<SymbolId, Callback>()

    fun bind(owner: Function, site: Parser.SelectorContext, receiver: MCFPPType, call: LambdaCollections.Call,
             lexical: Map<String, MCFPPType>, binding: DeclarationBinding, plan: LambdaCollections.Plan,
             narrowsFilter: Boolean): Bound? {
        val key = Site(owner.declarationId, site, listOf(receiver.typeId, plan.result.typeId) +
            plan.parameters.map { it.type.typeId } + lexical.values.map { it.typeId })
        return specializations[key] ?: run {
            val environment = binding.lambdaEnvironment()
            val captures = linkedMapOf<String, String>()
            val callbacks = linkedMapOf<String, Callback>()
            val arguments = arrayListOf<Int>()
            for ((index, parameter) in plan.parameters.withIndex()) {
                if (parameter.name !in LambdaCollections.callbackParameters) {
                    arguments += index
                    continue
                }
                val signature = parameter.type as MCFPPFunctionType
                if (signature.contexts.isNotEmpty()) return null
                val expression = call.arguments[index]
                val lambda = LambdaCollections.inlineLambda(expression)
                callbacks[parameter.name] = if (lambda == null) {
                    val name = LambdaCollections.functionReference(expression)?.takeUnless { it in lexical } ?: return null
                    val candidates = environment.functions(name).filter {
                        it.ownerType == Function.Companion.OwnerType.NONE && it !is GenericFunction && it !is NativeFunction
                    }
                    val reference = LambdaBinding.resolveReference(name, signature, candidates, expression)
                        as? LambdaBinding.Result.Bound ?: return null
                    Callback(reference.value.function, emptyMap())
                } else bindLambda(owner, lambda, signature, environment, lexical, captures) ?: return null
            }

            val source = if (call.name == "toImmutableList")
                "var output: CollectionOutput = []; for (entry : source) { output.add(entry); } return output as CollectionResult;"
            else plan.body
            val parser = Parser(CommonTokenStream(mcfppLexer(CharStreams.fromString(
                "{ ${source.replace("}", "}\n")} }", "standard ${call.name}"
            ))))
            val body = parser.curlBlock()
            if (parser.numberOfSyntaxErrors != 0) return null
            val traversal = generated(owner, "collection_${call.name}", body, plan.result)
            traversal.scope.putType("CollectionResult", plan.result, true)
            traversal.scope.putType("CollectionOutput", plan.helperResult, true)
            traversal.appendNormalParam(receiver, "source")
            arguments.map(plan.parameters::get).forEach { traversal.appendNormalParam(it.type, it.name) }
            captures.forEach { (name, alias) -> traversal.appendNormalParam(lexical.getValue(name), alias) }
            traversal.buildParamVar()
            Bound(traversal, arguments, captures, callbacks, narrowsFilter).also {
                specializations[key] = it
                traversals[traversal.declarationId] = it
            }
        }
    }

    private fun bindLambda(owner: Function, lambda: Parser.InlineLambdaContext, signature: MCFPPFunctionType,
                           environment: LambdaBinding.Environment, lexical: Map<String, MCFPPType>,
                           traversalCaptures: MutableMap<String, String>): Callback? {
        val bound = (LambdaBinding.bind(lambda, signature, environment) as? LambdaBinding.Result.Bound)?.value ?: return null
        val parameters = bound.parameters.mapTo(hashSetOf()) { it.name }
        val reads = referencedNames(lambda.lambdaBody())
        val capturedTypes = lexical.filterKeys { it in reads && it !in parameters }
        if (capturedTypes.values.any { !PrimitiveTypes.scalarCallbackCapture(it) }) return null
        val body = LambdaLowering.sourceBody(lambda, bound) ?: return null
        val target = generated(owner, "collection_callback", body, bound.resultType)
        bound.parameters.forEach { target.appendNormalParam(it.type, it.name) }
        val captures = capturedTypes.mapValues { (name, type) ->
            traversalCaptures.getOrPut(name) { "mcfpp-capture-${traversalCaptures.size}" }.also {
                target.appendNormalParam(type, it)
            }
        }
        target.buildParamVar()
        target.typePredicate = TypePredicateInference.lambda(owner, lambda, bound)
        for (alias in captures.values) {
            val variable = requireNotNull(target.scope.getVar(alias))
            val storage = StorageAccess.ensure(variable)
            val readonly = requireNotNull(variable.symbol).copy(readonly = true)
            variable.symbol = readonly
            storage.data.declarations[storage.place] = readonly
        }
        return Callback(target, captures).also { generatedCallbacks[target.declarationId] = it }
    }

    fun callback(function: Function, name: String): Callback? = traversals[function.declarationId]?.callbacks?.get(name)

    fun borrowsListElements(function: Function, effects: Map<SymbolId, Effect>): Boolean =
        traversals[function.declarationId]?.takeUnless { it.narrowsFilter }?.callbacks?.values
            ?.all { effects[it.target.declarationId] == Effect.Pure } == true

    fun captureAliases(function: Function): Map<String, String> = generatedCallbacks[function.declarationId]?.captures.orEmpty()

    fun functions(): List<Function> = traversals.values.map { it.traversal } + generatedCallbacks.values.map { it.target }

    fun unpreparedTargets(reachable: Set<SymbolId>, graph: Map<SymbolId, TypedIR>): Boolean =
        traversals.values.any { bound -> bound.traversal.declarationId in reachable &&
            bound.callbacks.values.any { it.target.declarationId !in graph } }

    private fun generated(owner: Function, name: String, body: Parser.CurlBlockContext, result: MCFPPType): Function =
        Function(TempPool.getFunctionIdentify(name), owner.namespace, body).apply {
            returnType = result
            isDerivedImplementation = true
            declarationFile = owner.declarationFile
            declarationEnvironment = owner.declarationEnvironment
            scope = FunctionScope(owner.scope.parent.filterIsInstance<FileScope>())
            contextParametersPrepared = true
        }

    private fun referencedNames(body: ParseTree): Set<String> = buildSet {
        fun visit(node: ParseTree) {
            when (node) {
                is Parser.VarWithSuffixContext -> add(node.Identifier().canonicalName)
                is Parser.FunctionCallContext -> add(node.namespaceID().lookupName)
            }
            repeat(node.childCount) { visit(node.getChild(it)) }
        }
        visit(body)
    }

}

internal fun PrimitiveLowering.collectionSelection(receiver: ValueRef, site: Parser.SelectorContext,
                                                    trailing: Parser.InlineLambdaContext?, filterTraversal: Boolean = false): ValueRef? {
    val type = types[receiver.type]
    if (type !is MCFPPListType && type !is MCFPPImmutableListType) return null
    val expected = expectedCollectionResult?.takeIf { it.first === site }?.second
    val call = LambdaCollections.selector(site, trailing)?.copy(expectedResult = expected) ?: return null
    if (filterTraversal && call.name != "filter" || !filterTraversal && call.name !in LambdaCollections.listMembers) return null
    val lexical = visible.mapValues { types.getValue(it.value.declaredType) }
    val binding = DeclarationBinding(function, emptyMap(), values = lexical.mapValues { DeclarationBinding.Bound(it.value) })
    if (filterTraversal && !LambdaCollections.usesFilterTraversal(type, call, binding.lambdaEnvironment())) return null
    val bound = try {
        val plan = binding.collectionPlan(type, call)
        val narrowsFilter = filterTraversal && plan.result != MCFPPListType((type as MCFPPTypeWithGeneric).generic.single())
        preparedBodies.collections.bind(function, site, type, call, lexical, binding, plan, narrowsFilter)
    } catch (_: DeclarationBinding.Failure) {
        null
    } ?: unsupported(Fallback.LAMBDA_CALL, site)
    val arguments = listOf(receiver) + bound.arguments.map { boundValue(expression(call.arguments[it])) } +
        bound.captures.keys.map { read(lookup(it), site) }
    return emitCall(site, bound.traversal, arguments, bound.traversal.returnType, Effect.Unknown)
}

internal fun PrimitiveLowering.collectionCallback(site: Parser.FunctionCallContext): ValueRef? {
    val bound = preparedBodies.collections.callback(function, site.namespaceID().lookupName) ?: return null
    val arguments = site.arguments().normalArgs().positionalArguments().orEmpty()
        .map { boundValue(expression(it)) } +
        bound.captures.values.map { read(lookup(it), site) }
    recordTypePredicate(site, bound.target.typePredicate, arguments)
    val converted = arguments.zip(bound.target.normalParams) { value, parameter -> promote(value, parameter.type.typeId) }
    return emitCall(site, bound.target, converted, bound.target.returnType, Effect.Unknown)
}
