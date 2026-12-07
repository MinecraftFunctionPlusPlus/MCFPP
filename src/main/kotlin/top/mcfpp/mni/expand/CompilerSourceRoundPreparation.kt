package top.mcfpp.mni.expand

import top.mcfpp.library.syntax.lookupName
import java.util.IdentityHashMap
import top.mcfpp.antlr.mcfppParser as P
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.Project
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.DeclarationDomainStamp
import top.mcfpp.analysis.DeclarationLexicalSnapshot
import top.mcfpp.analysis.DeclarationPreparationContext
import top.mcfpp.analysis.PreparedExpressionFact
import top.mcfpp.analysis.SignaturePreparationRequest
import top.mcfpp.analysis.SignaturePreparationResult
import top.mcfpp.analysis.SignaturePreparationSession
import top.mcfpp.core.lang.Var
import top.mcfpp.io.info.MacroLoadingSnapshot
import top.mcfpp.mni.api.*
import top.mcfpp.model.Member.AccessModifier
import top.mcfpp.model.Namespace
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.GenericDataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.*
import top.mcfpp.type.*
import java.util.Collections

internal fun CompilerSourceRound.prepare(): SourceRoundResult {
    DeclarationDomainStamp.captureRoots(roots, source)
    baseline.forEach(::collect)
    inference?.values?.values?.forEach { value ->
        collect(value.type)
        value.descriptors.values.forEach(::collect)
    }
    nativeDirectory?.let { directory ->
        directory.requireOpen()
        directory.sourceTypes.forEach { type ->
            // Native metadata also contains receiver/result views of open generic
            // owners. Their selected signatures supply concrete types after binding.
            val owner = (type as? MCFPPDataTemplateType)?.checkpointPrivateState()?.elements?.single()
            if (owner !is GenericDataTemplate) collect(type)
        }
    }
    discover(caller, lexical)
    declarationTarget?.let { target ->
        // The completed target is the actual lexical owner of the synthetic processor
        // caller. Collect its canonical type/fields and every visible member signature
        // before the immutable catalog is frozen.
        collect(target.getType())
        target.declarationMetadata().forEach { metadata ->
            metadata.arguments().values.forEach(::collectMetadataType)
        }
        declarationMethods += declarationMethodCandidates(target)
        declarationMethods.forEach { function ->
            (function.owner as? DataTemplate)?.let { collect(it.getType()) }
            collect(function.returnType)
            function.normalParams.forEach { collect(it.type) }
            (function as? top.mcfpp.model.Generic<*>)?.readOnlyParams?.forEach { collect(it.type) }
        }
    }
    val calls = arrayListOf<P.FunctionCallContext>()
    fun visit(node: ParseTree) {
        if (node is P.InlineLambdaContext) return
        if (node is P.FunctionCallContext) calls.add(node)
        for (index in 0 until node.childCount) visit(node.getChild(index))
    }
    visit(syntax)
    val callerTypeNames = lexicalTypeNames.getOrPut(caller) { linkedMapOf() }
    fun typeSyntax(node: ParseTree) {
        if (node is P.InlineLambdaContext) return
        if (node is P.TypeContext)
            callerTypeNames[node.text] = top.mcfpp.analysis.StructuredBindings.type(node, caller)
                ?: prepareType(UnresolvedType(node.text), lexical, preparationSpan(node))
        else for (index in 0 until node.childCount) typeSyntax(node.getChild(index))
    }
    typeSyntax(syntax)
    for (call in calls) {
        val name = call.namespaceID().lookupName
        val facts = call.arguments().readOnlyArgs()?.expressionList()?.expression().orEmpty().map {
            val session = SignaturePreparationSession()
            completing(session, lexical, preparationSpan(it)) {
                val binder = DeclarationBinding(DeclarationPreparationContext(lexical, headers = session))
                PreparedExpressionFact.fromBound(binder.readonly(it), preparationSpan(it), binder).also {
                    requireHeaders(session, preparationSpan(call))
                }
            }
        }
        facts.forEach { fact ->
            fact.bound.descriptors.values.forEach(::collect)
            constant(fact.value)
        }
        val member = (syntax as? P.VarWithSelectorContext)?.takeIf { it.selector().lastOrNull()?.`var`()?.functionCall() === call }
            ?: memberSelector(call)
        // A member's original call site is the whole selector expression, matching the
        // receiver+arguments SourceCall span; the inner function-call span is only a suffix.
        val site = member?.let { preparationSpan(it) } ?: preparationSpan(call)
        callNames[site] = name
        callSignatures[site] = emptyList()
        if (member == null) requestedBindings.add(BindingRequest(
            top.mcfpp.analysis.StructuredBindings.functions(call.namespaceID(), caller) ?: visibleFunctions(name, lexical, caller), facts, caller, site,
            top.mcfpp.analysis.StructuredAuthorAccess.capture(call.namespaceID(), caller)))
        else memberRequests.add(MemberRequest(member, name, facts, site))
    }
    val called = Collections.newSetFromMap(IdentityHashMap<Function, Boolean>())
    requestedBindings.filter { it.source != null }.forEach { called.addAll(it.functions) }
    fun prepareFunctions(
        found: List<Function>,
        facts: List<PreparedExpressionFact>,
        site: SourceSpan?,
        preparationCaller: Function,
        authorAccess: top.mcfpp.analysis.StructuredAuthorAccess? = null
    ): SourceRoundResult? {
        if (found.isEmpty()) return null
        roots.addAll(found)
        val session = SignaturePreparationSession()
        return when (
            val prepared = session.prepare(
                SignaturePreparationRequest(
                    found,
                    facts,
                    source,
                    caller = preparationCaller,
                    authorAccess = authorAccess
                )
            )
        ) {
            is SignaturePreparationResult.NeedsCompletion -> SourceRoundResult.Completion(prepared.staged)
            is SignaturePreparationResult.Rejected -> throwDiagnostics(prepared.diagnostics)
            is SignaturePreparationResult.Ready -> {
                site?.let { callSignatures[it] = prepared.declarations.signatures.map { signature -> signature.identity } }
                prepared.declarations.signatures.forEach { signature ->
                    signatures.putIfAbsent(signature.identity, signature)
                    roots.addAll(signature.lexical.domainRoots)
                    discover(signature.function, signature.lexical)
                    (signature.readonly + signature.normal).forEach { formal ->
                        collect(formal.type)
                        formal.defaultTypes.values.forEach(::collect)
                    }
                    declaredReceiver(signature)?.let { receiver ->
                        collect(receiver)
                        if (signature.function.isEntityMember) collect(MCFPPEntityRefType(receiver))
                    }
                    collect(signature.returnType)
                    signature.readonlyArguments.forEach { fact ->
                        fact.bound.descriptors.values.forEach(::collect)
                        constant(fact.value)
                    }
                }
                null
            }
        }
    }
    val preparedDiscovery = Collections.newSetFromMap(IdentityHashMap<Function, Boolean>())
    fun prepareRequest(index: Int): Pair<Int, SourceRoundResult?> {
        val request = requestedBindings[index]
        var next = index + 1
        val candidates = request.functions.toMutableList()
        if (request.source == null && request.facts.isEmpty() && request.authorAccess == null) {
            // Discovery of each signature can rediscover the same standard namespace.
            // Prepare one batch per lexical owner and each default signature only once.
            while (next < requestedBindings.size) {
                val following = requestedBindings[next]
                if (following.source != null || following.facts.isNotEmpty() || following.authorAccess != null || following.caller !== request.caller) break
                candidates.addAll(following.functions)
                next++
            }
        }
        val functions = if (request.source == null) candidates.filter { it !in called && preparedDiscovery.add(it) } else candidates
        return next to prepareFunctions(functions, request.facts, request.source, request.caller, request.authorAccess)
    }
    var requestIndex = 0
    while (requestIndex < requestedBindings.size) {
        val (next, result) = prepareRequest(requestIndex)
        requestIndex = next
        result?.let { return it }
    }
    // Parse provider type metadata through the same pure compiler type walker, before
    // MacroLoadingSnapshot freezes callback and ordinary types in one graph.
    for (namespace in namespaces) {
        val declaration = DeclarationLexicalSnapshot.capture(null, namespace.identifier)
        roots.addAll(declaration.domainRoots)
        val names = macroTypeNames.getOrPut(namespace.identifier) { linkedMapOf() }
        MacroSourceTypePreparer.prepare(namespace, names, ::collect)
    }
    callerValues = values(caller, lexical, includeLocals = true) + inference?.adapters.orEmpty()
    callerValues.values.forEach { value ->
        valueTypes[value] = prepareType(value.type, lexical, source)
        DeclarationLexicalSnapshot.rawValue(value)?.let {
            it.descriptors.values.forEach(::collect)
            it.constant?.let(::constant)
        }
    }
    val discoveryStart = requestedBindings.size
    if (memberRequests.isNotEmpty()) {
        // Resolve only the actual receiver prefix against the already-prepared caller
        // symbols, then prepare that receiver type's original declared member views.
        val preview = previewEnvironment()
        val binder = SnapshotSourceCodeBinder()
        memberRequests.forEach { request ->
            val receiver = binder.receiverLocation(request.syntax, preview)
            val receiverId = preview.types.facts(receiver.type).id
            val receiverType = types[receiverId] ?: throw SourceBindingFailure(
                request.site,
                "Member receiver type is outside the prepared declaration snapshot"
            )
            val memberDomain = (receiverType as? MCFPPDataTemplateType)?.template ?: receiverType.instanceData
            val candidates = memberDomain.scope.getFunctionCandidates(request.name, caller).filter { function ->
                !function.actualCallBody && accessible(caller, function.owner as? DataTemplate, function.accessModifier)
            }
            candidates.forEach { function -> memberReceivers.getOrPut(function) { linkedSetOf() }.add(receiverId) }
            prepareFunctions(candidates, request.facts, request.site, caller)?.let { return it }
        }
    }
    // Member declarations can discover further global declarations; finish that discovery
    // before freezing default expressions and validation facts for every signature.
    var discoveryIndex = discoveryStart
    while (discoveryIndex < requestedBindings.size) {
        val (next, result) = prepareRequest(discoveryIndex)
        discoveryIndex = next
        result?.let { return it }
    }
    signatures.values.forEach { signature ->
        val declarationValues = values(signature.function, signature.lexical, includeLocals = false)
        rawValues[signature.function] = declarationValues
        declarationValues.values.forEach { value ->
            valueTypes[value] = prepareType(value.type, signature.lexical, signature.source)
            DeclarationLexicalSnapshot.rawValue(value)?.let {
                it.descriptors.values.forEach(::collect)
                it.constant?.let(::constant)
            }
        }
        (signature.readonly + signature.normal).forEach { formal ->
            defaultFact(signature, formal)?.let {
                collect(it.type)
                it.descriptors.values.forEach(::collect)
                it.constant?.let(::constant)
            }
        }
    }
    completion?.let { return SourceRoundResult.Completion(it) }
    val namespaceMacros = macroNamespaces()
    val callbackShapes = signatures.values.filter { it.function.hasBody }.map { signature ->
            SourceCallbackSignature(
                signature.normal.map { SourceCallbackParameter(SourceCallbackType.Declared(it.type.typeId), ParamMode.VALUE) },
                SourceCallbackType.Declared(signature.returnType.typeId)
            )
        } + nativeDirectory?.callbacks.orEmpty()
    val preview = previewEnvironment()
    val memberCalls = memberRequests.mapNotNull { request ->
        val call = request.syntax.selector().lastOrNull()?.`var`()?.functionCall() ?: return@mapNotNull null
        val receiver = SnapshotSourceCodeBinder().receiverLocation(request.syntax, preview)
        MemberMacroBinder.Call(call, preview.types.source(receiver.type), request.site,
            (trailing.takeIf { request.syntax === syntax } ?: request.syntax.selector().lastOrNull()?.inlineLambda()))
    }
    val memberPreparation = MemberMacroBinder.prepare(namespaceMacros, types.values, macroTypeNames,
        fieldDeclarations.values, fieldViews, schemas, callbackShapes, nativeDirectory, memberCalls,
        DeclarationBinding(caller, emptyMap(), values = inference?.values.orEmpty(), contextDeclarations = inference?.declarations.orEmpty()),
        { namespace, name -> macroVisible(namespace, name, lexical) }, ::collect, {}, { macro, callName ->
            macro.identifier == callName || MemberMacroBinder.importedAlias(caller, macro.namespace, macro.identifier, callName)
        })
    val macroSnapshot = memberPreparation.snapshot
    if (macroSnapshot.diagnostics.isNotEmpty()) throw SourceBindingFailure(source,
        macroSnapshot.diagnostics.joinToString { it.message })
    val catalog = macroSnapshot.types
    val boundMemberMacroSites = memberPreparation.bySite
    val boundMemberMacros = boundMemberMacroSites.values.flatten().map { it.second }.distinctBy {
        (it.reference as ImmutableFunctionRef<*>).key
    }
    val preparedMacros = PreparedMacroCatalog(macroSnapshot, nativeDirectory, boundMemberMacros)
    val universe = (catalog.ref(MCFPPPrivateType.Void) as ImmutableTypeRef<*>).key.universe
    val declarations = linkedMapOf<FunctionKey, Function>()
    val memberCandidates = linkedMapOf<Pair<TypeId, String>, MutableList<SourceFunction>>()
    val projected = signatures.values.map { signature ->
        val projected = project(signature, catalog, universe)
        declarations[(projected.function as ImmutableFunctionRef<*>).key] = signature.function
        memberReceivers[signature.function]?.forEach { receiver ->
            memberCandidates.getOrPut(receiver to signature.function.identifier) { arrayListOf() }.add(projected)
        }
        projected
    }
    val memberMacroSources = MemberMacroBinder.register(boundMemberMacroSites, catalog, memberCandidates)
    val callbackCommands = CollectionMacroMembers.prepare(boundMemberMacroSites, catalog, universe, declarations, memberCandidates)
    val members = memberCandidates.mapValues { (_, values) -> immutableList(values) }
    val boundMacros = preparedMacros.namespaces.values.flatMap { it.functions }
    nativeDirectory?.validateOrdinary(signatures.values, catalog, boundMacros.filter { it.receiverType == null })
    val macros = boundMacros.filter { it.receiverType == null }.map {
        val macro = it
        SourceFunction(
            it.identifier,
            it.reference,
            preparedCallSites = callNames.filterValues { name ->
                name == macro.identifier || name == macro.reference.name()
            }.keys
        )
    }
    val allFunctions = projected + macros
    val projectedBySignature = signatures.keys.zip(projected).toMap()
    val callerFunctions = availableFunctions(caller, lexical, allFunctions, declarations) + callbackCommands
    val callerFunctionSet = callerFunctions.toHashSet()
    val callerFields = fields(caller, catalog)
    val binding = environment(
        caller, lexical, callerFunctions, callerFields, catalog,
        sourceBuffer(syntax), source.file, callerValues,
        callSignatures.mapValues { (site, identities) ->
            identities.map { projectedBySignature.getValue(it) } + macros.filter {
                val name = callNames.getValue(site)
                    (name == it.name || name == it.function.name()) && it in callerFunctionSet
            } + memberMacroSources[site].orEmpty()
        },
        members
    )
    val environments = linkedMapOf<FunctionKey, BindingEnvironment>()
    signatures.values.forEach { signature ->
        val key = declarationKey(signature, universe)
        if (key !in environments) {
            val function = projectedBySignature.getValue(signature.identity)
            val body = function.sourceBody
            environments[key] = environment(
                signature.function,
                signature.lexical,
                availableFunctions(signature.function, signature.lexical, allFunctions, declarations) + callbackCommands,
                fields(signature.function, catalog),
                catalog,
                body?.sourceBuffer ?: signature.function.ast?.let(::sourceBuffer),
                body?.source?.file ?: signature.function.declarationFile?.absolutePath ?: "<declaration>"
            )
        }
    }
    val revision = DeclarationDomainStamp.captureRoots(roots + types.values + signatures.values.map { it.function }, source)
    val capabilities = callerFields.map { (requireNotNull(it.canonical) as ImmutableFieldRef<*>).key }.toSet()
    val view = declarationTarget?.let { target ->
        declarationView(target, catalog, callerFields)
    }
    return SourceRoundResult.Complete(
        CompilerSourceEnvironment(
            binding,
            macroSnapshot,
            environments,
            declarations,
            compilerSymbols,
            capabilities,
            revision,
            view,
            preparedMacros
        )
    )
}

private val baseline = listOf(
    MCFPPBaseType.Int, MCFPPBaseType.Bool, MCFPPBaseType.Float, MCFPPBaseType.String,
    MCFPPBaseType.Any, MCFPPBaseType.Object, MCFPPConcreteType.Type, MCFPPPrivateType.Void,
    MCFPPPrivateType.Null, MCFPPNBTType.NBT, MCFPPNBTType.Double
)
