package top.mcfpp.mni.expand

import java.util.IdentityHashMap
import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.DeclarationDomainStamp
import top.mcfpp.analysis.PreparationDiagnostic
import top.mcfpp.analysis.PreparationFactCode
import top.mcfpp.analysis.PreparationFactFailure
import top.mcfpp.core.lang.Var
import top.mcfpp.io.info.MacroLoadingSnapshot
import top.mcfpp.mni.api.*
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.*
import top.mcfpp.type.*

import top.mcfpp.antlr.mcfppParser as P

/** Compiler handles are captured before session references or backend layouts are allocated. */
internal class CompilerSourceEnvironment internal constructor(
    val binding: BindingEnvironment,
    macros: MacroLoadingSnapshot,
    declarations: Map<FunctionKey, BindingEnvironment>,
    functions: Map<FunctionKey, Function>,
    symbols: Map<SymbolId, Var<*>>,
    fields: Set<FieldKey>,
    private val revision: DeclarationDomainStamp,
    /** Present only for declaration-processor preparation, never for ordinary call binding. */
    val declarationView: TemplateView? = null,
    preparedMacros: PreparedMacroCatalog? = null
) {
    internal constructor(
        binding: BindingEnvironment, macros: PreparedMacroCatalog,
        declarations: Map<FunctionKey, BindingEnvironment>, functions: Map<FunctionKey, Function>,
        symbols: Map<SymbolId, Var<*>>, fields: Set<FieldKey>, revision: DeclarationDomainStamp,
        declarationView: TemplateView? = null
    ) : this(binding, macros.sourceSnapshot, declarations, functions, symbols, fields, revision, declarationView, macros)

    val macros = preparedMacros ?: PreparedMacroCatalog(macros)
    val declarationEnvironments: Map<FunctionKey, BindingEnvironment> = immutableMap(declarations)
    val compilerFunctions: Map<FunctionKey, Function> = immutableMap(functions)
    val compilerSymbols: Map<SymbolId, Var<*>> = immutableMap(symbols)
    val fieldCapabilities: Set<FieldKey> = immutableSet(fields)
    fun requireCurrent() { macros.requireCurrent(); revision.requireCurrent() }

    internal fun withBinding(view: BindingEnvironment): CompilerSourceEnvironment {
        require(view.types === binding.types && view.scopeId == binding.scopeId &&
            view.executionContextId == binding.executionContextId) {
            "A frozen call view must retain its prepared type, scope and execution context"
        }
        return CompilerSourceEnvironment(view, macros, declarationEnvironments, compilerFunctions,
            compilerSymbols, fieldCapabilities, revision, declarationView)
    }
}

internal sealed interface CompilerCallPreparationResult {
    class Ready(val environment: CompilerSourceEnvironment, val call: SourceCall) : CompilerCallPreparationResult
    class Rejected(diagnostics: List<PreparationDiagnostic>) : CompilerCallPreparationResult {
        val diagnostics: List<PreparationDiagnostic> = immutableList(diagnostics)
    }
}

/** Declaration-only locals, such as callback parameters, have types before runtime Vars exist. */
internal class SourceInferenceBindings(
    val values: Map<String, DeclarationBinding.Bound>,
    val declarations: Map<top.mcfpp.library.syntax.DeclarationId, DeclarationBinding.Bound>,
    val adapters: Map<String, Var<*>> = emptyMap()
) {
    val identities = values.mapValues { Any() }
}

/** The caller supplies original syntax before visiting eager arguments. */
internal object CompilerBindingEnvironment {
    fun prepareCall(syntax: P.FunctionCallContext, caller: Function = Function.currFunction,
                    trailing: P.InlineLambdaContext? = null): CompilerCallPreparationResult = CompilerSourceIndex(caller).prepareCallDeclarations(syntax, trailing)
    fun prepareMemberCall(syntax: P.VarWithSelectorContext, caller: Function = Function.currFunction): CompilerCallPreparationResult = CompilerSourceIndex(caller).prepareMemberCallDeclarations(syntax)
}

/** One original syntax tree, one complete source domain. Each completion invalidates the entire
 * round, including ordinary declarations, defaults, callback descriptors and Java/Kotlin macros.
 */
internal class CompilerSourceIndex(
    private val caller: Function,
    private val maxRounds: Int = 32,
    private val declarationTarget: DataTemplate? = null,
    /** Original processor request whose closed arguments become an own view. */
    private val processorRequest: TemplateProcessorRequest? = null,
    private val nativeDirectory: PreparedNativeDirectory? = PreparedNativeDirectory.current(),
    private val inference: SourceInferenceBindings? = null
) {
    private fun preparationSpan(site: ParserRuleContext): SourceSpan = StructuredSourceFacts.span(site)
    init {
        require(maxRounds > 0)
    }
    private val symbolIds = IdentityHashMap<Any, SymbolId>()
    private var nextSymbol = 0L
    private fun symbol(identity: Any): SymbolId = symbolIds.getOrPut(identity) { SymbolId(SessionId(0), ++nextSymbol) }

    /**
     * Prepare the real canonical source domain for one completed declaration processor.
     *
     * The original annotation syntax is used only as the retained source root. The synthetic
     * caller is owned by [declarationTarget], so the ordinary accessibility walk yields the
     * template's legitimate private self fields without widening any capability. No preview or
     * manufactured public handle is used.
     */
    fun prepareDeclarationEnvironment(syntax: ParserRuleContext): CompilerSourceEnvironment {
        val source = preparationSpan(syntax)
        repeat(maxRounds) {
            val result = try {
                newRound(syntax, source).prepare()
            } catch (completion: CompletionRequired) {
                SourceRoundResult.Completion(completion.batch)
            }
            when (result) {
                is SourceRoundResult.Complete -> return result.environment
                is SourceRoundResult.Completion -> when (val completion = CompilerDeclarationPreparation().complete(result.batch)) {
                    is DeclarationCompletionResult.Rejected -> throw SourceBindingFailure(
                        source,
                        completion.diagnostics.joinToString { it.message }
                    )
                    is DeclarationCompletionResult.Completed -> completion.revision.requireCurrent()
                }
            }
        }
        throw SourceBindingFailure(source, "Declaration preparation exceeded its completion round budget")
    }

    fun prepareCallDeclarations(syntax: P.FunctionCallContext, trailing: P.InlineLambdaContext? = null): CompilerCallPreparationResult {
        val binder = SnapshotSourceCodeBinder(MacroCallPipeline::internalReferences)
        val root = if (trailing != null) syntax.parent as? P.LambdaCallExpressionContext ?: syntax else syntax
        return prepare(root) { environment -> binder.call(syntax, environment, trailing) }
    }

    fun prepareMemberCallDeclarations(syntax: P.VarWithSelectorContext, trailing: P.InlineLambdaContext? = null): CompilerCallPreparationResult {
        val binder = SnapshotSourceCodeBinder(MacroCallPipeline::internalReferences)
        return prepare(syntax, trailing) { environment -> binder.memberCall(syntax, environment, trailing) }
    }

    private fun prepare(syntax: ParserRuleContext, trailing: P.InlineLambdaContext? = null, bindCall: (BindingEnvironment) -> SourceCall): CompilerCallPreparationResult {
        val source = preparationSpan(syntax)
        try {
            repeat(maxRounds) {
                val result = try {
                    newRound(syntax, source, trailing).prepare()
                } catch (completion: CompletionRequired) {
                    SourceRoundResult.Completion(completion.batch)
                }
                when (result) {
                    is SourceRoundResult.Complete -> return CompilerCallPreparationResult.Ready(
                        result.environment,
                        bindCall(result.environment.binding)
                    )
                    is SourceRoundResult.Completion -> when (val completion = CompilerDeclarationPreparation().complete(result.batch)) {
                        is DeclarationCompletionResult.Rejected -> return CompilerCallPreparationResult.Rejected(completion.diagnostics)
                        is DeclarationCompletionResult.Completed -> completion.revision.requireCurrent()
                    }
                }
            }
            throw SourceBindingFailure(source, "Declaration preparation exceeded its completion round budget")
        } catch (failure: PreparationFactFailure) {
            return CompilerCallPreparationResult.Rejected(
                listOf(
                    PreparationDiagnostic(
                        failure.code,
                        failure.source,
                        failure.message.orEmpty(),
                        failure
                    )
                )
            )
        } catch (failure: SourceBindingFailure) {
            return CompilerCallPreparationResult.Rejected(
                listOf(
                    PreparationDiagnostic(
                        PreparationFactCode.UNSUPPORTED_EXPRESSION,
                        failure.source,
                        failure.message.orEmpty(),
                        failure
                    )
                )
            )
        } catch (failure: MacroSignatureException) {
            return CompilerCallPreparationResult.Rejected(
                listOf(
                    PreparationDiagnostic(
                        PreparationFactCode.UNPREPARED_TYPE,
                        source,
                        failure.message.orEmpty(),
                        failure
                    )
                )
            )
        } catch (failure: CodeModelException) {
            return CompilerCallPreparationResult.Rejected(
                listOf(
                    PreparationDiagnostic(
                        PreparationFactCode.UNPREPARED_TYPE,
                        failure.source,
                        failure.message.orEmpty(),
                        failure
                    )
                )
            )
        } catch (failure: ReflectiveOperationException) {
            return CompilerCallPreparationResult.Rejected(
                listOf(
                    PreparationDiagnostic(
                        PreparationFactCode.UNPREPARED_TYPE,
                        source,
                        "Cannot restore macro provider: ${failure.message}",
                        failure
                    )
                )
            )
        } catch (failure: LinkageError) {
            return CompilerCallPreparationResult.Rejected(
                listOf(
                    PreparationDiagnostic(
                        PreparationFactCode.UNPREPARED_TYPE,
                        source,
                        "Cannot link macro provider: ${failure.message}",
                        failure
                    )
                )
            )
        }
    }
    private fun newRound(syntax: ParserRuleContext, source: SourceSpan, trailing: P.InlineLambdaContext? = null) =
        CompilerSourceRound(caller, syntax, source, trailing, declarationTarget, processorRequest, nativeDirectory, inference, ::symbol)
}
