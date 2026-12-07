package top.mcfpp.library.compiler

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.antlr.mcfppLexer as L
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.library.syntax.ConstantValue
import top.mcfpp.library.syntax.TypeSyntax
import top.mcfpp.library.syntax.canonicalLocalName
import top.mcfpp.model.compound.GenericDataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPConcreteType
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.MCFPPNotCompiledGenericType
import top.mcfpp.type.TypeSyntaxResolver

internal fun ConstantValue.compilerLiteralValue(): CompilerValue = when (this) {
    is ConstantValue.Integral -> CompilerValue.Integral(value)
    is ConstantValue.FloatBits -> CompilerValue.FloatBits(bits)
    is ConstantValue.DoubleBits -> CompilerValue.DoubleBits(bits)
    is ConstantValue.Bool -> CompilerValue.Bool(value)
    is ConstantValue.Text -> CompilerValue.Text(value)
    else -> error("Literal type requires a scalar constant")
}

/** Nominal literal types retain their author bindings even before a nominal shell is available. */
internal fun ExpressionProjection.literalType(value: TypeSyntax.Literal): P.LiteralTypeContext? {
    val key = bindings.builtinKey(value.primitive) ?: return null
    val context = P.LiteralTypeContext(null, -1)
    if (key == "string") {
        val text = (bindings.constant(value.constant) as? ConstantValue.Text)?.value ?: return null
        return node(context, value) { token(this, L.LineString, quote(text)) }
    }
    val parsed = scalar(value.constant, key, value) ?: return null
    return node(context, value) { child(this, parsed) }
}

/** The parser can only distinguish these type arguments from values after resolving the formal. */
internal fun LibraryCaptureState.readonlyLiteralArgument(
    function: Function, site: P.TypeBodyContext, argument: P.ExpressionContext, index: Int,
): P.TypeContext? {
    val name = site.className() ?: return null
    val local = name.canonicalLocalName
    val namespace = name.namespacePath()?.text
    val takesType = if (namespace == null && local in setOf("NBTRef", "NBTView", "EntityRef")) true else {
        when (val constructor = declaredType(function, local, namespace)) {
            is MCFPPDataTemplateType -> (constructor.template as? GenericDataTemplate)
                ?.readOnlyParams?.getOrNull(index)?.type == MCFPPConcreteType.Type
            is MCFPPNotCompiledGenericType -> true
            else -> false
        }
    }
    if (!takesType) return null
    val parsed = TypeSyntaxResolver.parseSyntax(argument.text) ?: return null
    val body = parsed.typeBody()
    return parsed.takeIf {
        body.literalType() != null || body.unionType() != null || !body.className()?.nestedClassName().isNullOrEmpty()
    }
}
