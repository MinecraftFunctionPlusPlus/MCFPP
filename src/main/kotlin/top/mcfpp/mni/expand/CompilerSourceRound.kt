package top.mcfpp.mni.expand

import java.util.IdentityHashMap
import top.mcfpp.antlr.mcfppParser as P
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.misc.Interval
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.Project
import top.mcfpp.analysis.CallableDeclarationId
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.CompletionTarget
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.DeclarationCompletionRequest
import top.mcfpp.analysis.DeclarationDomainStamp
import top.mcfpp.analysis.DeclarationLexicalSnapshot
import top.mcfpp.analysis.DeclarationPreparationContext
import top.mcfpp.analysis.HeaderPhase
import top.mcfpp.analysis.PreparationDiagnostic
import top.mcfpp.analysis.PreparationFactCode
import top.mcfpp.analysis.PreparationFactFailure
import top.mcfpp.analysis.PreparedCompilerFormal
import top.mcfpp.analysis.PreparedCompilerSignature
import top.mcfpp.analysis.PreparedExpressionFact
import top.mcfpp.analysis.PreparedHeaderBatch
import top.mcfpp.analysis.SignatureDeclarationStamp
import top.mcfpp.analysis.SignaturePreparationSession
import top.mcfpp.core.lang.Var
import top.mcfpp.io.MCFPPFile
import top.mcfpp.mni.api.*
import top.mcfpp.model.Member.AccessModifier
import top.mcfpp.model.Namespace
import top.mcfpp.model.compound.CompiledGenericDataTemplate
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.GenericDataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.model.property.SimpleAccessor
import top.mcfpp.model.property.SimpleMutator
import top.mcfpp.model.scope.*
import top.mcfpp.type.*
import top.mcfpp.util.StringHelper.splitNamespaceID
import java.util.Collections

internal sealed interface SourceRoundResult {
    class Complete(val environment: CompilerSourceEnvironment) : SourceRoundResult
    class Completion(val batch: PreparedHeaderBatch) : SourceRoundResult
}

internal class CompilerSourceRound(
    val caller: Function,
    val syntax: ParserRuleContext,
    val source: SourceSpan,
    val trailing: P.InlineLambdaContext?,
    val declarationTarget: DataTemplate?,
    val processorRequest: TemplateProcessorRequest?,
    val nativeDirectory: PreparedNativeDirectory?,
    val inference: SourceInferenceBindings?,
    val symbol: (Any) -> SymbolId
) {
    val file = caller.declarationFile ?: MCFPPFile.currFile
    val declarationMethods = arrayListOf<Function>()
    val lexical = DeclarationLexicalSnapshot.capture(
        file,
        caller.declarationEnvironment?.namespace ?: caller.namespace,
        caller.declarationEnvironment?.imports.orEmpty(),
        caller.scope
    )
    val namespaces = arrayListOf<Namespace>()
    val roots = arrayListOf<Any>(caller).apply { addAll(lexical.domainRoots) }
    val types = linkedMapOf<TypeId, MCFPPType>()
    val signatures = linkedMapOf<top.mcfpp.analysis.PreparedSignatureIdentity, PreparedCompilerSignature>()
    val preparedKeys = linkedMapOf<top.mcfpp.analysis.PreparedSignatureIdentity, FunctionKey>()
    val ownerKeys = linkedMapOf<TypeId, Int>()
    val callSignatures = linkedMapOf<SourceSpan, List<top.mcfpp.analysis.PreparedSignatureIdentity>>()
    val callNames = linkedMapOf<SourceSpan, String>()
    val memberRequests = arrayListOf<MemberRequest>()
    val memberReceivers = IdentityHashMap<Function, MutableSet<TypeId>>()
    val compilerSymbols = linkedMapOf<SymbolId, Var<*>>()
    val fieldDeclarations = linkedMapOf<SourceFieldId, SourceFieldDeclaration>()
    val fieldViews = linkedSetOf<SourceFieldView>()
    val fieldAccess = linkedMapOf<SourceFieldId, Pair<DataTemplate?, AccessModifier>>()
    val schemas = linkedMapOf<TypeId, SourceConstantSchema>()
    val scopeNames = linkedSetOf<String>()
    val requestedBindings = arrayListOf<BindingRequest>()
    val discovered = Collections.newSetFromMap(IdentityHashMap<Function, Boolean>())
    val structuredFunctions = IdentityHashMap<Function, MutableSet<Function>>()
    val structuredUses = IdentityHashMap<Function, MutableMap<top.mcfpp.library.syntax.NameUse, String>>()
    val rawValues = IdentityHashMap<Function, Map<String, Var<*>>>()
    var callerValues: Map<String, Var<*>> = emptyMap()
    val valueTypes = IdentityHashMap<Var<*>, MCFPPType>()
    val macroTypeNames = linkedMapOf<String, MutableMap<String, MCFPPType>>()
    val lexicalTypeNames = IdentityHashMap<Function, MutableMap<String, MCFPPType>>()
    val metadataTypeIds = IdentityHashMap<TypeRef<*>, TypeId>()
    var completion: PreparedHeaderBatch? = null

    fun discover(function: Function, declaration: DeclarationLexicalSnapshot) {
        if (!discovered.add(function)) return
        val body = function.bodyHandle?.project()?.context
        fun structured(node: ParseTree) {
            if (node is ParserRuleContext) {
                val origin = top.mcfpp.model.function.StructuredBodyContexts.origin(node)
                if (origin?.node is top.mcfpp.library.syntax.Expression.Name) origin.nameUse?.let { use ->
                    origin.boundName?.name?.let { name -> structuredUses.getOrPut(function) { linkedMapOf() }[use] = name }
                }
                if (origin?.node is top.mcfpp.library.syntax.Expression.Name && origin.nameUse != null) {
                    (top.mcfpp.analysis.StructuredBindings.name(node, function) as? top.mcfpp.analysis.StructuredNameBinding.Type)?.let { collect(it.type) }
                    val found = top.mcfpp.analysis.StructuredBindings.functions(node, function).orEmpty()
                    val own = structuredFunctions.getOrPut(function) {
                        Collections.newSetFromMap(IdentityHashMap<Function, Boolean>())
                    }
                    val added = found.filter { own.add(it) }
                    if (added.isNotEmpty()) requestedBindings.add(BindingRequest(added, emptyList(), function,
                        authorAccess = top.mcfpp.analysis.StructuredAuthorAccess.capture(node, function)))
                }
                if (node is P.TypeContext) top.mcfpp.analysis.StructuredBindings.type(node, function)?.let {
                    lexicalTypeNames.getOrPut(function) { linkedMapOf() }[node.text] = it
                    collect(it)
                }
                top.mcfpp.analysis.StructuredBindings.constant(node, function)?.let { fact ->
                    collect(fact.type); fact.descriptors.values.forEach(::collect); fact.constant?.let(::constant)
                }
            }
            for (index in 0 until node.childCount) structured(node.getChild(index))
        }
        body?.let(::structured)
        val visible = visibleNamespaces(declaration)
        visible.forEach { namespace -> if (namespaces.none { it === namespace }) namespaces.add(namespace) }
        roots.addAll(visible)
        val names = linkedSetOf<String>()
        visible.forEach { namespace ->
            val scopes = listOf(namespace.scope) + namespace.scope.journalFileFields
            scopes.forEach { scope -> names.addAll(scope.functions.keys) }
            namespace.macroDeclarations().forEach { descriptor -> names.add(descriptor.identifier) }
        }
        (function.owner as? DataTemplate)?.scope?.functions?.keys?.let(names::addAll)
        function.declarationFile?.field?.functions?.keys?.let(names::addAll)
        scopeNames.addAll(names)
        names.forEach { name -> requestedBindings.add(BindingRequest(visibleFunctions(name, declaration, function), emptyList(), function)) }
        val aliases = lexicalTypeNames.getOrPut(function) { linkedMapOf() }
        val scopes = listOfNotNull(function.declarationFile?.field) + visible.flatMap { listOf(it.scope) + it.scope.journalFileFields }
        scopes.flatMap { it.journalTypeAliases.keys }.distinct().forEach { name ->
            // Resolve spelling through the original lexical relationship, including shadowing.
            try {
                aliases[name] = prepareType(UnresolvedType(name), declaration, source)
            } catch (failure: PreparationFactFailure) {
                if (failure.code != PreparationFactCode.UNKNOWN_NAME) throw failure
            }
        }
    }

    /** Merge local/library metadata without mutating the registered namespaces. */
    fun macroNamespaces(): List<Namespace> = namespaces.groupBy { it.identifier }.map { (name, originals) ->
        Namespace(name).apply {
            journalMacroDeclarations.addAll(originals.flatMap { it.macroDeclarations() }.distinct())
            originals.flatMap { listOf(it.scope) + it.scope.journalFileFields }.forEach { original ->
                original.functions.forEach { (identifier, overloads) ->
                    scope.functions.getOrPut(identifier) { arrayListOf() }.addAll(
                        overloads.filter { function ->
                            scope.functions[identifier].orEmpty().none { it === function }
                        }
                    )
                }
            }
        }
    }

    fun prepareType(type: MCFPPType, declaration: DeclarationLexicalSnapshot, site: SourceSpan): MCFPPType {
        val session = SignaturePreparationSession()
        return completing(session, declaration, site) {
            val prepared = DeclarationBinding(DeclarationPreparationContext(declaration, headers = session))
                .preparedDeclaredType(type, site)
            requireHeaders(session, site)
            collect(prepared)
            prepared
        }
    }

    fun requireHeaders(session: SignaturePreparationSession, site: SourceSpan) {
        session.stagedHeaderBatch().headers.firstOrNull { it.phase != HeaderPhase.COMPLETE }?.let { header ->
            throw PreparationFactFailure(
                PreparationFactCode.UNPREPARED_TYPE,
                site,
                "Prepared type requires canonical declaration materialization",
                CompletionTarget.Header(header)
            )
        }
    }

    inline fun <T> completing(
        session: SignaturePreparationSession,
        declaration: DeclarationLexicalSnapshot,
        site: SourceSpan,
        action: () -> T
    ): T = try {
        action()
    } catch (failure: PreparationFactFailure) {
        val target = failure.completion ?: throw failure
        val domain = DeclarationDomainStamp.captureRoots(roots + declaration.domainRoots, site)
        val request = DeclarationCompletionRequest(
            CallableDeclarationId(caller.declarationId), caller,
            declaration, site, failure.message.orEmpty(), emptyList(), emptyList(), true,
            SignatureDeclarationStamp(declaration.namespace, caller.identifier, declaration.imports, emptyList(), domain), target
        )
        val staged = session.stagedHeaderBatch()
        completion = PreparedHeaderBatch(
            listOf(request.declaration),
            listOf(request),
            staged.headers,
            domains = listOf(domain),
            productionOptions = session.generationOptions
        )
        throw CompletionRequired(checkNotNull(completion))
    }

    fun collect(type: MCFPPType) {
        if (type is MCFPPTypeAliasType) {
            collect(type.cachedTarget ?: throw SourceBindingFailure(source, "Unresolved type alias requires declaration completion"))
            return
        }
        if (types.putIfAbsent(type.typeId, type) != null) return
        roots.add(type)
        when (type) {
            is MCFPPTypeWithGeneric -> type.generic.forEach(::collect)
            is MCFPPUnionType -> type.types.forEach(::collect)
        }
        type.parentType.forEach(::collect)
        if (type is top.mcfpp.core.lang.context.MCFPPExecutionContextType) {
            for (name in listOf("executor", "pos", "rotation", "dimension", "anchor")) {
                val member = top.mcfpp.core.lang.context.ContextTypes.memberType(type, name) ?: continue
                val owner = with(top.mcfpp.core.lang.context.ContextTypes) { when (name) {
                    "executor" -> EntityContext
                    "pos" -> PosContext
                    "rotation" -> RotationContext
                    "dimension" -> DimensionContext
                    else -> AnchorContext
                } }.typeId
                collect(member)
                val identity = SourceFieldId(owner, "context-field:$name")
                val declaration = SourceFieldDeclaration(identity, owner, name, member.typeId, false, source)
                val previous = fieldDeclarations.putIfAbsent(identity, declaration)
                require(previous == null || previous == declaration) { "Conflicting context field declaration" }
                fieldViews.add(SourceFieldView(type.typeId, identity))
                fieldAccess[identity] = null to AccessModifier.PUBLIC
            }
        }
        if (type is MCFPPObjectType) {
            for (field in type.fields) {
                collect(field.type)
                // Source field descriptors have no presence predicate or getter capability.
                if (field.optional || !field.readable) continue
                val identity = SourceFieldId(type.typeId, "field:${field.name}")
                val declaration = SourceFieldDeclaration(identity, type.typeId, field.name, field.type.typeId,
                    field.kind == ObjectMemberKind.VAR && field.writable, source)
                val previous = fieldDeclarations.putIfAbsent(identity, declaration)
                require(previous == null || previous == declaration) { "Conflicting structural source field facts" }
                fieldViews.add(SourceFieldView(type.typeId, identity))
                fieldAccess[identity] = null to AccessModifier.PUBLIC
            }
            return
        }
        if (type is MCFPPDataTemplateType) {
            val template = type.checkpointPrivateState().elements.single()
            if (template is GenericDataTemplate || !template.hasCompletedDeclaration)
                throw SourceBindingFailure(source, "Source fields require a completed concrete template declaration")
            roots.add(template)
            val readonly = (template as? CompiledGenericDataTemplate)?.originTemplate?.readOnlyParams?.map { it.identifier }.orEmpty()
            template.scope.allVars.filter { it.identifier !in readonly }.forEach { value ->
                val property = template.scope.getProperty(value.identifier)
                if (property?.accessor != null && property.accessor !is SimpleAccessor) return@forEach
                if (property?.mutator != null && property.mutator !is SimpleMutator) return@forEach
                val origin = template.scope.fieldOrigins[value.identifier]?.singleOrNull()?.owner as? DataTemplate
                    ?: value.declaredParentTemplate ?: template
                val ownerType = origin.getType()
                collect(ownerType)
                val fieldType = prepareType(
                    value.type,
                    DeclarationLexicalSnapshot.capture(
                        template.declarationFile,
                        template.declarationEnvironment?.namespace ?: template.namespace,
                        template.declarationEnvironment?.imports.orEmpty()
                    ),
                    source
                )
                val identity = SourceFieldId(origin.inheritanceIdentity, "field:${value.identifier}")
                val declaration = SourceFieldDeclaration(
                    identity,
                    origin.inheritanceIdentity,
                    value.identifier,
                    fieldType.typeId,
                    !value.isConst && !value.isFinal && (property == null || property.mutator is SimpleMutator),
                    source
                )
                val previous = fieldDeclarations.putIfAbsent(identity, declaration)
                require(previous == null || previous == declaration) { "Conflicting canonical source field facts" }
                fieldViews.add(SourceFieldView(type.typeId, identity))
                fieldAccess[identity] = origin to (property?.accessModifier ?: value.accessModifier)
            }
        }
    }

    fun constant(value: CompilerValue) {
        when (value) {
            is CompilerValue.Typed -> {
                val payload = value.payload
                if (payload is CompilerValue.Record && payload.fields.values.all { it is CompilerValue.Typed }) {
                    val schema = SourceConstantSchema.Record(payload.fields.mapValues { (it.value as CompilerValue.Typed).type })
                    val old = schemas[value.type]
                    require(old == null || old is SourceConstantSchema.Record && old.fields == schema.fields) {
                        "Closed values of one type require a consistent record schema"
                    }
                    schemas[value.type] = schema
                }
                constant(payload)
            }
            is CompilerValue.Sequence -> value.elements.forEach(::constant)
            is CompilerValue.Record -> value.fields.values.forEach(::constant)
            else -> Unit
        }
    }

    fun defaultFact(signature: PreparedCompilerSignature, formal: PreparedCompilerFormal): DeclarationBinding.Bound? {
        if (!formal.hasDefault) return null
        formal.defaultValue?.let { proof ->
            val actual = (proof as? CompilerValue.Typed)?.type?.let { formal.defaultTypes[it] } ?: formal.type
            return DeclarationBinding.Bound(actual, proof, descriptors = formal.defaultTypes)
        }
        if (formal.readonly) return signature.readonlyArguments[signature.readonly.indexOf(formal)].bound
        val syntax = formal.defaultSyntax ?: throw SourceBindingFailure(
            signature.source,
            "Declared default has neither source syntax nor a closed compiler value"
        )
        val readonly = signature.readonly.zip(signature.readonlyArguments).associate { (parameter, argument) ->
            parameter.name to argument.bound
        }
        return DeclarationBinding(DeclarationPreparationContext(signature.lexical, predecessors = readonly))
            .readonly(syntax, formal.type)
    }

    fun declaredReceiver(signature: PreparedCompilerSignature): MCFPPDataTemplateType? =
        (signature.function.owner as? DataTemplate)?.takeUnless { signature.function.isStatic }?.getType()


    fun availableFunctions(
        function: Function,
        declaration: DeclarationLexicalSnapshot,
        all: List<SourceFunction>,
        handles: Map<FunctionKey, Function>
    ): List<SourceFunction> {
        val visible = Collections.newSetFromMap(IdentityHashMap<Function, Boolean>())
        visible.add(function)
        visible.addAll(structuredFunctions[function].orEmpty())
        scopeNames.forEach { name -> visible.addAll(visibleFunctions(name, declaration, function)) }
        return all.filter { source ->
            val original = handles[(source.function as ImmutableFunctionRef<*>).key]
            if (original != null) original in visible
            else visibleNamespaces(declaration).any { namespace ->
                source.function.name() == "${namespace.identifier}:${source.name}" &&
                    macroVisible(namespace.identifier, source.name, declaration)
            }
        }
    }

    fun macroVisible(namespace: String, name: String, declaration: DeclarationLexicalSnapshot): Boolean {
        if (namespace == declaration.namespace || namespace in GlobalScope.stdNamespaces) return true
        val originalFile = declaration.domainRoots.filterIsInstance<MCFPPFile>().firstOrNull()
        if (originalFile?.field?.importedNamespaceField?.containsKey(namespace) == true) return true
        val selected = originalFile?.field?.importField?.get(namespace)
        if (selected != null && name in selected.functions) return true
        return declaration.imports[namespace]?.let { it == "*" || it == name } == true
    }

    fun values(function: Function, declaration: DeclarationLexicalSnapshot, includeLocals: Boolean): Map<String, Var<*>> {
        val values = linkedMapOf<String, Var<*>>()
        val seen = Collections.newSetFromMap(IdentityHashMap<IScope, Boolean>())
        fun visit(scope: IScope?) {
            if (scope == null || !seen.add(scope)) return
            when (scope) {
                is FunctionScope -> {
                    scope.vars.forEach { (name, value) -> values.putIfAbsent(name, value) }
                    if (scope is top.mcfpp.analysis.lambda.LambdaCaptureScope) scope.allVars.forEach { value ->
                        values.putIfAbsent(value.symbol?.lambdaCaptureName ?: value.identifier, value)
                    }
                    scope.parent.firstOrNull()?.let(::visit)
                }
                is CompoundDataScope -> scope.allVars.forEach { value ->
                    val property = scope.getProperty(value.identifier)
                    if (property?.accessor != null && property.accessor !is SimpleAccessor) return@forEach
                    val owner = value.declaredParentTemplate
                    if (owner == null || accessible(function, owner, value.accessModifier)) values.putIfAbsent(value.identifier, value)
                }
                is SimpleLibScope -> {
                    scope.vars.forEach { (name, value) -> values.putIfAbsent(name, value) }
                    if (scope is NamespaceScope) scope.journalFileFields.forEach(::visit)
                }
            }
        }
        visit(if (includeLocals) function.scope else function.declarationFile?.field)
        function.declarationFile?.field?.let(::visit)
        val own = visibleNamespaces(declaration).filter { it.identifier == declaration.namespace }
        own.forEach { visit(it.scope) }
        function.declarationFile?.field?.importField?.values?.forEach(::visit)
        function.declarationFile?.field?.importedNamespaceField?.values?.forEach(::visit)
        for ((namespace, member) in declaration.imports) {
            visibleNamespaces(declaration).filter { it.identifier == namespace }.forEach { owner ->
                val imported = listOf(owner.scope) + owner.scope.journalFileFields
                imported.forEach { scope ->
                    scope.vars.forEach { (name, value) ->
                        if (member == "*" || member == name) values.putIfAbsent(name, value)
                    }
                }
            }
        }
        if (includeLocals) file?.field?.let(::visit)
        return values
    }

    /** The final selector of a member expression is the only supported member-call position. */
    fun memberSelector(call: P.FunctionCallContext): P.VarWithSelectorContext? {
        val variable = call.parent as? P.VarContext ?: return null
        if (variable.functionCall() !== call) return null
        val selector = variable.parent as? P.SelectorContext ?: return null
        val syntax = selector.parent as? P.VarWithSelectorContext ?: return null
        return syntax.takeIf { it.selector().lastOrNull() === selector }
    }

    fun visibleNamespaces(lexical: DeclarationLexicalSnapshot): List<Namespace> {
        val names = linkedSetOf(lexical.namespace)
        names.addAll(lexical.imports.keys)
        val sourceFile = lexical.domainRoots.filterIsInstance<MCFPPFile>().firstOrNull()
        sourceFile?.field?.importField?.values?.forEach { names.add(it.identifier) }
        sourceFile?.field?.importedNamespaceField?.values?.forEach { names.add(it.identifier) }
        names.addAll(GlobalScope.stdNamespaces.keys)
        return names.flatMap { name ->
            listOfNotNull(
                GlobalScope.localNamespaces[name],
                GlobalScope.importedLibNamespaces[name],
                GlobalScope.libNamespaces[name],
                GlobalScope.stdNamespaces[name]
            )
        }.distinct()
    }

    fun visibleFunctions(name: String, lexical: DeclarationLexicalSnapshot, function: Function): List<Function> {
        val (namespace, identifier) = name.splitNamespaceID()
        val members = if (namespace == null) (function.owner as? DataTemplate)?.scope?.functions?.get(identifier).orEmpty() else emptyList()
        val candidates = members + lexical.functions(namespace, identifier)
        return candidates.filter { candidate ->
            !candidate.actualCallBody &&
                accessible(
                    function,
                    candidate.owner as? DataTemplate,
                    candidate.accessModifier
                )
        }.distinctBy { it.declarationId }
    }

    fun accessible(function: Function, owner: DataTemplate?, access: AccessModifier): Boolean = access == AccessModifier.PUBLIC || owner != null && function.accessTo(owner) >= access

    fun throwDiagnostics(diagnostics: List<PreparationDiagnostic>): Nothing {
        val diagnostic = diagnostics.first()
        throw PreparationFactFailure(diagnostic.code, diagnostic.source, diagnostics.joinToString { it.message })
    }
    fun sourceBuffer(syntax: ParserRuleContext): String? = syntax.start.inputStream?.let {
        if (it.size() == 0) "" else it.getText(Interval(0, it.size() - 1))
    }
    fun sourceSlice(syntax: ParserRuleContext): String {
        val start = syntax.start ?: throw SourceBindingFailure(preparationSpan(syntax), "A source function requires its original body buffer")
        val stop = syntax.stop?.stopIndex ?: throw SourceBindingFailure(preparationSpan(syntax), "A source function requires its original body buffer")
        return start.inputStream?.getText(Interval(start.startIndex, stop))
            ?: throw SourceBindingFailure(preparationSpan(syntax), "A source function requires its original body buffer")
    }

    fun preparationSpan(site: ParserRuleContext): SourceSpan = StructuredSourceFacts.span(site)
}

internal class CompletionRequired(val batch: PreparedHeaderBatch) : RuntimeException()
internal data class BindingRequest(
    val functions: List<Function>,
    val facts: List<PreparedExpressionFact>,
    val caller: Function,
    val source: SourceSpan? = null,
    val authorAccess: top.mcfpp.analysis.StructuredAuthorAccess? = null
)
internal data class MemberRequest(
    val syntax: P.VarWithSelectorContext,
    val name: String,
    val facts: List<PreparedExpressionFact>,
    val site: SourceSpan
)
