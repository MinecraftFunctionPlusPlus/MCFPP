package top.mcfpp.antlr


import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.analysis.TypeUsage
import top.mcfpp.analysis.PrimitiveCompiler
import top.mcfpp.analysis.PrimitiveFallbackTelemetry
import top.mcfpp.analysis.StorageAccess

import org.antlr.v4.runtime.RuleContext
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.Project
import top.mcfpp.Project.withCompilationContext
import top.mcfpp.annotations.InsertCommand
import top.mcfpp.antlr.RuleContextExtension.children
import top.mcfpp.antlr.mcfppParser.BlockContext
import top.mcfpp.antlr.mcfppParser.CompileTimeFuncDeclarationContext
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.ScoreOperation
import top.mcfpp.core.lang.PropertyVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.ref.ReferenceAccess
import top.mcfpp.io.MCFPPFile
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.Generic
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.MCFPPEnumType
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPScoreRefType
import top.mcfpp.util.LogProcessor

open class MCFPPImVisitor: mcfppParserBaseVisitor<Any?>() {

    var isInTopStatement = false
    private val recovery = DeclarationRecovery()

    // Statements following a branch must run in each branch function, including nested branches.
    private data class Continuation(val statements: List<mcfppParser.StatementContext>, val next: Int,
                                    val outer: List<mcfppParser.StatementContext>) {
        fun remaining(): List<mcfppParser.StatementContext> {
            val local = statements.subList(next, statements.size)
            return if (outer.isEmpty()) local else local + outer
        }
    }
    private var continuation: Continuation? = null
    internal val followingStatements: List<mcfppParser.StatementContext>
        get() = continuation?.remaining().orEmpty()
    private data class DebugBlock(val context: mcfppParser.BlockContext,
        val declarations: MutableList<Triple<top.mcfpp.model.scope.FunctionScope, String, Var<*>?>> = mutableListOf(), var active: Boolean = true)
    private val debugBlocks = ArrayDeque<DebugBlock>()

    private fun leaveDebugBlock(block: DebugBlock) {
        if (!block.active) return
        block.declarations.asReversed().forEach { (scope, name, previous) ->
            if (previous == null) { scope.vars.remove(name); scope.fieldVarSet.remove(name) }
            else scope.vars[name] = previous
        }
        block.active = false
    }

    private fun enterDebugStatement(statement: mcfppParser.StatementContext) {
        if (!Project.config.debugInfo) return
        debugBlocks.reversed().forEach { block ->
            if (block.active && generateSequence(statement as org.antlr.v4.runtime.tree.ParseTree?) { it.parent }.none { it === block.context })
                leaveDebugBlock(block)
        }
    }

    private val controlFlow = StatementControlFlow(this)

    internal fun visitStatements(
        statements: List<mcfppParser.StatementContext>,
        afterBlock: List<mcfppParser.StatementContext> = emptyList()
    ) = BranchNarrowing.inScope {
        val previous = continuation
        val previousReturns = top.mcfpp.analysis.ExpressionReturns.current
        val previousDepth = top.mcfpp.analysis.ExpressionReturns.helperDepth
        if (previousReturns !== controlFlow.expressionReturns) top.mcfpp.analysis.ExpressionReturns.helperDepth = 0
        top.mcfpp.analysis.ExpressionReturns.current = controlFlow.expressionReturns
        try {
            statements.forEachIndexed { index, statement ->
                enterDebugStatement(statement)
                if (Function.currFunction.hasReturnStatement || Function.currFunction.isReturned || Function.currFunction.isEnded) return@forEachIndexed
                continuation = Continuation(statements, index + 1, afterBlock)
                visitStatement(statement)
            }
        } finally {
            continuation = previous
            top.mcfpp.analysis.ExpressionReturns.current = previousReturns
            top.mcfpp.analysis.ExpressionReturns.helperDepth = previousDepth
        }
    }

    override fun visitTopStatement(ctx: mcfppParser.TopStatementContext): Any? = withCompilationContext(ctx) {
        if(ctx.statement().size == 0) return null
        MCFPPFile.currFile!!.topFunction.runInFunction {
            //注册函数
            GlobalScope.localNamespaces[Project.currNamespace]!!.scope.addFunction(Function.currFunction, force = false)
            isInTopStatement = true
            if (Function.currFunction.scope.vars.isEmpty()) {
                val path = NBTPath(top.mcfpp.lib.StorageSource("mcfpp:system"))
                    .memberIndex("file_${Function.currFunction.identifier}")
                Function.addCommand(Commands.dataSetValue(path, top.mcfpp.nbt.tags.CompoundTag()))
            }
            val recoveryMark = recovery.mark()
            try {
                BranchNarrowing.inScope { super.visitTopStatement(ctx) }
            } finally {
                recovery.restore(recoveryMark)
                isInTopStatement = false
            }
            //变量移动到文件作用域
            MCFPPFile.currFile!!.field.vars.putAll(Function.currFunction.scope.vars)
        }
        return null
    }

    override fun visitFunctionDeclaration(ctx: mcfppParser.FunctionDeclarationContext): Any? = withCompilationContext(ctx) {
        if(ctx.parent is CompileTimeFuncDeclarationContext) return null
        enterFunctionDeclaration(ctx)
        super.visitFunctionDeclaration(ctx)
        exitFunctionDeclaration()
        return null
    }

    private fun enterFunctionDeclaration(ctx: mcfppParser.FunctionDeclarationContext) {
        val f: Function
        //获取函数对象
        // Declaration lookup is by the resolved declaration itself. Constructing fake
        // argument values here applies call conversions and cannot represent generic T.
        f = GlobalScope.localNamespaces[Project.currNamespace]!!.scope.functions[
            ctx.functionDeclarationPart().Identifier().canonicalName]?.firstOrNull { it.ast === ctx.curlBlock() }
            ?: UnknownFunction(ctx.functionDeclarationPart().Identifier().canonicalName)
        Function.currFunction = f
    }

    private fun exitFunctionDeclaration() {
        //函数是否有返回值
        if(Function.currFunction !is Generic<*> && Function.currFunction.returnType !=  MCFPPPrivateType.Void && !Function.currFunction.hasReturnStatement &&
            !SpecializationPolicy.needsStaticErasedBindings(Function.currFunction) && !Function.currFunction.needsActualBinding()){
            LogProcessor.error("Function should return a value: " + Function.currFunction.namespaceID)
        }
        //释放指针
        Function.currFunction = Function.nullFunction
    }

    override fun visitCurlBlock(ctx: mcfppParser.CurlBlockContext): Any? = withCompilationContext(ctx) {
        if(ctx.parent is CompileTimeFuncDeclarationContext) return null
        Function.currFunction.compileBody(context = ctx)
        return null
    }

    fun compileFunctionBody(ctx: mcfppParser.CurlBlockContext?, afterParameters: () -> Unit = {}, beforeBody: () -> Unit = {}) {
        if(Function.currFunction !is Generic<*>){
            val function = Function.currFunction
            if (function.needsActualBinding()) return
            if (!function.actualCallBody && SpecializationPolicy.needsStaticErasedBindings(function)) return
            if (function.bodyCompiled || function.bodyBeingCompiled) return
            function.bodyBeingCompiled = true
            val recoveryMark = recovery.mark()
            try {
                beforeBody()
                val compilation = ctx?.let { PrimitiveCompiler.compileBody(it, function) }
                if (compilation is PrimitiveCompiler.BodyCompilation.Unsupported)
                    PrimitiveFallbackTelemetry.record(function, compilation.reason, compilation.site)
                if (compilation != PrimitiveCompiler.BodyCompilation.Compiled) {
                    function.bindIncomingParameters()
                    afterParameters()
                    if (ctx != null) visitStatements(ctx.statement())
                    if (!function.hasReturnStatement && !function.isEnded) function.registerFrameExit(fallthrough = true)
                }
            } finally {
                recovery.restore(recoveryMark)
                function.bodyBeingCompiled = false
                function.bodyCompiled = true
            }
        }
    }

    /**
     * 变量声明
     * @param ctx the parse tree
     */
    @InsertCommand
    override fun visitFieldDeclaration(ctx: mcfppParser.FieldDeclarationContext): Any? = withCompilationContext(ctx) {
        evaluateFieldDeclaration(ctx, isInTopStatement, debugBlocks.lastOrNull { it.active }?.declarations, recovery, controlFlow::makeRuntime)
    }

    /**
     * 一个赋值的语句
     * @param ctx the parse tree
     */
    @InsertCommand
    override fun visitStatementExpression(ctx: mcfppParser.StatementExpressionContext):Any? = withCompilationContext(ctx) {
        Function.addComment("expression: " + ctx.text)
        if(ctx.varWithSelector() != null){
            val left: Var<*> = MCFPPExprVisitor().visitAssignableVarWithSelector(ctx.varWithSelector(), writing = true)
            if (left.isError || left is top.mcfpp.core.lang.UnknownVar) return null
            if (left is top.mcfpp.analysis.OptionalExpression) {
                if (ctx.expression().text == "null" && left.deletionAllowed == false) {
                    LogProcessor.error("Only optional fields can be deleted")
                    return null
                }
                left.emit({ assignExpression(it, ctx) }, {})
                return null
            }
            assignExpression(left, ctx)
        }else{
            val value = MCFPPExprVisitor(allowOptionalResult = true).visitDiscardedExpression(ctx.expression())
            top.mcfpp.analysis.OptionalExpressions.discard(value)
        }
        Function.addComment("expression end: " + ctx.text)
        return null
    }

    private fun assignExpression(left: Var<*>, ctx: mcfppParser.StatementExpressionContext) {
        val assignment = ctx.assignmentOperator().text
        val property = left as? PropertyVar
        val poolField = property?.property?.accessor as? top.mcfpp.core.lang.pool.PoolStateAccessor
        if (poolField != null) {
            val right = { MCFPPExprVisitor().visitExpression(ctx.expression(), left.type) }
            if (assignment == "=") poolField.write(if (ctx.expression().text == "null") top.mcfpp.core.lang.Null else right())
            else poolField.compound(assignment, right)
            return
        }
        val reference = property?.referenceForAssignment()
        if (reference?.isError == true) return
        if (assignment == "=" && ctx.expression().text == "null") {
            if (property != null) {
                if (reference == null) StorageAccess.removeField(property)
                else top.mcfpp.core.lang.ref.ReferenceAccess.set(reference, top.mcfpp.core.lang.Null)
            } else {
                top.mcfpp.analysis.NullableStorage.removeVar(left)
                BranchNarrowing.invalidate(left)
            }
            return
        }
        if (assignment == "=" && reference != null && top.mcfpp.core.lang.ref.NbtFloatAssignment.assign(reference, ctx.expression())) return
        val type = (reference?.type as? top.mcfpp.type.MCFPPReferenceType)?.valueType
            ?: property?.nativeWriteType ?: left.type
        (property?.property?.accessor as? top.mcfpp.core.lang.entity.EntityFieldAccessor)?.freezeWriteTarget()
        if (assignment != "=" && left.type == MCFPPScoreRefType) {
            val target = reference ?: property?.get() ?: left
            val receiver = ReferenceAccess.captureScoreOperand(target)
            if (!receiver.isError) {
                val right = StorageAccess.primitiveView(MCFPPExprVisitor().visitExpression(ctx.expression()))
                ReferenceAccess.operateScore(receiver, right, requireNotNull(ScoreOperation.compoundAssignment(assignment)))
            }
            return
        }
        if (assignment != "=" && property == null && left.nullable && !top.mcfpp.analysis.NullableStorage.canRead(left)) return
        val current = if (assignment == "=") null else {
            val value = BranchNarrowing.read(reference ?: property?.get() ?: left)
            val literal = if (value.isTemp) top.mcfpp.analysis.IntegralLiteralSyntax.parse(ctx.expression()) else null
            StorageAccess.capture(value, keepIntScore =
                (literal as? top.mcfpp.analysis.IntegralLiteralSyntax.Result.Value)?.type == MCFPPBaseType.Int)
        }
        val optionalTarget = assignment == "=" && reference == null &&
            top.mcfpp.analysis.NullableStorage.isOptional(left)
        val right = MCFPPExprVisitor(type as? MCFPPEnumType).apply {
            if (optionalTarget) preserveOptionalOperand = true
        }.visitExpression(ctx.expression(), type)
        if (optionalTarget && !right.isError && top.mcfpp.analysis.NullableStorage.isOptional(right)) {
            BranchNarrowing.invalidate(left)
            top.mcfpp.analysis.NullableStorage.writeOptional(left, right, keepDestinationIfAbsent = true)
            return
        }
        val assigned = current?.let { StorageAccess.binary(it, right, assignment.dropLast(1)) } ?: right
        if (assigned.isError) return
        TypeUsage.ordinaryDiagnostic(assigned.type, StorageAccess.snapshot(assigned))?.let {
            LogProcessor.error(it)
            return
        }
        BranchNarrowing.invalidate(left)
        when {
            reference != null -> top.mcfpp.core.lang.ref.ReferenceAccess.set(reference, assigned)
            property?.nativeWriteType?.let { it != property.type } == true -> property.set(assigned)
            else -> left.replacedBy(left.assignedBy(assigned))
        }
    }

    override fun visitExtensionFunctionDeclaration(ctx: mcfppParser.ExtensionFunctionDeclarationContext): Any? = withCompilationContext(ctx) {
        //是扩展函数
        enterExtensionFunctionDeclaration(ctx)
        super.visitExtensionFunctionDeclaration(ctx)
        exitExtensionFunctionDeclaration()

        return null
    }

    fun enterExtensionFunctionDeclaration(ctx: mcfppParser.ExtensionFunctionDeclarationContext) {
        val f: Function
        val data = MCFPPType.parseFromContext(ctx.type(), MCFPPFile.currFile!!.field)?.instanceData?: return
        val field = data.scope
        //获取缓存中的对象
        f = field.getFunctionCandidates(ctx.Identifier().canonicalName).firstOrNull { it.ast === ctx.curlBlock() }
            ?: UnknownFunction(ctx.Identifier().canonicalName)

        Function.currFunction = f
    }

    fun exitExtensionFunctionDeclaration() {
        //函数是否有返回值
        if (Function.currFunction !is Generic<*> && Function.currFunction.returnType != MCFPPPrivateType.Void &&
            !Function.currFunction.needsActualBinding() && !Function.currFunction.hasReturnStatement) {
            LogProcessor.error("A 'return' expression required in function: " + Function.currFunction.namespaceID)
        }
        //释放指针
        Function.currFunction = Function.nullFunction
    }

//region 逻辑语句
    
    @InsertCommand
    override fun visitReturnStatement(ctx: mcfppParser.ReturnStatementContext): Any? = controlFlow.visitReturnStatement(ctx)

    override fun visitBlock(ctx: mcfppParser.BlockContext): Any? = withCompilationContext(ctx) {
        visitBlock(ctx, emptyList())
        return null
    }

    internal fun visitBlock(ctx: mcfppParser.BlockContext, afterBlock: List<mcfppParser.StatementContext>) {
        val statements = ctx.curlBlock()?.statement() ?: ctx.children().map { it as mcfppParser.StatementContext }
        val block = if (Project.config.debugInfo && ctx.parent.let { it is mcfppParser.IfStatementContext ||
            it is mcfppParser.ElseIfStatementContext || it is mcfppParser.ElseStatementContext ||
            it is mcfppParser.WhileStatementContext || it is mcfppParser.DoWhileStatementContext ||
            it is mcfppParser.ForeachStatementContext || it is mcfppParser.ContextScopeStatementContext }) DebugBlock(ctx) else null
        if (block != null) debugBlocks.addLast(block)
        try { visitStatements(statements, afterBlock) }
        finally { if (block != null) { leaveDebugBlock(block); debugBlocks.removeLast() } }
    }

    override fun visitIfStatement(ctx: mcfppParser.IfStatementContext): Any? = controlFlow.visitIfStatement(ctx)
    override fun visitWhileStatement(ctx: mcfppParser.WhileStatementContext): Any? = controlFlow.visitWhileStatement(ctx)
    override fun visitDoWhileStatement(ctx: mcfppParser.DoWhileStatementContext): Any? = controlFlow.visitDoWhileStatement(ctx)

    /** Compile a raw Minecraft command in its original source context. */
    @InsertCommand
    override fun visitOrgCommand(ctx: mcfppParser.OrgCommandContext):Any? = withCompilationContext(ctx) {
        val observed = top.mcfpp.analysis.StorageAccess.visibleValues(Function.currField)
        top.mcfpp.analysis.StorageAccess.flush(observed)
        val command = Command()
        for (content in ctx.orgCommandContent()){
            if(content.OrgCommandText() != null){
                command.build(content.OrgCommandText().text, false)
            }else{
                val exp = MCFPPExprVisitor().visitExpression(content.orgCommandExpression().expression())
                command.build(exp.toCommandPart(), false)
            }
        }
        Function.addCommands(command.buildMacroFunction())
        val literalCommand = ctx.orgCommandContent().takeIf { contents ->
            contents.all { it.OrgCommandText() != null }
        }?.joinToString("") { it.OrgCommandText().text }
        val effect = literalCommand?.let(top.mcfpp.analysis.EffectAnalysis::rawCommandEffect)
            ?: top.mcfpp.analysis.Effect.Unknown
        top.mcfpp.analysis.EffectAnalysis.recordEffect(effect)
        if (effect == top.mcfpp.analysis.Effect.Unknown) {
            val scoreObjective = command.takeUnless { it.isMacro }?.toString()
                ?.let(top.mcfpp.analysis.EffectAnalysis::fixedScoreSetObjective)
            if (scoreObjective == null) StorageAccess.barrier(observed)
            else StorageAccess.barrierAfterScoreSet(observed, scoreObjective)
        }
        return null
    }

    /**
     * 进入任意语句，检查此函数是否还能继续添加语句
     * @param ctx the parse tree
     */

    @InsertCommand
    override fun visitStatement(ctx: mcfppParser.StatementContext): Any? = withCompilationContext(ctx) {
        if(Function.currFunction.isEnded){
            return null
        }
        if (Function.currFunction.isReturned) {
            LogProcessor.warn("Unreachable code: " + ctx.text)
            return null
        }
        BranchNarrowing.beforeStatement(ctx)
        super.visitStatement(ctx)
        return null
    }

    @InsertCommand
    override fun visitControlStatement(ctx: mcfppParser.ControlStatementContext): Any? = controlFlow.visitControlStatement(ctx)

    override fun visitContextScopeStatement(ctx: mcfppParser.ContextScopeStatementContext): Any? = withCompilationContext(ctx) {
        val syntax = ctx.normalArgs()
        val expressions = syntax.expressionList()?.expression()
            ?: syntax.callArgumentList()?.callArgument()?.map { it.expression() }.orEmpty()
        try {
            val values = expressions.map { expression ->
                val value = MCFPPExprVisitor().visitExpression(expression)
                value as? top.mcfpp.core.lang.context.ExecutionContextVar
                    ?: throw top.mcfpp.core.lang.context.ContextAccessException("context(...) requires bound Context values")
            }
            top.mcfpp.core.lang.context.ContextParameters.provide(values) { visit(ctx.block()) }
        } catch (failure: top.mcfpp.core.lang.context.ContextAccessException) {
            LogProcessor.error(failure.message.orEmpty())
        }
        null
    }

    override fun visitForeachStatement(ctx: mcfppParser.ForeachStatementContext): Any? = controlFlow.visitForeachStatement(ctx)

    //region template

    /**
     * 进入类体。
     * @param ctx the parse tree
     */
    override fun visitTemplateBody(ctx: mcfppParser.TemplateBodyContext): Any? = withCompilationContext(ctx) {
        //什么都不做哦
        return null
    }

    override fun visitObjectTemplateDeclaration(ctx: mcfppParser.ObjectTemplateDeclarationContext): Any? = withCompilationContext(ctx) {
        //什么都不做哦
        return null
    }

    //endregion

    companion object {
        /**
         * 判断这个语句是否在循环语句中。包括嵌套形式。
         * @param ctx 需要判断的语句
         * @return 是否在嵌套中
         */
        fun inLoopStatement(ctx: RuleContext): Boolean {
            if (ctx is mcfppParser.DoWhileStatementContext) {
                return true
            }
            if (ctx is mcfppParser.WhileStatementContext) {
                return true
            }
            return if (ctx.parent != null) {
                inLoopStatement(ctx.parent)
            } else false
        }
    }
}
