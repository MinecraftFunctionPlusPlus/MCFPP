package top.mcfpp.core.lang.entity

import top.mcfpp.antlr.positionalArguments
import top.mcfpp.antlr.mixedArguments
import top.mcfpp.antlr.inlineLambda

import top.mcfpp.library.syntax.lookupName
import top.mcfpp.library.syntax.canonicalName
import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.mni.ReferenceData
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.type.MCFPPFunctionType
import top.mcfpp.type.MCFPPType

/** Prepares synchronous inline arguments after resolving the reference's MNI member. */
internal object EntityReadCallbacks {
    class Call(val arguments: List<ParserRuleContext>, private val readonly: Boolean, provider: NativeFunction) {
        val signature = provider.normalParams.single().type as MCFPPFunctionType

        fun lambda(): P.InlineLambdaContext {
            if (readonly || arguments.size != 1) throw DeclarationBinding.Failure("tryRead expects one inline synchronous callback")
            val node = arguments.single()
            return top.mcfpp.syntax.ExpressionShape.inlineLambda(node)
                ?: throw DeclarationBinding.Failure("tryRead requires an inline synchronous callback")
        }
    }

    fun provider(type: MCFPPType, selector: P.SelectorContext): NativeFunction? {
        val name = memberName(selector) ?: return null
        return ReferenceData.reader(type, name)
    }

    fun memberName(selector: P.SelectorContext): String? {
        val member = selector.`var`() ?: return null
        return member.functionCall()?.namespaceID()?.lookupName ?: member.varWithSuffix()?.Identifier()?.canonicalName
    }

    fun selector(type: MCFPPType, selector: P.SelectorContext, trailing: P.InlineLambdaContext? = null): Call? {
        val provider = provider(type, selector) ?: return null
        val syntax = selector.`var`()?.functionCall()?.arguments() ?: selector.arguments()
        val normal = syntax?.normalArgs()
        val arguments = normal?.mixedArguments()?.callArgument()?.map {
            it.inlineLambda() ?: it.expression()
        } ?: normal?.positionalArguments().orEmpty()
        return Call(arguments.filterNotNull() + listOfNotNull(trailing ?: selector.inlineLambda()), syntax?.readOnlyArgs() != null, provider)
    }
}
