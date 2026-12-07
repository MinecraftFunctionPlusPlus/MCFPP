package top.mcfpp.analysis

import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.analysis.PrimitiveTypes.bool
import top.mcfpp.analysis.PrimitiveTypes.int
import top.mcfpp.analysis.PrimitiveTypes.types
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.command.ScoreOperation
import top.mcfpp.core.lang.context.ContextCallbacks
import top.mcfpp.type.*

internal fun PrimitiveLowering.referenceLambdaCall(node: Parser.LambdaCallExpressionContext): ValueRef {
    val lambda = node.inlineLambda()
    if (node.selector().isEmpty()) {
        val call = node.functionCall()
        call?.let { namespaceMacro(it, lambda) }?.let { return it }
        ContextCallbacks.global(call, lambda, node.varWithSuffix())?.let { return contextRegion(null, it) }
    }
    val operand = node.jvmAccessExpression() ?: unsupported(Fallback.LAMBDA_CALL, node)
    val selectors = node.selector()
    if (selectors.isEmpty() || selectors.any { it.SAFE_DOT() != null || it.EXCL().isNotEmpty() })
        unsupported(Fallback.LAMBDA_CALL, node)
    val before = selectors.takeWhile { it.start.tokenIndex < lambda.start.tokenIndex }
    if (before.isEmpty()) unsupported(Fallback.LAMBDA_CALL, node)
    return selectValue(selectedExpression(operand, before, lambda), selectors.drop(before.size))
}
internal fun PrimitiveLowering.referenceRead(receiver: ValueRef, selector: Parser.SelectorContext,
                          trailing: Parser.InlineLambdaContext?): ValueRef? {
    val reference = types[receiver.type] as? MCFPPReferenceType ?: return null
    if (top.mcfpp.core.lang.entity.EntityReadCallbacks.provider(reference, selector) == null) return null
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

internal fun PrimitiveLowering.scoreOperand(value: ValueRef): ValueRef {
    if (value.type != MCFPPScoreRefType.typeId) return runtimeOperand(value)
    register(MCFPPBaseType.Int)
    val result = nextResult++
    runtimeResults.add(result)
    instructions += Instruction.ScoreValue(result, value)
    return ValueRef.Result(int, result)
}

internal fun PrimitiveLowering.updateScore(reference: ValueRef, assignment: Parser.StatementExpressionContext) {
    val operation = requireNotNull(ScoreOperation.compoundAssignment(assignment.assignmentOperator().text))
    val value = runtimeOperand(boundValue(expression(assignment.expression())))
    if (value.type != int && value.type != MCFPPScoreRefType.typeId)
        invalid("ScoreRef compound assignment requires an int or ScoreRef operand")
    instructions += ScoreUpdate(reference, value, operation)
    knowledge.replaceAll { _, _ -> TypeKnowledge.Unknown }
}
