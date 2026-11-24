package top.mcfpp.mni.expand

import top.mcfpp.compiler.CompilationSession
import top.mcfpp.Project
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.mni.api.FunctionKind
import top.mcfpp.mni.api.ImmutableFunctionRef
import top.mcfpp.model.Namespace
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.StringHelper.splitNamespaceID
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.analysis.StructuredBindings
import top.mcfpp.analysis.StructuredNameBinding
import top.mcfpp.analysis.PreparationDiagnostic
import top.mcfpp.analysis.PreparationFactCode
import top.mcfpp.analysis.PreparationFactFailure
import org.antlr.v4.runtime.tree.ParseTree

/** Bound D11 tokens resolve only inside their original prepared unit directory. */
internal interface FrozenMacroCandidates {
    val directory: PreparedNativeDirectory
    fun bind(catalog: SourceTypeCatalog): List<MacroFunction>
}

/** Shared source-call preparation for TypedIR and the eager visitor. */
internal object MacroCallPipeline {
    /** Internal call sites may supply original writable addresses. Public call parsing supplies none. */
    fun bindInternalReferences(call: P.FunctionCallContext, positions: Set<Int>) =
        CompilationSession.currentState.macroExpansionCache.bindReferences(call, positions)

    fun internalReferences(call: P.FunctionCallContext): Set<Int> =
        CompilationSession.currentState.macroExpansionCache.references(call)

    /**
     * Purely detect whether [syntax] can name a declared namespace macro. This reads immutable
     * macro metadata only; it never visits an argument, completes a declaration or invokes a host.
     */
    fun isPotentialMacro(syntax: P.FunctionCallContext, caller: Function = Function.currFunction): Boolean {
        StructuredBindings.name(syntax.namespaceID(), caller)?.let { return it is StructuredNameBinding.Macros }
        val (namespace, identifier) = syntax.namespaceID().text.splitNamespaceID()
        val namespaces = if (namespace != null) listOfNotNull(
            GlobalScope.localNamespaces[namespace],
            GlobalScope.importedLibNamespaces[namespace],
            GlobalScope.libNamespaces[namespace],
            GlobalScope.stdNamespaces[namespace]
        ) else visibleNamespaces(caller)
        return namespaces.any { owner ->
            PreparedNativeDirectory.current()?.hasMacro(owner.identifier, identifier) == true ||
            owner.macroDeclarations().any { descriptor ->
                descriptor.receiverType == null && descriptor.identifier.ifEmpty { descriptor.methodName } == identifier
            }
        }
    }

    /** Declaration inference prepares immutable argument/type facts without invoking or expanding a host. */
    fun declaredResultType(syntax: P.FunctionCallContext, caller: Function,
                           values: Map<String, top.mcfpp.analysis.DeclarationBinding.Bound> = emptyMap(),
                           declarations: Map<top.mcfpp.library.syntax.DeclarationId, top.mcfpp.analysis.DeclarationBinding.Bound> = emptyMap(),
                           trailing: P.InlineLambdaContext? = null): top.mcfpp.type.MCFPPType? {
        val binding = StructuredBindings.name(syntax.namespaceID(), caller)
        val frozen = (binding as? StructuredNameBinding.Macros)?.candidates
        if (binding != null && frozen == null) return null
        val (namespace, identifier) = syntax.namespaceID().text.splitNamespaceID()
        if (frozen == null && namespace == null && caller.scope.getVar(identifier)?.type is top.mcfpp.type.MCFPPFunctionType)
            return null
        if (frozen == null && !isPotentialMacro(syntax, caller)) return null
        val inference = SourceInferenceBindings(values, declarations)
        val preparation = if (frozen == null) CompilerSourceIndex(caller, inference = inference).prepareCallDeclarations(syntax, trailing)
            else prepareFrozen(syntax, caller, trailing, frozen, inference)
        return declaredResult(preparation)
    }

    fun declaredMemberResultType(call: P.FunctionCallContext, receiver: top.mcfpp.type.MCFPPType, caller: Function,
                                 values: Map<String, top.mcfpp.analysis.DeclarationBinding.Bound>,
                                 declarations: Map<top.mcfpp.library.syntax.DeclarationId, top.mcfpp.analysis.DeclarationBinding.Bound>): top.mcfpp.type.MCFPPType? {
        val selection = memberSelection(call) ?: return null
        if (!isPotentialMember(call, caller, receiver)) return null
        return declaredResult(CompilerSourceIndex(caller, inference = SourceInferenceBindings(values, declarations))
            .prepareMemberCallDeclarations(selection))
    }

    private fun declaredResult(preparation: CompilerCallPreparationResult): top.mcfpp.type.MCFPPType? =
        when (preparation) {
            is CompilerCallPreparationResult.Rejected -> throw top.mcfpp.analysis.DeclarationBinding.Failure(
                preparation.diagnostics.joinToString("\n") { it.message }.ifBlank { "Cannot prepare macro result type" })
            is CompilerCallPreparationResult.Ready -> {
                if ((preparation.call.target.function as? ImmutableFunctionRef<*>)?.kind != FunctionKind.MACRO) null
                else {
                    preparation.environment.requireCurrent()
                    preparation.environment.binding.types.source(preparation.call.target.function.returnType())
                }
            }
        }

    fun lowerForTypedIR(syntax: P.FunctionCallContext, caller: Function, trailing: P.InlineLambdaContext?,
                        inference: () -> SourceInferenceBindings): TypedMacroCall? =
        MacroCallSession.forTypedIR(syntax, caller) { prepare(syntax, caller, trailing, inference = inference()) }

    fun lowerMemberForTypedIR(syntax: P.VarWithSelectorContext, caller: Function,
                              inference: () -> SourceInferenceBindings): TypedMacroCall? =
        MacroCallSession.forTypedIR(syntax, caller) {
            CompilerSourceIndex(caller, inference = inference()).prepareMemberCallDeclarations(syntax)
        }

    fun visitFunctionCall(syntax: P.FunctionCallContext, caller: Function = Function.currFunction,
                          trailing: P.InlineLambdaContext? = null, frozenCandidates: FrozenMacroCandidates? = null): Var<*>? {
        return try {
            if (frozenCandidates == null && !isPotentialMacro(syntax, caller)) return null
            visit(syntax, syntax, caller) { prepare(syntax, caller, trailing, frozenCandidates) }
        } catch (failure: Throwable) {
            unexpected(syntax, caller, failure)
        }
    }

    private fun prepare(syntax: P.FunctionCallContext, caller: Function, trailing: P.InlineLambdaContext?,
                        candidates: FrozenMacroCandidates? = null,
                        inference: SourceInferenceBindings? = null): CompilerCallPreparationResult {
        val frozen = candidates ?: (StructuredBindings.name(syntax.namespaceID(), caller) as? StructuredNameBinding.Macros)?.candidates
        return if (frozen == null) CompilerSourceIndex(caller, inference = inference).prepareCallDeclarations(syntax, trailing)
        else prepareFrozen(syntax, caller, trailing, frozen, inference)
    }

    fun isPotentialMember(call: P.FunctionCallContext, caller: Function, receiver: top.mcfpp.type.MCFPPType? = null): Boolean {
        if (call.namespaceID().namespacePath() != null) return false
        val name = call.namespaceID().text
        return visibleNamespaces(caller).any { namespace -> namespace.macroDeclarations().any { macro ->
            val identifier = macro.identifier.ifEmpty { macro.methodName }
            macro.receiverType != null &&
                (identifier == name || MemberMacroBinder.importedAlias(caller, namespace.identifier, identifier, name)) &&
                (receiver == null || MemberMacroBinder.receiverMatches(receiver, namespace, macro))
        } }
    }

    /** Intercept a receiver macro before the eager visitor evaluates its ordinary arguments. */
    fun visitMemberCall(call: P.FunctionCallContext, receiver: top.mcfpp.type.MCFPPType,
                        caller: Function = Function.currFunction): Var<*>? {
        val syntax = memberSelection(call) ?: return null
        if (!isPotentialMember(call, caller, receiver)) return null
        return visit(syntax, call, caller) { CompilerBindingEnvironment.prepareMemberCall(syntax, caller) }
    }

    private fun memberSelection(call: P.FunctionCallContext): P.VarWithSelectorContext? {
        val variable = call.parent as? P.VarContext ?: return null
        val selector = variable.parent as? P.SelectorContext ?: return null
        val syntax = selector.parent as? P.VarWithSelectorContext ?: return null
        return syntax.takeIf { it.selector().lastOrNull() === selector }
    }

    private fun visit(site: org.antlr.v4.runtime.ParserRuleContext, call: P.FunctionCallContext,
                      caller: Function, prepare: () -> CompilerCallPreparationResult): Var<*>? {
        if (call.arguments().normalArgs().callArgumentList()?.callArgument()?.any { it.ASSIGNMENT() != null } == true)
            return failed("Macros cannot receive runtime context arguments")
        return try {
            val budget = Project.macroExpansionBudget()
            val before = CompilationSession.currentState.checkpoint()
            var result: Var<*>? = null
            before.commitCumulative { enclosing ->
                prepareCaptures(call, caller)
                result = MacroCallSession.forLegacy(site, caller, budget, enclosing, prepare)
            }
            result
        } catch (failure: MacroCallSession.Rejected) {
            reject(failure.failure)
        } catch (failure: Throwable) {
            unexpected(call, caller, failure)
        }
    }

    /** Resolve incoming closure aliases before freezing source locations; arguments remain unevaluated. */
    private fun prepareCaptures(syntax: P.FunctionCallContext, caller: Function) {
        var scope: top.mcfpp.model.scope.IScope? = caller.scope
        while (scope is top.mcfpp.model.scope.FunctionScope && scope !is top.mcfpp.analysis.lambda.LambdaCaptureScope)
            scope = scope.parent.firstOrNull()
        if (scope !is top.mcfpp.analysis.lambda.LambdaCaptureScope) return
        fun visit(node: ParseTree) {
            if (node is P.InlineLambdaContext) return
            if (node is P.VarWithSuffixContext && node.parent?.parent !is P.SelectorContext) {
                if (StructuredBindings.isBound(node)) StructuredBindings.variable(node, caller)
                else caller.scope.getVar(node.Identifier().text)
            }
            for (index in 0 until node.childCount) visit(node.getChild(index))
        }
        visit(syntax)
    }

    /** Preserve the original syntax and source identities while replacing only frozen call candidates. */
    private fun prepareFrozen(syntax: P.FunctionCallContext, caller: Function, trailing: P.InlineLambdaContext?,
                              frozen: FrozenMacroCandidates, inference: SourceInferenceBindings? = null): CompilerCallPreparationResult = try {
        frozen.directory.requireOpen()
        val root = if (trailing != null) syntax.parent as? P.LambdaCallExpressionContext ?: syntax else syntax
        val prepared = CompilerSourceIndex(caller, nativeDirectory = frozen.directory, inference = inference).prepareDeclarationEnvironment(root)
        val base = prepared.binding
        val catalog = base.types
        val calls = arrayListOf<P.FunctionCallContext>()
        fun collect(node: ParseTree) {
            if (node is P.FunctionCallContext) calls += node
            for (index in 0 until node.childCount) collect(node.getChild(index))
        }
        collect(root)
        val admitted = prepared.macros.namespaces.values.flatMap { it.functions }.associateBy { it.reference.key }
        val allFunctions = base.functions.toMutableList()
        val explicit = linkedMapOf<top.mcfpp.mni.api.SourceSpan, List<SourceFunction>>()
        for (call in calls) {
            val bound = if (call === syntax) frozen else
                (StructuredBindings.name(call.namespaceID(), caller) as? StructuredNameBinding.Macros)?.candidates ?: continue
            check(bound.directory === frozen.directory) { "Frozen macro candidates belong to another prepared directory" }
            val source = StructuredSourceFacts.span(call, base.sourceFile)
            val exact = bound.bind(catalog).map { candidate ->
                val macro = admitted[candidate.reference.key]
                    ?: throw SourceBindingFailure(source, "Frozen macro is absent from its prepared author directory")
                if (macro.javaMethod != candidate.javaMethod) throw SourceBindingFailure(source, "Frozen macro binding differs from its prepared declaration")
                allFunctions.firstOrNull { (it.function as ImmutableFunctionRef<*>).key == macro.reference.key }
                    ?: SourceFunction(macro.identifier, macro.reference).also(allFunctions::add)
            }.distinctBy { (it.function as ImmutableFunctionRef<*>).key }
            if (exact.isEmpty()) throw SourceBindingFailure(source, "No author macro candidate is available")
            explicit[source] = exact
        }
        val binder = SnapshotSourceCodeBinder(::internalReferences)
        val binding = base.withFrozenCalls(allFunctions.filter { added -> base.functions.none { it === added } }, explicit)
        val environment = prepared.withBinding(binding)
        CompilerCallPreparationResult.Ready(environment, binder.call(syntax, binding, trailing))
    } catch (failure: PreparationFactFailure) {
        CompilerCallPreparationResult.Rejected(listOf(PreparationDiagnostic(failure.code, failure.source, failure.message.orEmpty(), failure)))
    } catch (failure: SourceBindingFailure) {
        CompilerCallPreparationResult.Rejected(listOf(PreparationDiagnostic(PreparationFactCode.UNSUPPORTED_EXPRESSION,
            failure.source, failure.message.orEmpty(), failure)))
    }

    private fun reject(failure: CachedMacroPlan.Failed): Var<*> {
        val message = (failure.preparation.map { "${it.code} at ${it.source}: ${it.message}" } +
            failure.expansion.map { it.toString() }).joinToString("\n")
        return failed(message.ifBlank { "Macro call preparation was rejected" })
    }

    private fun unexpected(syntax: P.FunctionCallContext, caller: Function, failure: Throwable): Var<*> {
        if (failure is VirtualMachineError) throw failure
        LogProcessor.debug("Macro call internal failure:\n${failure.stackTraceToString()}")
        val source = caller.namespace
        return failed(
            "Macro call '${syntax.namespaceID().text}' in '$source' failed: " +
                (failure.message ?: failure.javaClass.simpleName)
        )
    }

    private fun failed(message: String): Var<*> {
        LogProcessor.error(message)
        return UnknownVar("error_macro").apply { isError = true }
    }

    /**
     * Mirror the declaration phase's lexical visibility: the caller namespace, its imports,
     * and the always-visible standard namespaces. The actual selection still happens in
     * [CompilerBindingEnvironment.prepareCall], so this list only avoids intercepting
     * unrelated ordinary calls.
     */
    private fun visibleNamespaces(caller: Function): List<Namespace> {
        val names = linkedSetOf<String>()
        caller.declarationEnvironment?.let { environment ->
            names += environment.namespace
            names += environment.imports.keys
        }
        names += caller.namespace
        caller.declarationFile?.field?.importedNamespaceField?.values?.forEach { names += it.identifier }
        caller.declarationFile?.field?.importField?.values?.forEach { names += it.identifier }
        names += GlobalScope.stdNamespaces.keys
        return names.flatMap { name ->
            listOfNotNull(GlobalScope.localNamespaces[name], GlobalScope.importedLibNamespaces[name], GlobalScope.libNamespaces[name], GlobalScope.stdNamespaces[name])
        }.distinct()
    }
}
