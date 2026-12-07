package top.mcfpp.mni.expand

import top.mcfpp.api.resources.MinecraftNames
import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.Project
import top.mcfpp.analysis.SymbolId
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.mni.api.*
import top.mcfpp.model.function.Function
import top.mcfpp.util.LogProcessor

internal sealed interface TypedMacroCall {
    data class Ready(val cached: CachedMacroPlan.Expanded, val functions: Map<FunctionKey, Function>,
                     val references: Set<SymbolId>) : TypedMacroCall
    object NotMacro : TypedMacroCall
    object Failed : TypedMacroCall
    object Unsupported : TypedMacroCall
    object RuntimeValue : TypedMacroCall
}

internal object MacroCallSession {
    private val cache get() = CompilationSession.currentState.macroExpansionCache

    fun forTypedIR(
        syntax: ParserRuleContext,
        caller: Function,
        prepare: () -> CompilerCallPreparationResult
    ): TypedMacroCall? {
        val budget = Project.macroExpansionBudget()
        val before = CompilationSession.currentState.checkpoint(arrayListOf(caller))
        return try {
            LogProcessor.beginDiagnosticCapture().use {
                caller.runInFunction {
                    val prepared = when (val result = prepare()) {
                        is CompilerCallPreparationResult.Ready -> result
                        is CompilerCallPreparationResult.Rejected -> {
                            cache.reject(site(caller, syntax), result.diagnostics)
                            return@runInFunction TypedMacroCall.Unsupported
                        }
                    }
                    if (!prepared.isMacro()) return@runInFunction null
                    if (prepared.runtimeTraversal() != null) return@runInFunction TypedMacroCall.RuntimeValue
                    withBindings(syntax, caller, prepared, budget) { cached, bindings ->
                        when (cached) {
                            is CachedMacroPlan.Failed -> TypedMacroCall.Failed
                            is CachedMacroPlan.Expanded -> TypedMacroCall.Ready(cached,
                                cached.bindings.functions.keys.associateWith(requireNotNull(bindings)::function),
                                prepared.call.arguments.filterIsInstance<BoundCallArgument.Reference>().mapNotNullTo(hashSetOf()) {
                                    prepared.environment.compilerSymbols[it.location.root.symbol]?.symbol?.id
                                })
                        }
                    }
                }
            }
        } finally {
            before.restore()
        }
    }

    fun forLegacy(
        syntax: ParserRuleContext,
        caller: Function,
        budget: ExpansionBudget,
        enclosing: CompilerEnclosingPreparation,
        runtime: ((CompilerCallPreparationResult.Ready) -> top.mcfpp.core.lang.Var<*>)?,
        prepare: () -> CompilerCallPreparationResult
    ): top.mcfpp.core.lang.Var<*>? {
        val site = site(caller, syntax)
        val prepared = when (val result = prepare()) {
            is CompilerCallPreparationResult.Rejected -> throw Rejected(cache.reject(site, result.diagnostics))
            is CompilerCallPreparationResult.Ready -> result
        }
        if (!prepared.isMacro()) return null
        if (prepared.runtimeTraversal() != null) return requireNotNull(runtime)(prepared)
        return withBindings(syntax, caller, prepared, budget) { cached, bindings ->
            if (cached is CachedMacroPlan.Failed) throw Rejected(cached)
            cached as CachedMacroPlan.Expanded
            val current = requireNotNull(bindings)
            val bridge = CompilerBridge(current)
            CompilerCommitBackend(enclosing).attach(current).commitCached(cached, bridge.prepare(cached.plan))
            publishDump(cached)
            if (cached.plan.resultType == null) top.mcfpp.core.lang.Void
            else checkNotNull(bridge.result()) { "Macro '${prepared.call.name}' committed without a result adapter" }
        }
    }

    class Rejected(val failure: CachedMacroPlan.Failed) : RuntimeException()

    fun publishDump(cached: CachedMacroPlan.Expanded) {
        cached.dump?.let(LogProcessor::info)
    }

    private fun site(caller: Function, syntax: ParserRuleContext) =
        MacroCallSite.of(caller, StructuredSourceFacts.span(syntax))

    private fun CompilerCallPreparationResult.Ready.isMacro() =
        (call.target.function as? ImmutableFunctionRef<*>)?.kind == FunctionKind.MACRO

    internal fun CompilerCallPreparationResult.Ready.runtimeTraversal(): String? {
        val function = call.target.function as ImmutableFunctionRef<*>
        return function.runtimeTraversal?.takeIf {
            function.parameters().zip(call.arguments).any { (parameter, argument) ->
                parameter.mode() == ParamMode.INLINE && argument is BoundCallArgument.Value
            }
        }
    }

    private fun <T> withBindings(
        syntax: ParserRuleContext,
        caller: Function,
        prepared: CompilerCallPreparationResult.Ready,
        budget: ExpansionBudget,
        consume: (CachedMacroPlan, CompilerSourceBindings?) -> T
    ): T {
        val call = prepared.call
        val site = site(caller, syntax)
        val key = call.cacheKey(site, prepared.environment.binding.types)
        cache[key]?.let { if (it is CachedMacroPlan.Failed) return consume(it, null) }
        val namespace = caller.namespace.takeIf(MinecraftNames::isNamespace) ?: "mcfpp"
        val configuration = if (site.callerArguments.isEmpty()) key.configurationKey
            else "${key.configurationKey}/${site.callerArguments}"
        val environment = CompilerSourceBindings.expansionEnvironment(prepared.environment, configuration, namespace)
        val backend = CompilerTransactionBackend { error("A detached macro expansion cannot publish its transaction") }
        ExpansionSession(ExpansionSite(call.source, key.canonicalSignature, configuration),
            budget, environment, CompilerTransaction(backend)).use { session ->
            val bindings = CompilerSourceBindings.capture(prepared.environment, session, caller)
            val cached = cache.getOrExpand(key) { expand(call, key.canonicalSignature, bindings) }
            if (cached is CachedMacroPlan.Expanded && !bindings.accepts(cached.plan)) bindings.rebind(cached.bindings)
            return consume(cached, bindings)
        }
    }

    private fun expand(call: SourceCall, signature: String, bindings: CompilerSourceBindings): CachedMacroPlan {
        val session = bindings.session
        return try {
            val environment = SourceProjectionEnvironment(bindings)
            val validated = MacroExpander(environment).expandSource(call).validate()
            session.finalizeHelpers()
            val plan = CodeLowerer().lower(validated, bindings.loweringTarget)
            if ((call.target.function.returnType() as ImmutableTypeRef<*>).kind != TypeKind.VOID && plan.resultType == null)
                throw CodeModelException(call.source, "Macro '${call.name}' declared a value but produced no lowering result")
            val staged = session.transaction.snapshot()
            val helpers = CompilerCommitBackend.lowerHelpers(staged, plan.domain)
            val changes = CompilerChanges(staged.helpers.map(StagedHelper::detach), staged.resources, staged.names, staged.warnings)
            val dump = if (Project.config.macroExpansion.dump)
                ExpansionDiagnostics.dump(validated.code, call.source, signature)
            else null
            CachedMacroPlan.Expanded(plan, changes, helpers, bindings.detach(plan, helpers.values), dump)
        } catch (failure: ExpansionFailure) {
            CachedMacroPlan.Failed(expansion = listOf(failure.diagnostic))
        } catch (failure: CodeModelException) {
            CachedMacroPlan.Failed(expansion = listOf(ExpansionDiagnostic(failure.source,
                failure.message ?: "Invalid generated code", session.budget.frames())))
        } catch (failure: Exception) {
            CachedMacroPlan.Failed(expansion = listOf(ExpansionDiagnostic(call.source,
                failure.message ?: failure.javaClass.simpleName, session.budget.frames())))
        }
    }
}
