package top.mcfpp.analysis

import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.analysis.PrimitiveTypes.bool
import top.mcfpp.analysis.PrimitiveTypes.types
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.type.*

internal fun PrimitiveLowering.referenceLambdaCall(node: Parser.LambdaCallExpressionContext): ValueRef {
    val operand = node.jvmAccessExpression() ?: unsupported(Fallback.LAMBDA_CALL, node)
    val selector = node.selector().singleOrNull() ?: unsupported(Fallback.LAMBDA_CALL, node)
    if (selector.SAFE_DOT() != null || selector.EXCL().isNotEmpty() || !isReferenceReadMember(selector))
        unsupported(Fallback.LAMBDA_CALL, node)
    return referenceRead(expression(operand), selector, node.inlineLambda()) ?: unsupported(Fallback.LAMBDA_CALL, node)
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

internal fun PrimitiveLowering.literalEntityReceiver(node: Parser.VarWithSelectorContext): ValueRef.Constant? {
    val member = node.selector().firstOrNull()?.`var`()?.functionCall() ?: return null
    if (member.namespaceID().text !in entityInspectionNames) return null
    val syntax = singleExpression<Parser.ValueContext>(node.jvmAccessExpression()) ?: return null
    if (syntax.TargetSelector() == null) return null
    return commandLiteral(syntax)
}
