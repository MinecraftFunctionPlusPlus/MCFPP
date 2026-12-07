package top.mcfpp.antlr

import org.antlr.v4.runtime.ParserRuleContext

/** Finds a single expression through precedence rules and parentheses, stopping at operators or selectors. */
internal inline fun <reified T : ParserRuleContext> singleExpression(context: ParserRuleContext): T? {
    var node = context
    while (node !is T) {
        node = (if (node is mcfppParser.BucketExpressionContext) node.expression()
            else node.children?.singleOrNull() as? ParserRuleContext) ?: return null
    }
    return node
}
