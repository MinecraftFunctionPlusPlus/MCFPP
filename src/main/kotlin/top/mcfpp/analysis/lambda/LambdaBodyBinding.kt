package top.mcfpp.analysis.lambda

import top.mcfpp.antlr.positionalArguments
import top.mcfpp.antlr.mixedArguments
import top.mcfpp.antlr.inlineLambda

import top.mcfpp.library.syntax.lookupName
import top.mcfpp.library.syntax.canonicalName
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.io.MCFPPFile
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.SpecializationPolicy
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.model.scope.IScopeWithType
import top.mcfpp.model.scope.SimpleScopeWithType
import top.mcfpp.mni.api.SourceSpan
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPFunctionType
import top.mcfpp.type.MCFPPFunctionType.ExecutionCategory
import top.mcfpp.type.MCFPPGenericParamType
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.TypeRelations
import top.mcfpp.type.UnresolvedType
import top.mcfpp.util.StringHelper.splitNamespaceID
import top.mcfpp.analysis.lambda.LambdaBinding.Diagnostic
import top.mcfpp.analysis.lambda.LambdaBinding.DiagnosticCode
import top.mcfpp.analysis.lambda.LambdaBinding.Environment
import top.mcfpp.analysis.lambda.LambdaBinding.Result
import top.mcfpp.analysis.lambda.LambdaBinding.diagnostic

internal object LambdaBodyBinding {
    data class Returned(val type: MCFPPType, val site: ParserRuleContext)
    data class BodyFacts(val returned: List<Returned>, val tail: P.ExpressionContext?, val tailType: MCFPPType?)

    fun analyze(syntax: P.InlineLambdaContext, visible: MutableMap<String, MCFPPType?>,
                environment: Environment, expectedResult: MCFPPType?): Result<BodyFacts> {
        val scan = ReturnScan(arrayListOf(), arrayListOf())
        scanBody(syntax.lambdaBody(), visible, environment, scan, expectedResult)
            ?.let { return Result.Rejected(it) }
        val tail = top.mcfpp.syntax.LambdaBodySyntax.tail(syntax.lambdaBody())
        tail?.let { expression ->
            scanExpressionReturns(expression, visible, environment, scan, expectedResult)
            scanExpressionForIt(expression, visible, environment, expectedResult)
                ?.let { return Result.Rejected(it) }
        }
        val tailType = tail?.let {
            expressionType(it, environment, visible)
                ?: directLambda(it)?.let { lambda -> lambdaExpressionType(lambda, environment, expectedResult) }
        }
        scan.valueResults.firstOrNull()?.let { return Result.Rejected(it) }
        return Result.Bound(BodyFacts(scan.values.toList(), tail, tailType))
    }

    private class ReturnScan(
        val values: MutableList<Returned>,
        val valueResults: MutableList<Diagnostic>
    )

    private fun scanExpressionReturns(node: ParseTree, visible: Map<String, MCFPPType?>,
                                      environment: Environment, returns: ReturnScan, expected: MCFPPType?) {
        if (node is P.InlineLambdaContext || node is P.BlockContext || node is P.CurlBlockContext || node is P.CommandBlockContext) return
        if (node is P.ReturnExpressionContext) {
            val expression = node.expression()
            val type = if (expression == null) MCFPPPrivateType.Void else expressionType(expression, environment, visible)
                ?: directLambda(expression)?.let { lambdaExpressionType(it, environment, expected) }
            if (type == null) returns.valueResults += diagnostic(node, DiagnosticCode.UNRESOLVED_RETURN_TYPE,
                "Cannot resolve return expression type '${expression?.text}'")
            else returns.values += Returned(type, node)
        }
        for (index in 0 until node.childCount) scanExpressionReturns(node.getChild(index), visible, environment, returns, expected)
    }

    /**
     * Walks a lambda body in source order. Existing local declarations become visible to
     * later statements and to the tail expression, while every `it` reference is checked
     * against the lexical binding that is active at that point.
     */
    private fun scanBody(
        body: P.LambdaBodyContext,
        visible: MutableMap<String, MCFPPType?>,
        environment: Environment,
        returns: ReturnScan,
        expectedResult: MCFPPType? = null
    ): Diagnostic? {
        for (statement in top.mcfpp.syntax.LambdaBodySyntax.statements(body)) {
            scanStatement(statement, visible, environment, returns, expectedResult)?.let { return it }
        }
        return null
    }

    private fun scanBlock(
        block: P.BlockContext,
        visible: MutableMap<String, MCFPPType?>,
        environment: Environment,
        returns: ReturnScan,
        expectedResult: MCFPPType? = null
    ): Diagnostic? {
        val curl = block.curlBlock()
        if (curl != null) {
            for (statement in curl.statement()) {
                scanStatement(statement, visible, environment, returns, expectedResult)?.let { return it }
            }
            return null
        }
        return block.statement()?.let { scanStatement(it, visible, environment, returns, expectedResult) }
    }

    private fun scanStatement(
        statement: P.StatementContext,
        visible: MutableMap<String, MCFPPType?>,
        environment: Environment,
        returns: ReturnScan,
        expectedResult: MCFPPType?
    ): Diagnostic? {
        scanExpressionReturns(statement, visible, environment, returns, expectedResult)
        statement.commandBlock()?.let { block ->
            for (nested in block.statement()) {
                scanStatement(nested, visible, environment, returns, expectedResult)?.let { return it }
            }
            return null
        }
        statement.fieldDeclaration()?.let { declaration ->
            val declared = declaration.type()?.let { environment.resolveType(it) }
            declaration.expression()?.let { initializer ->
                scanExpressionForIt(initializer, visible, environment, declared)?.let { return it }
            }
            val name = declaration.Identifier().canonicalName
            val inferred = declaration.expression()?.let { expressionType(it, environment, visible) }
            // A declaration always shadows an outer binding, even when its initializer
            // cannot supply a type; a later unresolved use must not fall back to the outer
            // declaration.
            visible[name] = declared ?: inferred
            return null
        }
        statement.returnStatement()?.let { returned ->
            val expression = returned.expression()
            if (expression == null) {
                returns.values += Returned(MCFPPPrivateType.Void, returned)
            } else {
                scanExpressionForIt(expression, visible, environment, expectedResult)?.let { return it }
                val inline = directLambda(expression)
                val type = if (inline != null) lambdaExpressionType(inline, environment, expectedResult)
                    else expressionType(expression, environment, visible)
                if (type == null) returns.valueResults += diagnostic(returned,
                    DiagnosticCode.UNRESOLVED_RETURN_TYPE,
                    "Cannot resolve return expression type '${expression.text}'")
                else {
                    returns.values += Returned(type, returned)
                }
            }
            return null
        }
        statement.ifStatement()?.let { node ->
            node.conditionExpression()?.let { condition ->
                scanExpressionForIt(condition, visible, environment)?.let { return it }
            }
            val blocks = arrayListOf<P.BlockContext>()
            node.block()?.let { blocks += it }
            node.elseIfStatement().forEach { branch ->
                branch.conditionExpression()?.let { condition ->
                    scanExpressionForIt(condition, visible, environment)?.let { return it }
                }
                branch.block()?.let { blocks += it }
            }
            node.elseStatement()?.block()?.let { blocks += it }
            for (block in blocks) {
                scanBlock(block, LinkedHashMap(visible), environment, returns, expectedResult)?.let { return it }
            }
            return null
        }
        statement.whileStatement()?.let { node ->
            node.conditionExpression()?.let { condition ->
                scanExpressionForIt(condition, visible, environment)?.let { return it }
            }
            return scanBlock(node.block(), LinkedHashMap(visible), environment, returns, expectedResult)
        }
        statement.doWhileStatement()?.let { node ->
            node.expression()?.let { condition ->
                scanExpressionForIt(condition, visible, environment)?.let { return it }
            }
            return scanBlock(node.block(), LinkedHashMap(visible), environment, returns, expectedResult)
        }
        statement.foreachStatement()?.let { node ->
            node.expression()?.let { source ->
                scanExpressionForIt(source, visible, environment)?.let { return it }
            }
            val nested = LinkedHashMap(visible)
            nested[node.Identifier().canonicalName] = null
            return scanBlock(node.block(), nested, environment, returns, expectedResult)
        }
        statement.contextScopeStatement()?.let { node ->
            return scanBlock(node.block(), LinkedHashMap(visible), environment, returns, expectedResult)
        }
        statement.tryStoreStatement()?.let { node ->
            return scanBlock(node.block(), LinkedHashMap(visible), environment, returns, expectedResult)
        }
        return scanExpressionForIt(statement, visible, environment)
    }

    /**
     * Resolves `it` lexically. A nested lambda resolves its own target before this scan:
     * a contextual single-parameter target introduces/shadow `it`, while zero-parameter,
     * explicitly named and no-target nested lambdas keep reading the enclosing binding.
     */
    private fun scanExpressionForIt(
        node: ParseTree,
        visible: Map<String, MCFPPType?>,
        environment: Environment,
        expected: MCFPPType? = null
    ): Diagnostic? {
        // The expected result constrains a lambda used directly as this expression's value.
        // Keep it across the grammar's expression/primary wrappers, without applying it to
        // unrelated lambdas nested inside call arguments or binary operands.
        directLambda(node)?.let {
            return scanNestedLambda(it, visible, environment, expected)
        }
        if (node is P.VarWithSuffixContext && node.Identifier().canonicalName == "it" && !visible.containsKey("it"))
            return diagnostic(node, DiagnosticCode.UNBOUND_IT,
                "Cannot bind 'it': this lambda has no parameter list and no single-parameter target signature")
        for (index in 0 until node.childCount) {
            scanExpressionForIt(node.getChild(index), visible, environment)?.let { return it }
        }
        return null
    }

    private fun directLambda(syntax: ParseTree): P.InlineLambdaContext? {
        var node = syntax
        while (true) {
            if (node is P.InlineLambdaContext) return node
            if (node.childCount != 1) return null
            node = node.getChild(0)
        }
    }

    private fun scanNestedLambda(
        lambda: P.InlineLambdaContext,
        visible: Map<String, MCFPPType?>,
        environment: Environment,
        expected: MCFPPType?
    ): Diagnostic? {
        val parameters = lambda.lambdaParameterList()?.lambdaParameter().orEmpty()
        val targets = (environment.lambdaTargets(lambda) + listOfNotNull(expected as? MCFPPFunctionType))
            .distinctBy { it.typeId }
        if (targets.size > 1) return diagnostic(lambda, DiagnosticCode.AMBIGUOUS_TARGET,
            "Cannot infer the nested lambda's signature: overloaded targets are ambiguous (" +
                targets.joinToString { it.typeName } + ")")
        val target = targets.singleOrNull()
        if (parameters.isEmpty() && target != null && target.parameters.size > 1) return diagnostic(lambda,
            DiagnosticCode.PARAMETER_COUNT_MISMATCH,
            "A lambda without a parameter list can only target zero or one parameter, but " +
                "${target.typeName} expects ${target.parameters.size}")
        val nestedVisible = LinkedHashMap(visible)
        if (parameters.isEmpty()) {
            if (target != null && target.parameters.size == 1)
                nestedVisible["it"] = target.parameters.single()
        } else {
            parameters.forEachIndexed { index, parameter ->
                val name = parameter.Identifier().canonicalName
                nestedVisible[name] = parameter.type()?.let { environment.resolveType(it) }
                    ?: target?.parameters?.getOrNull(index)
            }
        }
        // Nested returns belong to the nested lambda's own binding call. They are scanned
        // here only so `it` in their expressions is checked against the nested scope.
        scanBody(lambda.lambdaBody(), nestedVisible, environment,
            ReturnScan(arrayListOf(), arrayListOf()), target?.result)
            ?.let { return it }
        top.mcfpp.syntax.LambdaBodySyntax.tail(lambda.lambdaBody())?.let { tail ->
            scanExpressionForIt(tail, nestedVisible, environment, target?.result)?.let { return it }
        }
        return null
    }

    /**
     * A lambda used as a value has the target signature resolved from its call/declaration
     * context or from the expected result type. Without a unique target its own parameters
     * would have to be inferred, which this source-binding boundary does not guess.
     */
    private fun lambdaExpressionType(
        lambda: P.InlineLambdaContext,
        environment: Environment,
        expected: MCFPPType?
    ): MCFPPType? = (environment.lambdaTargets(lambda) + listOfNotNull(expected as? MCFPPFunctionType))
        .distinctBy { it.typeId }
        .singleOrNull()

    private fun expressionType(
        syntax: P.ExpressionContext,
        environment: Environment,
        visible: Map<String, MCFPPType?>
    ): MCFPPType? {
        syntax.lambdaCallExpression()?.let { return null }
        return binaryType(syntax.commonBinaryOperatorExpression(), environment, visible)
    }

    private fun primaryType(
        syntax: P.PrimaryContext,
        environment: Environment,
        visible: Map<String, MCFPPType?>
    ): MCFPPType? = when {
        syntax.inlineLambda() != null -> null
        syntax.value()?.nbtValue()?.nbtList() != null -> {
            val elements = syntax.value().nbtValue().nbtList().expression().map { expressionType(it, environment, visible) }
            val element = elements.firstOrNull()
            if (element != null && elements.all { it == element }) top.mcfpp.type.MCFPPListType(element) else null
        }
        syntax.value() != null -> valueType(syntax.value())
        syntax.`var`() != null -> varType(syntax.`var`(), environment, visible)
        syntax.range() != null -> MCFPPBaseType.Range
        syntax.type() != null -> top.mcfpp.type.MCFPPConcreteType.Type
        syntax.THIS() != null -> environment.caller?.owner?.getType()
        else -> null
    }

    private fun varType(
        syntax: P.VarContext,
        environment: Environment,
        visible: Map<String, MCFPPType?>
    ): MCFPPType? {
        syntax.varWithSuffix()?.let { suffix ->
            if (suffix.identifierSuffix().isEmpty()) {
                val name = suffix.Identifier().canonicalName
                // A declaration that could not be typed still shadows the outer binding;
                // never fall back and silently reuse the shadowed type.
                if (visible.containsKey(name)) return visible[name]
                environment.symbolTypes[name]?.let { return it }
            }
            return null
        }
        syntax.functionCall()?.let { call ->
            val name = call.namespaceID().lookupName
            if (!name.contains(':') && visible.containsKey(name))
                return (visible[name] as? MCFPPFunctionType)?.result
            val normal = call.arguments().normalArgs()
            val arguments = normal.mixedArguments()?.callArgument()?.map { it.expression() }
                ?: normal.positionalArguments().orEmpty()
            return environment.callReturnTypeWithArguments(call, arguments.map { argument ->
                argument?.let { expressionType(it, environment, visible) }
            })
        }
        syntax.bucketExpression()?.expression()?.let { return expressionType(it, environment, visible) }
        return null
    }

    private fun valueType(syntax: P.ValueContext): MCFPPType? = when {
        syntax.nbtValue() != null -> when {
            syntax.nbtValue().nbtInt() != null -> MCFPPBaseType.Int
            syntax.nbtValue().nbtBool() != null -> MCFPPBaseType.Bool
            syntax.nbtValue().nbtFloat() != null -> MCFPPBaseType.Float
            syntax.nbtValue().nbtDouble() != null -> top.mcfpp.type.MCFPPNBTType.Double
            syntax.nbtValue().nbtByte() != null -> top.mcfpp.type.MCFPPNBTType.Byte
            syntax.nbtValue().nbtShort() != null -> top.mcfpp.type.MCFPPNBTType.Short
            syntax.nbtValue().nbtLong() != null -> top.mcfpp.type.MCFPPNBTType.Long
            syntax.nbtValue().LineString() != null -> MCFPPBaseType.String
            else -> null
        }
        syntax.multiLineStringLiteral()?.multiLineStringContent()?.any { it.multiLineStringExpression() != null } == true ->
            MCFPPBaseType.JsonText
        syntax.LineString() != null || syntax.multiLineStringLiteral() != null -> MCFPPBaseType.String
        syntax.TargetSelector() != null -> top.mcfpp.type.MCFPPEntityType.NormalSelector
        syntax.NULL() != null -> MCFPPPrivateType.Null
        else -> null
    }

    private fun binaryType(
        syntax: P.CommonBinaryOperatorExpressionContext?,
        environment: Environment,
        visible: Map<String, MCFPPType?>
    ): MCFPPType? = syntax?.let { treeType(it, environment, visible) }

    /** Type inference over the expression grammar, sufficient for contextual tail validation. */
    private fun treeType(
        node: ParserRuleContext,
        environment: Environment,
        visible: Map<String, MCFPPType?>
    ): MCFPPType? = when (node) {
        is P.ExpressionContext -> expressionType(node, environment, visible)
        is P.PrimaryContext -> primaryType(node, environment, visible)
        is P.ValueContext -> valueType(node)
        is P.VarContext -> varType(node, environment, visible)
        is P.VarWithSuffixContext -> if (node.identifierSuffix().isEmpty()) {
            val name = node.Identifier().canonicalName
            if (visible.containsKey(name)) visible[name] else environment.symbolTypes[name]
        } else null
        is P.FunctionCallContext -> environment.callReturnType(node)
        is P.RangeContext -> MCFPPBaseType.Range
        is P.BucketExpressionContext -> node.expression()?.let { expressionType(it, environment, visible) }
        is P.CastExpressionContext -> node.type()?.let { environment.resolveType(it) }
            ?: treeType(node.unaryExpression(), environment, visible)
        is P.UnaryExpressionContext -> if (node.rightVarExpression() != null)
            treeType(node.rightVarExpression(), environment, visible)
            else treeType(node.unaryExpression(), environment, visible)
        is P.RightVarExpressionContext -> treeType(node.varWithSelector(), environment, visible)
        is P.ElvisExpressionContext -> {
            val types = listOfNotNull(treeType(node.additiveExpression(), environment, visible)) +
                node.elvisOperand().mapNotNull { it.additiveExpression()?.let { rhs -> treeType(rhs, environment, visible) } }
            types.reduceOrNull(top.mcfpp.analysis.OptionalExpressions::resultType)
        }
        is P.VarWithSelectorContext -> {
            if (node.selector().isEmpty()) treeType(node.jvmAccessExpression(), environment, visible)
            else environment.caller?.let { caller ->
                try {
                    top.mcfpp.analysis.DeclarationBinding(caller,
                        visible.mapNotNull { (name, type) -> type?.let { name to it } }.toMap()).syntax(node).type
                } catch (_: top.mcfpp.analysis.DeclarationBinding.Failure) { null }
            }
        }
        is P.JvmAccessExpressionContext -> treeType(node.propertyOperator(), environment, visible)
        is P.PropertyOperatorContext -> treeType(node.primary(), environment, visible)
        is P.ConditionalOrExpressionContext,
        is P.ConditionalAndExpressionContext,
        is P.EqualityExpressionContext,
        is P.RelationalExpressionContext,
        is P.AdditiveExpressionContext,
        is P.MultiplicativeExpressionContext,
        is P.CommonBinaryOperatorExpressionContext -> foldType(node, environment, visible)
        else -> null
    }

    private fun foldType(
        node: ParserRuleContext,
        environment: Environment,
        visible: Map<String, MCFPPType?>
    ): MCFPPType? {
        val operands = (0 until node.childCount).mapNotNull { node.getChild(it) as? ParserRuleContext }
        if (operands.isEmpty()) return null
        val operators = (0 until node.childCount).mapNotNull { index ->
            val child = node.getChild(index)
            if (child is ParserRuleContext) null else child.text?.takeIf {
                it.isNotBlank() && it != "\n" && it != "\r\n"
            }
        }
        var result = treeType(operands.first(), environment, visible) ?: return null
        for ((index, operand) in operands.drop(1).withIndex()) {
            val right = treeType(operand, environment, visible) ?: return null
            val operation = operators.getOrNull(index) ?: return null
            result = operationType(operation, result, right) ?: return null
        }
        return result
    }

    private fun operationType(operation: String, left: MCFPPType, right: MCFPPType): MCFPPType? = when {
        operation == "|" && left == top.mcfpp.type.MCFPPConcreteType.Type &&
            right == top.mcfpp.type.MCFPPConcreteType.Type -> top.mcfpp.type.MCFPPConcreteType.Type
        operation == "+" && left == MCFPPBaseType.String && right == MCFPPBaseType.String -> MCFPPBaseType.String
        else -> (TypeRelations.resolveScoreOperator(operation, left.typeId, right.typeId)
            ?: TypeRelations.resolveOperator(operation, left.typeId, right.typeId))
            ?.let { MCFPPType.resolveTypeId(it) }
    }

}
