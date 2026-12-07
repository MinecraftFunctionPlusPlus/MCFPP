package top.mcfpp.antlr

import top.mcfpp.library.syntax.lookupName
import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.OptionalExpression
import top.mcfpp.analysis.OptionalExpressions
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.IntegralLiteralSyntax


import top.mcfpp.Project.withCompilationContext
import top.mcfpp.annotations.InsertCommand
import top.mcfpp.antlr.mcfppParser.Range1Context
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.nbt.*
import top.mcfpp.core.lang.obj.StaticMemberView
import top.mcfpp.core.lang.obj.snapshotObject
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NoStackFunction
import top.mcfpp.mni.expand.MacroCallPipeline
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPEnumType
import top.mcfpp.type.MCFPPFunctionType
import top.mcfpp.type.MCFPPReferenceType
import top.mcfpp.type.MCFPPType
import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool
import top.mcfpp.util.TextTranslator
import top.mcfpp.util.TextTranslator.translate
import java.util.*

class MCFPPExprVisitor(
    internal var enumType: MCFPPEnumType? = null,
    var processVarCache: ArrayList<Var<*>> = ArrayList(),
    internal val allowOptionalResult: Boolean = false
): mcfppParserBaseVisitor<Var<*>>() {

    internal var currSelector : Var<*>? = null
    internal var superSelector: DataTemplate? = null
    internal var expectedLiteral: Pair<Int, MCFPPType>? = null
    internal var expectedFunction: Pair<Int, top.mcfpp.type.MCFPPFunctionType>? = null
    internal var preserveFieldLocations = false
    internal var preserveOptionalOperand = false
    internal var expectedResultType: MCFPPType? = null
    internal var expectedResultCall: mcfppParser.FunctionCallContext? = null
    private var expectedResultSelector: mcfppParser.SelectorContext? = null
    private var discardedSelector: mcfppParser.SelectorContext? = null
    internal fun discardsResult(call: mcfppParser.FunctionCallContext) =
        discardedSelector?.`var`()?.functionCall() === call
    internal var entityFieldInitializer: Pair<mcfppParser.ExpressionContext, Var<*>>? = null

    internal fun integralLiteral(ctx: ParserRuleContext): Var<*>? =
        when (val parsed = top.mcfpp.analysis.IntegralLiteralSyntax.parse(ctx)) {
            is top.mcfpp.analysis.IntegralLiteralSyntax.Result.Value -> StorageAccess.literal(parsed.type, parsed.value)
            is top.mcfpp.analysis.IntegralLiteralSyntax.Result.Invalid -> {
                LogProcessor.error(parsed.diagnostic)
                UnknownVar("invalid_integer_literal")
            }
            null -> null
        }

    internal fun literalToken(node: ParserRuleContext): Int? = when {
            node is mcfppParser.NbtValueContext && (node.nbtList() != null || node.nbtCompound() != null) -> node.start.tokenIndex
            node is mcfppParser.InlineLambdaContext && top.mcfpp.analysis.TemplateLiteralSupport.ambiguousObjectEntries(node) != null -> node.start.tokenIndex
            else -> node.children.orEmpty().filterIsInstance<ParserRuleContext>().singleOrNull()?.let(::literalToken)
    }

    fun visitExpression(ctx: mcfppParser.ExpressionContext, expectedType: MCFPPType?): Var<*> {
        top.mcfpp.analysis.contextualDecimalLiteral(ctx, expectedType)?.let { return closedLiteral(it) }
        val previous = expectedLiteral
        val previousFunction = expectedFunction
        val previousResultType = expectedResultType
        val previousResultCall = expectedResultCall
        val previousResultSelector = expectedResultSelector
        val previousEnum = enumType
        enumType = expectedType as? MCFPPEnumType ?: previousEnum
        expectedResultType = expectedType
        expectedResultCall = expectedType?.let { top.mcfpp.syntax.ExpressionShape.resultCall(ctx) }
        expectedResultSelector = expectedType?.let { top.mcfpp.syntax.ExpressionShape.resultSelector(ctx) }
        expectedLiteral = expectedType?.let { type -> literalToken(ctx)?.let { it to type } }
        expectedFunction = (expectedType as? top.mcfpp.type.MCFPPFunctionType)?.let { ctx.start.tokenIndex to it }
        return try { visitExpression(ctx) } finally {
            expectedLiteral = previous
            expectedFunction = previousFunction
            expectedResultType = previousResultType
            expectedResultCall = previousResultCall
            expectedResultSelector = previousResultSelector
            enumType = previousEnum
        }
    }

    fun visitValue(ctx: mcfppParser.ValueContext, expectedType: MCFPPType?): Var<*> {
        top.mcfpp.analysis.contextualDecimalLiteral(ctx, expectedType)?.let { return closedLiteral(it) }
        val nbt = ctx.nbtValue()?.takeIf { it.nbtList() != null || it.nbtCompound() != null }
        val previous = expectedLiteral
        expectedLiteral = expectedType?.let { type -> nbt?.let { it.start.tokenIndex to type } }
        return try { visitValue(ctx) } finally { expectedLiteral = previous }
    }

    internal fun visitDiscardedExpression(ctx: mcfppParser.ExpressionContext): Var<*> {
        val previous = discardedSelector
        discardedSelector = top.mcfpp.syntax.ExpressionShape.resultSelector(ctx)
        return try { visitExpression(ctx) } finally { discardedSelector = previous }
    }

    /**
     * 计算一个复杂表达式
     * @param ctx the parse tree
     */
    @Override
    override fun visitExpression(ctx: mcfppParser.ExpressionContext): Var<*> = withCompilationContext(ctx) {
        top.mcfpp.analysis.StructuredBindings.literal(ctx)?.let { return@withCompilationContext it }
        val lambdaCall = ctx.lambdaCallExpression()
        if (lambdaCall != null) return@withCompilationContext evaluateInTemporary {
            val result = visitLambdaCall(lambdaCall)
            if (allowOptionalResult) result else OptionalExpressions.require(result)
        }
        val result = evaluateInTemporary {
            currSelector = null
            visitCommonBinaryOperatorExpression(ctx.commonBinaryOperatorExpression())
        }
        return@withCompilationContext if (result is StaticMemberView && result.declaration is MCFPPType) {
            if (EnumEvaluation.inProgress) result.snapshotObject()?.let { return@withCompilationContext it }
            val descriptor = result.declaration as MCFPPType
            top.mcfpp.analysis.StorageAccess.literal(top.mcfpp.type.MCFPPConcreteType.Type,
                top.mcfpp.analysis.CompilerValue.TypeValue(descriptor.typeId), types = mapOf(descriptor.typeId to descriptor))
        } else (top.mcfpp.core.lang.entity.EntityDataAddress.selected(result)?.let(StorageAccess::read) ?: result)
            .let {
                if (it === Null) {
                    LogProcessor.error("null is only allowed for field deletion and existence checks; it cannot be passed as a function argument")
                    UnknownVar("null_value")
                } else if (allowOptionalResult) it else OptionalExpressions.require(it)
            }
    }

    /** Real condition accessor: if/else-if/while no longer expose their condition as `expression()`. */
    override fun visitConditionExpression(ctx: mcfppParser.ConditionExpressionContext): Var<*> = withCompilationContext(ctx) {
        top.mcfpp.analysis.StructuredBindings.literal(ctx)?.let { return@withCompilationContext it }
        val result = evaluateInTemporary {
            currSelector = null
            visitCommonBinaryOperatorExpression(ctx.commonBinaryOperatorExpression())
        }
        StorageAccess.primitiveView(OptionalExpressions.require(
            top.mcfpp.core.lang.entity.EntityDataAddress.selected(result)?.let(StorageAccess::read) ?: result))
    }

    internal fun evaluateInTemporary(block: () -> Var<*>): Var<*> {
        val caller = Function.currFunction
        val temporary = NoStackFunction(TempPool.getFunctionIdentify("expression"), caller)
        Function.currFunction = temporary
        return try {
            block()
        } finally {
            Function.currFunction = caller
            caller.commands.addAll(temporary.commands)
            caller.nativeResultSlots += temporary.nativeResultSlots
            if (temporary.hasReturnStatement) caller.hasReturnStatement = true
        }
    }

    private fun visitLambdaCall(ctx: mcfppParser.LambdaCallExpressionContext): Var<*> {
        if (ctx.jvmAccessExpression() != null && ctx.selector().any { it.SAFE_DOT() != null || it.EXCL().isNotEmpty() }) {
            val lambdaSelector = ctx.selector().lastOrNull { it.start.tokenIndex < ctx.inlineLambda().start.tokenIndex }
            return resolveOptionalChain(ctx.jvmAccessExpression(), ctx.selector(), false, lambdaSelector, ctx.inlineLambda())
        }
        if (ctx.functionCall() != null && ctx.selector().isEmpty()) {
            val binding = top.mcfpp.analysis.StructuredBindings.name(ctx.functionCall().namespaceID(), Function.currFunction)
            if (binding is top.mcfpp.analysis.StructuredNameBinding.Macros)
                return MacroCallPipeline.visitFunctionCall(ctx.functionCall(), Function.currFunction, ctx.inlineLambda(), binding.candidates)
                    ?: UnknownVar("error_macro")
            if (binding == null)
                MacroCallPipeline.visitFunctionCall(ctx.functionCall(), Function.currFunction, ctx.inlineLambda())?.let { return it }
        }
        top.mcfpp.analysis.lambda.LambdaCollections.global(ctx.functionCall(), ctx.inlineLambda(), ctx.varWithSuffix())?.let {
            currSelector = top.mcfpp.analysis.lambda.LambdaCollections.invoke(null, it, processVarCache)
            for (selector in ctx.selector()) visitSelector(selector)
            return currSelector!!
        }
        top.mcfpp.core.lang.context.ContextCallbacks.global(ctx.functionCall(), ctx.inlineLambda(), ctx.varWithSuffix())?.let {
            return top.mcfpp.core.lang.context.ContextCallbackLowering.invoke(Void, it, processVarCache)
        }
        if (ctx.jvmAccessExpression() != null) {
            currSelector = null
            currSelector = visitJvmAccessExpression(ctx.jvmAccessExpression())
            if (currSelector is PropertyVar) currSelector = (currSelector as PropertyVar).get()
            val before = ctx.selector().filter { it.start.tokenIndex < ctx.inlineLambda().start.tokenIndex }
            for (selector in before.dropLast(1)) visitSelector(selector)
            val expected = expectedResultType.takeIf { expectedResultSelector === before.last() }
            MacroCallPipeline.visitMemberCall(before.last(), currSelector!!, processVarCache, trailing = ctx.inlineLambda(),
                expectedResult = expected)?.let {
                currSelector = it
                for (selector in ctx.selector().drop(before.size)) visitSelector(selector)
                return currSelector!!
            }
            val read = before.lastOrNull()?.let {
                top.mcfpp.core.lang.entity.EntityReadCallbacks.selector(currSelector!!.type, it, ctx.inlineLambda())
            }
            if (read != null) {
                currSelector = top.mcfpp.core.lang.ref.ReferenceReadCallbacks.tryRead(selectedReference(currSelector!!), read, processVarCache)
                for (selector in ctx.selector().drop(before.size)) visitSelector(selector)
                return currSelector!!
            }
            before.lastOrNull()?.let {
                top.mcfpp.core.lang.pool.PoolCallbacks.selector(currSelector!!.type, it, ctx.inlineLambda())
            }?.let {
                currSelector = top.mcfpp.core.lang.pool.PoolCallbacks.invoke(
                    currSelector!!, it, processVarCache, discardResult = discardedSelector === before.last())
                for (selector in ctx.selector().drop(before.size)) visitSelector(selector)
                return currSelector!!
            }
            val context = before.lastOrNull()?.let {
                top.mcfpp.core.lang.context.ContextCallbacks.selector(it, ctx.inlineLambda(), currSelector!!.type)
            }
            if (context != null) {
                if (ctx.selector().size != before.size) {
                    LogProcessor.error("Context '${context.name}' returns void; its callback result cannot be selected")
                    return UnknownVar("context_result")
                }
                currSelector = top.mcfpp.core.lang.context.ContextCallbackLowering.invoke(currSelector!!, context, processVarCache)
                return currSelector!!
            }
            val collection = before.lastOrNull()?.let {
                top.mcfpp.analysis.lambda.LambdaCollections.selector(it, ctx.inlineLambda())?.copy(expectedResult = expected)
            }
            if (collection != null && top.mcfpp.analysis.lambda.LambdaCollections.supports(currSelector!!.type, collection.name)) {
                currSelector = top.mcfpp.analysis.lambda.LambdaCollections.invoke(currSelector!!, collection, processVarCache)
                for (selector in ctx.selector().drop(before.size)) visitSelector(selector)
                return currSelector!!
            }
            LogProcessor.error("Trailing lambdas on this receiver have no collection target")
            return UnknownVar("lambda_call_${ctx.start.tokenIndex}")
        }
        val call = ctx.functionCall()
        val name = call?.namespaceID()?.lookupName ?: ctx.varWithSuffix()?.takeIf { it.identifierSuffix().isEmpty() }?.Identifier()?.canonicalName
        if (name == null || ctx.selector().isNotEmpty()) {
            LogProcessor.error("Trailing callback calls on receivers require receiver binding")
            return UnknownVar("lambda_call_${ctx.start.tokenIndex}")
        }
        return top.mcfpp.analysis.lambda.LambdaLowering.call(name, call?.arguments(), ctx.inlineLambda(), processVarCache,
            call?.namespaceID() ?: ctx.varWithSuffix())
    }

    /**
     * 计算其他运算符，例如 a | b
     * @param ctx the parse tree
     * @return 表达式的值
     */
    override fun visitCommonBinaryOperatorExpression(ctx: mcfppParser.CommonBinaryOperatorExpressionContext): Var<*> = evaluateCommonBinaryOperatorExpression(ctx)

    override fun visitConditionalOrExpression(ctx: mcfppParser.ConditionalOrExpressionContext): Var<*> = evaluateConditionalOrExpression(ctx)

    override fun visitConditionalAndExpression(ctx: mcfppParser.ConditionalAndExpressionContext): Var<*> = evaluateConditionalAndExpression(ctx)

    override fun visitEqualityExpression(ctx: mcfppParser.EqualityExpressionContext): Var<*> = evaluateEqualityExpression(ctx)

    override fun visitRelationalExpression(ctx: mcfppParser.RelationalExpressionContext): Var<*> = evaluateRelationalExpression(ctx)

    override fun visitElvisExpression(ctx: mcfppParser.ElvisExpressionContext): Var<*> = evaluateElvisExpression(ctx)

    override fun visitAdditiveExpression(ctx: mcfppParser.AdditiveExpressionContext): Var<*> = evaluateAdditiveExpression(ctx)

    override fun visitMultiplicativeExpression(ctx: mcfppParser.MultiplicativeExpressionContext): Var<*> = evaluateMultiplicativeExpression(ctx)

    override fun visitCastExpression(ctx: mcfppParser.CastExpressionContext): Var<*> = evaluateCastExpression(ctx)

    override fun visitUnaryExpression(ctx: mcfppParser.UnaryExpressionContext): Var<*> = evaluateUnaryExpression(ctx)

    override fun visitRightVarExpression(ctx: mcfppParser.RightVarExpressionContext): Var<*> = withCompilationContext(ctx) {
        return visitVarWithSelector(ctx.varWithSelector())
    }

    override fun visitVarWithSelector(ctx: mcfppParser.VarWithSelectorContext): Var<*> = withCompilationContext(ctx) {
        resolveVarWithSelector(ctx, false)
    }

    internal var assignmentTarget: mcfppParser.VarWithSuffixContext? = null
    internal var writeTarget: mcfppParser.VarWithSelectorContext? = null

    fun visitAssignableVarWithSelector(ctx: mcfppParser.VarWithSelectorContext, writing: Boolean = false): Var<*> = withCompilationContext(ctx) {
        val previous = assignmentTarget
        val previousWrite = writeTarget
        if (writing) writeTarget = ctx
        assignmentTarget = if (ctx.selector().isNotEmpty()) ctx.selector().last().`var`()?.varWithSuffix()
            else ctx.jvmAccessExpression().propertyOperator().primary().`var`()?.varWithSuffix()
        try {
            resolveVarWithSelector(ctx, true)
        } finally {
            assignmentTarget = previous
            writeTarget = previousWrite
        }
    }

    private fun resolveVarWithSelector(ctx: mcfppParser.VarWithSelectorContext, preserveFinalProperty: Boolean): Var<*> {
        if (ctx.selector().any { it.SAFE_DOT() != null || it.EXCL().isNotEmpty() })
            return resolveOptionalChain(ctx, preserveFinalProperty)
        currSelector = null
        superSelector = null
        val previousLocations = preserveFieldLocations
        val copyingNbt = ctx.selector().lastOrNull()?.copyFromCall() != null
        preserveFieldLocations = preserveOptionalOperand || preserveFinalProperty || copyingNbt
        currSelector = try { visitJvmAccessExpression(ctx.jvmAccessExpression()) } finally { preserveFieldLocations = previousLocations }
        if(currSelector is PropertyVar && !copyingNbt && ((!preserveFinalProperty && !preserveOptionalOperand) || ctx.selector().isNotEmpty())){
            currSelector = (currSelector as PropertyVar).get();
        }
        val initial = currSelector
        if (ctx.selector().isNotEmpty() && initial is MCFPPTypeVar) {
            val type = top.mcfpp.analysis.StorageAccess.resolveTypeValue(initial)
            if (type == null) return UnknownVar("unbound_type")
            currSelector = StaticMemberView(type)
        }
        for ((index, selector) in ctx.selector().withIndex()){
            if (!preserveFinalProperty && index == ctx.selector().lastIndex - 1) {
                val receiver = currSelector
                if (receiver != null && receiver !is PropertyVar)
                    evaluateImmediateNbtWrite(receiver, selector, ctx.selector().last())?.let { return it }
            }
            val expected = expectedFunction?.takeIf { it.first == ctx.start.tokenIndex }?.second
            val member = selector.`var`()?.varWithSuffix()?.takeIf { it.identifierSuffix().isEmpty() }
            if (!preserveFinalProperty && index == ctx.selector().lastIndex && expected != null && member != null) {
                val receiver = if (currSelector is PropertyVar) (currSelector as PropertyVar).get() else currSelector!!
                if (top.mcfpp.analysis.lambda.LambdaMemberReference.hasMethod(receiver.type, member.Identifier().canonicalName))
                    return top.mcfpp.analysis.lambda.LambdaMemberReference.create(receiver, member.Identifier().canonicalName, expected, selector)
            }
            preserveFieldLocations = preserveOptionalOperand || preserveFinalProperty || copyingNbt
            try { visitSelector(selector) } finally { preserveFieldLocations = previousLocations }
        }
        if (!preserveFinalProperty && !preserveOptionalOperand && currSelector is PropertyVar)
            currSelector = selectedMember(currSelector!!)
        return currSelector!!
    }

    private fun selectOptional(receiver: Var<*>, selector: mcfppParser.SelectorContext,
                               trailing: mcfppParser.InlineLambdaContext? = null): Var<*> {
        val previous = preserveFieldLocations
        preserveFieldLocations = true
        currSelector = OptionalExpressions.read(receiver)
        return try {
            if (trailing != null) {
                val expected = expectedResultType.takeIf { expectedResultSelector === selector }
                MacroCallPipeline.visitMemberCall(selector, currSelector!!, processVarCache, trailing = trailing,
                    expectedResult = expected)?.let { return it }
                val collection = top.mcfpp.analysis.lambda.LambdaCollections.selector(selector, trailing)?.copy(expectedResult = expected)
                if (collection != null && top.mcfpp.analysis.lambda.LambdaCollections.supports(currSelector!!.type, collection.name))
                    return top.mcfpp.analysis.lambda.LambdaCollections.invoke(currSelector!!, collection, processVarCache)
            }
            visitSelector(selector)
        } finally { preserveFieldLocations = previous }
    }

    internal fun resolveOptionalChain(ctx: mcfppParser.VarWithSelectorContext, assignment: Boolean): Var<*> =
        resolveOptionalChain(ctx.jvmAccessExpression(), ctx.selector(), assignment)

    internal fun resolveOptionalChain(root: mcfppParser.JvmAccessExpressionContext,
                                     selectors: List<mcfppParser.SelectorContext>, assignment: Boolean,
                                     lambdaSelector: mcfppParser.SelectorContext? = null,
                                     trailing: mcfppParser.InlineLambdaContext? = null): Var<*> {
        val previous = preserveFieldLocations
        preserveFieldLocations = true
        currSelector = null
        var result = try { visitJvmAccessExpression(root) } finally { preserveFieldLocations = previous }
        for (selector in selectors) {
            val lambda = trailing.takeIf { selector === lambdaSelector }
            if (selector.EXCL().isNotEmpty()) {
                result = OptionalExpressions.unchecked(result)
                for (suffix in selector.identifierSuffix()) {
                    result = evaluateIndex(result) {
                        suffix.expression()?.let { MCFPPExprVisitor(processVarCache = processVarCache).visitExpression(it) }
                    } ?: run { LogProcessor.error("Cannot index '${result.type}'"); UnknownVar("index") }
                }
            } else if (selector.SAFE_DOT() != null) {
                val receiver = result
                val type = try { DeclarationBinding(Function.currFunction, emptyMap()).selectedType(receiver.type, selector, lambda) }
                    catch (failure: DeclarationBinding.Failure) { LogProcessor.error(failure.message.orEmpty()); return UnknownVar("safe_call") }
                val fieldName = selector.`var`()?.varWithSuffix()?.takeIf { it.identifierSuffix().isEmpty() }?.Identifier()?.canonicalName
                val deletable = fieldName?.let { (receiver.type as? top.mcfpp.type.MCFPPDataTemplateType)?.template?.scope?.getVar(it)?.nullable }
                result = OptionalExpression(type, deletable) { yes, no ->
                    OptionalExpressions.inspect(receiver, { yes(selectOptional(it, selector, lambda)) }, no)
                }
            } else {
                result = selectOptional(OptionalExpressions.require(result), selector, lambda)
            }
        }
        return if (assignment || preserveOptionalOperand || result is OptionalExpression) result else OptionalExpressions.read(result)
    }

    override fun visitJvmAccessExpression(ctx: mcfppParser.JvmAccessExpressionContext): Var<*> = withCompilationContext(ctx) {
        visitPropertyOperator(ctx.propertyOperator())
    }

    override fun visitPropertyOperator(ctx: mcfppParser.PropertyOperatorContext): Var<*> = withCompilationContext(ctx) {
        val re = visitPrimary(ctx.primary())
        for (operator in ctx.propertyOperatorExpression()){
            val identifier = operator.Identifier().canonicalName //要操作的字段名
            val value = visitExpression(operator.expression())
            val member = re.getMemberVar(identifier, Function.currFunction)   //获取字段
            val field = Var.checkMember(member, identifier)
            if (field.isError || field is UnknownVar || value.isError) return@withCompilationContext UnknownVar(identifier)
            field.replacedBy(field.assignedBy(value))
        }
        return re
    }

    override fun visitSelector(ctx: mcfppParser.SelectorContext): Var<*> = withCompilationContext(ctx) {
        val receiver = currSelector!!
        ctx.copyFromCall()?.let { call ->
            if (receiver.type !is MCFPPReferenceType &&
                receiver.type.instanceData.scope.getFunctionCandidates("copyFrom").isEmpty()) {
                return@withCompilationContext copyFrom(receiver, call).also { currSelector = it }
            }
        }
        if (currSelector is PropertyVar) currSelector = selectedMember(currSelector!!)
        top.mcfpp.core.lang.pool.PoolCallbacks.selector(currSelector!!.type, ctx)?.let {
            currSelector = top.mcfpp.core.lang.pool.PoolCallbacks.invoke(
                currSelector!!, it, processVarCache, discardResult = discardedSelector === ctx)
            return@withCompilationContext currSelector!!
        }
        val addressCall = ctx.`var`()?.functionCall()?.takeIf {
            top.mcfpp.core.lang.ref.NbtSchemaResolver.isAddress(currSelector?.type) &&
                it.namespaceID().lookupName in setOf("path", "view")
        }
        if (addressCall != null) {
            currSelector = visitFunctionCall(addressCall)
            return@withCompilationContext currSelector!!
        }
        val expected = expectedResultType.takeIf { expectedResultSelector === ctx }
        if (superSelector == null) MacroCallPipeline.visitMemberCall(ctx, currSelector!!, processVarCache, expectedResult = expected)?.let {
            currSelector = it
            return@withCompilationContext it
        }
        top.mcfpp.core.lang.entity.EntityReadCallbacks.selector(currSelector!!.type, ctx)?.let { read ->
            currSelector = top.mcfpp.core.lang.ref.ReferenceReadCallbacks.tryRead(selectedReference(currSelector!!), read, processVarCache)
            return@withCompilationContext currSelector!!
        }
        top.mcfpp.core.lang.context.ContextCallbacks.selector(ctx, receiver = currSelector!!.type)?.let { context ->
            currSelector = top.mcfpp.core.lang.context.ContextCallbackLowering.invoke(currSelector!!, context, processVarCache)
            return@withCompilationContext currSelector!!
        }
        val collection = top.mcfpp.analysis.lambda.LambdaCollections.selector(ctx)?.copy(expectedResult = expected)
        if (collection != null && top.mcfpp.analysis.lambda.LambdaCollections.supports(currSelector!!.type, collection.name)) {
            currSelector = top.mcfpp.analysis.lambda.LambdaCollections.invoke(currSelector!!, collection, processVarCache)
            return@withCompilationContext currSelector!!
        }
        val variable = ctx.`var`()
        if (variable == null) {
            val keyword = ctx.memberKeyword()?.text ?: ctx.text
            if (keyword == "text" && ctx.arguments() == null) {
                currSelector = Var.checkMember(currSelector!!.getMemberVar(keyword, Function.currFunction), keyword)
                return@withCompilationContext currSelector!!
            }
            if (keyword == "set" && currSelector!!.type is top.mcfpp.type.MCFPPReferenceType) {
                currSelector = invokeReferenceSet(currSelector!!, ctx)
                return@withCompilationContext currSelector!!
            }
            KeywordMemberCalls.call(ctx)?.let { call ->
                currSelector = visitFunctionCall(call)
                return@withCompilationContext currSelector!!
            }
            LogProcessor.error("Member function '$keyword' requires a function-value call binding, which is not executable yet")
            return@withCompilationContext UnknownVar("member_${ctx.start.tokenIndex}")
        }
        currSelector = try { visitVar(variable) } finally { superSelector = null }
        return@withCompilationContext currSelector!!
    }

    @Override
    override fun visitPrimary(ctx: mcfppParser.PrimaryContext): Var<*> = withCompilationContext(ctx) {
        if (ctx.inlineLambda() != null) {
            val syntax = ctx.inlineLambda()
            val expected = expectedFunction?.takeIf { it.first == ctx.start.tokenIndex }?.second
            if (expected == null && top.mcfpp.analysis.TemplateLiteralSupport.ambiguousObjectEntries(syntax) != null)
                return@withCompilationContext visitAmbiguousObject(syntax,
                    expectedLiteral?.takeIf { it.first == ctx.start.tokenIndex }?.second)
            return@withCompilationContext top.mcfpp.analysis.lambda.LambdaLowering.literal(ctx.inlineLambda(),
                expected)
        }
        val reference = ctx.`var`()?.varWithSuffix()
        val expected = expectedFunction?.takeIf { it.first == ctx.start.tokenIndex }?.second
        if (expected != null && ctx.value()?.nbtValue()?.nbtCompound()?.text == "{}")
            return@withCompilationContext top.mcfpp.analysis.lambda.LambdaLowering.empty(expected)
        if (expected != null && reference != null && reference.identifierSuffix().isEmpty() &&
            (top.mcfpp.analysis.StructuredBindings.functions(reference, Function.currFunction)?.isNotEmpty() == true ||
                !top.mcfpp.analysis.StructuredBindings.isBound(reference) && Function.currFunction.scope.getVar(reference.Identifier().canonicalName) == null))
            return@withCompilationContext top.mcfpp.analysis.lambda.LambdaLowering.reference(reference.Identifier().canonicalName, expected, reference)
        if (ctx.`var`() != null) {
            //变量
            return visitVar(ctx.`var`())
        } else if (ctx.value() != null) {
            return visitValue(ctx.value())
        } else if (ctx.range() != null){
            //是范围
            fun qwq(ctx: Range1Context): Var<*> {
                return if(ctx.`var`() != null){
                    visitVar(ctx.`var`())
                }else{
                    visitValue(ctx.value())
                }
            }
            val left = ctx.range().num1?.let { top.mcfpp.analysis.StorageAccess.capture(qwq(it)) }
            val pending = processVarCache.size
            left?.let(processVarCache::add)
            val right = try { ctx.range().num2?.let { qwq(it) } }
                finally { if (left != null) processVarCache.removeAt(pending) }
            if(left is MCNumber<*>? && right is MCNumber<*>?){
                return RangeVar.fromBounds(left, right)
            }else{
                LogProcessor.error("Range sides should be a number: ${left?.type} and ${right?.type}")
                return UnknownVar("range_" + UUID.randomUUID())
            }
        } else if (ctx.type() != null){
            return MCFPPTypeVar(MCFPPType.parseFromContext(ctx.type(), Function.currFunction.scope, Function.currFunction)?: run {
                LogProcessor.error(TextTranslator.INVALID_TYPE_ERROR.translate(ctx.type().text))
                MCFPPBaseType.Any
            })
        } else {
            //this或者super
            if (ctx.SUPER() != null) {
                LogProcessor.error("'super' dispatch is unavailable; template functions bind an ordinary receiver")
                return UnknownVar("super")
            }
            val re: Var<*>? = Function.currField.getVar(ctx.text)
            if (re == null) {
                LogProcessor.error("${ctx.text} can only be used in member functions.")
                return UnknownVar("error_" + ctx.text)
            }
            return re
        }
    }

    /**
     * 变量
     * @param ctx the parse tree
     * @return 变量
     */
    @Override
    @InsertCommand
    override fun visitVar(ctx: mcfppParser.VarContext): Var<*> = withCompilationContext(ctx) {
        return if (ctx.varWithSuffix() != null) {
            visitVarWithSuffix(ctx.varWithSuffix())
        } else if (ctx.bucketExpression() != null) {
            // '(' expression ')'
            visitBucketExpression(ctx.bucketExpression())
        } else {
            //函数调用
            visitFunctionCall(ctx.functionCall())
        }
    }

    override fun visitBucketExpression(ctx: mcfppParser.BucketExpressionContext): Var<*> = withCompilationContext(ctx) {
        if (ctx.expression() == null) {
            LogProcessor.error("An empty expression cannot produce a value")
            return UnknownVar("expression")
        }
        // Keep separate expression result fields while preserving outer values across nested calls.
        return MCFPPExprVisitor(processVarCache = processVarCache, allowOptionalResult = true).visit(ctx.expression())
    }

    override fun visitFunctionCall(ctx: mcfppParser.FunctionCallContext): Var<*> = evaluateFunctionCall(ctx)

    override fun visitVarWithSuffix(ctx: mcfppParser.VarWithSuffixContext): Var<*> = evaluateVarWithSuffix(ctx)

    internal fun selectedMember(value: Var<*>): Var<*> =
        ((value as? PropertyVar)?.property?.accessor as? top.mcfpp.core.lang.pool.PoolStateAccessor)?.read()
            ?: top.mcfpp.core.lang.entity.EntityDataAddress.selected(value) ?: (value as? PropertyVar)?.get() ?: value

    internal fun selectedReference(value: Var<*>): Var<*> =
        top.mcfpp.core.lang.entity.EntityDataAddress.selected(value)?.bareRead() ?: (value as? PropertyVar)?.get() ?: value

    internal fun invokeReferenceSet(receiver: Var<*>, selector: mcfppParser.SelectorContext): Var<*> {
        fun failed(message: String): Var<*> {
            LogProcessor.error(message)
            return UnknownVar("reference_set")
        }
        val source = selectedReference(receiver)
        val type = source.type as? MCFPPReferenceType ?: return failed("set requires ScoreRef or NBTRef<T>")
        val arguments = selector.arguments() ?: return failed("set expects one value argument")
        if (arguments.readOnlyArgs() != null) return failed("set does not accept readonly arguments")
        val normal = arguments.normalArgs()
        val mixed = normal.callArgumentList()?.callArgument()
        val expressions = normal.expressionList()?.expression().orEmpty()
        if (mixed != null && mixed.size != 1 || mixed == null && expressions.size != 1)
            return failed("set expects one value argument")
        val owned = StorageAccess.capture(source)
        if (owned.isError) return owned
        val pending = processVarCache.size
        processVarCache.add(owned)
        try {
            val visitor = MCFPPExprVisitor(processVarCache = processVarCache)
            val argument = mixed?.single()
            val value = if (argument?.inlineLambda() != null)
                top.mcfpp.analysis.lambda.LambdaLowering.literal(argument.inlineLambda(), type.valueType as? MCFPPFunctionType)
            else visitor.visitExpression(argument?.expression() ?: expressions.single(), type.valueType)
            return top.mcfpp.core.lang.ref.ReferenceAccess.set(owned, value)
        } finally { processVarCache.removeAt(pending) }
    }

    override fun visitValue(ctx: mcfppParser.ValueContext): Var<*> = evaluateValue(ctx)

    override fun visitCoordinateDimension(ctx: mcfppParser.CoordinateDimensionContext): Var<*> = evaluateCoordinateDimension(ctx)

    override fun visitNbtValue(ctx: mcfppParser.NbtValueContext): Var<*> = evaluateNbtValue(ctx)

    internal fun visitAmbiguousObject(ctx: mcfppParser.InlineLambdaContext, expected: MCFPPType?): Var<*> =
        evaluateAmbiguousObject(ctx, expected)

}
