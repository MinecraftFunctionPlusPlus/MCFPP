package top.mcfpp.mni.expand

import top.mcfpp.antlr.positionalArguments
import top.mcfpp.antlr.mixedArguments
import top.mcfpp.antlr.inlineLambda

import top.mcfpp.library.syntax.canonicalName
import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.mni.api.*

/**
 * Discover the genuinely free source symbols of one deferred body from its original syntax alone.
 *
 * This is deliberately not a binding pass: no expression is converted, folded or evaluated, so a
 * body whose `const` initializer depends on an actual CONST formal is not closed under a guessed
 * value. Names declared anywhere in this body tree (the formals and every local or nested lambda
 * parameter) are owned by the callback; a read that resolves outside that tree is a free capture.
 * Nested callback bodies are traversed too, because the outer descriptor must forward the runtime
 * capabilities their later insertions will need.
 */
internal fun sourceCaptureManifest(request: SourceCallbackBodyRequest): Map<SymbolId, SourceSymbol> = SourceCaptureScanner(request).scan()

private class SourceCaptureScanner(private val request: SourceCallbackBodyRequest) {
    /** A static callback body resolves against its frozen declaration environment, not the caller. */
    private val environment: BindingEnvironment = request.syntax.functionTarget?.let { target ->
        request.declarations[target.declarationIdentity]
            ?: throw SourceBindingFailure(
                request.syntax.source,
                "Static callback requires its original declaration environment"
            )
    } ?: request.environment
    private val syntax = request.syntax
    private val scopes = ArrayList<MutableSet<String>>()
    private val free = LinkedHashMap<SymbolId, SourceSymbol>()

    fun scan(): Map<SymbolId, SourceSymbol> {
        val tree = SnapshotSourceBodyBinder.parseCallbackBlock(syntax)
        val parameters = when (val target = syntax.functionTarget) {
            null -> syntax.parameterNames
            else -> target.readonlySymbols.map { it.name } + target.normalSymbols.map { it.name }
        }
        scopes += LinkedHashSet(parameters)
        block(tree)
        return immutableMap(free)
    }

    private fun block(tree: SnapshotSourceBodyBinder.CallbackBody) {
        scopes.add(LinkedHashSet<String>())
        try {
            tree.statements.forEach(::statement)
            tree.tailExpression?.let(::expression)
        } finally {
            scopes.removeAt(scopes.lastIndex)
        }
    }

    private fun block(tree: P.CurlBlockContext) {
        scopes.add(LinkedHashSet<String>())
        try {
            tree.statement().forEach(::statement)
        } finally {
            scopes.removeAt(scopes.lastIndex)
        }
    }

    private fun block(tree: P.BlockContext) {
        val curl = tree.curlBlock()
        if (curl != null) {
            block(curl)
            return
        }
        scopes.add(LinkedHashSet<String>())
        try {
            tree.statement()?.let(::statement)
        } finally {
            scopes.removeAt(scopes.lastIndex)
        }
    }

    private fun statement(tree: P.StatementContext) {
        tree.fieldDeclaration()?.let { declaration ->
            // The initializer is evaluated before the declared name becomes visible, exactly as in
            // the real body binder (so a declaration cannot capture itself).
            declaration.expression()?.let(::expression)
            scopes.last().add(declaration.Identifier().canonicalName)
            return
        }
        tree.statementExpression()?.let { statement ->
            statement.varWithSelector()?.let(::location)
            expression(statement.expression())
            return
        }
        tree.ifStatement()?.let { conditional ->
            condition(conditional.conditionExpression())
            block(conditional.block())
            conditional.elseIfStatement().forEach { branch ->
                condition(branch.conditionExpression())
                block(branch.block())
            }
            conditional.elseStatement()?.block()?.let { block(it) }
            return
        }
        val whileLoop = tree.whileStatement()
        val doLoop = tree.doWhileStatement()
        if (whileLoop != null || doLoop != null) {
            if (whileLoop != null) condition(whileLoop.conditionExpression()) else expression(doLoop!!.expression())
            block(whileLoop?.block() ?: doLoop!!.block())
            return
        }
        tree.returnStatement()?.expression()?.let(::expression)
        // break/continue, empty statements and statement kinds outside the supported callback
        // subset neither declare nor read a source location. The real binder reports those later.
    }

    private fun expression(tree: P.ExpressionContext) {
        tree.commonBinaryOperatorExpression()?.let(::visit)
    }

    private fun condition(tree: P.ConditionExpressionContext) {
        tree.commonBinaryOperatorExpression()?.let(::visit)
    }

    private fun location(tree: P.VarWithSelectorContext) = selector(tree)

    private fun visit(tree: ParserRuleContext) {
        when (tree) {
            is P.ExpressionContext -> expression(tree)
            is P.PrimaryContext -> {
                val variable = tree.`var`()
                val range = tree.range()
                when {
                    variable != null -> visit(variable)
                    range != null -> visit(range)
                }
            }
            is P.CommonBinaryOperatorExpressionContext,
            is P.ConditionalOrExpressionContext,
            is P.ConditionalAndExpressionContext,
            is P.EqualityExpressionContext,
            is P.RelationalExpressionContext,
        is P.ElvisExpressionContext,
        is P.ElvisOperandContext,
            is P.AdditiveExpressionContext,
            is P.MultiplicativeExpressionContext -> visitChildren(tree)
            is P.CastExpressionContext -> visit(tree.unaryExpression())
            is P.UnaryExpressionContext -> {
                val variable = tree.rightVarExpression()
                if (variable != null) visit(variable) else visit(tree.unaryExpression())
            }
            is P.RightVarExpressionContext -> visit(tree.varWithSelector())
            is P.VarWithSelectorContext -> selector(tree)
            is P.JvmAccessExpressionContext -> visit(tree.propertyOperator())
            is P.PropertyOperatorContext -> {
                visit(tree.primary())
                tree.propertyOperatorExpression().forEach { visit(it.expression()) }
            }
            is P.VarContext -> {
                val bucket = tree.bucketExpression()
                val call = tree.functionCall()
                val suffix = tree.varWithSuffix()
                when {
                    bucket != null -> bucket.expression()?.let(::visit)
                    call != null -> visit(call)
                    suffix != null -> read(suffix)
                }
            }
            is P.BucketExpressionContext -> tree.expression()?.let(::visit)
            is P.FunctionCallContext -> call(tree)
            is P.VarWithSuffixContext -> read(tree)
            is P.IdentifierSuffixContext -> tree.expression()?.let(::visit)
            is P.CallArgumentContext -> {
                val lambda = tree.inlineLambda()
                if (lambda != null) visit(lambda) else tree.expression()?.let(::visit)
            }
            is P.InlineLambdaContext -> lambda(tree)
            is P.RangeContext -> tree.range1().forEach(::visit)
            is P.Range1Context -> tree.`var`()?.let(::visit)
            else -> Unit
        }
    }

    private fun visitChildren(tree: ParserRuleContext) {
        for (index in 0 until tree.childCount) {
            (tree.getChild(index) as? ParserRuleContext)?.let(::visit)
        }
    }

    private fun selector(tree: P.VarWithSelectorContext) {
        visit(tree.jvmAccessExpression())
        tree.selector().forEach { selector ->
            val value = selector.`var`() ?: return@forEach
            val call = value.functionCall()
            val suffix = value.varWithSuffix()
            val bucket = value.bucketExpression()
            when {
                // A selector field name or member call is never a free root symbol.
                call != null -> visit(call)
                suffix != null -> suffix.identifierSuffix().forEach { it.expression()?.let(::visit) }
                bucket != null -> bucket.expression()?.let(::visit)
            }
        }
    }

    private fun read(tree: P.VarWithSuffixContext) {
        val name = tree.Identifier().canonicalName
        if (scopes.none { name in it }) {
            environment.symbol(name)?.let { symbol -> free.putIfAbsent(symbol.symbol, symbol) }
        }
        tree.identifierSuffix().forEach { it.expression()?.let(::visit) }
    }

    private fun call(tree: P.FunctionCallContext) {
        val arguments = tree.arguments()
        arguments.readOnlyArgs()?.expressionList()?.expression()?.forEach(::visit)
        val normal = arguments.normalArgs()
        normal.positionalArguments()?.forEach(::visit)
        normal.mixedArguments()?.callArgument()?.forEach(::visit)
    }

    private fun lambda(tree: P.InlineLambdaContext) {
        scopes += LinkedHashSet(tree.lambdaParameterList()?.lambdaParameter()?.map { it.Identifier().canonicalName }.orEmpty())
        try {
            val body = tree.lambdaBody()
            top.mcfpp.syntax.LambdaBodySyntax.statements(body).forEach(::statement)
            top.mcfpp.syntax.LambdaBodySyntax.tail(body)?.let(::expression)
        } finally {
            scopes.removeAt(scopes.lastIndex)
        }
    }
}
