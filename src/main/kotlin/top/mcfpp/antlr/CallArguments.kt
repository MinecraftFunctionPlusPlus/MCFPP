package top.mcfpp.antlr

/** Calls with named arguments require the signature-aware binder. */
internal fun mcfppParser.NormalArgsContext.mixedArguments(): mcfppParser.CallArgumentListContext? =
    callArgumentList()?.takeIf { list -> list.callArgument().any { it.ASSIGNMENT() != null } }

internal fun mcfppParser.NormalArgsContext.positionalArguments(): List<mcfppParser.ExpressionContext>? =
    callArgumentList()?.callArgument()
        ?.takeIf { list -> list.none { it.ASSIGNMENT() != null } }
        ?.mapNotNull { it.expression() }

internal fun mcfppParser.CallArgumentContext.inlineLambda(): mcfppParser.InlineLambdaContext? =
    expression()?.let { singleExpression<mcfppParser.InlineLambdaContext>(it) }
