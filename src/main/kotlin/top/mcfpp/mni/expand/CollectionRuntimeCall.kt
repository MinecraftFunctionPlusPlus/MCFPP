package top.mcfpp.mni.expand

import top.mcfpp.analysis.lambda.LambdaCollections
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.core.lang.Var
import top.mcfpp.mni.expand.MacroCallSession.runtimeTraversal

/** Use the runtime function-value ABI only when the selected macro receives a dynamic callback. */
internal object CollectionRuntimeCall {
    fun invoke(receiver: Var<*>, syntax: P.FunctionCallContext, prepared: CompilerCallPreparationResult.Ready,
               cache: ArrayList<Var<*>>): Var<*> {
        val name = requireNotNull(prepared.runtimeTraversal())
        val catalog = prepared.environment.binding.types
        val function = prepared.call.target.function
        val result = catalog.source(function.returnType())
        val parameters = function.parameters().map {
            LambdaCollections.Parameter(it.name(), requireNotNull(MemberMacroBinder.sourceType(it.type(), catalog)))
        }
        val body = when (name) {
            "map" -> "var output: CollectionResult = []; for (entry : source) { output.add(transform(entry)); } return output;"
            "filter" -> "var output: CollectionResult = []; for (entry : source) { if (predicate(entry)) { output.add(entry); } } return output;"
            "fold" -> "var accumulator: CollectionResult = initial; for (entry : source) { accumulator = operation(accumulator, entry); } return accumulator;"
            else -> error("Unknown runtime traversal '$name'")
        }
        val call = LambdaCollections.arguments(name, syntax.arguments(), null)
        return LambdaCollections.invoke(receiver, call, cache, LambdaCollections.Plan(result, parameters, body))
    }
}
