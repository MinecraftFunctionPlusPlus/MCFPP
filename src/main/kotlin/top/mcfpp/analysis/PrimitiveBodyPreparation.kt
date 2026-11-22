package top.mcfpp.analysis

import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.Project
import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.analysis.PrimitiveTypes.any
import top.mcfpp.analysis.PrimitiveTypes.supportedType
import top.mcfpp.analysis.PrimitiveTypes.types
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.Function.Companion.OwnerType
import top.mcfpp.model.function.GenericFunction
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.function.SpecializationPolicy
import top.mcfpp.model.scope.FileScope
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.*
import top.mcfpp.core.lang.ref.ReferenceReadCallbacks

internal class PrimitiveUnsupported(
    val reason: Fallback,
    val site: ParserRuleContext? = null,
) : RuntimeException(null, null, false, false)
internal class PrimitiveInvalid(val diagnostic: String, val recoverDeclaration: Boolean = true) : RuntimeException()
internal data class PreparedPrimitiveBody(val function: Function, val declarations: MutableMap<Int, SymbolId>,
                            val lowering: PrimitiveLowering, val diagnostics: List<String>)
internal data class PrimitiveGenericBody(val prototype: GenericFunction, val key: SpecializationKey, val function: Function)
internal data class ReferenceCapture(val name: String, val parameterName: String, val type: MCFPPType)
internal data class ReferenceCallback(val target: Function, val captures: List<ReferenceCapture>)
internal data class PrimitivePreparation(val entries: List<PreparedPrimitiveBody>, val graph: Map<SymbolId, TypedIR>,
                               val genericBodies: List<PrimitiveGenericBody>, val referenceCallbacks: List<Function>)

internal class PrimitivePreparedBodies {
    private val drafts = linkedMapOf<SpecializationKey, PrimitiveGenericBody>()
    private val referenceCallbacks = linkedMapOf<Pair<SymbolId, Parser.InlineLambdaContext>, ReferenceCallback>()

    fun referenceCallback(creator: Function, site: Parser.SelectorContext, type: MCFPPReferenceType,
                          trailing: Parser.InlineLambdaContext?,
                          outerValues: Map<String, MCFPPType>): ReferenceCallback? {
        try {
            val call = ReferenceReadCallbacks.selector(site, trailing) ?: return null
            val syntax = call.lambda()
            if (top.mcfpp.model.function.StructuredBodyContexts.body(syntax) != null) return null
            return referenceCallbacks.getOrPut(creator.declarationId to syntax) {
                val lexicalValues = outerValues.mapValues { (_, capturedType) -> DeclarationBinding.Bound(capturedType) }
                val binding = DeclarationBinding(creator, emptyMap(), values = lexicalValues).entityReadPlan(type.valueType, call)
                if (binding.parameters.single().type != type.valueType) return null
                val parameters = binding.parameters.map { it.name }.toSet()
                val captures = outerValues.filterKeys { it !in parameters && canCapture(syntax.lambdaBody(), it) }
                    .entries.mapIndexed { index, (name, capturedType) ->
                        if (capturedType !in PrimitiveTypes.scalarFrameArguments) return null
                        ReferenceCapture(name, "mcfpp-capture-$index", capturedType)
                    }
                val body = ReferenceReadCallbacks.sourceBody(call, binding)
                val target = Function(top.mcfpp.util.TempPool.getFunctionIdentify("reference_read_body"), creator.namespace, body).apply {
                    returnType = MCFPPPrivateType.Void
                    // This generated function owns its runtime parameters.
                    isDerivedImplementation = true
                    declarationFile = creator.declarationFile
                    declarationEnvironment = creator.declarationEnvironment
                    scope = top.mcfpp.model.scope.FunctionScope(creator.scope.parent.filterIsInstance<FileScope>())
                    binding.parameters.forEach { appendNormalParam(it.type, it.name) }
                    captures.forEach { appendNormalParam(it.type, it.parameterName) }
                    buildParamVar()
                    for (capture in captures) {
                        val adapter = requireNotNull(scope.getVar(capture.parameterName))
                        val stored = StorageAccess.ensure(adapter)
                        val symbol = requireNotNull(adapter.symbol).copy(readonly = true)
                        adapter.symbol = symbol
                        stored.data.declarations[stored.place] = symbol
                    }
                }
                ReferenceCallback(target, captures)
            }
        } catch (_: DeclarationBinding.Failure) {
            return null
        }
    }

    fun reachableReferenceCallbacks(declarations: Set<SymbolId>) =
        referenceCallbacks.values.map { it.target }.filter { it.declarationId in declarations }

    fun referenceCaptures(function: Function): Map<String, String> =
        referenceCallbacks.values.firstOrNull { it.target === function }?.captures
            ?.associate { it.name to it.parameterName }.orEmpty()

    private fun canCapture(node: org.antlr.v4.runtime.tree.ParseTree, name: String): Boolean {
        if (node is Parser.VarWithSuffixContext && node.Identifier().text == name ||
            node is Parser.FunctionCallContext && node.namespaceID().text == name) return true
        return (0 until node.childCount).any { canCapture(node.getChild(it), name) }
    }

    fun bind(function: GenericFunction, readonly: List<DeclarationBinding.Bound>): Function? {
        if (function.ownerType != OwnerType.NONE || function.contextParams.isNotEmpty() ||
            function.readOnlyParams.size != readonly.size ||
            function.readOnlyParams.any {
                it.type != MCFPPConcreteType.Type && !PrimitiveTypes.commandArgument(it.type.typeId)
            }) return null
        val values = readonly.map { argument ->
            val constant = argument.constant ?: return null
            StorageAccess.literal(argument.type, constant, types = argument.descriptors)
        }
        val signature = SpecializationPolicy.resolveBoundSignature(function, function.readOnlyParams, values) ?: return null
        if (!signature.normalTypes.all(::supportedType) ||
            signature.returnType != MCFPPPrivateType.Void && !supportedType(signature.returnType)) return null
        val key = SpecializationKey(function.declarationId, signature.readonlyValues.map(SpecializationKeys::argument) +
            List(signature.normalTypes.size) { SpecializationArgument.Unknown },
            GenerationOptions(Project.config.version, top.mcfpp.CompileSettings.maxWhileInline,
                top.mcfpp.CompileSettings.foldIRConstants))
        return function.compiledFunctions[key] ?: drafts.getOrPut(key) {
            val specialized = SpecializationPolicy.genericBody(function, function.readOnlyParams, signature,
                function.identifier)
            PrimitiveGenericBody(function, key, specialized)
        }.function
    }

    fun reachable(declarations: Set<SymbolId>): List<PrimitiveGenericBody> =
        drafts.values.filter { it.function.declarationId in declarations }
}

internal data class PrimitiveInitializerFields(val expressions: LinkedHashMap<String, Parser.ExpressionContext>,
                                     val declared: Map<String, MCFPPType>, val file: FileScope?)

internal fun primitiveFunctions(): List<Function> = (GlobalScope.localNamespaces.values + GlobalScope.libNamespaces.values + GlobalScope.stdNamespaces.values)
    .flatMap { it.scope.functions.values.flatten() }.flatMap { listOf(it) + it.compiledFunctions.values }

private fun lower(context: Parser.CurlBlockContext, lowering: PrimitiveLowering): List<String> {
    context.statement().forEach(lowering::statement)
    return lowering.diagnostics.toList()
}

/** Discover and bind an entire reachable call graph before any backend mutates a scope or emits commands. */
internal fun preparePrimitiveBodies(context: Parser.CurlBlockContext?, root: Function, fields: PrimitiveInitializerFields? = null): PrimitivePreparation {
    val prepared = linkedMapOf<SymbolId, PreparedPrimitiveBody>()
    val preparedBodies = PrimitivePreparedBodies()
    val unsupported = hashMapOf<SymbolId, PrimitiveUnsupported>()
    val bodies = java.util.IdentityHashMap<Function, Parser.CurlBlockContext?>()
    fun rootFields(function: Function) = fields?.takeIf { function === root }
    fun lowerBody(function: Function, lowering: PrimitiveLowering): List<String> = if (rootFields(function) != null)
        lowering.initializers() else lower(requireNotNull(bodies[function]), lowering)
    fun discover(function: Function, receiverType: MCFPPDataTemplateType? = null) {
        val initializerRoot = rootFields(function) != null
        if (function.declarationId in prepared || function.declarationId in unsupported ||
            !initializerRoot && function.bodyCompiled) return
        val body = if (initializerRoot) null else if (function === root) context else function.bodyContext()
        if (!initializerRoot && body == null) return
        bodies[function] = body
        if (!initializerRoot) {
            val receiver = if (function === root) incomingTemplateReceiver(function) else null
            val field = receiver?.let { incomingAccessorField(function, it) }
            val reason = signatureFallback(function, receiver != null || receiverType != null) ?: Fallback.PREBOUND_LOCAL.takeIf {
                function.scope.vars.keys.any { name ->
                    !(name == "this" && receiver != null || name == "field" && field != null) &&
                        name !in function.boundReadonlyNames && name !in function.boundContextArguments &&
                        function.normalParams.none { it.identifier == name }
                }
            }
            if (reason != null) {
                unsupported[function.declarationId] = PrimitiveUnsupported(reason, body)
                return
            }
        }
        val declarations = mutableMapOf<Int, SymbolId>()
        val draft: PrimitiveLowering
        val diagnostics = try {
            draft = PrimitiveLowering(function, declarations, preparedBodies, exploratory = true, initializerFields = rootFields(function),
                instanceReceiverType = receiverType)
            lowerBody(function, draft)
        } catch (failure: PrimitiveUnsupported) {
            unsupported[function.declarationId] = failure
            return
        }
        prepared[function.declarationId] = PreparedPrimitiveBody(function, declarations, draft, diagnostics)
        draft.calls.values.forEach { discover(it, draft.callReceivers[it.declarationId]) }
    }
    discover(root)
    if (root.declarationId !in prepared) throw unsupported[root.declarationId] ?: PrimitiveUnsupported(Fallback.BODY_UNAVAILABLE, context)
    fun moduleBodies(): Map<SymbolId, TypedIR> {
        val known = primitiveFunctions().asSequence() + prepared.values.asSequence().flatMap { it.lowering.calls.values.asSequence() }
        return known.mapNotNull { function -> function.typedIR?.let { function.declarationId to it } }.toMap() +
            prepared.mapValues { it.value.lowering.finish() }
    }
    var graph: Map<SymbolId, TypedIR>
    while (true) {
        graph = moduleBodies()
        val effects = EffectAnalysis.analyze(graph)
        graph = graph.mapValues { (_, ir) -> EffectAnalysis.bind(ir, graph, effects) }
        val summarize = ReturnTypeAnalysis.summarizer(graph)
        val before = prepared.mapValues { it.value.lowering.finish() }
        for ((id, entry) in prepared.toMap()) {
            val draft = entry.lowering
            val binding = FlowAnalysis.analyze(graph.getValue(id), initial = draft.initialFacts, evaluator = PrimitiveEvaluation::binary,
                callSummary = summarize,
                declarations = draft.symbols.values.associateBy { it.id }, boundTypes = draft.types)
            val valueTypes = draft.valueSites.mapValues { (_, result) -> binding.values[result]?.type ?: TypeKnowledge.Unknown }
            val valueConstants = draft.valueSites.mapNotNull { (site, result) ->
                (binding.values[result]?.value as? ValueKnowledge.Constant)?.value?.let { site to it }
            }.toMap()
            val valueLengths = draft.valueSites.mapNotNull { (site, result) -> binding.lengths[result]?.let { site to it } }.toMap()
            val bound: PrimitiveLowering
            val diagnostics = try {
                bound = PrimitiveLowering(entry.function, entry.declarations, preparedBodies, valueTypes, valueConstants, valueLengths,
                    initializerFields = rootFields(entry.function), instanceReceiverType = draft.instanceReceiverType,
                    callEffects = effects)
                lowerBody(entry.function, bound)
            } catch (failure: PrimitiveUnsupported) {
                prepared.remove(id)
                unsupported[id] = failure
                continue
            }
            prepared[id] = PreparedPrimitiveBody(entry.function, entry.declarations, bound, diagnostics)
        }
        if (root.declarationId !in prepared) throw unsupported.getValue(root.declarationId)
        prepared.values.toList().flatMap { it.lowering.calls.values }.forEach(::discover)
        if (before == prepared.mapValues { it.value.lowering.finish() }) break
    }
    graph = moduleBodies()
    val effects = EffectAnalysis.analyze(graph)
    graph = graph.mapValues { (_, ir) -> EffectAnalysis.bind(ir, graph, effects) }
    val reachable = hashSetOf<SymbolId>()
    val pending = ArrayDeque<SymbolId>().apply { add(root.declarationId) }
    while (pending.isNotEmpty()) {
        val id = pending.removeFirst()
        if (!reachable.add(id)) continue
        prepared[id]?.lowering?.calls?.keys?.forEach(pending::add)
    }
    val specializations = preparedBodies.reachable(reachable)
    if (specializations.any { it.function.declarationId !in prepared })
        throw PrimitiveUnsupported(Fallback.GENERIC_CALL, context)
    val entries = prepared.filterKeys { it in reachable }.values.toList()
    if (entries.any { entry -> entry.lowering.staticTargets.keys.any {
            it !in graph && entry.lowering.calls[it] !is NativeFunction
        } })
        throw PrimitiveUnsupported(Fallback.MEMBER_FUNCTION, context)
    // An unported reference callee binds its address evidence before choosing a body.
    // The ordinary typed frame ABI carries the descriptor payload, without that binding.
    if (entries.any { entry -> entry.lowering.calls.values.any { target ->
            target !is NativeFunction && target.declarationId !in graph &&
                target.normalParams.any { it.type is MCFPPReferenceType }
        } })
        throw PrimitiveUnsupported(Fallback.UNSUPPORTED_CALL, context)
    val referenceCallbacks = preparedBodies.reachableReferenceCallbacks(reachable)
    if (referenceCallbacks.isNotEmpty()) {
        val program = top.mcfpp.optimization.ProgramAnalysis(graph)
        // The result register stays live throughout this synchronous callback.
        if (referenceCallbacks.any { target ->
                program.effects[target.declarationId]?.let { it.unknown || it.mayReenter } != false
            }) throw PrimitiveUnsupported(Fallback.LAMBDA_CALL, context)
    }
    return PrimitivePreparation(entries, graph, specializations, referenceCallbacks)
}
