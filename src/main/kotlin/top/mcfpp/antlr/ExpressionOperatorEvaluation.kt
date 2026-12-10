package top.mcfpp.antlr

import top.mcfpp.Project
import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.ConstantBinding
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageConversions
import top.mcfpp.analysis.OptionalExpression
import top.mcfpp.analysis.OptionalExpressions
import top.mcfpp.analysis.ExpressionReturns
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.IntegralLiteralSyntax
import top.mcfpp.analysis.TemplateLiteralSupport

import top.mcfpp.command.FloatProviders

import top.mcfpp.Project.withCompilationContext
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.nbt.*
import top.mcfpp.core.lang.ref.ReferenceAccess
import top.mcfpp.model.function.Function
import top.mcfpp.optimization.PassIds
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPDictType
import top.mcfpp.type.MCFPPEnumType
import top.mcfpp.type.MCFPPMapType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPScoreRefType
import top.mcfpp.type.TypeCompositions
import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool
import java.util.*

internal fun MCFPPExprVisitor.evaluateCommonBinaryOperatorExpression(ctx: mcfppParser.CommonBinaryOperatorExpressionContext): Var<*> = withCompilationContext(ctx) {
    var visitCommonBinaryOperatorExpressionRe = visitConditionalOrExpression(ctx.conditionalOrExpression(0))
    processVarCache.add(visitCommonBinaryOperatorExpressionRe)
    for (i in 1..<ctx.conditionalOrExpression().size) {
        visitCommonBinaryOperatorExpressionRe = top.mcfpp.analysis.StorageAccess.capture(visitCommonBinaryOperatorExpressionRe)
        processVarCache[processVarCache.lastIndex] = visitCommonBinaryOperatorExpressionRe
        var b: Var<*>? = visitConditionalOrExpression(ctx.conditionalOrExpression(i))
        if(b is MCFloat && !FloatProviders.enabled) b = b.toTempEntity()
        if(visitCommonBinaryOperatorExpressionRe !== MCFloat.ssObj){
            visitCommonBinaryOperatorExpressionRe = visitCommonBinaryOperatorExpressionRe.getTempVar()
        }
        visitCommonBinaryOperatorExpressionRe = top.mcfpp.analysis.StorageAccess.binary(visitCommonBinaryOperatorExpressionRe, b!!, ctx.op[i-1].text)
        processVarCache[processVarCache.size - 1] = visitCommonBinaryOperatorExpressionRe
    }
    processVarCache.remove(visitCommonBinaryOperatorExpressionRe)
    return visitCommonBinaryOperatorExpressionRe
}

/**
 * 计算一个或表达式。例如 a || b。
 * @param ctx the parse tree
 * @return 表达式的值
 */
internal fun MCFPPExprVisitor.evaluateConditionalOrExpression(ctx: mcfppParser.ConditionalOrExpressionContext): Var<*> = withCompilationContext(ctx) {
    var result = visitConditionalAndExpression(ctx.conditionalAndExpression(0))
    for (i in 1..<ctx.conditionalAndExpression().size) {
        result = shortCircuit(result, false) { visitConditionalAndExpression(ctx.conditionalAndExpression(i)) }
    }
    return result
}

/**
 * 计算一个与表达式。例如a && b
 * @param ctx the parse tree
 * @return 表达式的值
 */
//和
@Override
internal fun MCFPPExprVisitor.evaluateConditionalAndExpression(ctx: mcfppParser.ConditionalAndExpressionContext): Var<*> = withCompilationContext(ctx) {
    var result = visitEqualityExpression(ctx.equalityExpression(0))
    for (i in 1..<ctx.equalityExpression().size) {
        result = shortCircuit(result, true) { visitEqualityExpression(ctx.equalityExpression(i)) }
    }
    return result
}

private fun MCFPPExprVisitor.shortCircuit(left: Var<*>, evaluateWhen: Boolean, right: () -> Var<*>): Var<*> {
    val base = StorageAccess.primitiveView(left)
    var constant = StorageAccess.snapshot(base)
    while (constant is CompilerValue.Typed) constant = constant.payload
    if (constant is CompilerValue.Bool) {
        if (constant.value != evaluateWhen) return base
        val value = StorageAccess.primitiveView(right())
        if (value.isError || value.type.isSubOf(MCFPPBaseType.Bool)) {
            return if (!ConstantBinding.hasLiteralIdentity(left) && ConstantBinding.literalSnapshot(value) != null)
                ConstantBinding.preserveLiteralIdentity(StorageAccess.capture(value), left) else value
        }
        LogProcessor.error("Logical operands must have boolean type")
        return UnknownVar("logical_operand")
    }
    val captured = StorageAccess.capture(base)
    if (captured.isError) return captured
    if (!captured.type.isSubOf(MCFPPBaseType.Bool)) {
        LogProcessor.error("Logical operands must have boolean type")
        return UnknownVar("logical_operand")
    }
    val condition = if (evaluateWhen) captured else StorageAccess.unary(captured, "!")
    if (condition.isError) return condition
    val result = MCFPPBaseType.Bool.buildUnConcrete(TempPool.getVarIdentify())
    StorageAccess.ensure(result)
    StorageAccess.write(result, captured)
    StorageAccess.materialize(result)
    OptionalExpressions.branch(condition, listOf(result), {
        (left as? top.mcfpp.core.lang.bool.PresenceBool)?.assume(evaluateWhen)
        val value = right()
        if (!Function.currFunction.hasReturnStatement && !value.isError && value.type.isSubOf(MCFPPBaseType.Bool)) StorageAccess.write(result, value)
        else if (!Function.currFunction.hasReturnStatement && !value.isError) LogProcessor.error("Logical operands must have boolean type")
    }, {})
    return StorageAccess.read(result)
}

/**
 * 计算一个等于或不等于表达式，例如a == b和a != b
 * @param ctx the parse tree
 * @return 表达式的值
 */
@Override
internal fun MCFPPExprVisitor.evaluateEqualityExpression(ctx: mcfppParser.EqualityExpressionContext): Var<*> = withCompilationContext(ctx)  {
    if (ctx.relationalExpression().size == 2 && ctx.op.single().text in setOf("==", "!=")) {
        val operands = ctx.relationalExpression()
        val nullIndex = operands.indexOfFirst { it.text == "null" }
        if (nullIndex >= 0) {
            var node: org.antlr.v4.runtime.tree.ParseTree = operands[1 - nullIndex]
            while (node !is mcfppParser.VarWithSelectorContext && node.childCount == 1) node = node.getChild(0)
            if (node is mcfppParser.VarWithSelectorContext) {
                val address = visitAssignableVarWithSelector(node)
                if (address is OptionalExpression) return@withCompilationContext OptionalExpressions.presence(address, ctx.op.single().text == "!=")
                if (address is PropertyVar) return@withCompilationContext StorageAccess.presence(address, ctx.op.single().text == "!=")
                if (address.nullable) return@withCompilationContext top.mcfpp.analysis.NullableStorage.presence(address, ctx.op.single().text == "!=")
                return@withCompilationContext StorageAccess.binary(address,
                    visitRelationalExpression(operands[nullIndex]), ctx.op.single().text)
            }
        }
    }
    var visitEqualityExpressionRe = visitRelationalExpression(ctx.relationalExpression(0))
    processVarCache.add(visitEqualityExpressionRe)
    for (i in 1..<ctx.relationalExpression().size) {
        val right = ctx.relationalExpression(i)
        val scoreLeft = visitEqualityExpressionRe.type == MCFPPScoreRefType
        visitEqualityExpressionRe = if (scoreLeft) ReferenceAccess.scoreValue(visitEqualityExpressionRe)
            else captureComparisonLeft(visitEqualityExpressionRe, right)
        processVarCache[processVarCache.lastIndex] = visitEqualityExpressionRe
        val previousEnum = enumType
        enumType = TypeCompositions.runtimeBase(visitEqualityExpressionRe.type) as? MCFPPEnumType
        val b = try { visitRelationalExpression(right) } finally { enumType = previousEnum }
        visitEqualityExpressionRe = evaluateBinary(visitEqualityExpressionRe, b, ctx.op[i-1].text, scoreLeft)
        processVarCache[processVarCache.size - 1] = visitEqualityExpressionRe
    }
    processVarCache.remove(visitEqualityExpressionRe)
    return visitEqualityExpressionRe
}

/**
 * 计算一个比较表达式，例如a > b
 * @param ctx the parse tree
 * @return 表达式的值
 */
@Override
internal fun MCFPPExprVisitor.evaluateRelationalExpression(ctx: mcfppParser.RelationalExpressionContext): Var<*> = withCompilationContext(ctx) {
    var visitRelationalExpressionRe = visitElvisExpression(ctx.elvisExpression(0))
    processVarCache.add(visitRelationalExpressionRe)
    for (i in 1..<ctx.elvisExpression().size) {
        val right = ctx.elvisExpression(i)
        val scoreLeft = visitRelationalExpressionRe.type == MCFPPScoreRefType
        visitRelationalExpressionRe = if (scoreLeft) ReferenceAccess.scoreValue(visitRelationalExpressionRe)
            else captureComparisonLeft(visitRelationalExpressionRe, right)
        processVarCache[processVarCache.lastIndex] = visitRelationalExpressionRe
        val b: Var<*> = visitElvisExpression(right)
        visitRelationalExpressionRe = evaluateBinary(visitRelationalExpressionRe, b, ctx.op[i-1].text, scoreLeft)
        processVarCache[processVarCache.size - 1] = visitRelationalExpressionRe
    }
    processVarCache.remove(visitRelationalExpressionRe)
    return visitRelationalExpressionRe
}

private fun MCFPPExprVisitor.captureComparisonLeft(left: Var<*>, right: ParserRuleContext): Var<*> {
    val enum = left as? top.mcfpp.core.lang.obj.EnumVar
    if (enum != null && !Project.config.debugInfo && Project.config.optimization.enabled(PassIds.COPIES) &&
        constantEnumOperand(right, enum.enum.getType())) return left
    // A bare integer literal cannot change the score before it is compared.
    val canKeepScore = left is MCInt && !Project.config.debugInfo && Project.config.optimization.enabled(PassIds.COPIES)
    val keepScore = canKeepScore &&
        (IntegralLiteralSyntax.parse(right) as? IntegralLiteralSyntax.Result.Value)?.type == MCFPPBaseType.Int
    val purePoolOperand = canKeepScore && left is top.mcfpp.core.lang.pool.PoolInteger &&
        isPurePoolComparisonRight(right)
    return StorageAccess.capture(left, keepIntScore = keepScore || purePoolOperand)
}

/**
 * Sound purity check for the RHS of a PoolInteger comparison:
 * either a compile-time constant or a direct non-nullable MCInt local read
 * (not a property getter, entity/context handle, or pool integer).
 */
private fun isPurePoolComparisonRight(right: ParserRuleContext): Boolean {
    val constant = try {
        DeclarationBinding(Function.currFunction, emptyMap()).syntax(right, MCFPPBaseType.Int).constant != null
    } catch (_: DeclarationBinding.Failure) { false }
    if (constant) return true
    var node: org.antlr.v4.runtime.tree.ParseTree = right
    while (node !is mcfppParser.VarWithSelectorContext) {
        node = if (node is mcfppParser.BucketExpressionContext && node.expression() != null) node.expression()
        else if (node.childCount == 1) node.getChild(0)
        else return false
    }
    if (node.selector().isNotEmpty()) return false
    val base = node.jvmAccessExpression().propertyOperator()
    if (base.propertyOperatorExpression().isNotEmpty()) return false
    val varRef = base.primary().`var`()?.varWithSuffix() ?: return false
    if (varRef.identifierSuffix().isNotEmpty()) return false
    val resolved = Function.currFunction.scope.getVar(varRef.Identifier().canonicalName) ?: return false
    return resolved is MCInt && resolved !is top.mcfpp.core.lang.pool.PoolInteger && !resolved.nullable
}

/** A plain enum member cannot run a call or mutate the location compared on its left. */
private fun constantEnumOperand(right: ParserRuleContext, type: MCFPPEnumType): Boolean {
    var node: org.antlr.v4.runtime.tree.ParseTree = right
    while (node !is mcfppParser.VarWithSelectorContext && node.childCount == 1) node = node.getChild(0)
    if (node !is mcfppParser.VarWithSelectorContext) return false
    val selector = node.selector().singleOrNull() ?: return false
    val member = selector.`var`()?.varWithSuffix() ?: return false
    if (selector.SAFE_DOT() != null || member.identifierSuffix().isNotEmpty()) return false
    val base = node.jvmAccessExpression().propertyOperator()
    if (base.propertyOperatorExpression().isNotEmpty() ||
        base.primary().`var`()?.varWithSuffix()?.identifierSuffix()?.isEmpty() != true) return false
    val bound = try { DeclarationBinding(Function.currFunction, emptyMap()).syntax(right, type) }
        catch (_: DeclarationBinding.Failure) { return false }
    return type.member(bound.constant) != null
}

private fun evaluateBinary(left: Var<*>, right: Var<*>, operation: String, scoreLeft: Boolean): Var<*> =
    if (scoreLeft) StorageConversions.scoreBinary(left, right, operation, leftScoreAlreadyRead = true)
    else StorageAccess.binary(left, right, operation)

private fun MCFPPExprVisitor.optionalOperand(body: () -> Var<*>): Var<*> {
    val previous = preserveOptionalOperand
    preserveOptionalOperand = true
    return try { body() } finally { preserveOptionalOperand = previous }
}

internal fun MCFPPExprVisitor.evaluateElvisExpression(ctx: mcfppParser.ElvisExpressionContext): Var<*> {
    if (ctx.elvisOperand().isEmpty()) return visitAdditiveExpression(ctx.additiveExpression())
    val binding = DeclarationBinding(Function.currFunction, emptyMap())
    val bound = try { binding.syntax(ctx, expectedResultType) }
        catch (failure: DeclarationBinding.Failure) {
            LogProcessor.error(failure.message.orEmpty()); return UnknownVar("elvis")
        }
    var result = optionalOperand { visitAdditiveExpression(ctx.additiveExpression()) }
    val fallback = ctx.elvisOperand().singleOrNull()?.additiveExpression()
    if (fallback != null && result is PropertyVar && isElvisLiteral(fallback)) {
        val literal = binding.syntax(fallback, bound.type)
        OptionalExpressions.copyOrDefault(result, bound.type, literal)?.let { return it }
    }
    for (operand in ctx.elvisOperand()) {
        val left = result
        if (operand.returnExpression() != null) {
            result = OptionalExpressions.coalesce(left, left.type) {
                ExpressionReturns.emit(operand.returnExpression().expression())
                Void
            }
        } else {
            // Keep the fallback lazy, including any optional result it produces.
            val fallbackType = expectedResultType ?: left.type
            result = OptionalExpression(bound.type) { yes, no ->
                OptionalExpressions.inspect(left, { yes(OptionalExpressions.read(it)) }, {
                    val previous = expectedLiteral
                    expectedLiteral = literalToken(operand.additiveExpression())?.let { it to fallbackType }
                    val right = try { optionalOperand { visitAdditiveExpression(operand.additiveExpression()) } }
                        finally { expectedLiteral = previous }
                    OptionalExpressions.inspect(right, { yes(OptionalExpressions.read(it)) }, no)
                })
            }
        }
    }
    return result
}

private fun MCFPPExprVisitor.isElvisLiteral(node: mcfppParser.AdditiveExpressionContext): Boolean =
    IntegralLiteralSyntax.parse(node) is IntegralLiteralSyntax.Result.Value ||
        node.start.tokenIndex == node.stop.tokenIndex && node.start.type in setOf(mcfppLexer.TRUE, mcfppLexer.FALSE, mcfppLexer.LineString)

/**
 * 计算一个加减法表达式，例如a + b
 * @param ctx the parse tree
 * @return 表达式的值
 */
@Override
internal fun MCFPPExprVisitor.evaluateAdditiveExpression(ctx: mcfppParser.AdditiveExpressionContext): Var<*> = withCompilationContext(ctx) {
    var visitAdditiveExpressionRe = visitMultiplicativeExpression(ctx.multiplicativeExpression(0))
    processVarCache.add(visitAdditiveExpressionRe)
    for (i in 1..<ctx.multiplicativeExpression().size) {
        val scoreLeft = visitAdditiveExpressionRe.type == MCFPPScoreRefType
        visitAdditiveExpressionRe = if (scoreLeft) ReferenceAccess.scoreValue(visitAdditiveExpressionRe)
            else StorageAccess.capture(visitAdditiveExpressionRe)
        processVarCache[processVarCache.lastIndex] = visitAdditiveExpressionRe
        var b: Var<*>? = visitMultiplicativeExpression(ctx.multiplicativeExpression(i))
        if(b is MCFloat && !FloatProviders.enabled) {
            b = b.toTempEntity()
            if(visitAdditiveExpressionRe !== MCFloat.ssObj){
                visitAdditiveExpressionRe = visitAdditiveExpressionRe.getTempVar()
            }
        }
        visitAdditiveExpressionRe = evaluateBinary(visitAdditiveExpressionRe, b!!, ctx.op[i-1].text, scoreLeft)
        processVarCache[processVarCache.size - 1] = visitAdditiveExpressionRe
    }
    processVarCache.remove(visitAdditiveExpressionRe)
    return visitAdditiveExpressionRe
}

/**
 * 计算一个乘除法表达式，例如a * b
 * @param ctx the parse tree
 * @return 表达式的值
 */
//乘法
@Override
internal fun MCFPPExprVisitor.evaluateMultiplicativeExpression(ctx: mcfppParser.MultiplicativeExpressionContext): Var<*> = withCompilationContext(ctx) {
    var visitMultiplicativeExpressionRe = visitCastExpression(ctx.castExpression(0))
    processVarCache.add(visitMultiplicativeExpressionRe)
    for (i in 1..<ctx.castExpression().size) {
        val scoreLeft = visitMultiplicativeExpressionRe.type == MCFPPScoreRefType
        visitMultiplicativeExpressionRe = if (scoreLeft) ReferenceAccess.scoreValue(visitMultiplicativeExpressionRe)
            else StorageAccess.capture(visitMultiplicativeExpressionRe)
        processVarCache[processVarCache.lastIndex] = visitMultiplicativeExpressionRe
        var b: Var<*>? = visitCastExpression(ctx.castExpression(i))
        if(b is MCFloat && !FloatProviders.enabled) b = b.toTempEntity()
        if((!FloatProviders.enabled || visitMultiplicativeExpressionRe !is MCFloat) && visitMultiplicativeExpressionRe !== MCFloat.ssObj){
            visitMultiplicativeExpressionRe = visitMultiplicativeExpressionRe.getTempVar()
        }
        visitMultiplicativeExpressionRe = evaluateBinary(visitMultiplicativeExpressionRe, b!!, ctx.op[i-1].text, scoreLeft)
        processVarCache[processVarCache.size - 1] = visitMultiplicativeExpressionRe
    }
    processVarCache.remove(visitMultiplicativeExpressionRe)
    return visitMultiplicativeExpressionRe
}

/**
 * 计算一个强制转换表达式。
 * @param ctx the parse tree
 * @return 表达式的值
 */
@Override
internal fun MCFPPExprVisitor.evaluateCastExpression(ctx: mcfppParser.CastExpressionContext): Var<*> = withCompilationContext(ctx) {
    val operand = ctx.unaryExpression()
    val syntax = ctx.type() ?: return@withCompilationContext visitUnaryExpression(operand)
    val target = MCFPPType.parseFromContextNotNull(syntax, Function.currFunction.scope)
    val aggregate = when (target) {
        is MCFPPDictType -> target
        is MCFPPMapType -> TemplateLiteralSupport.mapLiteralShape(target)
        else -> null
    }
    val literal = if (TemplateLiteralSupport.isCompoundLiteral(operand)) literalToken(operand) else null
    val previous = expectedLiteral
    val previousPresence = optionalRecordLiteral
    if (literal != null) {
        if (aggregate != null) {
            expectedLiteral = literal to aggregate
        } else {
            val optionalFields = TemplateLiteralSupport.optionalRecordFields(target)
            if (optionalFields != null) {
                expectedLiteral = null
                optionalRecordLiteral = literal to optionalFields
            }
        }
    }
    val source = try { visitUnaryExpression(operand) } finally {
        expectedLiteral = previous
        optionalRecordLiteral = previousPresence
    }
    if (source.isError || literal != null && source.type == target) return@withCompilationContext source
    if (aggregate != null && EnumEvaluation.shouldMaterializeCast(literal != null)) {
        val snapshot = StorageAccess.snapshot(source) as? CompilerValue.Typed
        if (snapshot != null) {
            StorageAccess.restore(target, CompilerValue.Typed(target.typeId, snapshot.payload), source.identifier,
                StorageAccess.boundTypes(source))?.let { return@withCompilationContext it }
        }
    }
    StorageAccess.view(source, target)
}

/**
 * 计算一个单目表达式。比如!a 或者 (int)a
 * @param ctx the parse tree
 * @return 表达式的值
 */
@Override
internal fun MCFPPExprVisitor.evaluateUnaryExpression(ctx: mcfppParser.UnaryExpressionContext): Var<*> = withCompilationContext(ctx) {
    integralLiteral(ctx)?.let { return@withCompilationContext it }
    return if (ctx.rightVarExpression() != null) {
        visitRightVarExpression(ctx.rightVarExpression())
    } else {
        val a: Var<*> = visitUnaryExpression(ctx.unaryExpression())
        top.mcfpp.analysis.StorageAccess.unary(a, if (ctx.SUB() != null) "-" else "!")
    }
}

/**
 * 对获取到的变量进行包装处理
 *
 * @param ctx
 * @return
 */
