package top.mcfpp.mni.expand

import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.lambda.LambdaBinding
import top.mcfpp.analysis.lambda.LambdaCollections
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.core.lang.Var
import top.mcfpp.mni.expand.MacroCallSession.runtimeTraversal
import top.mcfpp.type.*

/** Use the runtime function-value ABI only when the selected macro receives a dynamic callback. */
internal object CollectionRuntimeCall {
    fun contextual(receiver: MCFPPType, syntax: P.FunctionCallContext, binding: DeclarationBinding)
        : Pair<LambdaCollections.Call, LambdaCollections.Plan>? {
        val name = syntax.namespaceID().text
        if (name !in setOf("map", "filter", "fold") || receiver !is MCFPPListType && receiver !is MCFPPImmutableListType) return null
        val call = LambdaCollections.arguments(name, syntax.arguments(), null)
        val callback = call.arguments.lastOrNull()?.let(LambdaCollections::functionReference) ?: return null
        val environment = binding.lambdaEnvironment()
        val local = environment.symbolTypes[callback]
        val signatures = if (local != null) listOfNotNull(local as? MCFPPFunctionType)
            else environment.functions(callback).mapNotNull(LambdaBinding::functionType)
        if (signatures.isEmpty() || signatures.any { it.contexts.isEmpty() }) return null
        return call to binding.collectionPlan(receiver, call)
    }

    fun invoke(receiver: Var<*>, syntax: P.FunctionCallContext, prepared: CompilerCallPreparationResult.Ready,
               cache: ArrayList<Var<*>>): Var<*> {
        val name = requireNotNull(prepared.runtimeTraversal())
        val catalog = prepared.environment.binding.types
        val function = prepared.call.target.function
        val result = catalog.source(function.returnType())
        val parameters = function.parameters().map {
            LambdaCollections.Parameter(it.name(), requireNotNull(MemberMacroBinder.sourceType(it.type(), catalog)))
        }
        val call = LambdaCollections.arguments(name, syntax.arguments(), null)
        return LambdaCollections.invoke(receiver, call, cache, plan(name, result, parameters))
    }

    fun plan(name: String, result: MCFPPType, parameters: List<LambdaCollections.Parameter>): LambdaCollections.Plan {
        val callback = parameters.last().name
        val body = when (name) {
            "map" -> "var output: CollectionResult = []; for (entry : source) { output.add($callback(entry)); } return output;"
            "filter" -> "var output: CollectionResult = []; for (entry : source) { if ($callback(entry)) { output.add(entry); } } return output;"
            "fold" -> "var accumulator: CollectionResult = initial; for (entry : source) { accumulator = $callback(accumulator, entry); } return accumulator;"
            else -> error("Unknown runtime traversal '$name'")
        }
        return LambdaCollections.Plan(result, parameters, body)
    }
}
