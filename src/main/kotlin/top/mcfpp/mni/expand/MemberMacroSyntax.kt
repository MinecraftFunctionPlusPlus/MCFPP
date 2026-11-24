package top.mcfpp.mni.expand

import org.antlr.v4.runtime.CommonToken
import org.antlr.v4.runtime.tree.TerminalNodeImpl
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.type.MCFPPImmutableListType
import top.mcfpp.type.MCFPPListType
import top.mcfpp.type.MCFPPType

/** Presents keyword and bare trailing-lambda selectors to the same member call binder. */
internal object MemberMacroSyntax {
    const val receiverName = "\$mni_receiver"

    fun usesValueReceiver(type: MCFPPType?) = type is MCFPPListType || type is MCFPPImmutableListType

    fun onValue(syntax: P.VarWithSelectorContext): P.VarWithSelectorContext =
        P.VarWithSelectorContext(syntax.parent as? org.antlr.v4.runtime.ParserRuleContext, -1).apply {
            start = syntax.start
            stop = syntax.stop
            val jvm = P.JvmAccessExpressionContext(this, -1)
            val property = P.PropertyOperatorContext(jvm, -1)
            val primary = P.PrimaryContext(property, -1)
            val variable = P.VarContext(primary, -1)
            val suffix = P.VarWithSuffixContext(variable, -1).apply {
                start = syntax.start
                stop = syntax.start
                addChild(TerminalNodeImpl(CommonToken(start).apply { type = mcfppLexer.Identifier; text = receiverName }))
            }
            variable.addChild(suffix)
            primary.addChild(variable)
            property.addChild(primary)
            jvm.addChild(property)
            addChild(jvm)
            val last = syntax.selector().last()
            addChild(P.SelectorContext(this, -1).apply {
                start = last.start
                stop = last.stop
                addAnyChild(last.`var`())
                last.inlineLambda()?.let(::addAnyChild)
            })
        }

    fun selection(site: P.SelectorContext, trailing: P.InlineLambdaContext?): P.VarWithSelectorContext? {
        val parent = site.parent
        val (root, selectors) = when (parent) {
            is P.VarWithSelectorContext -> parent.jvmAccessExpression() to parent.selector()
            is P.LambdaCallExpressionContext -> parent.jvmAccessExpression() to parent.selector()
            else -> return null
        }
        val position = selectors.indexOf(site)
        if (position < 0) return null
        if (parent is P.VarWithSelectorContext && position == selectors.lastIndex &&
            site.`var`()?.functionCall() != null) return parent
        val original = site.`var`()?.functionCall()
        val token = site.memberKeyword()?.start ?: site.`var`()?.varWithSuffix()
            ?.takeIf { trailing != null && it.identifierSuffix().isEmpty() }?.Identifier()?.symbol
        if (original == null && token == null) return null
        val arguments = original?.arguments() ?: site.arguments() ?: if (trailing != null) {
            P.ArgumentsContext(null, -1).apply { addChild(P.NormalArgsContext(this, -1)) }
        } else return null
        return P.VarWithSelectorContext(parent, -1).apply {
            start = root.start
            stop = trailing?.stop ?: site.stop
            addAnyChild(root)
            selectors.take(position).forEach(::addAnyChild)
            val selector = P.SelectorContext(this, -1).apply {
                start = site.start
                stop = site.stop
                (site.SAFE_DOT() ?: site.DOT())?.let(::addAnyChild)
            }
            val variable = P.VarContext(selector, -1)
            val call = P.FunctionCallContext(variable, -1).apply {
                start = original?.start ?: token
                stop = original?.stop ?: site.stop
                addAnyChild(original?.namespaceID() ?: P.NamespaceIDContext(this, -1).apply {
                    start = token
                    stop = token
                    addChild(TerminalNodeImpl(CommonToken(token).apply { type = mcfppLexer.Identifier }))
                })
                addAnyChild(arguments)
            }
            variable.addChild(call)
            selector.addChild(variable)
            addChild(selector)
        }
    }
}
