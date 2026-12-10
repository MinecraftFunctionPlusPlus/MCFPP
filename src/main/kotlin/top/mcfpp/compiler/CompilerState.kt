package top.mcfpp.compiler

import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.analysis.DeclarationDomainStamp
import top.mcfpp.analysis.EffectAnalysis
import top.mcfpp.analysis.ExpressionReturns
import top.mcfpp.backend.ReferenceAccessHelpers
import top.mcfpp.backend.SchedulerRuntime
import top.mcfpp.io.MCFPPFile
import top.mcfpp.io.info.LibraryMetadata
import top.mcfpp.mni.expand.ExpansionEpoch
import top.mcfpp.mni.expand.MacroExpansionCache
import top.mcfpp.mni.expand.PreparedNativeDirectory
import top.mcfpp.mni.expand.TemplateProcessorRunner
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.ProjectedSyntax
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool
import java.util.IdentityHashMap

/** Mutable state owned by one compiler invocation or by the thread's compatibility context. */
internal class CompilerState {
    val project = Project.State()
    var settings = CompileSettings.State()
    val globalScope = GlobalScope.State()
    val enumEvaluation = top.mcfpp.antlr.EnumEvaluation()
    var currentFile: MCFPPFile? = null
    var currentTemplate: DataTemplate? = null
    val functions by lazy(LazyThreadSafetyMode.NONE) { Function.State() }
    val entrypoints = linkedMapOf<String, Function>()
    val resourceIndex = CompilerResourceIndex.State()
    val referenceHelpers = ReferenceAccessHelpers.State()
    val declarationProcessors = TemplateProcessorRunner.State()
    val expansionEpoch = ExpansionEpoch()
    val macroExpansionCache = MacroExpansionCache()
    var compileTimeEvaluation: top.mcfpp.compiletime.CompileTimeEvaluation? = null
    var nativeDirectory: PreparedNativeDirectory? = null
    var temporaries = TempPool.State()
    val diagnostics = LogProcessor.State()
    val libraryMetadata = LibraryMetadata.State()
    val builtins = BuiltinDeclarations()
    val effects = EffectAnalysis.State()
    val expressionReturns = ExpressionReturns.State()
    var branchNarrowing: top.mcfpp.antlr.BranchNarrowing.Scope? = null
    val scheduler = SchedulerRuntime()
    val entityPoolLayouts = linkedMapOf<String, String>()
    var mirLowering = top.mcfpp.optimization.mir.LinkedMirProgram.Lowering()
    val structuredContexts = IdentityHashMap<ParserRuleContext, ProjectedSyntax>()
    val callbackRegistrationScopes = ArrayDeque<MutableList<Function>>()

    fun recordRegisteredFunction(function: Function) {
        for (scope in callbackRegistrationScopes) scope.add(function)
    }

    fun checkpoint(additionalRoots: List<Any> = emptyList()): CompilerSavepoint =
        CompilerSavepoint.capture(this, additionalRoots)

    fun checkpointDomains(
        domains: List<DeclarationDomainStamp.CompletionCapability>,
        additionalRoots: List<Any> = emptyList(),
    ): CompilerSavepoint = CompilerSavepoint.capture(this, domains, additionalRoots)

    fun requireActive() {
        check(CompilationSession.currentState === this) { "This compiler state is outside its active session" }
    }
}
