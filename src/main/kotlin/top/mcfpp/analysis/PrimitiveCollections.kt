package top.mcfpp.analysis

import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.analysis.lambda.BuiltinCollectionMember
import top.mcfpp.analysis.lambda.LambdaBinding
import top.mcfpp.analysis.lambda.LambdaCollections
import top.mcfpp.analysis.lambda.LambdaLowering
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.StructuredBodyContexts
import top.mcfpp.model.scope.FileScope
import top.mcfpp.model.scope.FunctionScope
import top.mcfpp.type.*
import top.mcfpp.util.TempPool

/** Specialize ordinary collection bodies to a statically bound callback before Typed IR lowering. */
internal class PrimitiveCollections {
    data class Bound(val traversal: Function, val callback: Function, val captures: List<String>)

    private data class Site(val owner: SymbolId, val syntax: Parser.SelectorContext, val types: List<TypeId>)
    private val specializations = linkedMapOf<Site, Bound>()
    private val traversals = linkedMapOf<SymbolId, Bound>()
    private val callbacks = linkedMapOf<SymbolId, Bound>()

    fun bind(owner: Function, site: Parser.SelectorContext, receiver: MCFPPType, call: LambdaCollections.Call,
             lexical: Map<String, MCFPPType>): Bound? {
        val expression = call.arguments.lastOrNull()
        val lambda = (expression as? Parser.InlineLambdaContext)
            ?: (expression as? Parser.ExpressionContext)?.primary()?.inlineLambda() ?: return null
        if (StructuredBodyContexts.body(lambda) != null) return null
        val binding = DeclarationBinding(owner, emptyMap(), values = lexical.mapValues { DeclarationBinding.Bound(it.value) })
        val plan = binding.collectionPlan(receiver, call)
        val callbackType = plan.parameters.last().type as? MCFPPFunctionType ?: return null
        if (callbackType.contexts.isNotEmpty()) return null
        val callback = (LambdaBinding.bind(lambda, callbackType, binding.lambdaEnvironment())
            as? LambdaBinding.Result.Bound)?.value ?: return null
        val parameters = callback.parameters.mapTo(hashSetOf()) { it.name }
        val reads = referencedNames(lambda.lambdaBody())
        val captures = lexical.filterKeys { it in reads && it !in parameters }
        if (captures.values.any { it !in PrimitiveTypes.scalarFrameArguments }) return null
        val key = Site(owner.declarationId, site, listOf(receiver.typeId) +
            plan.parameters.map { it.type.typeId } + captures.values.map { it.typeId })
        return specializations[key] ?: run {
            val callbackBody = LambdaLowering.sourceBody(lambda, callback) ?: return null
            val target = generated(owner, "collection_callback", callbackBody, callback.resultType)
            callback.parameters.forEach { target.appendNormalParam(it.type, it.name) }
            captures.values.forEachIndexed { index, type -> target.appendNormalParam(type, captureName(index)) }
            target.buildParamVar()
            for (index in captures.values.indices) {
                val variable = requireNotNull(target.scope.getVar(captureName(index)))
                val storage = StorageAccess.ensure(variable)
                val readonly = requireNotNull(variable.symbol).copy(readonly = true)
                variable.symbol = readonly
                storage.data.declarations[storage.place] = readonly
            }

            val parser = Parser(CommonTokenStream(mcfppLexer(CharStreams.fromString(
                "{ ${plan.body.replace("}", "}\n")} }", "standard ${call.name}"
            ))))
            val body = parser.curlBlock()
            if (parser.numberOfSyntaxErrors != 0) return null
            val traversal = generated(owner, "collection_${call.name}", body, plan.helperResult)
            traversal.scope.putType("CollectionResult", plan.result, true)
            traversal.appendNormalParam(receiver, "source")
            plan.parameters.dropLast(1).forEach { traversal.appendNormalParam(it.type, it.name) }
            captures.values.forEachIndexed { index, type -> traversal.appendNormalParam(type, captureName(index)) }
            traversal.buildParamVar()
            Bound(traversal, target, captures.keys.toList()).also {
                specializations[key] = it
                traversals[traversal.declarationId] = it
                callbacks[target.declarationId] = it
            }
        }
    }

    fun callback(function: Function, name: String): Bound? =
        traversals[function.declarationId]?.takeIf { name == "callback" }

    fun captureAliases(function: Function): Map<String, String> = callbacks[function.declarationId]
        ?.captures?.mapIndexed { index, name -> name to captureName(index) }?.toMap().orEmpty()

    fun functions(): List<Function> = specializations.values.flatMap { listOf(it.traversal, it.callback) }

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
                is Parser.VarWithSuffixContext -> add(node.Identifier().text)
                is Parser.FunctionCallContext -> add(node.namespaceID().text)
            }
            repeat(node.childCount) { visit(node.getChild(it)) }
        }
        visit(body)
    }

    companion object {
        fun captureName(index: Int) = "mcfpp-capture-$index"
    }
}

internal fun PrimitiveLowering.collectionSelection(receiver: ValueRef, site: Parser.SelectorContext,
                                                    trailing: Parser.InlineLambdaContext?): ValueRef? {
    val type = types[receiver.type]
    if (type !is MCFPPListType && type !is MCFPPImmutableListType) return null
    val call = LambdaCollections.selector(site, trailing) ?: return null
    if (BuiltinCollectionMember.entries.none { it.memberName == call.name }) return null
    val bound = try {
        preparedBodies.collections.bind(function, site, type, call, visible.mapValues { types.getValue(it.value.declaredType) })
    } catch (_: DeclarationBinding.Failure) {
        null
    } ?: unsupported(Fallback.LAMBDA_CALL, site)
    val arguments = listOf(receiver) + call.arguments.dropLast(1).map { boundValue(expression(it)) } +
        bound.captures.map { read(lookup(it), site) }
    return emitCall(site, bound.traversal, arguments, bound.traversal.returnType, Effect.Unknown)
}

internal fun PrimitiveLowering.collectionCallback(site: Parser.FunctionCallContext): ValueRef? {
    val bound = preparedBodies.collections.callback(function, site.namespaceID().text) ?: return null
    val arguments = site.arguments().normalArgs().expressionList()?.expression().orEmpty()
        .map { boundValue(expression(it)) } +
        bound.captures.indices.map { read(lookup(PrimitiveCollections.captureName(it)), site) }
    val converted = arguments.zip(bound.callback.normalParams) { value, parameter -> promote(value, parameter.type.typeId) }
    return emitCall(site, bound.callback, converted, bound.callback.returnType, Effect.Unknown)
}
