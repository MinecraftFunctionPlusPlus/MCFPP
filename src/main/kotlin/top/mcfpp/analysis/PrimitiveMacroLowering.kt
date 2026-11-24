package top.mcfpp.analysis

import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.mni.expand.*
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.type.TypeId

internal fun PrimitiveLowering.namespaceMacro(
    syntax: Parser.FunctionCallContext,
    trailing: Parser.InlineLambdaContext? = null
): ValueRef? {
    if (syntax.namespaceID().namespacePath() == null && syntax.namespaceID().text in visible &&
        !StructuredBindings.isBound(syntax.namespaceID())) return null
    if (!MacroCallPipeline.isPotentialMacro(syntax, function)) return null
    return macro(syntax, required = true) {
        MacroCallPipeline.lowerForTypedIR(syntax, function, trailing, ::macroInference)
    }
}

internal fun PrimitiveLowering.memberMacro(syntax: Parser.VarWithSelectorContext): ValueRef? {
    val call = syntax.selector().lastOrNull()?.`var`()?.functionCall() ?: return null
    if (!MacroCallPipeline.isPotentialMember(call, function)) return null
    return macro(syntax, required = false) {
        MacroCallPipeline.lowerMemberForTypedIR(syntax, function, ::macroInference)
    }
}

private fun PrimitiveLowering.macro(site: ParserRuleContext, required: Boolean, prepare: () -> TypedMacroCall?): ValueRef? {
    if (initializerFields != null) unsupported(Fallback.MACRO_CALL, site)
    val lexical = visible.toMutableMap()
    receiver?.let { lexical[it.name] = it }
    val key = PrimitiveMacroSite(MacroCallSite.of(function, StructuredSourceFacts.span(site)),
        lexical.mapValues { it.value.declaredType to macroConstants[it.value.id] })
    val prepared = preparedBodies.macroCalls.getOrPut(key) { prepare() ?: TypedMacroCall.NotMacro }
    if (prepared !is TypedMacroCall.Ready) {
        if (prepared == TypedMacroCall.Failed || required && prepared == TypedMacroCall.Unsupported)
            unsupported(Fallback.MACRO_CALL, site)
        return null
    }
    return try {
        MacroPlanToTypedIR(this, site, prepared).lower().also {
            expandedMacros += prepared.cached
            if (it is ValueRef.Result && it.type != MCFPPPrivateType.Void.typeId)
                valueSites[site.start.tokenIndex] = current.id to it.instruction
        }
    } catch (_: PrimitiveUnsupported) {
        unsupported(Fallback.MACRO_CALL, site)
    } catch (_: PrimitiveInvalid) {
        unsupported(Fallback.MACRO_CALL, site)
    }
}

private fun PrimitiveLowering.macroInference(): SourceInferenceBindings {
    val lexical = visible.toMutableMap()
    receiver?.let { lexical[it.name] = it }
    val values = lexical.mapValues { (_, symbol) ->
        val type = types.getValue(symbol.declaredType)
        DeclarationBinding.Bound(type, macroConstants[symbol.id]?.let { CompilerValue.Typed(type.typeId, it) })
    }
    val declarations = semanticLocals.mapNotNull { (id, symbol) ->
        values[symbol.name]?.takeIf { lexical[symbol.name] === symbol }?.let { id to it }
    }.toMap()
    val adapters = lexical.mapValues { (name, symbol) ->
        function.scope.vars[name]?.takeIf { it.symbol?.id == symbol.id } ?: types.getValue(symbol.declaredType)
            .buildUnConcrete(name).apply {
                this.symbol = symbol
                isConst = !symbol.mutable
            }
    }
    return SourceInferenceBindings(values, declarations, adapters)
}

internal data class PrimitiveMacroSite(
    val site: MacroCallSite,
    val lexical: Map<String, Pair<top.mcfpp.type.TypeId, CompilerValue?>>
)

internal fun PrimitiveLowering.macroSymbol(site: ParserRuleContext, hint: String, type: TypeId,
                                          runtime: Boolean = false): Symbol {
    val name = "\$macro_${site.start.tokenIndex}_$hint"
    val id = preparedBodies.macroSymbols.getOrPut(function.declarationId to name, SymbolId::fresh)
    return Symbol(id, name, type, mutable = true, forceRuntime = runtime, compilerTemporary = true)
        .also { symbols[name] = it }
}
