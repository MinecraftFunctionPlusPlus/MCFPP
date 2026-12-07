package top.mcfpp.analysis

import top.mcfpp.library.syntax.lookupName
import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.antlr.BranchNarrowing
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.mni.expand.*
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.TypeId

internal fun PrimitiveLowering.namespaceMacro(
    syntax: Parser.FunctionCallContext,
    trailing: Parser.InlineLambdaContext? = null
): ValueRef? {
    if (syntax.namespaceID().namespacePath() == null && syntax.namespaceID().lookupName in visible &&
        !StructuredBindings.isBound(syntax.namespaceID())) return null
    if (!MacroCallPipeline.isPotentialMacro(syntax, function)) return null
    return macro(syntax, required = true) { infer ->
        MacroCallPipeline.lowerForTypedIR(syntax, function, trailing, infer)
    }
}

internal fun PrimitiveLowering.memberMacro(selector: Parser.SelectorContext, trailing: Parser.InlineLambdaContext?,
                                          receiverValue: ValueRef): ValueRef? {
    val syntax = MemberMacroSyntax.selection(selector, trailing) ?: return null
    val call = syntax.selector().lastOrNull()?.`var`()?.functionCall() ?: return null
    val receiverType = types[receiverValue.type] ?: return null
    if (call.namespaceID().lookupName == "filter")
        collectionSelection(receiverValue, selector, trailing, filterTraversal = true)?.let { return it }
    if (!MacroCallPipeline.isPotentialMember(call, function, receiverType)) return null
    if (!MemberMacroSyntax.usesValueReceiver(receiverType)) return macro(selector, required = true) { infer ->
        MacroCallPipeline.lowerMemberForTypedIR(syntax, function, trailing, infer)
    }
    val name = MemberMacroSyntax.receiverName
    val symbol = macroSymbol(selector, "receiver", receiverValue.type)
    instructions += Instruction.Declare(symbol)
    write(symbol, receiverValue)
    visible[name] = symbol
    return try {
        macro(selector, required = true) { infer ->
            MacroCallPipeline.lowerMemberForTypedIR(MemberMacroSyntax.onValue(syntax), function, trailing, infer)
        }
    } finally {
        visible.remove(name)
    }
}

private fun PrimitiveLowering.macro(site: ParserRuleContext, required: Boolean,
                                    prepare: (() -> SourceInferenceBindings) -> TypedMacroCall?): ValueRef? {
    if (initializerFields != null) unsupported(Fallback.MACRO_CALL, site)
    val lexical = visible.toMutableMap()
    receiver?.let { lexical[it.name] = it }
    val narrowed = lexical.filterValues { it.id in narrowedTypes }.keys
    val writable = BranchNarrowing.mutations(site, narrowed)
    val readTypes = lexical.mapValues { (name, symbol) ->
        narrowedTypes[symbol.id]?.takeUnless { name in writable } ?: types.getValue(symbol.declaredType)
    }
    val key = PrimitiveMacroSite(MacroCallSite.of(function, StructuredSourceFacts.span(site)),
        lexical.mapValues { (name, symbol) ->
            Triple(symbol.declaredType, readTypes.getValue(name).typeId, macroConstants[symbol.id])
        })
    val prepared = preparedBodies.macroCalls.getOrPut(key) {
        prepare { macroInference(lexical, readTypes) } ?: TypedMacroCall.NotMacro
    }
    if (prepared !is TypedMacroCall.Ready) {
        if (prepared == TypedMacroCall.Failed || prepared == TypedMacroCall.RuntimeValue || required && prepared == TypedMacroCall.Unsupported)
            unsupported(Fallback.MACRO_CALL, site)
        return null
    }
    return try {
        MacroPlanToTypedIR(this, site, prepared).lower().also {
            prepared.references.forEach(::invalidateNarrowing)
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

private fun PrimitiveLowering.macroInference(lexical: Map<String, Symbol>, readTypes: Map<String, MCFPPType>): SourceInferenceBindings {
    val values = lexical.mapValues { (name, symbol) ->
        val type = readTypes.getValue(name)
        val constant = macroConstants[symbol.id]?.takeIf { type.typeId == symbol.declaredType }
        DeclarationBinding.Bound(type, constant?.let { CompilerValue.Typed(type.typeId, it) })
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
    val lexical: Map<String, Triple<TypeId, TypeId, CompilerValue?>>
)

internal fun PrimitiveLowering.macroSymbol(site: ParserRuleContext, hint: String, type: TypeId,
                                          runtime: Boolean = false): Symbol {
    val name = "\$macro_${site.start.tokenIndex}_$hint"
    val id = preparedBodies.macroSymbols.getOrPut(function.declarationId to name, SymbolId::fresh)
    return Symbol(id, name, type, mutable = true, forceRuntime = runtime, compilerTemporary = true)
        .also { symbols[name] = it }
}
