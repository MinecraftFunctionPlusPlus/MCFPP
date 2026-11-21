package top.mcfpp.core.lang.entity

import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.antlr.MCFPPExprVisitor
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.Var
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPBaseType

/** Integer results scaled straight into vanilla float NBT need no legacy float component round trip. */
internal object DisplayScalarExpression {
    private data class Plan(val integer: ParserRuleContext, val scale: Double)

    fun assign(reference: Var<*>, expression: Parser.ExpressionContext): Boolean {
        if (!DisplayProperties.isFloat(reference)) return false
        val plan = plan(expression) ?: return false
        val value = MCFPPExprVisitor().visit(plan.integer) as? MCInt ?: return true
        if (!value.isError) DisplayProperties.setScaled(reference, value, plan.scale)
        return true
    }

    private fun unwrap(node: ParseTree): ParseTree = when {
        node is Parser.BucketExpressionContext && node.expression() != null -> unwrap(node.expression())
        node.childCount == 1 -> unwrap(node.getChild(0))
        else -> node
    }

    private fun plan(expression: Parser.ExpressionContext): Plan? = try {
        val binding = DeclarationBinding(Function.currFunction, emptyMap())
        val root = unwrap(expression)
        if (binding.expression(expression).type == MCFPPBaseType.Int) Plan(expression, 1.0)
        else if (root is Parser.MultiplicativeExpressionContext && root.op.size == 1 && root.op.single().text in setOf("/", "*")) {
            val integer = root.castExpression(0)
            val factor = root.castExpression(1)
            // The scale is a numeric literal; evaluating a user expression is never skipped.
            if (!factor.text.matches(Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?[fF]?")) ||
                binding.subexpression(integer).type != MCFPPBaseType.Int) null
            else {
                val closed = binding.subexpression(factor).constant
                val bits = ((closed as? CompilerValue.Typed)?.payload ?: closed) as? CompilerValue.FloatBits
                val number = bits?.let { Float.fromBits(it.bits).toDouble() }
                val scale = number?.let { if (root.op.single().text == "/") 1.0 / it else it }
                if (scale == null || !scale.isFinite() || scale == 0.0) null else Plan(integer, scale)
            }
        } else null
    } catch (_: DeclarationBinding.Failure) { null }
}
