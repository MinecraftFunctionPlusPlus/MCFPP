package top.mcfpp.antlr

import org.antlr.v4.runtime.RuleContext

object RuleContextExtension {
    fun RuleContext.children() : List<RuleContext>{
        val list = mutableListOf<RuleContext>()
        for(i in 0..<childCount){
            list.add(getChild(i) as RuleContext)
        }
        return list
    }
}

internal fun mcfppParser.VarWithSuffixContext.isFinalMemberOf(expression: mcfppParser.ExpressionContext): Boolean {
    val selector = parent?.parent as? mcfppParser.SelectorContext ?: return false
    val chain = selector.parent as? mcfppParser.VarWithSelectorContext ?: return false
    return identifierSuffix().isEmpty() && chain.selector().lastOrNull() === selector &&
        chain.sourceInterval == expression.sourceInterval
}
