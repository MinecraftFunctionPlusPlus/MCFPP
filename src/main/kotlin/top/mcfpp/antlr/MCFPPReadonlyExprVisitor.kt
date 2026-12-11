package top.mcfpp.antlr

import top.mcfpp.Project.withCompilationContext
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.core.lang.Var
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.IScopeWithType
import top.mcfpp.type.MCFPPEnumType
import top.mcfpp.type.MCFPPType

/** Readonly expressions use the declaration binder and immutable values, never executable bodies. */
class MCFPPReadonlyExprVisitor(
    private val enumType: MCFPPEnumType? = null,
    private val lookupTypeScope: IScopeWithType? = null,
    private val lexicalCaller: Function? = null,
    private val expectedType: MCFPPType? = null
) : mcfppParserBaseVisitor<Var<*>?>() {
    override fun visitExpression(ctx: mcfppParser.ExpressionContext): Var<*>? = withCompilationContext(ctx) {
        val caller = lexicalCaller ?: Function.currFunction
        val scope = lookupTypeScope ?: caller.scope
        val members = enumType?.let { type ->
            type.enum.members.mapValues { (_, member) ->
                DeclarationBinding.Bound(type, type.snapshot(member))
            }
        }.orEmpty()
        try {
            val binding = DeclarationBinding(caller, emptyMap(), members, lookupScope = scope, captureValues = true,
                declarationConstantsOnly = true)
            binding.closedValue(binding.readonly(ctx, expectedType))
        } catch (_: DeclarationBinding.Failure) {
            null
        } catch (_: top.mcfpp.analysis.PreparationFactFailure) {
            null
        }
    }
}
