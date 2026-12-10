package top.mcfpp.core.lang.ref

import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.antlr.MCFPPExprVisitor
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.Var
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPBaseType

private val floatFactor = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?[fF]?")

/** 将可识别的整数或缩放表达式直接写成实体 float 标签，省去中间的 MCFPP 浮点布局。 */
internal object NbtFloatAssignment {
    /** 一次可直接生成 execute store 的赋值。 */
    private data class Plan(
        /** 按普通规则求值的整数表达式。 */
        val integer: ParserRuleContext,
        /** 写入原版 float 标签时乘以的已知比例。 */
        val scale: Double
    )

    /** 尝试接管赋值。返回 false 时，调用方继续走普通属性赋值。 */
    fun assign(reference: Var<*>, expression: Parser.ExpressionContext, visitor: MCFPPExprVisitor = MCFPPExprVisitor()): Boolean {
        val field = EntityNbtField.from(reference) ?: return false
        if (field.encoding != EntityNbtEncoding.FLOAT) return false
        val plan = plan(expression) ?: return false
        val evaluated = if (plan.integer is Parser.ExpressionContext) visitor.visitExpression(plan.integer, MCFPPBaseType.Int)
        else visitor.visit(plan.integer)
        val value = (evaluated as? MCInt) ?: (StorageAccess.primitiveView(evaluated) as? MCInt) ?: return false
        if (!value.isError) field.writeScaledFloat(reference, value, plan.scale)
        return true
    }

    /** 跳过括号和单子节点，找到实际决定表达式形状的语法节点。 */
    private fun unwrap(node: ParseTree): ParseTree = when {
        node is Parser.BucketExpressionContext && node.expression() != null -> unwrap(node.expression())
        node.childCount == 1 -> unwrap(node.getChild(0))
        else -> node
    }

    /** 识别整数，或整数乘除可用的浮点字面量，返回需要求值的部分及写入比例。 */
    private fun plan(expression: Parser.ExpressionContext): Plan? = try {
        val binding = DeclarationBinding(Function.currFunction, emptyMap())
        val root = unwrap(expression)
        if (binding.expression(expression).type == MCFPPBaseType.Int) Plan(expression, 1.0)
        else if (root is Parser.MultiplicativeExpressionContext && root.op.size == 1 && root.op.single().text in setOf("/", "*")) {
            val integer = root.castExpression(0)
            val factor = root.castExpression(1)
            // 比例只从字面量取得，含函数调用等求值行为的右侧表达式留给普通赋值处理。
            if (!factor.text.matches(floatFactor) ||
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
