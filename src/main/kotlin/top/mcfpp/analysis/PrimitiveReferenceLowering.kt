package top.mcfpp.analysis

import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.analysis.PrimitiveTypes.bool
import top.mcfpp.analysis.PrimitiveTypes.types
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.core.lang.context.ContextCallbacks
import top.mcfpp.type.*

internal fun PrimitiveLowering.referenceLambdaCall(node: Parser.LambdaCallExpressionContext): ValueRef {
    val lambda = node.inlineLambda()
    if (node.selector().isEmpty()) {
        val call = node.functionCall()
        if (call != null && top.mcfpp.mni.expand.MacroCallPipeline.isPotentialMacro(call, function))
            unsupported(Fallback.MACRO_CALL, call)
        ContextCallbacks.global(call, lambda, node.varWithSuffix())?.let { return contextRegion(null, it) }
    }
    val operand = node.jvmAccessExpression() ?: unsupported(Fallback.LAMBDA_CALL, node)
    val selectors = node.selector()
    if (selectors.isEmpty() || selectors.any { it.SAFE_DOT() != null || it.EXCL().isNotEmpty() })
        unsupported(Fallback.LAMBDA_CALL, node)
    val before = selectors.takeWhile { it.start.tokenIndex < lambda.start.tokenIndex }
    if (before.isEmpty()) unsupported(Fallback.LAMBDA_CALL, node)
    val final = before.last()
    val member = final.`var`()
    val name = member?.functionCall()?.namespaceID()?.text ?: member?.varWithSuffix()?.Identifier()?.text
        ?: final.memberKeyword()?.text
    if (name == null || name != "tryRead" && !ContextCallbacks.recognizes(name) &&
        top.mcfpp.analysis.lambda.BuiltinCollectionMember.entries.none { it.memberName == name })
        unsupported(Fallback.LAMBDA_CALL, node)
    return selectValue(selectedExpression(operand, before, lambda), selectors.drop(before.size))
}
private fun PrimitiveLowering.isReferenceReadMember(selector: Parser.SelectorContext): Boolean {
    val selected = selector.`var`() ?: return false
    val name = selected.varWithSuffix()?.Identifier()?.text ?: selected.functionCall()?.namespaceID()?.text
    return name == "tryRead"
}

internal fun PrimitiveLowering.referenceRead(receiver: ValueRef, selector: Parser.SelectorContext,
                          trailing: Parser.InlineLambdaContext?): ValueRef? {
    val reference = types[receiver.type] as? MCFPPReferenceType ?: return null
    if (!isReferenceReadMember(selector)) return null
    val callback = preparedBodies.referenceCallback(function, selector, reference, trailing,
        visible.mapValues { (_, symbol) -> types.getValue(symbol.declaredType) })
        ?: unsupported(Fallback.LAMBDA_CALL, selector)
    val target = callback.target
    calls[target.declarationId] = target
    val captures = callback.captures.map { capture -> read(lookup(capture.name), selector) }
    val result = nextResult++
    runtimeResults.add(result)
    instructions += Instruction.ReferenceRead(result, receiver, target.declarationId, captures)
    knowledge.replaceAll { _, _ -> TypeKnowledge.Unknown }
    return ValueRef.Result(bool, result)
}
