package top.mcfpp.analysis

import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.antlr.singleExpression
import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.FunctionTypePredicate
import top.mcfpp.model.property.SimpleAccessor
import top.mcfpp.syntax.LambdaBodySyntax
import top.mcfpp.type.*

/** Infer only predicates whose boolean result covers both outcomes of the selected parameter. */
internal object TypePredicateInference {
    fun publish(function: Function, body: Parser.CurlBlockContext? = function.ast) {
        if (function.typePredicate != null || function.returnType != MCFPPBaseType.Bool) return
        val expression = body?.statement()?.singleOrNull()?.returnStatement()?.expression() ?: return
        function.typePredicate = infer(function, expression, function.normalParams.map { it.identifier to it.type })
    }

    fun lambda(caller: Function, syntax: Parser.InlineLambdaContext,
               binding: top.mcfpp.analysis.lambda.LambdaBinding.BoundLambda): FunctionTypePredicate? {
        if (binding.resultType != MCFPPBaseType.Bool) return null
        val statements = LambdaBodySyntax.statements(syntax.lambdaBody())
        val expression = if (statements.isEmpty()) binding.tailExpression
            else if (binding.tailExpression == null) statements.singleOrNull()?.returnStatement()?.expression()
            else null
        return expression?.let { infer(caller, it, binding.parameters.map { parameter -> parameter.name to parameter.type }) }
    }

    private fun infer(caller: Function, expression: ParserRuleContext,
                      parameters: List<Pair<String, MCFPPType>>, negated: Boolean = false): FunctionTypePredicate? {
        val unary = singleExpression<Parser.UnaryExpressionContext>(expression)
        if (unary?.EXCL() != null) return infer(caller, unary.unaryExpression(), parameters, !negated)
        val comparison = singleExpression<Parser.EqualityExpressionContext>(expression) ?: return null
        val equal = when (comparison.op.singleOrNull()?.text) { "==" -> true; "!=" -> false; else -> return null }
        val left = comparison.relationalExpression(0)
        val right = comparison.relationalExpression(1)
        val equality = equal != negated
        return compare(caller, parameters, left, right, equality) ?: compare(caller, parameters, right, left, equality)
    }

    private fun compare(caller: Function, parameters: List<Pair<String, MCFPPType>>,
                        subject: ParserRuleContext, constant: ParserRuleContext, equal: Boolean): FunctionTypePredicate? {
        val selection = singleExpression<Parser.VarWithSelectorContext>(subject) ?: return null
        val base = singleExpression<Parser.VarWithSuffixContext>(selection.jvmAccessExpression())
            ?.takeIf { it.identifierSuffix().isEmpty() } ?: return null
        val index = parameters.indexOfFirst { it.first == base.Identifier().canonicalName }
        if (index < 0) return null
        val current = parameters[index].second
        val fields = selection.selector().map { selector ->
            if (selector.dot?.type != Parser.DOT) return null
            selector.`var`()?.varWithSuffix()?.takeIf { it.identifierSuffix().isEmpty() }
                ?.Identifier()?.canonicalName ?: return null
        }
        val selected = pathType(current, fields) ?: return null
        val literal = literal(caller, constant, selected) ?: return null
        if (!ControlFlowNarrowing.provesLiteralIdentity(selected, literal, nativeFloat = top.mcfpp.command.FloatProviders.enabled)) return null
        val target = if (fields.isEmpty() && equal) ControlFlowNarrowing.narrowEqual(current, literal)
            else if (fields.isEmpty()) {
                val complement = ControlFlowNarrowing.narrowNotEqual(current, literal)
                complement.takeIf { ControlFlowNarrowing.narrowEqual(it, literal) == MCFPPNeverType } ?: return null
            } else {
                val alternatives = (current as? MCFPPUnionType)?.types ?: return null
                val matching = alternatives.filter { alternative ->
                    val type = pathType(alternative, fields) ?: return null
                    val matches = when {
                        TypeRelations.isSubtype(type, literal) -> true
                        ControlFlowNarrowing.narrowEqual(type, literal) == MCFPPNeverType -> false
                        else -> return null
                    }
                    matches == equal
                }
                TypeCompositions.union(matching)
            }
        if (target == current || target == MCFPPNeverType || !TypeRelations.isSubtype(target, current)) return null
        return FunctionTypePredicate(index, target)
    }

    private fun pathType(type: MCFPPType, fields: List<String>): MCFPPType? {
        if (fields.isEmpty()) return type
        if (type is MCFPPUnionType)
            return TypeCompositions.union(type.types.map { pathType(it, fields) ?: return null })
        val name = fields.first()
        val property = (type as? MCFPPDataTemplateType)?.template?.scope?.getProperty(name)
        if (property != null && property.accessor !is SimpleAccessor) return null
        val field = RuntimeObjectLayouts.field(type, name)?.takeIf { it.readable && !it.optional } ?: return null
        return pathType(field.type, fields.drop(1))
    }

    private fun literal(caller: Function, constant: ParserRuleContext, expected: MCFPPType): MCFPPLiteralType? {
        val unary = singleExpression<Parser.UnaryExpressionContext>(constant) ?: return null
        val operand = unary.unaryExpression().takeIf { unary.SUB() != null } ?: unary
        val value = singleExpression<Parser.ValueContext>(operand)
        val enum = TypeCompositions.runtimeBase(expected) as? MCFPPEnumType
        if (value == null && enum == null) return null
        if (value == null && singleExpression<Parser.VarWithSelectorContext>(operand)?.selector()
                ?.all { it.`var`()?.varWithSuffix()?.identifierSuffix()?.isEmpty() == true } != true) return null
        return try {
            val bound = DeclarationBinding(caller, emptyMap()).syntax(constant, enum)
            bound.literalConstant?.let { bound.type as? MCFPPLiteralType ?: ConstantBinding.literalType(bound.type, it) }
        } catch (_: DeclarationBinding.Failure) { null }
    }
}
