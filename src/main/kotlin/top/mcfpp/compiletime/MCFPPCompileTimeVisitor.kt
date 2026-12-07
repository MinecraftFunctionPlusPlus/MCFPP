package top.mcfpp.compiletime

import top.mcfpp.library.syntax.canonicalName

import top.mcfpp.Project
import top.mcfpp.Project.withCompilationContext
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.antlr.DeclarationRecovery
import top.mcfpp.antlr.MCFPPExprVisitor
import top.mcfpp.antlr.MCFPPImVisitor
import top.mcfpp.antlr.evaluateFieldDeclaration
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.Void
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.type.MCFPPType

internal class MCFPPCompileTimeVisitor(
    private val returnType: MCFPPType,
    private val budget: CompileTimeEvaluation,
) : MCFPPImVisitor() {
    private enum class Flow { NEXT, BREAK, CONTINUE, RETURN }

    private val errors = Project.errorCount
    private val recovery = DeclarationRecovery()
    private var flow = Flow.NEXT
    private var loopDepth = 0
    var returnValue: Var<*>? = null
        private set

    private fun runStatements(statements: List<mcfppParser.StatementContext>) {
        for (statement in statements) {
            if (flow != Flow.NEXT || Project.errorCount != errors) break
            visitStatement(statement)
        }
    }

    override fun visitCurlBlock(ctx: mcfppParser.CurlBlockContext): Any? {
        runStatements(ctx.statement())
        return null
    }

    override fun visitStatement(ctx: mcfppParser.StatementContext): Any? {
        budget.charge()
        if (ctx.tryStoreStatement() != null || ctx.contextScopeStatement() != null ||
            ctx.orgCommand() != null || ctx.foreachStatement() != null || ctx.commandBlock() != null)
            throw CompileTimeEvaluation.Failure("statement '${ctx.start.text}' requires runtime execution")
        return super.visitStatement(ctx)
    }

    override fun visitFieldDeclaration(ctx: mcfppParser.FieldDeclarationContext): Any? = withCompilationContext(ctx) {
        val modifier = ctx.fieldModifier()
        if (modifier?.EXTERNAL() != null || modifier?.IMPORT() != null)
            throw CompileTimeEvaluation.Failure("'${ctx.Identifier().canonicalName}' requires runtime storage")
        evaluateFieldDeclaration(ctx, false, null, recovery, {}, compileTime = true)
    }

    override fun visitStatementExpression(ctx: mcfppParser.StatementExpressionContext): Any? {
        val target = ctx.varWithSelector()
        if (target != null) {
            val base = target.jvmAccessExpression().propertyOperator()
            val name = base.primary().`var`()?.varWithSuffix()?.Identifier()?.canonicalName
            if (name == null || name !in Function.currFunction.scope.vars || base.propertyOperatorExpression().isNotEmpty() ||
                target.selector().any { it.`var`()?.functionCall() != null })
                throw CompileTimeEvaluation.Failure("assignment requires a local variable")
        }
        return super.visitStatementExpression(ctx)
    }

    override fun visitBlock(ctx: mcfppParser.BlockContext): Any? {
        val scope = Function.currFunction.scope
        val variables = scope.vars.keys.toSet()
        val mark = recovery.mark()
        try {
            runStatements(ctx.curlBlock()?.statement() ?: listOf(ctx.statement()))
        } finally {
            recovery.restore(mark)
            scope.vars.keys.retainAll(variables)
            scope.fieldVarSet.retainAll(variables)
        }
        return null
    }

    override fun visitIfStatement(ctx: mcfppParser.IfStatementContext): Any? {
        val expr = MCFPPExprVisitor()
        if (condition(expr.visitConditionExpression(ctx.conditionExpression()))) visitBlock(ctx.block())
        else {
            val branch = ctx.elseIfStatement().firstOrNull { condition(expr.visitConditionExpression(it.conditionExpression())) }
            (branch?.block() ?: ctx.elseStatement()?.block())?.let(::visitBlock)
        }
        return null
    }

    override fun visitReturnStatement(ctx: mcfppParser.ReturnStatementContext): Any? {
        returnValue = ctx.expression()?.let { MCFPPExprVisitor().visitExpression(it, returnType) }
            ?: if (returnType == MCFPPPrivateType.Void) Void
            else throw CompileTimeEvaluation.Failure("a return value is required")
        flow = Flow.RETURN
        return null
    }

    override fun visitWhileStatement(ctx: mcfppParser.WhileStatementContext): Any? {
        val expr = MCFPPExprVisitor()
        return loop(ctx.block(), false) { condition(expr.visitConditionExpression(ctx.conditionExpression())) }
    }

    override fun visitDoWhileStatement(ctx: mcfppParser.DoWhileStatementContext): Any? {
        val expr = MCFPPExprVisitor()
        return loop(ctx.block(), true) { condition(expr.visitExpression(ctx.expression())) }
    }

    private fun loop(block: mcfppParser.BlockContext, enter: Boolean, test: () -> Boolean): Any? {
        loopDepth++
        try {
            var first = enter
            while (Project.errorCount == errors && (first || test())) {
                budget.charge()
                first = false
                visitBlock(block)
                if (flow == Flow.RETURN) break
                if (flow == Flow.BREAK) {
                    flow = Flow.NEXT
                    break
                }
                flow = Flow.NEXT
            }
        } finally {
            loopDepth--
        }
        return null
    }

    override fun visitControlStatement(ctx: mcfppParser.ControlStatementContext): Any? {
        if (loopDepth == 0) throw CompileTimeEvaluation.Failure("'${ctx.text}' requires a loop")
        flow = if (ctx.BREAK() != null) Flow.BREAK else Flow.CONTINUE
        return null
    }

    private fun condition(value: Var<*>): Boolean {
        if (value.isError) return false
        var snapshot = StorageAccess.snapshot(value)
        while (snapshot is CompilerValue.Typed) snapshot = snapshot.payload
        return (snapshot as? CompilerValue.Bool)?.value
            ?: throw CompileTimeEvaluation.Failure("conditions require a compile-time boolean")
    }
}
