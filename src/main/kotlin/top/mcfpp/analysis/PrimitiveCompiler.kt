package top.mcfpp.analysis

import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.Token
import top.mcfpp.Project
import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.analysis.PrimitiveTypes.any
import top.mcfpp.analysis.PrimitiveTypes.bool
import top.mcfpp.analysis.PrimitiveTypes.erased
import top.mcfpp.analysis.PrimitiveTypes.float
import top.mcfpp.analysis.PrimitiveTypes.int
import top.mcfpp.analysis.PrimitiveTypes.nbt
import top.mcfpp.analysis.PrimitiveTypes.obj
import top.mcfpp.analysis.PrimitiveTypes.supportedType
import top.mcfpp.analysis.PrimitiveTypes.types
import top.mcfpp.analysis.lambda.LambdaCaptureScope
import top.mcfpp.analysis.lambda.LambdaLowering
import top.mcfpp.antlr.KeywordMemberCalls
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.backend.PrimitiveBackend
import top.mcfpp.backend.PrimitiveBackendBindings
import top.mcfpp.command.FloatProviders
import top.mcfpp.core.lang.FunctionValue
import top.mcfpp.core.lang.MCAny
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.MCObject
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.debug.PrimitiveDebugSite
import top.mcfpp.io.FunctionInventory
import top.mcfpp.lib.NBTPath
import top.mcfpp.mni.annotation.NoInstance
import top.mcfpp.mni.expand.MacroCallPipeline
import top.mcfpp.model.Generic
import top.mcfpp.model.Member
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.GenericDataTemplate
import top.mcfpp.model.function.DataTemplateConstructor
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.Function.Companion.OwnerType
import top.mcfpp.model.function.FunctionParam
import top.mcfpp.model.function.GenericFunction
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.function.ParameterMatcher
import top.mcfpp.model.function.SpecializationPolicy
import top.mcfpp.model.function.TemplateFactory
import top.mcfpp.model.property.SimpleAccessor
import top.mcfpp.model.property.SimpleMutator
import top.mcfpp.model.scope.FileScope
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.type.*
import top.mcfpp.util.NBTUtil.toNBTByte
import top.mcfpp.util.NBTUtil.toNBTDouble
import top.mcfpp.util.NBTUtil.toNBTFloat
import top.mcfpp.util.NBTUtil.toNBTLong
import top.mcfpp.util.NBTUtil.toNBTShort
import top.mcfpp.util.StringHelper.splitNamespaceID
import top.mcfpp.core.lang.ref.ReferenceReadCallbacks

/**
 * 绑定标量、擦除值和集合源码，建立调用图并完成 Typed IR 的分析与验证。
 * 命令生成接收 [PrimitiveBackendBindings]，不再保留完整的语法 lowering 对象。
 */
object PrimitiveCompiler {
    private class Unsupported(
        val reason: Fallback,
        val site: ParserRuleContext? = null,
    ) : RuntimeException(null, null, false, false)
    private class Invalid(val diagnostic: String, val recoverDeclaration: Boolean = true) : RuntimeException()
    private data class Prepared(val function: Function, val declarations: MutableMap<Int, SymbolId>,
                                val lowering: Lowering, val diagnostics: List<String>)
    private data class GenericBody(val prototype: GenericFunction, val key: SpecializationKey, val function: Function)
    private data class ReferenceCapture(val name: String, val parameterName: String, val type: MCFPPType)
    private data class ReferenceCallback(val target: Function, val captures: List<ReferenceCapture>)
    private data class Preparation(val entries: List<Prepared>, val graph: Map<SymbolId, TypedIR>,
                                   val genericBodies: List<GenericBody>, val referenceCallbacks: List<Function>)

    private class PreparedBodies {
        private val drafts = linkedMapOf<SpecializationKey, GenericBody>()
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
                GenericBody(function, key, specialized)
            }.function
        }

        fun reachable(declarations: Set<SymbolId>): List<GenericBody> =
            drafts.values.filter { it.function.declarationId in declarations }
    }

    internal data class InitializerBinding(val inferredTypes: Map<String, MCFPPType>, val diagnostics: List<String>)
    private data class InitializerFields(val expressions: LinkedHashMap<String, Parser.ExpressionContext>,
                                         val declared: Map<String, MCFPPType>, val file: FileScope?)

    /** Declaration-only binding: all IR and facts remain local, and no function is compiled or invoked. */
    internal fun prepareInitializers(constructor: Function, initializers: LinkedHashMap<String, Parser.ExpressionContext>,
                                     declaredFields: Map<String, MCFPPType>): InitializerBinding? {
        val file = (constructor as? top.mcfpp.model.function.DataTemplateConstructor)?.file?.field
            ?: top.mcfpp.io.MCFPPFile.currFile?.field
        val fields = InitializerFields(initializers, declaredFields, file)
        val (prepared, _) = try {
            prepare(null, constructor, fields)
        } catch (_: Unsupported) {
            return null
        }
        val root = prepared.first { it.function === constructor }
        return InitializerBinding(root.lowering.inferredFields.toMap(), prepared.flatMap { it.diagnostics }.distinct())
    }

    private fun functions(): List<Function> = (GlobalScope.localNamespaces.values + GlobalScope.libNamespaces.values + GlobalScope.stdNamespaces.values)
        .flatMap { it.scope.functions.values.flatten() }.flatMap { listOf(it) + it.compiledFunctions.values }

    private fun signatureFallback(function: Function, acceptsReceiver: Boolean = false): Fallback? = when {
        function.contextParams.isNotEmpty() -> Fallback.CONTEXT_PARAMETER
        function.actualCallBody && function.normalParams.any { parameter ->
            !boundContextParameter(function, parameter.identifier) && function.scope.vars[parameter.identifier]?.let { value ->
                top.mcfpp.core.lang.context.ContextBorrowing.provenance(value).isNotEmpty()
            } == true
        } -> Fallback.CONTEXT_PARAMETER
        function.ownerType != OwnerType.NONE && !acceptsReceiver && function !is TemplateFactory &&
            !staticRoutine(function) && !emptyObjectInitializer(function) -> Fallback.MEMBER_FUNCTION
        function is NativeFunction -> Fallback.NATIVE_FUNCTION
        function is Generic<*> -> Fallback.GENERIC_FUNCTION
        function.normalParams.any { !boundContextParameter(function, it.identifier) &&
            !supportedType(it.type) && boundCallback(function, it) == null } ||
            function.returnType !== MCFPPPrivateType.Void && !supportedType(function.returnType) -> Fallback.UNSUPPORTED_SIGNATURE
        else -> null
    }

    // The execution region supplies its borrow before the body runs. It has no NBT parameter slot.
    private fun boundContextParameter(function: Function, name: String): Boolean =
        function.contextGenerated && function.callbackContextArguments.any {
            it.identifier == name && function.scope.vars[name] === it
        }

    private data class BoundCallback(val target: Function, val hasEnvironment: Boolean)

    private fun boundCallback(function: Function, parameter: FunctionParam): BoundCallback? {
        // Collection traversal owns the element slot and the callback's return destination.
        if (!function.actualCallBody || function.isCollectionHelper) return null
        val signature = parameter.type as? MCFPPFunctionType ?: return null
        if (signature.executionCategory != MCFPPFunctionType.ExecutionCategory.NORMAL || signature.contexts.isNotEmpty()) return null
        val callable = function.scope.vars[parameter.identifier] as? FunctionValue ?: return null
        val target = LambdaLowering.singleTarget(callable) ?: return null
        if (target.ownerType != OwnerType.NONE || target.contextParams.isNotEmpty() || target.returnType != signature.result ||
            target.normalParams.take(signature.parameters.size).map { it.type } != signature.parameters) return null
        val extras = target.normalParams.drop(signature.parameters.size)
        if (extras.isEmpty()) return BoundCallback(target, hasEnvironment = false)
        val environment = extras.singleOrNull()?.takeIf { it.type == MCFPPNBTType.NBT } ?: return null
        val scope = target.scope as? LambdaCaptureScope ?: return null
        return BoundCallback(target, hasEnvironment = true).takeIf {
            scope.isEnvironmentParameter(environment.identifier)
        }
    }

    private fun staticRoutine(function: Function): Boolean =
        function.isStatic && function.owner is top.mcfpp.model.compound.ObjectDataTemplate &&
            function !is DataTemplateConstructor && !function.initializesReceiver

    private fun emptyObjectInitializer(function: Function): Boolean =
        function is DataTemplateConstructor && function.data is top.mcfpp.model.compound.ObjectCompoundData &&
            function.data.preInit.isEmpty() && function.data.scope.allVars.isEmpty() &&
            function.bodyContext()?.statement()?.isEmpty() == true

    private fun nominalShape(type: MCFPPType): MCFPPObjectType? {
        if (type !is MCFPPDataTemplateType || type is MCFPPObjectType || !supportedType(type)
        ) return null
        return TypeCompositions.objectShape(type)?.takeIf { shape -> shape.fields.all { it.kind == ObjectMemberKind.VAR } }
    }

    private fun incomingTemplateReceiver(function: Function): DataTemplateObject? {
        if (function.ownerType != OwnerType.TEMPLATE || function.isStatic || function.isEntityMember ||
            function is DataTemplateConstructor || function.initializesReceiver
        ) return null
        return (function.scope.vars["this"] as? DataTemplateObject)?.takeIf {
            it !== function.constructedReceiver && it.storageBinding != null && StorageAccess.hasRuntimeRepresentation(it)
        }
    }

    private fun incomingAccessorField(function: Function, receiver: DataTemplateObject): Var<*>? {
        val name = function.accessorField ?: return null
        val field = function.scope.vars["field"] ?: return null
        val owner = receiver.storageBinding ?: return null
        val binding = field.storageBinding ?: return null
        return field.takeIf {
            binding.data === owner.data && binding.place == owner.place.field(name) && !field.nullable &&
                supportedType(field.type) && StorageAccess.hasRuntimeRepresentation(field)
        }
    }

    private fun callSignatureFallback(function: Function, acceptsReceiver: Boolean = false, readonlyCount: Int = 0,
                                      explicitStatic: Boolean = false): Fallback? {
        if (function !is NativeFunction) return signatureFallback(function, acceptsReceiver)
        if (referenceWrite(function) && acceptsReceiver && readonlyCount == 0 &&
            supportedType((function.caller as MCFPPReferenceType).valueType)) return null
        if (literalEntityInspection(function) && acceptsReceiver && readonlyCount == 0 &&
            function.contextParams.isEmpty() && supportedType(function.returnType) &&
            EffectAnalysis.previewCall(function) == Effect.ReadsRuntime) return null
        if (literalTeleport(function) && !acceptsReceiver && readonlyCount == 0 &&
            function.contextParams.isEmpty() && supportedType(function.returnType)) return null
        if (scoreboardObjectiveCommand(function) && !acceptsReceiver && explicitStatic && readonlyCount == 0 &&
            function.caller == MCFPPPrivateType.Void && function.contextParams.isEmpty() &&
            supportedType(function.returnType)) return null
        if (storageReferenceFactory(function) && !acceptsReceiver && readonlyCount == 1) return null
        val scalarTypes = PrimitiveTypes.scalarFrameArguments
        val caller = if (acceptsReceiver) MCFPPBaseType.JsonText else MCFPPPrivateType.Void
        val types = scalarTypes + MCFPPBaseType.JsonText
        if (function.caller != caller ||
            function.ownerType != OwnerType.NONE && !acceptsReceiver && !(explicitStatic && staticRoutine(function)) ||
            function.contextParams.isNotEmpty() || function.readOnlyParams.size != readonlyCount ||
            function.readOnlyParams.any { it.type !in scalarTypes } ||
            function.normalParams.any { it.type !in types } ||
            function.returnType !== MCFPPPrivateType.Void && function.returnType !in types && !scoreReferenceFactory(function) ||
            EffectAnalysis.previewCall(function) != Effect.ReadsRuntime
        ) return Fallback.NATIVE_FUNCTION
        return null
    }

    private fun conversion(function: Function) = function is NativeFunction &&
        function.javaMethod.declaringClass == top.mcfpp.mni.ConversionData::class.java

    private fun referenceWrite(function: Function) = function is NativeFunction &&
        function.caller is MCFPPReferenceType && function.javaMethod.declaringClass == top.mcfpp.mni.ReferenceData::class.java &&
        function.javaMethod.name == "set"

    private fun scoreReferenceFactory(function: Function) = function is NativeFunction &&
        function.returnType == MCFPPScoreRefType && function.javaMethod.declaringClass == top.mcfpp.mni.ReferenceData::class.java &&
        function.javaMethod.name == "scoreRef"

    private fun literalTeleport(function: Function) = function is NativeFunction &&
        function.javaMethod.declaringClass == top.mcfpp.mni.minecraft.EntityTeleportData::class.java &&
        function.javaMethod.name == "teleportEntitiesToPosition"

    private val entityInspectionNames = setOf("count", "exists", "hasTag")

    private fun literalEntityInspection(function: Function) = function is NativeFunction &&
        function.caller is MCFPPEntityType &&
        function.javaMethod.declaringClass == top.mcfpp.mni.EntityInspectionData::class.java &&
        function.javaMethod.name in entityInspectionNames

    private fun scoreboardObjectiveCommand(function: Function) = function is NativeFunction &&
        function.javaMethod.declaringClass == top.mcfpp.mni.minecraft.ScoreboardData::class.java &&
        function.normalParams.isNotEmpty() && function.normalParams.all { it.type == MCFPPBaseType.String }

    private fun storageReferenceFactory(function: Function) = function is NativeFunction &&
        function.javaMethod.declaringClass == top.mcfpp.mni.ReferenceData::class.java &&
        function.javaMethod.name in setOf("nbtStorageRef", "nbtBlockRef")

    private fun lower(context: Parser.CurlBlockContext, lowering: Lowering): List<String> {
        context.statement().forEach(lowering::statement)
        return lowering.diagnostics.toList()
    }

    /** Discover and bind an entire reachable call graph before any backend mutates a scope or emits commands. */
    private fun prepare(context: Parser.CurlBlockContext?, root: Function, fields: InitializerFields? = null): Preparation {
        val prepared = linkedMapOf<SymbolId, Prepared>()
        val preparedBodies = PreparedBodies()
        val unsupported = hashMapOf<SymbolId, Unsupported>()
        val bodies = java.util.IdentityHashMap<Function, Parser.CurlBlockContext?>()
        fun rootFields(function: Function) = fields?.takeIf { function === root }
        fun lowerBody(function: Function, lowering: Lowering): List<String> = if (rootFields(function) != null)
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
                            name !in function.boundReadonlyNames && function.normalParams.none { it.identifier == name }
                    }
                }
                if (reason != null) {
                    unsupported[function.declarationId] = Unsupported(reason, body)
                    return
                }
            }
            val declarations = mutableMapOf<Int, SymbolId>()
            val draft: Lowering
            val diagnostics = try {
                draft = Lowering(function, declarations, preparedBodies, exploratory = true, initializerFields = rootFields(function),
                    instanceReceiverType = receiverType)
                lowerBody(function, draft)
            } catch (failure: Unsupported) {
                unsupported[function.declarationId] = failure
                return
            }
            prepared[function.declarationId] = Prepared(function, declarations, draft, diagnostics)
            draft.calls.values.forEach { discover(it, draft.callReceivers[it.declarationId]) }
        }
        discover(root)
        if (root.declarationId !in prepared) throw unsupported[root.declarationId] ?: Unsupported(Fallback.BODY_UNAVAILABLE, context)
        fun moduleBodies(): Map<SymbolId, TypedIR> {
            val known = functions().asSequence() + prepared.values.asSequence().flatMap { it.lowering.calls.values.asSequence() }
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
                val bound: Lowering
                val diagnostics = try {
                    bound = Lowering(entry.function, entry.declarations, preparedBodies, valueTypes, valueConstants, valueLengths,
                        initializerFields = rootFields(entry.function), instanceReceiverType = draft.instanceReceiverType,
                        callEffects = effects)
                    lowerBody(entry.function, bound)
                } catch (failure: Unsupported) {
                    prepared.remove(id)
                    unsupported[id] = failure
                    continue
                }
                prepared[id] = Prepared(entry.function, entry.declarations, bound, diagnostics)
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
            throw Unsupported(Fallback.GENERIC_CALL, context)
        val entries = prepared.filterKeys { it in reachable }.values.toList()
        if (entries.any { entry -> entry.lowering.staticTargets.keys.any {
                it !in graph && entry.lowering.calls[it] !is NativeFunction
            } })
            throw Unsupported(Fallback.MEMBER_FUNCTION, context)
        // An unported reference callee binds its address evidence before choosing a body.
        // The ordinary typed frame ABI carries the descriptor payload, without that binding.
        if (entries.any { entry -> entry.lowering.calls.values.any { target ->
                target !is NativeFunction && target.declarationId !in graph &&
                    target.normalParams.any { it.type is MCFPPReferenceType }
            } })
            throw Unsupported(Fallback.UNSUPPORTED_CALL, context)
        val referenceCallbacks = preparedBodies.reachableReferenceCallbacks(reachable)
        if (referenceCallbacks.isNotEmpty()) {
            val program = top.mcfpp.optimization.ProgramAnalysis(graph)
            // The result register stays live throughout this synchronous callback.
            if (referenceCallbacks.any { target ->
                    program.effects[target.declarationId]?.let { it.unknown || it.mayReenter } != false
                }) throw Unsupported(Fallback.LAMBDA_CALL, context)
        }
        return Preparation(entries, graph, specializations, referenceCallbacks)
    }

    fun tryCompile(context: Parser.CurlBlockContext, function: Function): Boolean {
        val (prepared, graph, specializations, referenceCallbacks) = try {
            prepare(context, function)
        } catch (failure: Unsupported) {
            return PrimitiveFallbackTelemetry.record(function, failure.reason, failure.site ?: context)
        }
        val effects = EffectAnalysis.analyze(graph)
        // Legacy lowering materializes captured locals for commands that may observe their frame.
        if (prepared.any { entry ->
                val id = entry.function.declarationId
                entry.lowering.readsClosedCapture && (effects[id] == Effect.Unknown ||
                    graph.getValue(id).blocks.any { block -> block.instructions.any { it is Instruction.RawCommand } })
            }) return PrimitiveFallbackTelemetry.record(function, Fallback.CAPTURED_RUNTIME_EFFECT, context)
        for (entry in prepared) {
            entry.lowering.publishReceiver()
            entry.lowering.publishRuntimeCaptures()
            entry.function.typedIR = graph.getValue(entry.function.declarationId)
            entry.function.runtimeEffect = effects.getValue(entry.function.declarationId)
        }
        for (specialization in specializations) {
            val prototype = specialization.prototype
            specialization.function.identifier = "${prototype.identifier}-${prototype.compiledFunctions.size}"
            specialization.prototype.compiledFunctions[specialization.key] = specialization.function
        }
        referenceCallbacks.forEach { GlobalScope.getOrCreateNamespace(it.namespace).scope.addFunction(it, false) }
        prepared.flatMap { it.lowering.staticTargets.values + it.lowering.staticFieldOwners }
            .distinct().forEach(Project::prepareObjectInitializer)
        top.mcfpp.optimization.OptimizationPipeline.conventions(graph, prepared.map { it.function })
        // Publish the backend's parameter locations for the whole graph before recursive
        // calls consume them. This establishes layout, not an initialized value.
        for (entry in prepared) for (parameter in entry.function.normalParams) {
            val symbol = entry.lowering.symbols[parameter.identifier] ?: continue
            if (symbol.declaredType != int && symbol.declaredType != bool) continue
            val adapter = entry.function.scope.getVar(parameter.identifier) ?: continue
            adapter.symbol = symbol
            val binding = StorageAccess.ensure(adapter)
            val layout = StorageLayout.Scoreboard(
                top.mcfpp.optimization.OptimizationPipeline.scoreName(entry.function, symbol.name, symbol),
                if (symbol.declaredType == int) "mcfpp_default" else "mcfpp_boolean")
            when (adapter) {
                is MCInt -> adapter.name = layout.player
                is ScoreBool -> adapter.name = layout.player
            }
            if (binding.place == binding.data.root) {
                binding.data.layout = layout
                binding.data.refreshWriter(StorageAccess.scoreWriter(binding.path, layout.player, layout.objective,
                    if (symbol.declaredType == bool) "byte" else "int"))
            }
            else binding.data.registerLayout(binding.place, layout)
        }
        val module = top.mcfpp.optimization.OptimizationPipeline.Module(graph)
        for (entry in prepared) entry.function.runInFunction {
            generate(entry, graph, module)
            entry.function.bodyCompiled = true
        }
        return true
    }

    private fun generate(entry: Prepared, graph: Map<SymbolId, TypedIR>, module: top.mcfpp.optimization.OptimizationPipeline.Module) {
        val function = entry.function
        val lowering = entry.lowering
        val diagnostics = entry.diagnostics.toMutableList()
        val ir = graph.getValue(function.declarationId)
        val evaluator = if (top.mcfpp.CompileSettings.foldIRConstants) PrimitiveEvaluation::binary else { _: String, _: CompilerValue, _: CompilerValue -> null }
        val facts = FlowAnalysis.analyze(ir, initial = lowering.initialFacts, evaluator = evaluator, canFoldBranch = { !lowering.runtime(it) },
            callSummary = module.summarize, foldIntrinsics = top.mcfpp.CompileSettings.foldIRConstants,
            declarations = lowering.symbols.values.associateBy { it.id }, boundTypes = lowering.types)
        val typeFacts = if (top.mcfpp.CompileSettings.foldIRConstants) facts else FlowAnalysis.analyze(ir,
            initial = lowering.initialFacts, evaluator = PrimitiveEvaluation::binary, canFoldBranch = { !lowering.runtime(it) },
            callSummary = module.summarize,
            declarations = lowering.symbols.values.associateBy { it.id }, boundTypes = lowering.types)
        if (diagnostics.isEmpty() && function.returnType !== MCFPPPrivateType.Void &&
            ir.blocks.any { it.id in typeFacts.entries && it.terminator == Terminator.Return(null) }
        ) diagnostics += "Function '${function.identifier}' does not produce a value on every reachable exit"
        diagnostics += IRCollectionValidation.validate(ir, typeFacts, lowering.types,
            top.mcfpp.command.TargetCapabilities.forVersion(top.mcfpp.Project.config.version)!!)
        if (typeFacts.values.values.any { fact ->
            val value = (fact.value as? ValueKnowledge.Constant)?.value
            value is CompilerValue.FloatBits && !Float.fromBits(value.bits).isFinite()
        }) diagnostics += "Float values require finite input"
        if (!FloatProviders.enabled && ir.blocks.any { block -> block.instructions.any {
                it is Instruction.Binary && it.operation == "%" && (it.left.type == float || it.right.type == float)
            } }) diagnostics += "Legacy float remainder has no runtime implementation"
        if (!FloatProviders.enabled) for (block in ir.blocks) for (instruction in block.instructions.filterIsInstance<Instruction.Read>()) {
            val actual = (typeFacts.values[block.id to instruction.result]?.type as? TypeKnowledge.Exact)?.type
            if (instruction.type == float && actual in setOf(int, bool, MCFPPNBTType.Byte.typeId, MCFPPNBTType.Short.typeId))
                diagnostics += "Legacy float requires its four-component layout; use toFloat(value) for numeric conversion"
        }
        val conversionDiagnostics = linkedMapOf<Pair<Int, Int>, String>()
        for (block in ir.blocks) for (instruction in block.instructions.filterIsInstance<Instruction.Convert>()) {
            if (instruction.value.type != float || instruction.type !in setOf(int, MCFPPNBTType.Byte.typeId, MCFPPNBTType.Short.typeId)) continue
            val value = when (val source = instruction.value) {
                is ValueRef.Constant -> source.value
                is ValueRef.Result -> (typeFacts.values[block.id to source.instruction]?.value as? ValueKnowledge.Constant)?.value
                else -> null
            }
            (value as? CompilerValue.FloatBits)?.let {
                val number = Float.fromBits(it.bits)
                if (FloatProviders.enabled || !number.isFinite()) NumericConversion.floatToIntError(number) else null
            }?.let { conversionDiagnostics[block.id to instruction.result] = it }
        }
        var permissionsValid = true
        val symbols = lowering.symbols.values.associateBy { it.id }
        for (block in ir.blocks.filter { it.id in facts.entries }) for ((position, instruction) in block.instructions.withIndex()) {
            if (instruction is Instruction.Read && facts.values[block.id to instruction.result]?.state == ValueState.ERROR) {
                diagnostics.add(if (instruction.requiresPresence) "Expression may be absent; use ?:, !!, a safe call or an existence check before using its value"
                    else "Cannot read uninitialized or possibly uninitialized variable '${symbols[instruction.place.root]?.name ?: instruction.place}'")
                continue
            }
            val before = facts.beforeWrites[block.id to position] ?: continue
            fun check(place: Place, contents: Boolean = false, declaration: Symbol? = null, rebindsDeclaration: Boolean = true) {
                val source = symbols[place.root]
                val access = declaration ?: source ?: return
                val accessAllowed = FlowAnalysis.canWrite(access, place, before, contents || !rebindsDeclaration)
                if (!accessAllowed) permissionsValid = false
                if (accessAllowed && source != null && source.id != access.id &&
                    !FlowAnalysis.canWrite(source, place, before, contents || place.path.isNotEmpty())) permissionsValid = false
            }
            when (instruction) {
                is Instruction.Write -> {
                    check(instruction.place, declaration = instruction.declaration,
                        rebindsDeclaration = instruction.rebindsDeclaration)
                    val symbol = instruction.declaration ?: symbols[instruction.place.root]
                    if (symbol?.mutable == false && lowering.declarationSites.containsKey(symbol.id) &&
                        instruction.rebindsDeclaration && before.read(instruction.place)?.state == ValueState.UNINITIALIZED) {
                        val constant = if (lowering.runtime(instruction.value)) null else when (val value = instruction.value) {
                            is ValueRef.Constant -> value.value
                            is ValueRef.Result -> (typeFacts.values[block.id to value.instruction]?.value as? ValueKnowledge.Constant)?.value
                            is ValueRef.Read -> (typeFacts.beforeWrites[block.id to position]?.read(value.place)?.value as? ValueKnowledge.Constant)?.value
                            is ValueRef.TypedView -> null
                        }
                        if (!ConstantBinding.requireValue(symbol.name, constant)) permissionsValid = false
                    }
                }
                is Instruction.ListMember -> if (!instruction.operation.query) check(instruction.receiver.place, contents = true, declaration = instruction.declaration)
                is Instruction.MapMember -> if (!instruction.operation.query) check(instruction.receiver.place, contents = true, declaration = instruction.declaration)
                is Instruction.DictionaryMember -> if (instruction.operation != DictionaryOperation.CONTAINS_KEY)
                    check(instruction.receiver.place, contents = true, declaration = instruction.declaration)
                else -> Unit
            }
        }
        diagnostics.distinct().forEach(top.mcfpp.util.LogProcessor::error)
        conversionDiagnostics.values.forEach(top.mcfpp.util.LogProcessor::error)
        val returns = ir.blocks.filter { it.id in facts.entries && it.terminator is Terminator.Return }
        val valid = diagnostics.isEmpty() && conversionDiagnostics.isEmpty() && permissionsValid
        function.backendValid = valid
        if (!valid) {
            function.optimizedScalar = false
            function.optimizedRegisters = false
            function.optimizedStaticFrame = null
        }
        val optimized = if (valid) top.mcfpp.optimization.OptimizationPipeline.optimize(function, ir, graph,
            lowering.initialFacts, lowering.exportedSymbols.map { it.id }.toSet(), module) else ir
        val foldGeneration = top.mcfpp.CompileSettings.foldIRConstants && Project.config.optimization.enabled(top.mcfpp.optimization.PassIds.CONSTANTS)
        val generationFacts = if (optimized == ir && foldGeneration) facts else FlowAnalysis.analyze(optimized, initial = lowering.initialFacts,
            evaluator = if (foldGeneration) PrimitiveEvaluation::binary else { _: String, _: CompilerValue, _: CompilerValue -> null },
            canFoldBranch = { foldGeneration && (it !is ValueRef.Result || it.instruction !in optimized.runtimeValues) },
            callSummary = module.summarize,
            declarations = optimized.declarations, boundTypes = optimized.boundTypes, foldIntrinsics = foldGeneration)
        val generationTypes = if (optimized == ir) typeFacts else FlowAnalysis.analyze(optimized, initial = lowering.initialFacts,
            evaluator = PrimitiveEvaluation::binary,
            canFoldBranch = { it !is ValueRef.Result || it.instruction !in optimized.runtimeValues },
            callSummary = module.summarize,
            declarations = optimized.declarations, boundTypes = optimized.boundTypes)
        val bindings = PrimitiveBackendBindings(lowering.symbols, lowering.types, lowering.calls,
            lowering.debugSites, lowering.debugExits)
        val backend = PrimitiveBackend(function, bindings, optimized, generationFacts, generationTypes, graph) { id ->
            requireNotNull(FunctionInventory.boundTarget(id)) { "Missing bound call target $id in '${function.namespaceID}'" }
        }
        backend.prepareLayout()
        if (valid) function.pendingBackend = { function.runInFunction { backend.generate() } }
        lowering.warnings.forEach(top.mcfpp.util.LogProcessor::warn)
        function.hasReturnStatement = function.returnType !== MCFPPPrivateType.Void ||
            returns.any { (it.terminator as Terminator.Return).value == null }
        // Existing consumers receive a single backend adapter per declaration, after analysis.
        // The compiler above never replaces a Symbol or relies on Concrete subclass identity.
        val exits = ir.blocks.filter { it.terminator is Terminator.Return }.mapNotNull { facts.exits[it.id] }
        val finalFacts = exits.reduceOrNull { a, b -> a.join(b) } ?: FlowFacts()
        val finalTypes = ir.blocks.filter { it.terminator is Terminator.Return }.mapNotNull { typeFacts.exits[it.id] }
            .reduceOrNull { a, b -> a.join(b) } ?: FlowFacts()
        for (symbol in lowering.exportedSymbols.filter { !it.mutable && it.id in lowering.declarationSites }) {
            val place = lowering.place(symbol)
            if (finalTypes.read(place)?.value is ValueKnowledge.Constant)
                finalFacts.copyFrom(finalTypes, place, place)
        }
        if (diagnostics.isEmpty() && permissionsValid && function.returnType !== MCFPPPrivateType.Void) {
            val result = StorageAccess.declareReturnSlot(function.returnVar)
            result.data.types.putAll(lowering.types)
            val evidence = returns.mapNotNull { block -> typeFacts.returns[block.id] }.map { snapshot ->
                FlowFacts().apply { copyFrom(snapshot.facts.withoutValues(), snapshot.place, result.place) }
            }.reduceOrNull { left, right -> left.join(right) }
            if (evidence?.read(result.place)?.state == ValueState.INITIALIZED)
                result.data.facts.copyFrom(evidence, result.place, result.place)
            else top.mcfpp.util.LogProcessor.error("Cannot prove an initialized return producer for '${function.identifier}'")
        }
        val stored = mutableMapOf<SymbolId, StoredData>()
        fun data(place: Place): StoredData = stored.getOrPut(place.root) {
            val root = Place(place.root)
            val layout = if (root !in backend.materializedPlaces && finalFacts.read(root)?.value is ValueKnowledge.Constant)
                StorageLayout.Constant else backend.layout(root)
            val writer = (layout as? StorageLayout.Scoreboard)?.let { score ->
                StorageAccess.scoreWriter(backend.address(root), score.player, score.objective,
                    if (lowering.symbols.values.first { it.id == root.root }.declaredType == bool) "byte" else "int")
            }
            StoredData(root, backend.address(root), initialize = writer, layout = layout).also {
                it.types.putAll(lowering.types)
                lowering.symbols.values.firstOrNull { declaration -> declaration.id == root.root }?.let { declaration ->
                    it.declarations[root] = declaration
                }
                it.facts.copyFrom(finalFacts, root, root)
                it.facts.refineTypes(finalTypes)
                finalTypes.knownLengths().filterKeys { location -> location.root == root.root }.forEach { (location, size) -> it.facts.setLength(location, size) }
            }
        }
        for (symbol in lowering.exportedSymbols) {
            val place = lowering.place(symbol)
            val adapter: Var<*> = when (symbol.declaredType) {
                int -> MCInt(function, symbol.name)
                bool -> ScoreBool(function, symbol.name)
                any, obj -> {
                    val value = if (symbol.declaredType == any) MCAny(symbol.name) else MCObject(symbol.name)
                    value.nbtPath = NBTPath.getNormalStackPath(value)
                    val data = data(place)
                    if (symbol.declaredType == any && finalTypes.read(place)?.type is TypeKnowledge.Candidates)
                        top.mcfpp.util.LogProcessor.warn("Any '${symbol.name}' has multiple actual types after a control-flow join; use 'as' before concrete operations")
                    value.storageBinding = StorageBinding(data, place, backend.address(lowering.location(symbol)))
                    value
                }
                else -> lowering.types.getValue(symbol.declaredType).buildUnConcrete(symbol.name).also { value ->
                    val data = data(place)
                    value.storageBinding = StorageBinding(data, place, backend.address(lowering.location(symbol)))
                }
            }
            adapter.symbol = symbol
            when (adapter) {
                is MCInt -> adapter.name = top.mcfpp.optimization.OptimizationPipeline.scoreName(function, symbol.name, symbol)
                is ScoreBool -> adapter.name = top.mcfpp.optimization.OptimizationPipeline.scoreName(function, symbol.name, symbol)
            }
            adapter.isConst = !symbol.mutable
            val binding = StorageBinding(data(place), place, backend.address(lowering.location(symbol)))
            adapter.storageBinding = binding
            adapter.nbtPath = if (nbt(symbol.declaredType)) backend.address(lowering.location(symbol)) else NBTPath.getNormalStackPath(adapter)
            if (adapter.isConst) StorageAccess.snapshot(adapter)?.let {
                ConstantBinding.bindDeclaration(adapter, it, binding.data.types)
            }
            function.scope.putVar(symbol.name, adapter, true)
            lowering.declarationSites[symbol.id]?.let { StructuredBindings.publish(it, function, adapter) }
        }
    }

    /** Call-specific type knowledge from semantic IR. */
    fun returnKnowledge(function: Function, arguments: Map<String, Var<*>>): TypeKnowledge {
        val types = function.normalParams.map { parameter ->
            val argument = arguments[parameter.identifier]
            if (argument is MCAny) argument.typeKnowledge else argument?.let { TypeKnowledge.Exact(it.type.typeId) } ?: TypeKnowledge.Unknown
        }
        val graph = functions().mapNotNull { f -> f.typedIR?.let { f.declarationId to it } }.toMap()
        return ReturnTypeAnalysis.knowledge(function.declarationId, graph, types)
    }

    internal fun constantCall(function: Function, arguments: Map<String, Var<*>>, receiver: DataTemplateObject?): Var<*>? {
        if (!top.mcfpp.optimization.OptimizationPipeline.canEvaluateConstantCalls() || function.backendValid != true) return null
        val body = function.typedIR ?: return null
        val closedReceiver = receiver?.let {
            val root = body.externalRoots.singleOrNull() ?: return null
            if (it.isError || it.symbol?.forceRuntime == true ||
                body.declarations[root]?.declaredType != it.type.typeId) return null
            root to (StorageAccess.snapshot(it) ?: return null)
        }
        val inputs = function.normalParams.map { parameter ->
            val argument = arguments[parameter.identifier]?.takeUnless { it.isError || it.symbol?.forceRuntime == true } ?: return null
            StorageAccess.snapshot(argument) ?: return null
        }
        val availableFunctions by lazy { functions().associateBy { it.declarationId } }
        val boundMembers by lazy { FunctionInventory.all().associateBy { it.declarationId } }
        val evaluator = top.mcfpp.optimization.ScalarCallEvaluator { declaration ->
            if (declaration == function.declarationId) body
            else (availableFunctions[declaration] ?: boundMembers[declaration])?.takeIf { it.backendValid == true }?.typedIR
        }
        val result = evaluator.evaluate(function.declarationId, inputs, function.returnType.typeId, closedReceiver) ?: return null
        return StorageAccess.literal(function.returnType, result, types = body.boundTypes)
    }

    private class Lowering(val function: Function, private val declarationIds: MutableMap<Int, SymbolId>,
                           private val preparedBodies: PreparedBodies,
                           private val valueTypes: Map<Int, TypeKnowledge> = emptyMap(),
                           private val valueConstants: Map<Int, CompilerValue> = emptyMap(),
                           private val valueLengths: Map<Int, Int> = emptyMap(), private val exploratory: Boolean = false,
                           private val initializerFields: InitializerFields? = null,
                           val instanceReceiverType: MCFPPDataTemplateType? = null,
                           private val callEffects: Map<SymbolId, Effect> = emptyMap()) {
        val symbols = linkedMapOf<String, Symbol>()
        val types = PrimitiveTypes.types.toMutableMap()
        val staticTargets = linkedMapOf<SymbolId, DataTemplate>()
        val staticFieldOwners = linkedSetOf<DataTemplate>()
        fun location(symbol: Symbol) = Location(Place(symbol.id))
        fun place(symbol: Symbol) = location(symbol).place
        private fun register(type: MCFPPType): MCFPPType {
            if (!supportedType(type) && type !== MCFPPPrivateType.Wildcard)
                unsupported(Fallback.UNSUPPORTED_TYPE)
            types[type.typeId] = type
            (type as? MCFPPTypeWithGeneric)?.generic?.forEach(::register)
            (type as? MCFPPUnionType)?.types?.forEach(::register)
            (type as? MCFPPObjectType)?.fields?.forEach { register(it.type) }
            return type
        }
        /** Reconstruct structural types learned from already compiled callees, without a global type cache. */
        private fun register(id: TypeId): MCFPPType = types[id] ?: register(TypeCompositions.restore(id) { register(it) } ?: when (id) {
            MCFPPPrivateType.Wildcard.typeId -> MCFPPPrivateType.Wildcard
            is TypeId.Applied -> when (id.constructor) {
                TypeId.Builtin("list") -> MCFPPListType(register(id.arguments.single()))
                TypeId.Builtin("ImmutableList") -> MCFPPImmutableListType(register(id.arguments.single()))
                TypeId.Builtin("dict") -> MCFPPDictType(register(id.arguments.single()))
                TypeId.Builtin("map") -> MCFPPMapType(register(id.arguments.single()))
                TypeId.Builtin("NBTRef") -> MCFPPNBTRefType(register(id.arguments.single()))
                else -> unsupported(Fallback.UNSUPPORTED_TYPE)
            }
            is TypeId.Union -> MCFPPUnionType(*id.alternatives.map(::register).toTypedArray())
            else -> unsupported(Fallback.UNSUPPORTED_TYPE)
        })
        private fun type(context: Parser.TypeContext): MCFPPType {
            StructuredBindings.type(context, function)?.let { return register(it) }
            val syntax = context.typeBody()
            val element = syntax.type()?.let(::type) ?: MCFPPPrivateType.Wildcard
            val result = when {
                syntax.LIST() != null -> MCFPPListType(element)
                syntax.DICT() != null -> MCFPPDictType(element)
                syntax.MAP() != null -> MCFPPMapType(element)
                syntax.IMMUTABLE_LIST() != null -> MCFPPImmutableListType(element)
                syntax.literalObjectType() != null ||
                    (syntax.className()?.text ?: syntax.Identifier()?.text) in setOf("NBTRef", "ScoreRef") -> try {
                    TypeSyntaxResolver.resolve(context, object : TypeSyntaxContext() {
                        override fun named(namespace: String?, identifier: String, site: Parser.TypeBodyContext) =
                            function.scope.getType(site.text)

                        override fun finishNamed(type: MCFPPType, site: Parser.TypeBodyContext) =
                            type.takeIf { site.readOnlyArgs() == null }
                    }) ?: unsupported(Fallback.UNSUPPORTED_TYPE, syntax)
                } catch (_: TypeSyntaxFailure) {
                    unsupported(Fallback.UNSUPPORTED_TYPE, syntax)
                }
                syntax.text == "range" -> MCFPPBaseType.Range
                syntax.normalType() != null -> types.values.firstOrNull { it.typeName == syntax.text }
                    ?: unsupported(Fallback.UNSUPPORTED_TYPE, syntax)
                syntax.readOnlyArgs() != null || syntax.anonymousTemplateType() != null -> unsupported(Fallback.UNSUPPORTED_TYPE, syntax)
                else -> function.scope.getType(syntax.text) ?: unsupported(Fallback.UNSUPPORTED_TYPE, syntax)
            }
            TypeUsage.ordinaryDiagnostic(result)?.let { throw Invalid(it, recoverDeclaration = false) }
            return register(result)
        }
        private data class Block(val id: Int, val instructions: MutableList<Instruction> = mutableListOf(), var terminator: Terminator? = null)
        private val blocks = mutableListOf(Block(0))
        val debugSites = mutableMapOf<Pair<Int, Int>, PrimitiveDebugSite>()
        val debugExits = mutableMapOf<Int, PrimitiveDebugSite>()
        private var current = blocks.first()
        private val instructions get() = current.instructions
        private val visible = linkedMapOf<String, Symbol>()
        private val semanticLocals = mutableMapOf<top.mcfpp.library.syntax.DeclarationId, Symbol>()
        val declarationSites = mutableMapOf<SymbolId, Parser.FieldDeclarationContext>()
        private var declaredHere = linkedSetOf<String>()
        private val localNames = hashSetOf<String>()
        val exportedSymbols = mutableListOf<Symbol>()
        private var depth = 0
        private val loops = ArrayDeque<Pair<Int, Int>>()
        val runtimeResults = hashSetOf<Int>()
        private val runtimeSymbols = hashSetOf<SymbolId>()
        val initialFacts = FlowFacts()
        private var knowledge = linkedMapOf<SymbolId, TypeKnowledge>()
        private val origins = mutableMapOf<Int, Place>()
        private val locations = mutableMapOf<Int, Location>()
        private val sourceTypes = mutableMapOf<Int, TypeId>()
        private val accessDeclarations = mutableMapOf<Int, Symbol>()
        private val accessRebindings = mutableSetOf<Int>()
        private val parentTypes = mutableMapOf<Int, TypeId>()
        private data class MapDestination(val receiver: Location, val key: ValueRef, val type: TypeId)
        private val mapDestinations = mutableMapOf<Int, MapDestination>()
        private var expectedLiteral: Pair<Int, MCFPPType>? = null
        private fun literalToken(node: ParserRuleContext): Int? = when {
            node is Parser.NbtValueContext && (node.nbtList() != null || node.nbtCompound() != null) -> node.start.tokenIndex
            node is Parser.InlineLambdaContext && TemplateLiteralSupport.ambiguousObjectEntries(node) != null -> node.start.tokenIndex
            else -> node.children.orEmpty().filterIsInstance<ParserRuleContext>().singleOrNull()?.let(::literalToken)
        }
        private val provenConstants = mutableMapOf<Int, CompilerValue>()
        var readsClosedCapture = false
            private set
        private val provenResults = mutableMapOf<Int, TypeId>()
        private val views = mutableSetOf<Int>()
        val warnings = mutableListOf<String>()
        val valueSites = mutableMapOf<Int, Pair<Int, Int>>()
        val calls = linkedMapOf<SymbolId, Function>()
        private val referenceCaptures = preparedBodies.referenceCaptures(function)
        val callReceivers = linkedMapOf<SymbolId, MCFPPDataTemplateType>()
        val diagnostics = mutableListOf<String>()
        val inferredFields = linkedMapOf<String, MCFPPType>()
        private val fields = linkedMapOf<String, Symbol>()
        private val fieldNames = initializerFields?.let { (it.expressions.keys + it.declared.keys).distinct() }.orEmpty()
        private val incomingReceiver = incomingTemplateReceiver(function)
        private val callbacks = function.normalParams.mapNotNull { parameter ->
            boundCallback(function, parameter)?.let { parameter.identifier to it }
        }.toMap()
        private val callbackSlots = mutableMapOf<String, Symbol>()
        private val captureScope = function.scope as? LambdaCaptureScope
        private val runtimeCaptures = linkedMapOf<String, LambdaCaptureScope.RuntimeScalarCapture>()
        private var newCaptureEnvironment: Symbol? = null
        private val accessorField = incomingReceiver?.let { incomingAccessorField(function, it) }
        private val receiver = (incomingReceiver?.type ?: instanceReceiverType)?.let { type ->
            val binding = incomingReceiver?.storageBinding
            val root = binding?.place?.root ?: declarationIds.getOrPut(Int.MIN_VALUE, SymbolId::fresh)
            val symbol = Symbol(root, "this", type.typeId, mutable = true, forceRuntime = true)
            types[symbol.declaredType] = type
            symbols[symbol.name] = symbol
            runtimeSymbols.add(symbol.id)
            if (binding == null) initializeParameter(place(symbol), type)
            else initialFacts.copyFrom(binding.data.facts, binding.place, place(symbol))
            symbol
        }

        fun publishReceiver() {
            if (instanceReceiverType != null && incomingReceiver == null)
                function.runInFunction { function.bindPreparedReceiver(requireNotNull(receiver)) }
        }

        fun publishRuntimeCaptures() {
            if (runtimeCaptures.isEmpty()) return
            val scope = requireNotNull(captureScope)
            val name = newCaptureEnvironment?.name ?: requireNotNull(scope.environmentParameterName())
            function.runInFunction {
                runtimeCaptures.values.forEach { scope.bindRuntimeScalarCapture(it, name) }
            }
        }

        private fun backingField(site: Parser.VarWithSuffixContext): Var<*>? {
            val field = accessorField ?: return null
            if (!StructuredBindings.isBound(site))
                return field.takeIf { site.Identifier().text == "field" && "field" !in visible }
            // A projected body carries the backing declaration, whose display name can differ from `field`.
            val binding = StructuredBindings.name(site, function) as? StructuredNameBinding.Value ?: return null
            return field.takeIf { binding.resolve(StructuredBindings.frame(function)) === it }
        }

        private fun backingLocation(): Location = location(requireNotNull(receiver))
            .child(PathSegment.Field(requireNotNull(function.accessorField)))
        init {
            declaredHere.addAll(function.boundReadonlyNames)
            for ((index, parameter) in function.normalParams.withIndex()) {
                val callback = callbacks[parameter.identifier]
                if (boundContextParameter(function, parameter.identifier) || callback?.hasEnvironment == false) {
                    declaredHere.add(parameter.identifier)
                    continue
                }
                val type = parameter.type
                if (callback == null) register(type) else types[type.typeId] = type
                val declaration = if (initializerFields != null)
                    Symbol(declarationIds.getOrPut(Int.MIN_VALUE + index, SymbolId::fresh), parameter.identifier, type.typeId, mutable = true)
                else {
                    val existing = function.scope.getVar(parameter.identifier) ?: unsupported(Fallback.PREBOUND_LOCAL)
                    existing.symbol ?: Symbol(SymbolId.fresh(), parameter.identifier, type.typeId, mutable = true)
                }
                val symbol = declaration
                symbols[symbol.name] = symbol
                if (callback != null) callbackSlots[symbol.name] = symbol
                visible[symbol.name] = symbol
                declaredHere.add(symbol.name)
                exportedSymbols.add(symbol)
                runtimeSymbols.add(symbol.id)
                val actual = if (symbol.declaredType in erased) TypeKnowledge.Unknown else TypeKnowledge.Exact(symbol.declaredType)
                knowledge[symbol.id] = actual
                initializeParameter(Place(symbol.id), type)
            }
            if (initializerFields == null && function.returnType !== MCFPPPrivateType.Void) register(function.returnType)
            initializerFields?.declared?.forEach { (name, type) ->
                val symbol = field(name, register(type).typeId)
                val actual = if (symbol.declaredType in erased) TypeKnowledge.Unknown else TypeKnowledge.Exact(symbol.declaredType)
                initialFacts.write(place(symbol), ValueFacts(actual, ValueKnowledge.Unknown))
            }
        }

        private fun initializeParameter(place: Place, type: MCFPPType) {
            val actual = if (type.typeId in erased) TypeKnowledge.Unknown else TypeKnowledge.Exact(type.typeId)
            initialFacts.refine(place, ValueFacts(actual, ValueKnowledge.Unknown,
                readableLayout = RuntimeObjectLayouts.identity(type)))
            // Required fields are part of the parameter contract and survive copying the value.
            when (type) {
                is MCFPPUnionType -> {
                    val alternatives = type.types.map { TypeCompositions.objectShape(it) ?: return }
                    for (field in alternatives.first().fields) {
                        val required = alternatives.mapNotNull { it.fieldsByName[field.name]?.takeUnless { member -> member.optional } }
                        if (required.size == alternatives.size)
                            initializeParameter(place.field(field.name), TypeCompositions.union(required.map { it.type }))
                    }
                }
                is MCFPPObjectType -> for (field in type.fields) if (!field.optional) {
                    initializeParameter(place.field(field.name), field.type)
                }
                is MCFPPDataTemplateType -> for (field in type.instanceFields) if (!field.nullable) {
                    initializeParameter(place.field(field.identifier), field.type)
                }
            }
        }
        private fun field(name: String, type: TypeId): Symbol = fields.getOrPut(name) {
            Symbol(declarationIds.getOrPut(Int.MIN_VALUE / 2 + fieldNames.indexOf(name), SymbolId::fresh), name, type,
                mutable = false).also { symbols["\$field_$name"] = it }
        }

        fun initializers(): List<String> {
            for ((name, initializer) in initializerFields!!.expressions) {
                try {
                    val value = boundValue(expression(initializer))
                    if (value.type == MCFPPPrivateType.Void.typeId) invalid("A void expression cannot initialize field '$name'")
                    val declaration = fields[name] ?: field(name, register(value.type).typeId).also {
                        inferredFields[name] = types.getValue(it.declaredType)
                    }
                    // Keep nominal field types; actual RHS facts refine erased fields for later inference.
                    write(declaration, promote(value, declaration.declaredType))
                } catch (failure: Invalid) {
                    diagnostics += failure.diagnostic
                }
            }
            return diagnostics.toList()
        }

        private fun receiverSelection(node: Parser.VarWithSelectorContext): Parser.VarWithSuffixContext? {
            val property = node.jvmAccessExpression().propertyOperator()
            if (property.propertyOperatorExpression().isNotEmpty() || property.primary().THIS() == null) return null
            val selected = node.selector().singleOrNull()?.`var`()
            if (initializerFields == null && receiver != null &&
                (node.selector().size != 1 || selected?.functionCall() != null)) return null
            return selected?.varWithSuffix() ?: unsupported(Fallback.MEMBER_ACCESS, node)
        }

        private fun receiverField(node: Parser.VarWithSelectorContext): ValueRef? {
            if (initializerFields == null && receiver == null) return null
            val selected = receiverSelection(node) ?: return null
            val name = selected.Identifier().text
            if (initializerFields == null) {
                val owner = requireNotNull(receiver)
                val type = types.getValue(owner.declaredType) as MCFPPDataTemplateType
                if (node.selector().any { it.SAFE_DOT() != null || it.EXCL().isNotEmpty() })
                    unsupported(Fallback.MEMBER_ACCESS, selected)
                val field = readTemplateField(location(owner), type, name, selected)
                return indexed(selected, initialValue = field)
            }
            val symbol = fields[name] ?: if (name in initializerFields.expressions)
                invalid("Cannot infer field '$name' before its initializer is evaluated (forward or self reference)") else unsupported(Fallback.MEMBER_ACCESS, node)
            return indexed(selected, initialValue = read(symbol, selected))
        }
        private fun newBlock() = Block(blocks.size).also(blocks::add)
        private fun terminate(terminator: Terminator) { current.terminator = terminator }
        private fun jump(block: Block) { if (current.terminator == null) terminate(Terminator.Jump(block.id)) }
        fun finish(): TypedIR {
            if (current.terminator == null) terminate(Terminator.Return(null))
            return TypedIR(0, blocks.map { BasicBlock(it.id, it.instructions, it.terminator ?: Terminator.Unreachable) }, runtimeResults.toSet(),
                function.normalParams.filterNot { boundContextParameter(function, it.identifier) ||
                    callbacks[it.identifier]?.hasEnvironment == false }
                    .map { symbols.getValue(it.identifier).id } + listOfNotNull(newCaptureEnvironment?.id),
                externalRoots = receiver?.let { setOf(it.id) }.orEmpty(),
                declarations = symbols.values.associateBy { it.id }, boundTypes = types.toMap())
        }
        private fun scoped(block: Parser.BlockContext, bindings: Map<String, Symbol> = emptyMap()) {
            val prior = LinkedHashMap(visible)
            val priorDeclarations = declaredHere
            declaredHere = LinkedHashSet(bindings.keys)
            localNames.addAll(bindings.keys)
            visible.putAll(bindings)
            depth++
            try {
                if (block.curlBlock() != null) block.curlBlock().statement().forEach(::statement)
                else statement(block.statement())
            } finally {
                depth--
                visible.clear()
                visible.putAll(prior)
                declaredHere = priorDeclarations
            }
        }
        private fun condition(context: Parser.ExpressionContext): ValueRef =
            boundValue(expression(context)).also { if (it.type != bool && !(exploratory && it.type == any)) invalid("Condition must be bool") }
        private fun condition(context: Parser.ConditionExpressionContext): ValueRef =
            boundValue(context.primary()?.let(::expression) ?: expression(context.commonBinaryOperatorExpression()))
                .also { if (it.type != bool && !(exploratory && it.type == any)) invalid("Condition must be bool") }

        private inline fun <reified T : ParserRuleContext> singleExpression(context: ParserRuleContext): T? {
            var node = context
            while (node !is T) {
                node = (if (node is Parser.BucketExpressionContext) node.expression()
                    else node.children?.singleOrNull() as? ParserRuleContext) ?: return null
            }
            return node
        }

        private fun presenceBranch(predicate: ParserRuleContext, whenTrue: Int, whenFalse: Int): Terminator.PresenceBranch? {
            var equality = singleExpression<Parser.EqualityExpressionContext>(predicate) ?: return null
            while (equality.op.isEmpty()) {
                val operand = equality.relationalExpression().singleOrNull() ?: return null
                equality = singleExpression<Parser.EqualityExpressionContext>(operand) ?: return null
            }
            val operation = equality.op.singleOrNull()?.text?.takeIf { it == "==" || it == "!=" } ?: return null
            val (left, right) = equality.relationalExpression()
            val operand = when {
                singleExpression<Parser.ValueContext>(right)?.NULL() != null -> left
                singleExpression<Parser.ValueContext>(left)?.NULL() != null -> right
                else -> return null
            }
            val target = singleExpression<Parser.VarWithSelectorContext>(operand) ?: return null
            val (base, field) = optionalMember(target) ?: return null
            read(base)
            val place = place(base).field(field.name)
            val present = if (operation == "!=") whenTrue else whenFalse
            val absent = if (operation == "!=") whenFalse else whenTrue
            return Terminator.PresenceBranch(place, register(field.type).typeId, present, absent)
        }

        private fun optionalMember(target: Parser.VarWithSelectorContext, writing: Boolean = false): Pair<Symbol, ObjectFieldContract>? {
            val selector = target.selector().singleOrNull() ?: return null
            if (selector.SAFE_DOT() != null || selector.EXCL().isNotEmpty()) return null
            val selected = selector.`var`()?.varWithSuffix()?.takeIf { it.identifierSuffix().isEmpty() } ?: return null
            val property = target.jvmAccessExpression().propertyOperator()
            if (property.propertyOperatorExpression().isNotEmpty()) return null
            val primary = property.primary()
            val base = if (primary.THIS() != null) receiver else
                primary.`var`()?.varWithSuffix()?.takeIf { it.identifierSuffix().isEmpty() && it.Identifier().text in visible }
                    ?.let { lookup(it.Identifier().text, it) }
            base ?: return null
            val type = types[base.declaredType] as? MCFPPDataTemplateType ?: return null
            val field = TypeCompositions.objectShape(type)?.fieldsByName?.get(selected.Identifier().text)
                ?.takeIf { it.optional && if (writing) it.writable && it.kind == ObjectMemberKind.VAR else it.readable }
                ?: return null
            if (type !is MCFPPObjectType) storedTemplateField(type, field.name, selected, writing, allowOptional = true)
            return base to field
        }

        private fun writeOptionalField(target: Parser.VarWithSelectorContext, assignment: Parser.StatementExpressionContext): Boolean {
            if (assignment.assignmentOperator().text != "=") return false
            val (base, field) = optionalMember(target, writing = true) ?: return false
            read(base)
            val destination = location(base).child(PathSegment.Field(field.name))
            val type = register(field.type).typeId
            val source = assignment.expression()
            val value = if (singleExpression<Parser.ValueContext>(source)?.NULL() != null)
                ValueRef.Constant(type, CompilerValue.NullValue)
            else assignmentValue(assignment, destination, type, field.name)
            instructions += Instruction.Write(destination.place, value, location = destination,
                declaration = base, rebindsDeclaration = false, optionalField = true)
            return true
        }
        private fun conditional(context: Parser.IfStatementContext) {
            val merge = newBlock()
            val before = LinkedHashMap(knowledge)
            val branches = mutableListOf<Map<SymbolId, TypeKnowledge>>()
            val choices = listOf(context.conditionExpression() to context.block()) +
                context.elseIfStatement().map { it.conditionExpression() to it.block() }
            for ((predicate, body) in choices) {
                knowledge = LinkedHashMap(before)
                val whenTrue = newBlock()
                val whenFalse = newBlock()
                terminate(presenceBranch(predicate, whenTrue.id, whenFalse.id)
                    ?: Terminator.Branch(condition(predicate), whenTrue.id, whenFalse.id))
                current = whenTrue
                scoped(body)
                if (current.terminator !is Terminator.Return) branches.add(LinkedHashMap(knowledge))
                jump(merge)
                current = whenFalse
            }
            knowledge = LinkedHashMap(before)
            context.elseStatement()?.let { scoped(it.block()) }
            if (current.terminator !is Terminator.Return) branches.add(LinkedHashMap(knowledge))
            jump(merge)
            current = merge
            knowledge = LinkedHashMap(before.mapValues { (id, original) -> branches.map { it[id] ?: original }.reduceOrNull(TypeKnowledge::join) ?: original })
        }
        private fun loop(context: Parser.WhileStatementContext) {
            val header = newBlock()
            val body = newBlock()
            val exit = newBlock()
            jump(header)
            current = header
            val predicate = context.conditionExpression()
            terminate(presenceBranch(predicate, body.id, exit.id)
                ?: Terminator.Branch(condition(predicate), body.id, exit.id))
            current = body
            loops.addLast(header.id to exit.id)
            try { scoped(context.block()) } finally { loops.removeLast() }
            jump(header)
            current = exit
        }
        private fun loop(context: Parser.DoWhileStatementContext) {
            val body = newBlock()
            val test = newBlock()
            val exit = newBlock()
            jump(body)
            current = body
            loops.addLast(test.id to exit.id)
            try { scoped(context.block()) } finally { loops.removeLast() }
            jump(test)
            current = test
            val predicate = context.expression()
            terminate(presenceBranch(predicate, body.id, exit.id)
                ?: Terminator.Branch(condition(predicate), body.id, exit.id))
            current = exit
        }
        private fun range(node: ParserRuleContext): Parser.RangeContext? = if (node is Parser.RangeContext) node else
            node.children.orEmpty().filterIsInstance<ParserRuleContext>().singleOrNull()?.let(::range)

        private fun loop(context: Parser.ForeachStatementContext) {
            val range = range(context.expression())
            fun bound(node: Parser.Range1Context?): ValueRef {
                if (node == null) invalid("Both sides of the iterated range must exist")
                return boundValue(expression(node.`var`() ?: node.value())).also {
                    if (it.type != int && !(exploratory && it.type == any)) invalid("Range iteration requires integer bounds")
                }
            }
            val first: ValueRef
            val last: ValueRef
            if (range != null) {
                first = bound(range.num1)
                last = bound(range.num2)
            } else {
                val source = boundValue(expression(context.expression()))
                val collection = types[source.type]
                if (collection is MCFPPListType || collection is MCFPPImmutableListType) {
                    listIteration(context, source, (collection as MCFPPTypeWithGeneric).generic.single())
                    return
                }
                if (source.type != MCFPPBaseType.Range.typeId && !(exploratory && source.type == any)) {
                    unsupported(Fallback.UNSUPPORTED_TYPE, context)
                }
                val location = locations[(source as? ValueRef.Result)?.instruction] ?: unsupported(Fallback.UNBOUND_REFERENCE, context)
                fun endpoint(name: String, token: Int): ValueRef = read(location.child(PathSegment.Field(name)), any, null, token).also {
                    if (it.type != int && !exploratory) invalid("Range iteration requires proven integer endpoints on both sides")
                }
                first = endpoint("left", context.start.tokenIndex)
                last = endpoint("right", context.COLON().symbol.tokenIndex)
            }
            fun known(value: ValueRef) = ((if (value is ValueRef.Constant) value.value else
                (value as? ValueRef.Result)?.let { provenConstants[it.instruction] }) as? CompilerValue.Integral)?.value
            val start = known(first)
            val end = known(last)
            if (start != null && end != null && start > end) invalid("Left range bound must not exceed the right bound")

            val loopVariable = context.Identifier().text
            fun local(kind: String, label: String, token: Int): Symbol {
                val key = "\$for_${context.start.tokenIndex}_$kind"
                // Each synthetic declaration has a stable source token in every binding pass.
                return Symbol(declarationIds.getOrPut(-token - 1, SymbolId::fresh), "\$$label", int, mutable = true).also { symbols[key] = it }
            }
            val index = local("index", "${loopVariable}_index", context.start.tokenIndex)
            val limit = local("end", "${loopVariable}_end", context.COLON().symbol.tokenIndex)
            val item = local("value", loopVariable, context.Identifier().symbol.tokenIndex)
            top.mcfpp.model.function.StructuredBodyContexts.declaration(context)?.let { semanticLocals[it] = item }
            write(index, first)
            write(limit, last)
            val header = newBlock()
            val body = newBlock()
            val step = newBlock()
            val increment = newBlock()
            val exit = newBlock()
            jump(header)
            current = header
            terminate(Terminator.Branch(binary("<=", read(index), read(limit)), body.id, exit.id))
            current = body
            write(item, read(index))
            loops.addLast(step.id to exit.id)
            try { scoped(context.block(), mapOf(loopVariable to item)) } finally { loops.removeLast() }
            jump(step)
            current = step
            // Stop before incrementing the inclusive upper bound, including Int.MAX_VALUE.
            terminate(Terminator.Branch(binary("<", read(index), read(limit)), increment.id, exit.id))
            current = increment
            write(index, binary("+", read(index), ValueRef.Constant(int, CompilerValue.Integral(1))))
            // The step guard guarantees that the incremented index is within the range.
            jump(body)
            current = exit
        }

        private fun listIteration(context: Parser.ForeachStatementContext, source: ValueRef, element: MCFPPType) {
            if (!runtime(source) || element == MCFPPPrivateType.Wildcard || element.typeId in erased)
                unsupported(Fallback.UNSUPPORTED_TYPE, context)
            val elementType = register(element).typeId
            val name = context.Identifier().text
            val iteratorName = "\$foreach_${context.start.tokenIndex}_source"
            val iterator = Symbol(declarationIds.getOrPut(-context.start.tokenIndex - 1, SymbolId::fresh),
                iteratorName, source.type, mutable = true, forceRuntime = true).also { symbols[iteratorName] = it }
            val item = Symbol(declarationIds.getOrPut(-context.Identifier().symbol.tokenIndex - 1, SymbolId::fresh),
                name, elementType, mutable = true).also { symbols["\$foreach_${context.start.tokenIndex}_value"] = it }
            top.mcfpp.model.function.StructuredBodyContexts.declaration(context)?.let { semanticLocals[it] = item }
            // The source expression is evaluated once. Iteration consumes its own snapshot.
            write(iterator, source)
            val container = location(iterator)
            val head = container.child(PathSegment.Index(0))
            val header = newBlock()
            val body = newBlock()
            val advance = newBlock()
            val exit = newBlock()
            jump(header)
            current = header
            terminate(Terminator.PresenceBranch(head.place, elementType, body.id, exit.id))
            current = body
            write(item, read(head, elementType, null))
            loops.addLast(advance.id to exit.id)
            try { scoped(context.block(), mapOf(name to item)) } finally { loops.removeLast() }
            jump(advance)
            current = advance
            instructions += Instruction.ListMember(ListOperation.REMOVE_AT, container, source.type,
                index = ValueRef.Constant(int, CompilerValue.Integral(0)), knownIndex = 0, declaration = iterator)
            jump(header)
            current = exit
        }
        private var nextResult = 0
        private fun unsupported(reason: Fallback, site: ParserRuleContext? = null): Nothing =
            throw Unsupported(reason, site)
        private fun invalid(message: String): Nothing = throw Invalid(message)

        private fun lookup(name: String, site: Parser.VarWithSuffixContext? = null): Symbol {
            if (site != null && StructuredBindings.isBound(site)) {
                val use = top.mcfpp.model.function.StructuredBodyContexts.origin(site)?.nameUse
                if (use is top.mcfpp.library.syntax.NameUse.Local) semanticLocals[use.target]?.let { return it }
                when (val binding = StructuredBindings.name(site, function)) {
                    is StructuredNameBinding.Frame -> {
                        // Parameters are established before lowering; locals carry their D directly above.
                        function.normalParams.firstOrNull { it.identifier == binding.identifier }?.let { parameter ->
                            exportedSymbols.firstOrNull { it.name == parameter.identifier }?.let { return it }
                        }
                    }
                    is StructuredNameBinding.Value -> {
                        val value = StructuredBindings.variable(site, function) ?: unsupported(Fallback.UNBOUND_REFERENCE, site)
                        symbols.values.firstOrNull { it.id == value.symbol?.id }?.let { return it }
                    }
                    else -> Unit
                }
                unsupported(Fallback.UNBOUND_REFERENCE, site)
            }
            return visible[name] ?: referenceCaptures[name]?.let(visible::get) ?: run {
            if (name in localNames && function.scope.getType(name) == null) invalid("Symbol is outside its scope: $name")
            unsupported(Fallback.UNBOUND_REFERENCE, site)
            }
        }

        private fun declare(context: Parser.FieldDeclarationContext, type: TypeId): Symbol {
            val name = context.Identifier().text
            if (!declaredHere.add(name)) invalid("Duplicate defined variable: $name")
            localNames.add(name)
            val modifier = context.fieldModifier()?.start?.text
            val storedName = if (depth == 0) name else "\$local_${context.start.tokenIndex}_$name"
            val symbol = Symbol(declarationIds.getOrPut(context.start.tokenIndex, SymbolId::fresh), name,
                type, modifier != "const", forceRuntime = context.fieldModifier()?.EXTERNAL() != null || Project.config.debugInfo && modifier != "const")
            symbols[storedName] = symbol
            declarationSites[symbol.id] = context
            top.mcfpp.model.function.StructuredBodyContexts.declaration(context)?.let { semanticLocals[it] = symbol }
            visible[name] = symbol
            instructions += Instruction.Declare(symbol)
            if (depth == 0) exportedSymbols.add(symbol)
            return symbol
        }

        fun statement(context: Parser.StatementContext) {
            val debugSite = if (Project.config.debugInfo) PrimitiveDebugSite(context, visible.values.toList()) else null
            val debugStarts = if (debugSite != null) blocks.associate { it.id to it.instructions.size } else emptyMap()
            val debugTerminators = if (debugSite != null) blocks.associate { it.id to it.terminator } else emptyMap()
            // An error in a nested statement must not erase the loop's remaining body or backedge.
            try { lowerStatement(context) } catch (invalid: Invalid) {
                diagnostics += invalid.diagnostic
                // A later binding pass may resolve this initializer. Keep its name visible meanwhile.
                context.fieldDeclaration()?.takeIf { invalid.recoverDeclaration }?.let { declaration ->
                    val name = declaration.Identifier().text
                    if (name !in declaredHere) declare(declaration, declaration.type()?.let(::type)?.typeId ?: any)
                }
            } finally {
                if (debugSite != null) for (block in blocks) {
                    (debugStarts.getOrDefault(block.id, 0) until block.instructions.size).forEach { debugSites.putIfAbsent(block.id to it, debugSite) }
                    if (block.terminator != null && debugTerminators[block.id] !== block.terminator) debugExits.putIfAbsent(block.id, debugSite)
                }
            }
        }

        private fun lowerStatement(context: Parser.StatementContext) {
            if (current.terminator != null) current = newBlock() // Check unreachable source too.
            context.ifStatement()?.let { conditional(it); return }
            context.whileStatement()?.let { loop(it); return }
            context.doWhileStatement()?.let { loop(it); return }
            context.foreachStatement()?.let { loop(it); return }
            context.commandBlock()?.let {
                it.statement().forEach(::statement)
                return
            }
            context.orgCommand()?.let {
                val text = mutableListOf<String>()
                val arguments = mutableListOf<ValueRef>()
                val part = StringBuilder()
                for (content in it.orgCommandContent()) {
                    val interpolation = content.orgCommandExpression()
                    if (interpolation == null) {
                        part.append(content.OrgCommandText().text)
                    } else {
                        text.add(part.toString())
                        part.clear()
                        val value = closedCommandLiteral(interpolation.expression())
                            ?: boundValue(expression(interpolation.expression()))
                        if (!PrimitiveTypes.commandArgument(value.type) && !(exploratory && value.type == any) &&
                            !(value is ValueRef.Constant && PrimitiveTypes.closedCommandOperand(types[value.type])))
                            unsupported(Fallback.RAW_COMMAND_INTERPOLATION, interpolation)
                        arguments.add(value)
                    }
                }
                text.add(part.toString().trimEnd())
                text[0] = text[0].trimStart()
                if (arguments.isNotEmpty() && !text[0].startsWith("say ") &&
                    !EffectAnalysis.fixedExternalScoreArgument(text, arguments) && arguments.any { it !is ValueRef.Constant })
                    unsupported(Fallback.RAW_COMMAND_INTERPOLATION, it)
                if (loops.isNotEmpty() && rawLoopControl(text, arguments, it)) return
                val instruction = Instruction.RawCommand(text, arguments)
                instructions += instruction
                if (instruction.effect == Effect.Unknown) knowledge.replaceAll { _, _ -> TypeKnowledge.Unknown }
                return
            }
            context.returnStatement()?.let {
                returnValue(it.expression())
                return
            }
            context.controlStatement()?.let {
                val targets = loops.lastOrNull() ?: invalid("Loop control outside a loop")
                terminate(Terminator.Jump(if (it.BREAK() != null) targets.second else targets.first)); return
            }
            val declaration = context.fieldDeclaration()
            if (declaration != null) {
                val modifier = declaration.fieldModifier()?.start?.text
                if (modifier == "import") unsupported(Fallback.IMPORTED_LOCAL, declaration)
                val initializer = declaration.expression()
                if (initializer == null) {
                    if (modifier == "const") invalid("Constant '${declaration.Identifier().text}' requires a complete compile-time initializer")
                    val declared = declaration.type()?.let(::type)?.typeId ?: unsupported(Fallback.UNSUPPORTED_TYPE, declaration)
                    declare(declaration, declared)
                    return
                }
                val declared = declaration.type()?.let(::type)?.typeId
                val previous = expectedLiteral
                expectedLiteral = declared?.let { literalToken(initializer)?.let { token -> token to types.getValue(it) } }
                val value = try { expression(initializer) } finally { expectedLiteral = previous }
                if (modifier == "const" && types[value.type] is MCFPPObjectType) unsupported(Fallback.TEMPLATE_LITERAL, declaration)
                checkOrdinary(boundValue(value))
                val view = value is ValueRef.Result && value.instruction in views
                if (view && value.type !in setOf(float, MCFPPBaseType.Range.typeId) &&
                    types[value.type] !is MCFPPTypeWithGeneric && TypeRelations.arrayElementType(value.type) == null &&
                    types[value.type]?.let(::nominalShape) == null
                ) unsupported(Fallback.UNSUPPORTED_CAST, declaration)
                val type = declared ?: value.type
                if (type !in types) invalid("A void expression cannot initialize a value")
                val assigned = promote(boundValue(value), type)
                if (modifier == "const" && types[type] is MCFPPReferenceType && runtime(assigned))
                    unsupported(Fallback.UNSUPPORTED_CONSTRUCT, declaration)
                if (!assignable(assigned, type)) invalid("Cannot assign ${assigned.type} to $type")
                val symbol = declare(declaration, type)
                write(symbol, assigned)
                return
            }
            val assignment = context.statementExpression()
            if (assignment != null) {
                val target = assignment.varWithSelector()
                if (target == null) { expression(assignment.expression()); return }
                if (writeOptionalField(target, assignment)) return
                if (receiver != null) {
                    val selected = receiverSelection(target)
                    if (selected != null) {
                        if (target.selector().any { it.SAFE_DOT() != null || it.EXCL().isNotEmpty() })
                            unsupported(Fallback.MEMBER_ACCESS, selected)
                        val name = selected.Identifier().text
                        val type = types.getValue(receiver.declaredType) as MCFPPDataTemplateType
                        val field = storedTemplateField(type, name, selected, writing = true)
                        val destination = location(receiver).child(PathSegment.Field(name))
                        val fieldType = register(field.type).typeId
                        if (selected.identifierSuffix().isEmpty()) {
                            val value = assignmentValue(assignment, destination, fieldType, name)
                            instructions += Instruction.Write(destination.place, value, location = destination,
                                declaration = receiver, rebindsDeclaration = false)
                        } else {
                            val base = read(destination, fieldType, selected)
                            writeIndexed(assignment, selected, receiver, base)
                        }
                        return
                    }
                }
                if (writeStaticField(target, assignment)) return
                val suffix = target.jvmAccessExpression().propertyOperator().primary().`var`()?.varWithSuffix()
                    ?: unsupported(Fallback.MEMBER_ACCESS, target)
                if (target.selector().isNotEmpty()) unsupported(Fallback.MEMBER_ACCESS, target)
                val backing = backingField(suffix)
                if (backing != null) {
                    if (backing.isConst || suffix.identifierSuffix().isNotEmpty()) unsupported(Fallback.MEMBER_ACCESS, suffix)
                    val destination = backingLocation()
                    val value = assignmentValue(assignment, destination, register(backing.type).typeId, "field")
                    instructions += Instruction.Write(destination.place, value, location = destination,
                        declaration = requireNotNull(receiver), rebindsDeclaration = false)
                    return
                }
                val symbol = lookup(suffix.Identifier().text, suffix)
                if (suffix.identifierSuffix().isEmpty())
                    write(symbol, assignmentValue(assignment, location(symbol), symbol.declaredType, symbol.name))
                else writeIndexed(assignment, suffix, symbol)
                return
            }
            if (context.SEMICOLON() == null) unsupported(Fallback.UNSUPPORTED_CONSTRUCT, context)
        }

        private fun rawLoopControl(text: List<String>, arguments: List<ValueRef>, site: Parser.OrgCommandContext): Boolean {
            val tokens = top.mcfpp.optimization.MinecraftLowering.tokens(text.joinToString(""))
            if (!top.mcfpp.optimization.LoopReturns.hasReturn(tokens)) return false
            if (arguments.isNotEmpty() ||
                top.mcfpp.command.TargetCapabilities.forVersion(Project.config.version)?.functionReturnRun != true)
                unsupported(Fallback.UNSUPPORTED_CONSTRUCT, site)
            val (advance, exit) = loops.last()
            val destination = when (tokens.lastOrNull()) {
                "0" -> exit
                "1" -> advance
                else -> unsupported(Fallback.UNSUPPORTED_CONSTRUCT, site)
            }
            if (tokens.size == 2 && tokens[0] == "return") {
                terminate(Terminator.Jump(destination))
                return true
            }
            if (tokens.size != 10 || tokens[0] != "execute" || tokens[1] !in setOf("if", "unless") ||
                tokens[2] != "score" || tokens[5] != "matches" || tokens[7] != "run" || tokens[8] != "return" ||
                !Terminator.ScoreBranch.validRange(tokens[6])) unsupported(Fallback.UNSUPPORTED_CONSTRUCT, site)
            val next = newBlock()
            terminate(Terminator.ScoreBranch(StorageLayout.Scoreboard(tokens[3], tokens[4]), tokens[6],
                tokens[1] == "unless", destination, next.id))
            current = next
            return true
        }

        private fun writeIndexed(assignment: Parser.StatementExpressionContext, suffix: Parser.VarWithSuffixContext,
                                 declaration: Symbol, base: ValueRef? = null) {
            val target = indexed(suffix, writing = true, readFinal = assignment.assignmentOperator().text != "=",
                initialValue = base) as ValueRef.Result
            val location = locations.getValue(target.instruction)
            val value = assignmentValue(assignment, location, sourceTypes.getValue(target.instruction), suffix.Identifier().text)
            val map = mapDestinations[target.instruction]
            if (map != null)
                instructions += Instruction.MapMember(MapOperation.PUT, map.receiver, map.type, map.key, value, declaration = declaration)
            else instructions += Instruction.Write(location.place, value, parentTypes[target.instruction], location,
                declaration = declaration, rebindsDeclaration = false)
        }

        private fun assignmentValue(
            assignment: Parser.StatementExpressionContext, destination: Location, type: TypeId, name: String,
        ): ValueRef {
            val operation = assignment.assignmentOperator().text
            val source = assignment.expression()
            val value = promote(if (operation == "=") boundValue(expression(source))
                else binary(operation.dropLast(1), read(destination, type, assignment.varWithSelector()), expression(source)), type)
            checkOrdinary(value)
            if (!assignable(value, type))
                invalid("Assignment type mismatch for $name")
            return value
        }

        private fun assignable(value: ValueRef, target: TypeId): Boolean {
            if (value.type == target || target in erased || exploratory && value.type == any) return true
            val expected = types[target] ?: return false
            val actual = types[value.type] ?: return false
            return (expected is MCFPPObjectType || nominalShape(expected) != null) && TypeRelations.isSubtype(actual, expected)
        }

        fun runtime(value: ValueRef): Boolean = when (value) {
            is ValueRef.Result -> value.instruction in runtimeResults
            is ValueRef.Read -> value.place.root in runtimeSymbols
            else -> false
        }
        private fun write(symbol: Symbol, value: ValueRef) {
            if (callbackSlots[symbol.name] === symbol) unsupported(Fallback.LAMBDA_CALL)
            val location = location(symbol)
            knowledge[symbol.id] = if (value.type in erased) TypeKnowledge.Unknown else TypeKnowledge.Exact(value.type)
            if (symbol.forceRuntime || runtime(value)) runtimeSymbols.add(symbol.id) else runtimeSymbols.remove(symbol.id)
            instructions += Instruction.Write(location.place, value, location = location, declaration = symbol)
        }
        private fun read(symbol: Symbol, site: ParserRuleContext? = null): ValueRef {
            if (callbackSlots[symbol.name] === symbol) unsupported(Fallback.LAMBDA_CALL, site)
            return read(location(symbol), symbol.declaredType, site).also { value ->
                val result = (value as ValueRef.Result).instruction
                accessDeclarations[result] = symbol
                accessRebindings.add(result)
            }
        }
        private fun read(location: Location, declared: TypeId, site: ParserRuleContext?, token: Int? = site?.start?.tokenIndex,
                         requiresPresence: Boolean = false): ValueRef {
            val place = location.place
            val result = nextResult++
            if (place.root in runtimeSymbols || location.indices.isNotEmpty() || location.keys.values.any { it is ValueRef.Result }) runtimeResults.add(result)
            val actual = token?.let(valueTypes::get) ?: if (place.path.isEmpty()) knowledge[place.root] else null
            val type = if (declared == any && !exploratory) (actual as? TypeKnowledge.Exact)?.type ?: any else declared
            register(type)
            if (token != null) valueSites[token] = current.id to result
            origins[result] = place
            locations[result] = location
            sourceTypes[result] = declared
            token?.let(valueConstants::get)?.let { provenConstants[result] = it }
            instructions += Instruction.Read(result, place, type, location, requiresPresence)
            return ValueRef.Result(type, result)
        }

        private fun readonlyConstant(site: Parser.VarWithSuffixContext): ValueRef.Constant? {
            val readonly = function.boundReadonlyNames
            if (readonly.isEmpty()) return null
            val name = if (StructuredBindings.isBound(site)) {
                val use = top.mcfpp.model.function.StructuredBodyContexts.origin(site)?.nameUse
                if (use is top.mcfpp.library.syntax.NameUse.Local && use.target in semanticLocals) return null
                (StructuredBindings.name(site, function) as? StructuredNameBinding.Frame)?.identifier ?: return null
            } else site.Identifier().text.takeUnless { it in visible } ?: return null
            if (name !in readonly) return null
            val variable = function.scope.vars[name] ?: return null
            val type = variable.type
            if (!PrimitiveTypes.commandArgument(type.typeId)) return null
            var value = StorageAccess.snapshot(variable) ?: return null
            while (value is CompilerValue.Typed) value = value.payload
            return ValueRef.Constant(register(type).typeId, value)
        }

        private fun runtimeCapture(name: String, site: Parser.VarWithSuffixContext): ValueRef? {
            val scope = captureScope ?: return null
            val capture = runtimeCaptures[name] ?: scope.runtimeScalarCapture(name) ?: return null
            val environment = scope.environmentParameterName()?.let(symbols::getValue) ?: newCaptureEnvironment
                ?: Symbol(declarationIds.getOrPut(Int.MIN_VALUE + 1, SymbolId::fresh), "mcfpp-captures",
                    MCFPPNBTType.NBT.typeId, mutable = true, readonly = true).also {
                    newCaptureEnvironment = it
                    symbols[it.name] = it
                    runtimeSymbols.add(it.id)
                    initializeParameter(place(it), MCFPPNBTType.NBT)
                }
            runtimeCaptures.putIfAbsent(name, capture)
            val location = location(environment).child(PathSegment.Field(capture.field))
            val type = register(capture.source.type).typeId
            initialFacts.refine(location.place, ValueFacts(TypeKnowledge.Exact(type), ValueKnowledge.Unknown))
            return read(location, type, site)
        }

        private fun indexed(node: Parser.VarWithSuffixContext, writing: Boolean = false, readFinal: Boolean = true, initialValue: ValueRef? = null): ValueRef {
            val name = node.Identifier().text
            if (initialValue == null && !writing && node.identifierSuffix().isEmpty())
                readonlyConstant(node)?.let { return it }
            if (initialValue == null && !writing && node.identifierSuffix().isEmpty() && name !in visible &&
                !StructuredBindings.isBound(node)) {
                val capture = captureScope?.closedScalar(name)
                if (capture != null) {
                    register(capture.type)
                    readsClosedCapture = true
                    return capture
                }
                runtimeCapture(name, node)?.let { return it }
            }
            val backing = if (initialValue == null) backingField(node) else null
            var value = initialValue ?: backing?.let { read(backingLocation(), register(it.type).typeId, node) }
                ?: read(lookup(name, node), node)
            val declaration = (value as? ValueRef.Result)?.let { accessDeclarations[it.instruction] }
            for ((index, suffix) in node.identifierSuffix().withIndex()) {
                val key = boundValue(expression(suffix.expression() ?: unsupported(Fallback.INDEX_ACCESS, suffix)))
                val container = if (value.type == any) {
                    if (!exploratory) invalid("Actual type of any is unknown; use 'as' before indexed access")
                    register(if (key.type == MCFPPBaseType.String.typeId) MCFPPDictType(MCFPPBaseType.Any) else MCFPPListType(MCFPPBaseType.Any))
                } else types[value.type] ?: unsupported(Fallback.INDEX_ACCESS, suffix)
                if (writing && index == node.identifierSuffix().lastIndex && container is MCFPPImmutableListType)
                    invalid("ImmutableList elements cannot be assigned")
                val arrayElement = TypeRelations.arrayElementType(container.typeId)
                val element = arrayElement ?: (container as? MCFPPTypeWithGeneric)?.generic?.single()
                    ?: unsupported(Fallback.INDEX_ACCESS, suffix)
                val constant = when (key) {
                    is ValueRef.Constant -> key.value
                    is ValueRef.Result -> provenConstants[key.instruction]
                    else -> null
                }
                if (container is MCFPPMapType) {
                    if (key.type != MCFPPBaseType.String.typeId && !(exploratory && key.type == any)) invalid("Map index must be string")
                    val source = locations[(value as? ValueRef.Result)?.instruction] ?: unsupported(Fallback.INDEX_ACCESS, suffix)
                    val captured = MapFacts.text(constant)?.let { ValueRef.Constant(MCFPPBaseType.String.typeId, CompilerValue.Text(it)) } ?: run {
                        val result = nextResult++
                        instructions += Instruction.CaptureKey(result, key)
                        ValueRef.Result(MCFPPBaseType.String.typeId, result)
                    }
                    val destination = source.child(PathSegment.Field("entries")).child(PathSegment.UnknownIndex, key = captured).child(PathSegment.Field("value"))
                    value = if (!readFinal && index == node.identifierSuffix().lastIndex) {
                        val result = nextResult++
                        origins[result] = destination.place
                        locations[result] = destination
                        sourceTypes[result] = element.typeId
                        ValueRef.Result(element.typeId, result)
                    } else read(destination, element.typeId, suffix)
                    val result = (value as ValueRef.Result).instruction
                    parentTypes[result] = container.typeId
                    declaration?.let { accessDeclarations[result] = it }
                    mapDestinations[result] = MapDestination(source, key, container.typeId)
                    continue
                }
                val knownSize = valueLengths[if (index == 0) node.start.tokenIndex else node.identifierSuffix()[index - 1].start.tokenIndex]
                val segment = when {
                    container is MCFPPListType || container is MCFPPImmutableListType || arrayElement != null -> {
                        if (key.type != int && !(exploratory && key.type == any)) invalid("Sequence index must be int")
                        val number = (constant as? CompilerValue.Integral)?.value?.toInt()
                        if (number == null) PathSegment.UnknownIndex
                        else {
                            val normalized = if (number < 0) knownSize?.plus(number) else number
                            if (normalized == null) {
                                // Old targets retain their literal negative-index backend until captured offsets
                                // can be lowered without macros. Unknown runtime indices remain a diagnostic.
                                if (!exploratory && !top.mcfpp.command.TargetCapabilities.forVersion(Project.config.version)!!.functionMacros) {
                                    unsupported(Fallback.INDEX_ACCESS, suffix)
                                }
                                PathSegment.UnknownIndex
                            }
                            else {
                                if (knownSize != null && normalized !in 0 until knownSize) invalid("Sequence index $number is outside length $knownSize")
                                PathSegment.Index(normalized)
                            }
                        }
                    }
                    container is MCFPPDictType -> {
                        if (key.type != MCFPPBaseType.String.typeId && !(exploratory && key.type == any)) invalid("Dictionary key must be string")
                        val text = (constant as? CompilerValue.Text)?.value
                        if (text == null) {
                            if (!exploratory) unsupported(Fallback.INDEX_ACCESS, suffix)
                            PathSegment.UnknownIndex
                        } else PathSegment.Field(text)
                    }
                    else -> unsupported(Fallback.INDEX_ACCESS, suffix)
                }
                val source = locations[(value as? ValueRef.Result)?.instruction] ?: unsupported(Fallback.INDEX_ACCESS, suffix)
                val captured = if (segment == PathSegment.UnknownIndex && container !is MCFPPDictType) {
                    val result = nextResult++
                    instructions += Instruction.CaptureIndex(result, key, source)
                    result
                } else null
                val destination = source.child(segment, captured)
                value = if (!readFinal && index == node.identifierSuffix().lastIndex) {
                    val result = nextResult++
                    origins[result] = destination.place
                    locations[result] = destination
                    sourceTypes[result] = element.typeId
                    ValueRef.Result(element.typeId, result)
                } else read(destination, element.typeId, suffix)
                parentTypes[(value as ValueRef.Result).instruction] = container.typeId
                declaration?.let { accessDeclarations[(value as ValueRef.Result).instruction] = it }
            }
            return value
        }
        private fun construct(node: ParserRuleContext, parts: Map<PathSegment, ValueRef>, sequence: Boolean, valueType: MCFPPType? = null): ValueRef {
            val alternatives = parts.values.map { types[it.type] ?: invalid("A void expression cannot initialize a collection element") }.distinctBy { it.typeId }
            val element = when (alternatives.size) {
                0 -> if (sequence) MCFPPPrivateType.Wildcard else MCFPPBaseType.Any
                1 -> alternatives.single()
                else -> register(MCFPPUnionType(*alternatives.toTypedArray()))
            }
            val expected = expectedLiteral?.takeIf { it.first == node.start.tokenIndex }?.second
            val contextual = expected?.takeIf {
                if (sequence) it is MCFPPListType || it is MCFPPImmutableListType else it is MCFPPDictType
            }
            if (expected != null && expected != valueType && contextual == null &&
                (TemplateLiteralSupport.containsTemplateLiteralTarget(expected) || expected is MCFPPUnionType)
            ) unsupported(Fallback.TEMPLATE_LITERAL, node)
            if (contextual != null) {
                val target = (contextual as MCFPPTypeWithGeneric).generic.single()
                for (part in parts.values) if (!(exploratory && part.type == any) &&
                    TypeRelations.resolveImplicitConversion(types.getValue(part.type), target) == null)
                    invalid("Literal element cannot be assigned to ${target.typeName}")
            }
            val type = register(valueType ?: contextual ?: if (sequence) MCFPPListType(element) else MCFPPDictType(element)).typeId
            val token = if (node is Parser.RangeContext) node.RANGE().symbol.tokenIndex else node.start.tokenIndex
            val name = "\$collection_$token"
            val symbol = Symbol(declarationIds.getOrPut(-token - 1, SymbolId::fresh), name, type, mutable = true)
            symbols[name] = symbol
            val result = nextResult++
            if (parts.values.any(::runtime)) runtimeResults.add(result)
            val place = Place(symbol.id)
            origins[result] = place
            locations[result] = Location(place)
            sourceTypes[result] = type
            val assignedParts = if (contextual == null) parts.toMap() else
                parts.mapValues { promote(it.value, (contextual as MCFPPTypeWithGeneric).generic.single().typeId) }
            instructions += Instruction.Construct(result, place, type, assignedParts, sequence)
            return ValueRef.Result(type, result)
        }
        private fun objectLiteral(node: ParserRuleContext, entries: List<Pair<String, ParserRuleContext>>): ValueRef {
            val expected = expectedLiteral?.takeIf { it.first == node.start.tokenIndex }?.second
            val dictionary = expected as? MCFPPDictType
            val nominal = (expected as? MCFPPDataTemplateType)?.takeIf { type ->
                !type.template.isAbstract && type.template.annotations.none { it is NoInstance }
            }?.let(::nominalShape)
            if (expected != null && nominal == null && dictionary == null && TemplateLiteralSupport.containsTemplateLiteralTarget(expected))
                unsupported(Fallback.TEMPLATE_LITERAL, node)
            val contracts = (nominal ?: expected?.let(TypeCompositions::objectShape))?.fieldsByName.orEmpty()
            val parts = entries.associate { (name, child) ->
                val previous = expectedLiteral
                val target = dictionary?.generic?.single() ?: contracts[name]?.type
                expectedLiteral = target?.let { literalToken(child)?.let { token -> token to it } }
                val field = try {
                    when {
                        node is Parser.InlineLambdaContext && TemplateLiteralSupport.hasInactiveObjectParameter(node, name) -> read(lookup(name), child)
                        child is Parser.NbtKeyValuePairContext -> child.expression()?.let(::expression) ?: read(lookup(name), child)
                        else -> expression(child)
                    }
                } finally { expectedLiteral = previous }
                val supplied = boundValue(field)
                val assigned = if (dictionary == null && target != null &&
                    types[supplied.type]?.let { TypeRelations.resolveImplicitConversion(it, target) } != null)
                    promote(supplied, target.typeId) else supplied
                PathSegment.Field(name) as PathSegment to assigned
            }
            val descriptor = when {
                nominal != null -> {
                    val missing = nominal.fields.filter { !it.optional && PathSegment.Field(it.name) !in parts }
                    if (missing.isNotEmpty())
                        invalid("Missing required fields ${missing.joinToString { it.name }} for '${expected.typeName}'")
                    for ((name, contract) in contracts) {
                        val part = parts[PathSegment.Field(name)] ?: continue
                        val actual = types[part.type] ?: invalid("A void expression cannot initialize an object field")
                        if (!(exploratory && part.type == any) && TypeRelations.resolveImplicitConversion(actual, contract.type) == null)
                            invalid("Field '$name' expects '${contract.type.typeName}', found '${actual.typeName}'")
                    }
                    expected
                }
                dictionary != null -> null
                expected == MCFPPNBTType.NBT -> MCFPPNBTType.NBT
                else -> MCFPPObjectType(parts.map { (path, value) ->
                    val name = (path as PathSegment.Field).name
                    val supplied = types[value.type] ?: invalid("A void expression cannot initialize an object field")
                    val target = contracts[name]?.type
                    val fieldType = if (target != null && !TypeRelations.isSubtype(supplied, target) &&
                        TypeRelations.resolveImplicitConversion(supplied, target) != null) target else supplied
                    ObjectFieldContract(name, fieldType)
                })
            }
            return construct(node, parts, false, descriptor)
        }
        private fun mapRepresentation(type: MCFPPMapType): MCFPPObjectType = MCFPPObjectType(listOf(
            ObjectFieldContract("entries", MCFPPListType(MCFPPObjectType(listOf(
                ObjectFieldContract("key", MCFPPBaseType.String), ObjectFieldContract("value", type.generic.single())
            ))))
        ))
        private fun array(node: Parser.NbtValueContext, type: MCFPPType, elements: List<Long>): ValueRef {
            val elementType = TypeRelations.arrayElementType(type.typeId)!!.typeId
            val parts = elements.mapIndexed { index, value ->
                PathSegment.Index(index) as PathSegment to ValueRef.Constant(elementType, CompilerValue.Integral(value))
            }.toMap()
            return construct(node, parts, sequence = true, valueType = type)
        }
        private fun rangeValue(node: Parser.RangeContext): ValueRef {
            val parts = linkedMapOf<PathSegment, ValueRef>()
            for ((name, endpoint) in listOf("left" to node.num1, "right" to node.num2)) {
                if (endpoint == null) continue
                val value = boundValue(expression(endpoint.`var`() ?: endpoint.value()))
                if (value.type !in setOf(int, float) && !(exploratory && value.type == any)) unsupported(Fallback.UNSUPPORTED_TYPE, node)
                parts[PathSegment.Field(name)] = value
            }
            val numbers = parts.values.map { value ->
                when (val number = (value as? ValueRef.Constant)?.value ?: (value as? ValueRef.Result)?.let { provenConstants[it.instruction] }) {
                    is CompilerValue.Integral -> number.value.toDouble()
                    is CompilerValue.FloatBits -> if (FloatProviders.enabled) Float.fromBits(number.bits).toDouble() else null
                    else -> null
                }
            }
            if (numbers.size == 2 && numbers.all { it != null } && numbers[0]!! > numbers[1]!!)
                invalid("Left range bound must not exceed the right bound")
            return construct(node, parts, sequence = false, valueType = MCFPPBaseType.Range)
        }
        private fun boundValue(value: ValueRef): ValueRef = if (value is ValueRef.Result)
            provenResults[value.instruction]?.let { value.copy(type = it) } ?: value else value

        private fun checkOrdinary(value: ValueRef) {
            val constant = when (value) {
                is ValueRef.Constant -> value.value
                is ValueRef.Result -> provenConstants[value.instruction]
                else -> null
            }
            val type = types[value.type] ?: return
            TypeUsage.ordinaryDiagnostic(type, constant)?.let { throw Invalid(it, recoverDeclaration = false) }
        }

        private fun promote(value: ValueRef, target: TypeId): ValueRef {
            if (value.type != int || target != float) return value
            register(MCFPPBaseType.Float)
            val result = nextResult++
            if (runtime(value)) runtimeResults.add(result)
            instructions += Instruction.Promote(result, value, float)
            return ValueRef.Result(float, result)
        }
        private fun binary(operation: String, sourceLeft: ValueRef, sourceRight: ValueRef): ValueRef {
            var left = boundValue(sourceLeft)
            var right = boundValue(sourceRight)
            val text = MCFPPBaseType.JsonText
            if (operation == "+" && left.type == text.typeId) {
                val rightType = types[right.type] ?: unsupported(Fallback.UNSUPPORTED_OPERATOR)
                val operator = text.instanceData.getOperator(operation, rightType) as? NativeFunction
                    ?: unsupported(Fallback.UNSUPPORTED_OPERATOR)
                if (operator.javaMethod.declaringClass != top.mcfpp.mni.JsonTextData::class.java ||
                    callSignatureFallback(operator, acceptsReceiver = true) != null)
                    unsupported(Fallback.UNSUPPORTED_OPERATOR)
                val result = nextResult++
                runtimeResults.add(result)
                calls[operator.declarationId] = operator
                instructions += Instruction.Call(result, operator.declarationId, listOf(right), Effect.ReadsRuntime,
                    text.typeId, receiver = left)
                return ValueRef.Result(text.typeId, result)
            }
            fun hasMemberOperator(value: ValueRef): Boolean = types[value.type] is MCFPPDataTemplateType || types[value.type] is MCFPPEnumType
            if (hasMemberOperator(left) || hasMemberOperator(right))
                unsupported(Fallback.UNSUPPORTED_OPERATOR)
            if (left.type == MCFPPBaseType.String.typeId || right.type == MCFPPBaseType.String.typeId) unsupported(Fallback.UNSUPPORTED_OPERATOR)
            if (operation !in setOf("+", "-", "*", "/", "%", "==", "!=", "<", ">", "<=", ">=", "&&", "||")) unsupported(Fallback.UNSUPPORTED_OPERATOR)
            if (operation in setOf("/", "%") && left.type != float && right.type != float) {
                // Zero and unknown divisors can fail at runtime. Keep their existing lowering.
                val divisor = (right as? ValueRef.Constant)?.value as? CompilerValue.Integral
                if (left.type != int || right.type != int || divisor == null || divisor.value == 0L) unsupported(Fallback.UNSUPPORTED_OPERATOR)
            }
            val type = if (left.type == any || right.type == any) {
                if (!exploratory) invalid("Actual type of any is unknown; use 'as' before a concrete operation")
                any
            } else top.mcfpp.type.TypeRelations.resolveOperator(operation, left.type, right.type)
                ?: invalid("Unsupported operation '$operation' between ${left.type} and ${right.type}")
            if (left.type == float || right.type == float) {
                left = promote(left, float)
                right = promote(right, float)
            }
            val result = nextResult++
            if (runtime(left) || runtime(right)) runtimeResults.add(result)
            instructions += Instruction.Binary(result, operation, left, right, type)
            return ValueRef.Result(type, result)
        }
        private fun fold(nodes: List<ParserRuleContext>, operations: List<Token>): ValueRef {
            var value = expression(nodes.first())
            operations.forEachIndexed { index, operation -> value = binary(operation.text, value, expression(nodes[index + 1])) }
            return value
        }

        private fun writableReceiver(receiver: ValueRef): Place? {
            val result = (receiver as? ValueRef.Result)?.instruction ?: return null
            val source = locations[result] ?: return null
            val declaration = accessDeclarations[result] ?: return null
            val place = source.place
            return place.takeIf {
                it.path.isEmpty() && source == Location(it) && declaration.id == it.root &&
                    declaration.mutable && declaration.declaredType == receiver.type
            }
        }

        private fun teleportOperand(argument: Parser.ExpressionContext, index: Int): ValueRef.Constant? {
            val syntax = singleExpression<Parser.ValueContext>(argument) ?: return null
            val expectedLiteral = if (index == 0) syntax.TargetSelector() != null else syntax.coordinate() != null
            if (!expectedLiteral) return null
            return commandLiteral(syntax)
        }

        private fun closedCommandLiteral(argument: Parser.ExpressionContext): ValueRef.Constant? {
            val syntax = singleExpression<Parser.ValueContext>(argument) ?: return null
            if (syntax.TargetSelector() == null && syntax.coordinate() == null) return null
            return commandLiteral(syntax)
        }

        private fun commandLiteral(syntax: Parser.ValueContext): ValueRef.Constant? {
            val bound = DeclarationBinding(function, emptyMap()).value(syntax)
            val constant = bound.constant as? CompilerValue.Typed ?: return null
            types[bound.type.typeId] = bound.type
            return ValueRef.Constant(constant.type, constant.payload)
        }

        private fun call(context: Parser.FunctionCallContext, explicitFactory: DataTemplate? = null, receiver: ValueRef? = null,
                         staticOwner: DataTemplate? = null): ValueRef {
            // This compiler is exploratory: it may not complete declarations, run a macro host or
            // publish a transaction. Recognize the macro from pure metadata and fall back to the
            // legacy body compiler before any argument expression is visited.
            val receiverType = receiver?.let { types.getValue(it.type) }
            val receiverMembers = when (receiverType) {
                is MCFPPDataTemplateType -> receiverType.template.scope
                is MCFPPEntityType -> receiverType.instanceData.scope
                is MCFPPReferenceType, MCFPPBaseType.JsonText -> receiverType.instanceData.scope
                else -> null
            }
            val name = context.namespaceID().text.splitNamespaceID()
            if (receiverType == null && explicitFactory == null && staticOwner == null && name.first == null &&
                name.second in referenceCaptures && name.second !in visible) unsupported(Fallback.LAMBDA_CALL, context)
            val callbackName = if (receiverType == null && staticOwner == null && explicitFactory == null &&
                name.first == null && callbacks.isNotEmpty()) {
                when (val binding = StructuredBindings.name(context.namespaceID(), function)) {
                    is StructuredNameBinding.Frame -> binding.identifier.takeIf { binding.declaration !in semanticLocals }
                    null -> name.second
                    else -> null
                }
            } else null
            val callback = callbackName?.takeIf { visible[it] == null || visible[it] === callbackSlots[it] }?.let(callbacks::get)
            val boundCandidates = when {
                callback != null -> listOf(callback.target)
                staticOwner != null -> StructuredBindings.staticMemberFunctions(context.namespaceID(), staticOwner, function)
                receiverType == null -> StructuredBindings.functions(context.namespaceID(), function)
                else -> StructuredBindings.memberFunctions(context.namespaceID(), receiverType, function)
            }
            if (explicitFactory == null && receiverType == null && staticOwner == null && boundCandidates == null &&
                MacroCallPipeline.isPotentialMacro(context, function))
                unsupported(Fallback.MACRO_CALL, context)
            val readonlyArgs = context.arguments().readOnlyArgs()?.let { syntax ->
                if (callback != null) unsupported(Fallback.LAMBDA_CALL, syntax)
                if (initializerFields != null || receiver != null || explicitFactory != null || staticOwner != null)
                    unsupported(Fallback.GENERIC_CALL, syntax)
                syntax.expressionList()?.expression().orEmpty().map(::readonlyArgument)
                    .takeIf { it.isNotEmpty() } ?: unsupported(Fallback.GENERIC_CALL, syntax)
            }
            val file = function.scope.parent.filterIsInstance<FileScope>().firstOrNull() ?: initializerFields?.file
            val functions = boundCandidates ?: staticOwner?.scope?.getFunctionCandidates(name.second, function)?.filter(::staticRoutine)
                ?: receiverMembers?.getFunctionCandidates(name.second)
                ?: GlobalScope.getFunctionCandidates(name.first, name.second, file)
            val factoryOwner = if (receiverType != null || staticOwner != null) null else explicitFactory ?: (StructuredBindings.name(context.namespaceID(), function) as? StructuredNameBinding.Type)
                ?.type?.let { it as? MCFPPDataTemplateType }?.template
                ?: if (boundCandidates == null && functions.isEmpty()) GlobalScope.getTemplate(name.first, name.second) else null
            val factoryCandidates = factoryOwner?.takeIf { template ->
                !template.isAbstract && template.annotations.none { it is NoInstance } &&
                    nominalShape(template.getType()) != null
            }?.scope?.functions?.get("new")?.filterIsInstance<TemplateFactory>()?.takeIf { it.isNotEmpty() }
            if (explicitFactory != null && factoryCandidates == null) unsupported(Fallback.UNSUPPORTED_CALL, context)
            if ((factoryCandidates != null || receiverType != null || staticOwner != null) &&
                context.arguments().normalArgs().callArgumentList() != null)
                unsupported(Fallback.CONTEXT_PARAMETER, context)
            val candidateFunctions = factoryCandidates ?: functions
            val rawArgs = context.arguments().normalArgs().expressionList()?.expression().orEmpty()
            val normalCount = rawArgs.size + if (callback?.hasEnvironment == true) 1 else 0
            if (callback != null && (normalCount != callback.target.normalParams.size ||
                    context.arguments().normalArgs().callArgumentList() != null)) unsupported(Fallback.LAMBDA_CALL, context)
            val environment = if (callback?.hasEnvironment == true) {
                val slot = callbackSlots.getValue(requireNotNull(callbackName))
                read(location(slot).child(PathSegment.Field("environment")), MCFPPNBTType.NBT.typeId, null)
            } else null
            if (rawArgs.any { literalToken(it) != null } && candidateFunctions.any { candidate ->
                    candidate.normalParams.any { TemplateLiteralSupport.containsTemplateLiteralTarget(it.type) || it.type is MCFPPUnionType }
                }) unsupported(Fallback.UNSUPPORTED_CALL, context)
            val hasTeleportCandidate = rawArgs.size == 2 && candidateFunctions.any(::literalTeleport)
            val args = rawArgs.mapIndexed { index, argument ->
                if (hasTeleportCandidate)
                    teleportOperand(argument, index)?.let { return@mapIndexed it }
                val targets = candidateFunctions.filter { candidate ->
                    normalCount <= candidate.normalParams.size && candidate.normalParams.drop(normalCount).all { it.hasDefault }
                }.mapNotNull { it.normalParams.getOrNull(index)?.type }.distinctBy { it.typeId }
                val previous = expectedLiteral
                expectedLiteral = targets.singleOrNull()?.let { expected -> literalToken(argument)?.let { it to expected } }
                try { boundValue(expression(argument)) } finally { expectedLiteral = previous }
            }.toMutableList()
            if (environment != null) args.add(environment)
            fun argumentType(value: ValueRef): MCFPPType {
                val actual = if (exploratory && value.type == any) (value as? ValueRef.Result)?.let { origins[it.instruction] }
                    ?.let { (knowledge[it.root] as? TypeKnowledge.Exact)?.type } else null
                return types[actual ?: value.type] ?: unsupported(Fallback.UNSUPPORTED_TYPE, context)
            }
            var provisional = false
            var provisionalType: TypeId? = null
            val selected = when {
                readonlyArgs != null -> ParameterMatcher.selectDeclaredTypes(candidateFunctions,
                    name.second.takeIf { boundCandidates == null }, readonlyArgs, args.map(::argumentType))
                receiverType != null -> ParameterMatcher.selectDeclaredTypes(candidateFunctions,
                    name.second.takeIf { boundCandidates == null }, emptyList(),
                    args.map(::argumentType), receiver = receiverType)
                factoryCandidates != null -> ParameterMatcher.selectTypes(candidateFunctions,
                    candidateFunctions.firstOrNull()?.identifier ?: name.second, args.map(::argumentType))
                staticOwner != null -> ParameterMatcher.selectDeclaredTypes(candidateFunctions,
                    name.second.takeIf { boundCandidates == null }, emptyList(), args.map(::argumentType))
                boundCandidates != null -> ParameterMatcher.selectDeclaredTypes(candidateFunctions, null, emptyList(), args.map(::argumentType))
                else -> GlobalScope.getFunctionByTypes(name.first, name.second, args.map(::argumentType), file)
            }
            val target = when (selected) {
                is ParameterMatcher.TypeSelection.Selected -> when (val declaration = selected.function) {
                    is GenericFunction -> if (readonlyArgs == null) declaration else
                        preparedBodies.bind(declaration, readonlyArgs) ?: unsupported(Fallback.GENERIC_CALL, context)
                    is NativeFunction -> declaration
                    else -> declaration.also { if (readonlyArgs != null) unsupported(Fallback.GENERIC_CALL, context) }
                }
                is ParameterMatcher.TypeSelection.Ambiguous -> invalid(ParameterMatcher.ambiguity(name.second, selected.functions))
                ParameterMatcher.TypeSelection.Missing -> {
                    if (readonlyArgs != null) unsupported(Fallback.GENERIC_CALL, context)
                    if (!args.any { it.type == any }) unsupported(Fallback.UNSUPPORTED_CALL, context)
                    if (!exploratory) invalid("Actual type of any is unknown; use 'as' before binding '${name.second}'")
                    // A draft records possibilities; only the fixed-point binding may select a concrete overload.
                    val candidates = candidateFunctions.filter {
                        (callSignatureFallback(it, receiver != null) == null || conversion(it)) && args.size <= it.normalParams.size &&
                            it.normalParams.drop(args.size).all { parameter -> parameter.hasDefault }
                    }.distinctBy { it.declarationId }
                    if (candidates.isEmpty()) unsupported(Fallback.UNSUPPORTED_CALL, context)
                    candidates.filterNot(::conversion).forEach { calls[it.declarationId] = it }
                    provisional = true
                    provisionalType = candidates.map { it.returnType.typeId }.distinct().singleOrNull() ?: any
                    candidates.first()
                }
            }
            if (target is TemplateFactory && function.accessTo(target.template) < target.accessModifier)
                invalid("Cannot access factory '${target.template.identifier}.new'")
            if (staticOwner != null) {
                val owner = target.owner as? DataTemplate ?: unsupported(Fallback.MEMBER_ACCESS, context)
                if (function.accessTo(owner) < target.accessModifier) invalid("Cannot access member '${target.identifier}'")
                staticTargets[target.declarationId] = staticOwner
            }
            val receiverDestination = if (target is NativeFunction) null else receiver?.let(::writableReceiver)
            val receiverEffect = if (receiverType != null && target !is NativeFunction) {
                val templateType = receiverType as? MCFPPDataTemplateType ?: unsupported(Fallback.MEMBER_ACCESS, context)
                val owner = target.owner as? DataTemplate ?: unsupported(Fallback.MEMBER_ACCESS, context)
                if (owner !== templateType.template || target.isStatic || target.isEntityMember || target.returnType.typeId in erased ||
                    target.bodyCompiled && target.typedIR?.externalRoots?.size != 1
                ) unsupported(Fallback.MEMBER_ACCESS, context)
                if (function.accessTo(owner) < target.accessModifier) invalid("Cannot access member '${target.identifier}'")
                val effect = callEffects[target.declarationId] ?: target.runtimeEffect
                if ((!exploratory || target.bodyCompiled) &&
                    (effect == Effect.Unknown || effect is Effect.Writes && receiverDestination == null))
                    unsupported(Fallback.MEMBER_ACCESS, context)
                callReceivers[target.declarationId] = templateType
                effect
            } else null
            if (initializerFields != null && target is NativeFunction) unsupported(Fallback.NATIVE_FUNCTION, context)
            if (conversion(target)) {
                val value = args.single()
                val type = register(target.returnType).typeId
                if (!(exploratory && value.type == any) && !NumericConversion.supported(value.type, type))
                    invalid("${target.identifier}(${types.getValue(value.type).typeName}) has no runtime implementation for this target")
                val result = nextResult++
                val place = memberResult(context, result, type, runtime(value))
                instructions += Instruction.Convert(result, value, type, place)
                return ValueRef.Result(type, result)
            }
            val nativeReadonly = if (target is NativeFunction && readonlyArgs != null) {
                if (target.readOnlyParams.size != readonlyArgs.size) unsupported(Fallback.DEFAULT_ARGUMENT, context)
                target.readOnlyParams.zip(readonlyArgs).map { (parameter, argument) ->
                    val constant = argument.constant as CompilerValue.Typed
                    if (constant.type != parameter.type.typeId) unsupported(Fallback.GENERIC_CALL, context)
                    if (storageReferenceFactory(target) && parameter.type == MCFPPConcreteType.Type)
                        types[parameter.type.typeId] = parameter.type
                    else register(parameter.type)
                    ValueRef.Constant(constant.type, constant.payload)
                }
            } else emptyList()
            if (receiverType is MCFPPEntityType && (receiver !is ValueRef.Constant || !literalEntityInspection(target)))
                unsupported(Fallback.NATIVE_FUNCTION, context)
            if (receiver != null && target is NativeFunction && receiver.type != MCFPPBaseType.JsonText.typeId &&
                !referenceWrite(target) && !literalEntityInspection(target))
                unsupported(Fallback.NATIVE_FUNCTION, context)
            callSignatureFallback(target, receiver != null, nativeReadonly.size, staticOwner != null)?.let { unsupported(it, context) }
            if (scoreboardObjectiveCommand(target) && !exploratory) for ((index, argument) in args.withIndex()) {
                if (argument is ValueRef.Constant) continue
                val known = (argument as? ValueRef.Result)?.takeUnless { runtime(it) }?.let { provenConstants[it.instruction] }
                    ?: unsupported(Fallback.NATIVE_FUNCTION, rawArgs[index])
                args[index] = ValueRef.Constant(argument.type, known)
            }
            val returnType = if (storageReferenceFactory(target)) {
                val argument = readonlyArgs?.singleOrNull() ?: unsupported(Fallback.GENERIC_CALL, context)
                val value = (argument.constant as? CompilerValue.Typed)?.payload as? CompilerValue.TypeValue
                    ?: unsupported(Fallback.GENERIC_CALL, context)
                val stored = argument.descriptors[value.id] ?: unsupported(Fallback.GENERIC_CALL, context)
                if (!supportedType(stored) || !stored.hasRuntimeRepresentation) unsupported(Fallback.GENERIC_CALL, context)
                MCFPPNBTRefType(stored)
            } else target.returnType
            if (literalTeleport(target)) {
                if (args.size != 2 || args.any { it !is ValueRef.Constant } ||
                    types[args[0].type] !is MCFPPEntityType || args[1].type != MCFPPBaseType.Pos3.typeId)
                    unsupported(Fallback.NATIVE_FUNCTION, context)
            } else target.normalParams.forEach { register(it.type) }
            if (returnType !== MCFPPPrivateType.Void) register(returnType)
            for (parameter in target.normalParams.drop(args.size)) {
                val constant = (parameter.defaultSyntax()?.let {
                    try { DeclarationBinding(target, emptyMap()).value(it).constant }
                    catch (_: DeclarationBinding.Failure) { null }
                } ?: parameter.defaultVar?.let(StorageAccess::snapshot)) as? CompilerValue.Typed
                    ?: unsupported(Fallback.DEFAULT_ARGUMENT, context)
                if (!PrimitiveTypes.commandArgument(constant.type)) unsupported(Fallback.DEFAULT_ARGUMENT, context)
                args += ValueRef.Constant(constant.type, constant.payload)
            }
            target.normalParams.forEachIndexed { index, parameter ->
                args[index] = promote(args[index], parameter.type.typeId)
            }
            if (referenceWrite(target)) {
                instructions += Instruction.ReferenceWrite(requireNotNull(receiver), args.single())
                knowledge.replaceAll { _, _ -> TypeKnowledge.Unknown }
                return ValueRef.Result(MCFPPPrivateType.Void.typeId, -1)
            }
            calls[target.declarationId] = target
            val type = provisionalType ?: returnType.typeId
            val result = if (type == MCFPPPrivateType.Void.typeId) null else nextResult++
            result?.let(runtimeResults::add)
            val resultPlace = result?.let {
                valueSites[context.start.tokenIndex] = current.id to it
                val name = "\$call_${context.start.tokenIndex}"
                val symbol = Symbol(declarationIds.getOrPut(-context.start.tokenIndex - 1, SymbolId::fresh), name, type, mutable = false, forceRuntime = true)
                symbols[name] = symbol
                sourceTypes[it] = type
                Place(symbol.id).also { place -> origins[it] = place; locations[it] = Location(place) }
            }
            val effect = receiverEffect ?: if (target is NativeFunction) EffectAnalysis.previewCall(target) else target.runtimeEffect
            val writeback = receiverDestination?.takeIf { exploratory || receiverEffect is Effect.Writes }
            instructions += Instruction.Call(result, target.declarationId, args, effect, type,
                provisional, resultPlace, receiver, writeback, nativeReadonly,
                scoreReferenceFactory = scoreReferenceFactory(target))
            if (writeback != null && receiverEffect is Effect.Writes) runtimeSymbols.add(writeback.root)
            if (effect == Effect.Unknown) knowledge.replaceAll { _, _ -> TypeKnowledge.Unknown }
            val actual = if (type == any && !exploratory) (valueTypes[context.start.tokenIndex] as? TypeKnowledge.Exact)?.type else null
            if (actual != null && result != null) { register(actual); provenResults[result] = actual }
            return ValueRef.Result(type, result ?: -1)
        }

        private fun readonlyArgument(argument: Parser.ExpressionContext): DeclarationBinding.Bound {
            var node: ParserRuleContext? = argument
            while (node != null && node !is Parser.PrimaryContext)
                node = node.children?.singleOrNull() as? ParserRuleContext
            val atom = node as? Parser.PrimaryContext
            val descriptor = atom?.type()?.let(::type) ?: atom?.`var`()?.varWithSuffix()
                ?.takeIf { it.identifierSuffix().isEmpty() }?.let(::readonlyTypeName)
            if (descriptor != null) {
                val type = MCFPPConcreteType.Type
                val value = CompilerValue.Typed(type.typeId, CompilerValue.TypeValue(descriptor.typeId))
                return DeclarationBinding.Bound(type, value, descriptors = mapOf(descriptor.typeId to descriptor))
            }
            val value = expression(argument) as? ValueRef.Constant ?: unsupported(Fallback.GENERIC_CALL, argument)
            val type = types[value.type]?.takeIf { PrimitiveTypes.commandArgument(it.typeId) }
                ?: unsupported(Fallback.GENERIC_CALL, argument)
            return DeclarationBinding.Bound(type, CompilerValue.Typed(type.typeId, value.value),
                descriptors = mapOf(type.typeId to type))
        }

        private fun readonlyTypeName(site: Parser.VarWithSuffixContext): MCFPPType? {
            val name = site.Identifier().text
            fun readonly(name: String): MCFPPType? =
                if (name in function.boundReadonlyNames) function.scope.vars[name]?.let(StorageAccess::resolveTypeValue)
                else null
            return when (val binding = StructuredBindings.name(site, function)) {
                is StructuredNameBinding.Type -> binding.type
                is StructuredNameBinding.Frame -> if (binding.declaration in semanticLocals) null else readonly(binding.identifier)
                null -> if (name in visible) null else readonly(name) ?:
                    function.scope.getType(name)?.takeIf { function.scope.getVar(name) == null }
                else -> null
            }
        }

        private fun staticFactory(node: Parser.VarWithSelectorContext): Pair<DataTemplate, Parser.FunctionCallContext>? {
            val selector = node.selector().firstOrNull() ?: return null
            if (selector.memberKeyword()?.text != "new") return null
            val call = KeywordMemberCalls.call(selector) ?: return null
            val owner = (staticQualifier(node) as? MCFPPDataTemplateType)?.template ?: return null
            return owner to call
        }

        private fun staticMethod(node: Parser.VarWithSelectorContext): Pair<DataTemplate, Parser.FunctionCallContext>? {
            val call = node.selector().firstOrNull()?.`var`()?.functionCall() ?: return null
            return staticOwner(node)?.let { it to call }
        }

        private fun staticOwner(node: Parser.VarWithSelectorContext): DataTemplate? {
            val type = staticQualifier(node) as? MCFPPDataTemplateType ?: return null
            val owner = type.template as? top.mcfpp.model.compound.ObjectDataTemplate ?: type.template.companionObject
            return owner?.takeUnless { it is GenericDataTemplate || it is top.mcfpp.model.compound.CompiledGenericDataTemplate }
        }

        private data class StaticFieldBinding(val storage: StorageLayout.Nbt, val type: TypeId)

        private fun staticFieldBinding(node: Parser.VarWithSelectorContext, selected: Parser.VarWithSuffixContext,
                                       writing: Boolean = false): StaticFieldBinding? {
            if (StructuredBindings.isBound(selected)) return null
            val owner = staticOwner(node) ?: return null
            val storageOwner = owner as? top.mcfpp.model.compound.ObjectCompoundData ?: return null
            val name = selected.Identifier().text
            val field = owner.scope.getVar(name) ?: return null
            val property = owner.scope.getProperty(name)
            if (field.nullable || field.isConst || owner.deferredFields.containsKey(name) ||
                property != null && (property.accessor !is SimpleAccessor || writing && property.mutator !is SimpleMutator)) return null
            val declaredOwner = property?.declaredParentTemplate ?: field.declaredParentTemplate ?: owner
            if (function.accessTo(declaredOwner) < (property?.accessModifier ?: field.accessModifier))
                invalid("Cannot access member $name")
            // Direct operations use an existing initialized slot. First assignments still
            // need the declaration's flow contract to establish that slot on every path.
            val binding = field.storageBinding ?: return null
            if (binding.data.facts.read(binding.place)?.state != ValueState.INITIALIZED) return null
            val storage = StorageLayout.Nbt("mcfpp:system", storageOwner.nbtPath.memberIndex(name).pathToCommandPart().toString())
            staticFieldOwners.add(owner)
            return StaticFieldBinding(storage, register(field.type).typeId)
        }

        private fun readStaticField(field: StaticFieldBinding, selected: Parser.VarWithSuffixContext): ValueRef {
            val result = nextResult++
            val place = memberResult(selected, result, field.type, runtime = true)
            instructions += Instruction.StaticRead(result, field.storage, field.type, place)
            return ValueRef.Result(field.type, result)
        }

        private fun staticField(node: Parser.VarWithSelectorContext): ValueRef? {
            val selected = node.selector().firstOrNull()?.`var`()?.varWithSuffix() ?: return null
            val field = staticFieldBinding(node, selected) ?: return null
            return indexed(selected, initialValue = readStaticField(field, selected))
        }

        private fun writeStaticField(node: Parser.VarWithSelectorContext, assignment: Parser.StatementExpressionContext): Boolean {
            val selector = node.selector().singleOrNull() ?: return false
            if (selector.SAFE_DOT() != null || selector.EXCL().isNotEmpty()) return false
            val selected = selector.`var`()?.varWithSuffix()?.takeIf { it.identifierSuffix().isEmpty() } ?: return false
            val destination = staticFieldBinding(node, selected, writing = true) ?: return false
            val operation = assignment.assignmentOperator().text
            val previous = if (operation == "=") null else readStaticField(destination, selected)
            val operand = boundValue(expression(assignment.expression()))
            val result = if (previous == null) operand else binary(operation.dropLast(1), previous, operand)
            val value = promote(result, destination.type)
            checkOrdinary(value)
            if (!assignable(value, destination.type))
                invalid("Assignment type mismatch for ${selected.Identifier().text}")
            instructions += Instruction.StaticWrite(destination.storage, destination.type, value)
            return true
        }

        private fun enumMember(node: Parser.VarWithSelectorContext): ValueRef.Constant? {
            val selector = node.selector().firstOrNull()?.`var`()?.varWithSuffix() ?: return null
            if (selector.identifierSuffix().isNotEmpty()) return null
            val type = staticQualifier(node) as? MCFPPEnumType ?: return null
            val member = type.enum.members[selector.Identifier().text] ?: unsupported(Fallback.MEMBER_ACCESS, selector)
            return ValueRef.Constant(register(type).typeId, type.snapshot(member).payload)
        }

        private fun staticQualifier(node: Parser.VarWithSelectorContext): MCFPPType? {
            val property = node.jvmAccessExpression().propertyOperator()
            if (property.propertyOperatorExpression().isNotEmpty()) return null
            val primary = property.primary()
            return primary.type()?.let(::type) ?: primary.`var`()?.varWithSuffix()?.let { name ->
                if (name.identifierSuffix().isNotEmpty()) return null
                val identifier = name.Identifier().text
                when (val binding = StructuredBindings.name(name, function)) {
                    is StructuredNameBinding.Type -> binding.type
                    null -> if (identifier in visible || function.scope.getVar(identifier) != null) null
                        else function.scope.getType(identifier) ?: GlobalScope.getTemplate(null, identifier)?.getType()
                            ?: (GlobalScope.getObject(null, identifier) as? DataTemplate)?.getType()
                            ?: GlobalScope.getEnum(null, identifier)?.getType()
                    else -> null
                }
            }
        }
        private fun memberResult(context: ParserRuleContext, result: Int, type: TypeId, runtime: Boolean): Place {
            if (runtime) runtimeResults.add(result)
            valueSites[context.start.tokenIndex] = current.id to result
            val identifier = "\$member_${context.start.tokenIndex}"
            val symbol = Symbol(declarationIds.getOrPut(-context.start.tokenIndex - 1, SymbolId::fresh), identifier, type, mutable = false, forceRuntime = runtime)
            symbols[identifier] = symbol
            sourceTypes[result] = type
            return Place(symbol.id).also { origins[result] = it; locations[result] = Location(it) }
        }
        private fun projection(source: ValueRef, context: Parser.VarWithSuffixContext): ValueRef {
            val receiver = boundValue(source)
            val name = context.Identifier().text
            val declared = types[receiver.type]
            if (declared == MCFPPBaseType.JsonText) {
                val style = TextStyle.named(name) ?: unsupported(Fallback.MEMBER_ACCESS, context)
                val result = nextResult++
                val type = style.type.typeId
                val place = memberResult(context, result, type, runtime(receiver))
                instructions += Instruction.TextStyleRead(result, receiver, style, place)
                return indexed(context, initialValue = ValueRef.Result(type, result))
            }
            if (declared is MCFPPEnumType) {
                val field = EnumField.entries.firstOrNull { it.sourceName == name }
                    ?: unsupported(Fallback.MEMBER_ACCESS, context)
                val result = nextResult++
                val place = memberResult(context, result, field.type, runtime(receiver))
                instructions += Instruction.EnumProjection(result, receiver, field, place)
                return indexed(context, initialValue = ValueRef.Result(field.type, result))
            }
            if (declared is MCFPPObjectType) {
                val contract = declared.fieldsByName[name] ?: unsupported(Fallback.MEMBER_ACCESS, context)
                if (!contract.readable) unsupported(Fallback.MEMBER_ACCESS, context)
                val location = locations[(receiver as? ValueRef.Result)?.instruction] ?: unsupported(Fallback.MEMBER_ACCESS, context)
                if (contract.optional && (location.place.path.isNotEmpty() || location != Location(location.place)))
                    unsupported(Fallback.OPTIONAL_OPERATOR, context)
                val field = location.child(PathSegment.Field(name))
                return indexed(context, initialValue = read(field, register(contract.type).typeId, context,
                    requiresPresence = contract.optional))
            }
            if (declared is MCFPPDataTemplateType && supportedType(declared)) {
                val location = locations[(receiver as? ValueRef.Result)?.instruction] ?: unsupported(Fallback.MEMBER_ACCESS, context)
                return indexed(context, initialValue = readTemplateField(location, declared, name, context))
            }
            if (declared is MCFPPUnionType && declared.types.all { it is MCFPPDataTemplateType }) {
                val members = declared.types.map { alternative ->
                    if (alternative is MCFPPObjectType) {
                        alternative.fieldsByName[name]?.takeIf { !it.optional && it.readable }?.type
                            ?: unsupported(Fallback.MEMBER_ACCESS, context)
                    } else storedTemplateField(alternative as MCFPPDataTemplateType, name, context).type
                }
                val type = register(TypeCompositions.union(members)).typeId
                val location = locations[(receiver as? ValueRef.Result)?.instruction] ?: unsupported(Fallback.MEMBER_ACCESS, context)
                return indexed(context, initialValue = read(location.child(PathSegment.Field(name)), type, context))
            }
            if (name !in setOf("keys", "keyValueSet")) unsupported(Fallback.MEMBER_ACCESS, context)
            val container = if (receiver.type == any) {
                if (!exploratory) invalid("Actual type of any is unknown; use 'as' before a map projection")
                register(MCFPPMapType(MCFPPBaseType.Any))
            } else types[receiver.type]
            if (container !is MCFPPMapType) unsupported(Fallback.MEMBER_ACCESS, context)
            val dictionary = name == "keyValueSet"
            val type = register(if (dictionary) MCFPPDictType(container.generic.single()) else MCFPPListType(MCFPPBaseType.String)).typeId
            val result = nextResult++
            val place = memberResult(context, result, type, runtime(receiver))
            val location = locations[(receiver as? ValueRef.Result)?.instruction] ?: unsupported(Fallback.MEMBER_ACCESS, context)
            instructions += Instruction.MapProjection(result, place, location, type, dictionary)
            return indexed(context, initialValue = ValueRef.Result(type, result))
        }

        private fun readTemplateField(location: Location, type: MCFPPDataTemplateType, name: String, site: ParserRuleContext): ValueRef {
            val field = storedTemplateField(type, name, site,
                allowOptional = location.place.path.isEmpty() && location == Location(location.place))
            return read(location.child(PathSegment.Field(name)), register(field.type).typeId, site,
                requiresPresence = field.nullable)
        }

        private fun storedTemplateField(
            type: MCFPPDataTemplateType, name: String, site: ParserRuleContext, writing: Boolean = false,
            allowOptional: Boolean = false,
        ): Var<*> {
            val field = type.instanceFields.firstOrNull { it.identifier == name }
                ?: unsupported(Fallback.MEMBER_ACCESS, site)
            val property = type.template.scope.getProperty(name)
            val simple = property == null || property.accessor is SimpleAccessor && (!writing || property.mutator is SimpleMutator)
            if (field.nullable && !allowOptional || !simple || writing && field.isConst)
                unsupported(Fallback.MEMBER_ACCESS, site)
            val owner = property?.declaredParentTemplate ?: field.declaredParentTemplate ?: type.template
            val access = property?.accessModifier ?: field.accessModifier
            if (function.accessTo(owner) < access) invalid("Cannot access member $name")
            return field
        }
        private fun member(source: ValueRef, context: Parser.FunctionCallContext): ValueRef {
            val receiver = boundValue(source)
            if (context.arguments().readOnlyArgs() != null) unsupported(Fallback.GENERIC_CALL, context)
            val name = context.namespaceID().text
            val container = types[receiver.type].let { declared ->
                if (receiver.type != any) declared else if (exploratory) {
                    val place = (receiver as? ValueRef.Result)?.let { origins[it.instruction] }
                    types[(knowledge[place?.root] as? TypeKnowledge.Exact)?.type] ?:
                        register(if (name in setOf("merge", "containsKey", "remove", "clear")) MCFPPDictType(MCFPPBaseType.Any) else MCFPPListType(MCFPPBaseType.Any))
                } else invalid("Actual type of any is unknown; use 'as' before a member call")
            }
            if (container is MCFPPDataTemplateType && container !is MCFPPObjectType &&
                receiver.type == container.typeId && supportedType(container))
                return call(context, receiver = receiver)
            if (container == MCFPPBaseType.JsonText || container is MCFPPReferenceType || container is MCFPPEntityType)
                return call(context, receiver = receiver)
            if (container !is MCFPPDictType && container !is MCFPPListType && container !is MCFPPImmutableListType && container !is MCFPPMapType) {
                unsupported(Fallback.MEMBER_ACCESS, context)
            }
            if (top.mcfpp.analysis.lambda.LambdaCollections.supports(container, name)) unsupported(Fallback.LAMBDA_CALL, context)
            val members = if (container is MCFPPDictType || container is MCFPPMapType) container.objectData else container.instanceData
            val frozen = StructuredBindings.memberFunctions(context.namespaceID(), container, function)
            if (frozen != null && frozen.isEmpty()) invalid("No author member candidate '$name'")
            if (frozen != null && frozen.any { it !is NativeFunction }) unsupported(Fallback.COLLECTION_OPERATION, context)
            val nativeCandidates = (frozen ?: members.scope.getFunctionCandidates(name)).filterIsInstance<NativeFunction>()
            // Dictionary mutations keep the element contract even when an NBT parent has the same name.
            val candidates = (if (container is MCFPPDictType && name in setOf("merge", "clear", "remove", "containsKey"))
                nativeCandidates.filter { it.javaMethod.declaringClass == top.mcfpp.mni.NBTDictionaryData::class.java }
                else nativeCandidates)
                .map { it.replaceGenericParams(mapOf("E" to (container as MCFPPTypeWithGeneric).generic.single())) }
            val arguments = context.arguments().normalArgs().expressionList()?.expression().orEmpty().mapIndexed { index, argument ->
                val previous = expectedLiteral
                expectedLiteral = candidates.singleOrNull()?.normalParams?.getOrNull(index)?.type?.let { expected ->
                    literalToken(argument)?.let { it to expected }
                }
                try { boundValue(expression(argument)) } finally { expectedLiteral = previous }
            }.toMutableList()
            // Frozen candidates already identify the author's declarations and may have private runtime names.
            val selected = when (val selection = ParameterMatcher.selectDeclaredTypes(candidates, name.takeIf { frozen == null }, emptyList(),
                arguments.map { types[it.type] ?: unsupported(Fallback.UNSUPPORTED_TYPE, context) }, receiver = container)) {
                is ParameterMatcher.TypeSelection.Selected -> selection.function as NativeFunction
                is ParameterMatcher.TypeSelection.Ambiguous -> invalid("Ambiguous member '$name'")
                ParameterMatcher.TypeSelection.Missing -> if (exploratory && arguments.any { it.type == any })
                    candidates.singleOrNull { it.normalParams.size == arguments.size } ?: unsupported(Fallback.COLLECTION_OPERATION, context)
                else invalid("No matching ${container.typeName} member '$name'")
            }
            selected.normalParams.forEachIndexed { index, parameter ->
                arguments[index] = promote(arguments[index], parameter.type.typeId)
            }
            val location = locations[(receiver as? ValueRef.Result)?.instruction] ?: unsupported(Fallback.COLLECTION_OPERATION, context)
            val method = selected.javaMethod
            val intrinsic = method.getAnnotation(top.mcfpp.annotations.MNIFunction::class.java)
                ?.identifier?.ifEmpty { method.name } ?: unsupported(Fallback.COLLECTION_OPERATION, context)
            if (method.declaringClass == top.mcfpp.mni.NBTMapData::class.java) {
                val operation = when (intrinsic) {
                    "clear" -> MapOperation.CLEAR
                    "remove" -> MapOperation.REMOVE
                    "merge" -> MapOperation.MERGE
                    "containsKey" -> MapOperation.CONTAINS_KEY
                    "size" -> MapOperation.SIZE
                    "isEmpty" -> MapOperation.IS_EMPTY
                    else -> unsupported(Fallback.COLLECTION_OPERATION, context)
                }
                val result = if (operation.query) nextResult++ else null
                val type = if (operation == MapOperation.SIZE) int else bool
                val resultPlace = result?.let { memberResult(context, it, type, runtime(receiver) || arguments.any(::runtime)) }
                val key = arguments.singleOrNull()?.takeIf { operation == MapOperation.REMOVE || operation == MapOperation.CONTAINS_KEY }
                instructions += Instruction.MapMember(operation, location, container.typeId, key,
                    arguments.singleOrNull()?.takeIf { operation == MapOperation.MERGE }, result, resultPlace,
                    declaration = (receiver as? ValueRef.Result)?.let { accessDeclarations[it.instruction] })
                return ValueRef.Result(if (result == null) MCFPPPrivateType.Void.typeId else type, result ?: -1)
            }
            if (method.declaringClass in setOf(top.mcfpp.mni.NBTListData::class.java, top.mcfpp.mni.ImmutableListData::class.java)) {
                val operation = when (intrinsic) {
                    "clear" -> ListOperation.CLEAR
                    "add" -> ListOperation.APPEND
                    "prepend" -> ListOperation.PREPEND
                    "addAll" -> ListOperation.APPEND_ALL
                    "prependAll" -> ListOperation.PREPEND_ALL
                    "insert" -> ListOperation.INSERT
                    "removeAt" -> ListOperation.REMOVE_AT
                    "indexOf" -> ListOperation.INDEX_OF
                    "lastIndexOf" -> ListOperation.LAST_INDEX_OF
                    "contains" -> ListOperation.CONTAINS
                    "remove" -> ListOperation.REMOVE
                    else -> unsupported(Fallback.COLLECTION_OPERATION, context)
                }
                val index = arguments.firstOrNull()?.takeIf { operation == ListOperation.INSERT || operation == ListOperation.REMOVE_AT }
                val constant = if (index is ValueRef.Constant) index.value else (index as? ValueRef.Result)?.let { provenConstants[it.instruction] }
                val argument = arguments.lastOrNull()?.takeUnless { operation == ListOperation.REMOVE_AT }
                val result = if (operation.query) nextResult++ else null
                val type = if (operation == ListOperation.CONTAINS) bool else int
                val resultPlace = result?.let { memberResult(context, it, type, runtime(receiver) || arguments.any(::runtime)) }
                instructions += Instruction.ListMember(operation, location, container.typeId, argument,
                    (argument as? ValueRef.Result)?.let { origins[it.instruction] }, index,
                    (constant as? CompilerValue.Integral)?.value?.toInt(), result, resultPlace,
                    declaration = (receiver as? ValueRef.Result)?.let { accessDeclarations[it.instruction] })
                return ValueRef.Result(if (result == null) MCFPPPrivateType.Void.typeId else type, result ?: -1)
            }
            if (method.declaringClass != top.mcfpp.mni.NBTDictionaryData::class.java) unsupported(Fallback.COLLECTION_OPERATION, context)
            val operation = when (intrinsic) {
                "clear" -> DictionaryOperation.CLEAR
                "remove" -> DictionaryOperation.REMOVE
                "merge" -> DictionaryOperation.MERGE
                "containsKey" -> DictionaryOperation.CONTAINS_KEY
                else -> unsupported(Fallback.COLLECTION_OPERATION, context)
            }
            val key = if (operation == DictionaryOperation.REMOVE || operation == DictionaryOperation.CONTAINS_KEY) {
                val value = arguments.single()
                val constant = if (value is ValueRef.Constant) value.value else (value as? ValueRef.Result)?.let { provenConstants[it.instruction] }
                (constant as? CompilerValue.Text)?.value.also {
                    if (it == null && !exploratory) invalid("Cannot generate dictionary access with an unknown string key: no verified NBT-path escaping backend is available")
                }
            } else null
            val result = if (operation == DictionaryOperation.CONTAINS_KEY) nextResult++ else null
            val resultPlace = result?.let { memberResult(context, it, bool, true) }
            instructions += Instruction.DictionaryMember(operation, location, container.typeId, arguments.singleOrNull(), key, result, resultPlace,
                declaration = (receiver as? ValueRef.Result)?.let { accessDeclarations[it.instruction] })
            return ValueRef.Result(if (result == null) MCFPPPrivateType.Void.typeId else bool, result ?: -1)
        }
        private fun integralLiteral(node: ParserRuleContext): IntegralLiteralSyntax.Result.Value? =
            when (val literal = IntegralLiteralSyntax.parse(node)) {
                is IntegralLiteralSyntax.Result.Value -> literal.also { register(it.type) }
                is IntegralLiteralSyntax.Result.Invalid -> invalid(literal.diagnostic)
                null -> null
            }

        private fun returnValue(syntax: Parser.ExpressionContext?) {
            val target = function.returnType
            val value = syntax?.let { node ->
                val previous = expectedLiteral
                if (target is MCFPPDataTemplateType)
                    expectedLiteral = literalToken(node)?.let { it to target }
                val value = try { boundValue(expression(node)) } finally { expectedLiteral = previous }
                checkOrdinary(value)
                promote(value, target.typeId)
            }
            if (value != null && (target === MCFPPPrivateType.Void || !assignable(value, target.typeId)))
                invalid("Return type mismatch")
            // A bare return in a context callback reports success to its execute wrapper.
            terminate(Terminator.Return(value, commandStatus = 1.takeIf { function.contextGenerated && value == null }))
        }

        private fun isStatementValue(node: ParserRuleContext): Boolean {
            val parent = node.parent as? ParserRuleContext ?: return false
            return when (parent) {
                is Parser.ReturnStatementContext -> parent.expression() === node
                is Parser.FieldDeclarationContext -> parent.expression() === node
                is Parser.BucketExpressionContext -> parent.expression() === node && isStatementValue(parent)
                else -> parent.children?.singleOrNull() === node && isStatementValue(parent)
            }
        }

        private fun elvis(node: Parser.ElvisExpressionContext): ValueRef {
            if (node.elvisOperand().isEmpty()) return expression(node.additiveExpression())
            val alternativeSyntax = node.elvisOperand().singleOrNull() ?: unsupported(Fallback.OPTIONAL_OPERATOR, node)
            var left: ParserRuleContext = node.additiveExpression()
            while (left !is Parser.VarWithSelectorContext) {
                left = (left.children?.singleOrNull() as? ParserRuleContext) ?: unsupported(Fallback.OPTIONAL_OPERATOR, node)
            }
            val selector = left.selector().singleOrNull() ?: unsupported(Fallback.OPTIONAL_OPERATOR, left)
            val selection = selector.`var`()?.varWithSuffix() ?: unsupported(Fallback.OPTIONAL_OPERATOR, selector)
            if (selector.SAFE_DOT() != null || selector.EXCL().isNotEmpty() || selection.identifierSuffix().isNotEmpty())
                unsupported(Fallback.OPTIONAL_OPERATOR, selection)
            val base = boundValue(expression(left.jvmAccessExpression())) as? ValueRef.Result
                ?: unsupported(Fallback.OPTIONAL_OPERATOR, left)
            val type = types[base.type] as? MCFPPDataTemplateType ?: unsupported(Fallback.OPTIONAL_OPERATOR, left)
            val location = locations[base.instruction] ?: unsupported(Fallback.OPTIONAL_OPERATOR, left)
            if (location.place.path.isNotEmpty() || location != Location(location.place) || sourceTypes[base.instruction] != type.typeId)
                unsupported(Fallback.OPTIONAL_OPERATOR, left)
            val name = selection.Identifier().text
            val field = TypeCompositions.objectShape(type)?.fieldsByName?.get(name)
                ?: unsupported(Fallback.OPTIONAL_OPERATOR, selection)
            if (!field.optional || !field.readable || !PrimitiveTypes.commandArgument(field.type.typeId))
                unsupported(Fallback.OPTIONAL_OPERATOR, selection)
            if (type !is MCFPPObjectType) {
                val declared = type.instanceFields.firstOrNull { it.identifier == name }
                val property = type.template.scope.getProperty(name)
                if (declared?.accessModifier != Member.AccessModifier.PUBLIC || property != null && property.accessor !is SimpleAccessor)
                    unsupported(Fallback.OPTIONAL_OPERATOR, selection)
            }
            val source = location.place.field(name)
            val fieldType = register(field.type).typeId
            val origin = current
            val before = LinkedHashMap(knowledge)
            current = newBlock()
            val absent = current
            val earlyReturn = alternativeSyntax.returnExpression()
            val alternative = if (earlyReturn == null) {
                boundValue(expression(alternativeSyntax.additiveExpression())).also {
                    if (it.type != fieldType && !(exploratory && it.type == any))
                        unsupported(Fallback.OPTIONAL_OPERATOR, alternativeSyntax)
                }
            } else {
                if (!isStatementValue(node)) unsupported(Fallback.OPTIONAL_OPERATOR, node)
                returnValue(earlyReturn.expression())
                null
            }
            if (alternative is ValueRef.Constant && current === absent && absent.instructions.isEmpty()) {
                blocks.removeLast()
                current = origin
                val result = nextResult++
                val destination = memberResult(node, result, fieldType, runtime(base))
                instructions += Instruction.Elvis(result, source, alternative, destination)
                return ValueRef.Result(fieldType, result)
            }
            // Values evaluated earlier in a larger expression are local to their original block.
            if (initializerFields != null || !isStatementValue(node) || current !== absent)
                unsupported(Fallback.OPTIONAL_OPERATOR, node)
            val afterAbsent = knowledge
            knowledge = LinkedHashMap(before)
            val present = newBlock()
            origin.terminator = Terminator.PresenceBranch(source, fieldType, present.id, absent.id)
            if (earlyReturn != null) {
                current = present
                return read(Location(source), fieldType, null)
            }
            val nameKey = "\$elvis_${node.start.tokenIndex}"
            val destination = Symbol(declarationIds.getOrPut(-node.start.tokenIndex - 1, SymbolId::fresh),
                nameKey, fieldType, mutable = true).also { symbols[nameKey] = it }
            val merge = newBlock()
            current = present
            write(destination, read(Location(source), fieldType, null))
            jump(merge)
            current = absent
            write(destination, requireNotNull(alternative))
            jump(merge)
            current = merge
            knowledge = LinkedHashMap(before.mapValues { (id, fact) -> fact.join(afterAbsent[id] ?: fact) })
            runtimeSymbols.add(destination.id)
            return read(destination)
        }

        private fun expression(node: ParserRuleContext): ValueRef {
            if (node is Parser.UnaryExpressionContext || node is Parser.NbtValueContext)
                integralLiteral(node)?.let { return ValueRef.Constant(it.type.typeId, it.value) }
            StructuredBindings.constant(node, function)?.let { bound ->
                bound.descriptors.values.forEach(::register)
                val type = register(bound.type)
                val constant = requireNotNull(bound.constant)
                return ValueRef.Constant(type.typeId, (constant as? CompilerValue.Typed)?.payload ?: constant)
            }
            return when (node) {
            is Parser.ExpressionContext -> node.lambdaCallExpression()?.let(::referenceLambdaCall)
                ?: expression(node.primary() ?: node.commonBinaryOperatorExpression())
            is Parser.CommonBinaryOperatorExpressionContext -> fold(node.conditionalOrExpression(), node.op)
            is Parser.ConditionalOrExpressionContext -> fold(node.conditionalAndExpression(), node.op)
            is Parser.ConditionalAndExpressionContext -> fold(node.equalityExpression(), node.op)
            is Parser.EqualityExpressionContext -> fold(node.relationalExpression(), node.op)
            is Parser.RelationalExpressionContext -> fold(node.elvisExpression(), node.op)
            is Parser.ElvisExpressionContext -> elvis(node)
            is Parser.AdditiveExpressionContext -> fold(node.multiplicativeExpression(), node.op)
            is Parser.MultiplicativeExpressionContext -> fold(node.castExpression(), node.op)
            is Parser.CastExpressionContext -> {
                val targetDescriptor = node.type()?.let(::type)
                val previous = expectedLiteral
                if (targetDescriptor is MCFPPDictType || targetDescriptor is MCFPPMapType)
                    literalToken(node.unaryExpression())?.let { expectedLiteral = it to
                        if (targetDescriptor is MCFPPMapType) mapRepresentation(targetDescriptor) else targetDescriptor }
                val source = try { expression(node.unaryExpression()) } finally { expectedLiteral = previous }
                if (targetDescriptor == null) source else {
                    val target = targetDescriptor.typeId
                    val nominal = nominalShape(targetDescriptor)
                    if (!FloatProviders.enabled && target == float && boundValue(source).type in
                        setOf(int, bool, MCFPPNBTType.Byte.typeId, MCFPPNBTType.Short.typeId)) unsupported(Fallback.UNSUPPORTED_CAST, node)
                    if (target !in setOf(int, bool, float, MCFPPBaseType.Range.typeId, MCFPPNBTType.NBT.typeId) &&
                        types[target] !is MCFPPTypeWithGeneric && TypeRelations.arrayElementType(target) == null && nominal == null
                    ) unsupported(Fallback.UNSUPPORTED_CAST, node)
                    val place = (source as? ValueRef.Result)?.let { origins[it.instruction] } ?: unsupported(Fallback.UNSUPPORTED_CAST, node)
                    val sourceType = (source as? ValueRef.Result)?.let { sourceTypes[it.instruction] } ?: source.type
                    if (nbt(target) && !nbt(sourceType)) unsupported(Fallback.UNSUPPORTED_CAST, node)
                    // A fresh literal has no other aliases. Its proven NBT shape can be copied to a local.
                    if (nominal != null && (!TemplateLiteralSupport.isCompoundLiteral(node.unaryExpression()) ||
                            types[sourceType]?.let { TypeRelations.isSubtype(it, targetDescriptor) } != true)
                    ) unsupported(Fallback.UNSUPPORTED_CAST, node)
                    if (sourceType != any) {
                        val relation = top.mcfpp.type.TypeRelations.checkReinterpretation(types.getValue(sourceType), types.getValue(target))
                        if (relation is top.mcfpp.type.ReinterpretationCompatibility.Result.Unproven)
                            warnings.add("Unproven reinterpretation: ${relation.reason}")
                    }
                    val result = nextResult++
                    views.add(result)
                    origins[result] = place
                    locations[result] = locations.getValue((source as ValueRef.Result).instruction)
                    sourceTypes[result] = target
                    accessDeclarations[(source as ValueRef.Result).instruction]?.let { accessDeclarations[result] = it }
                    if (source.instruction in accessRebindings) accessRebindings.add(result)
                    runtimeResults.add(result)
                    instructions += Instruction.View(result, ValueRef.TypedView(target, source, place, locations.getValue(result)))
                    ValueRef.Result(target, result)
                }
            }
            is Parser.UnaryExpressionContext -> if (node.rightVarExpression() != null) expression(node.rightVarExpression()) else {
                val value = expression(node.unaryExpression())
                if (node.SUB() != null && value is ValueRef.Constant && value.value is CompilerValue.Integral &&
                    value.type in setOf(int, MCFPPNBTType.Byte.typeId, MCFPPNBTType.Short.typeId, MCFPPNBTType.Long.typeId)) {
                    val negated = when (value.type) {
                        MCFPPNBTType.Byte.typeId -> (-value.value.value).toByte().toLong()
                        MCFPPNBTType.Short.typeId -> (-value.value.value).toShort().toLong()
                        MCFPPNBTType.Long.typeId -> -value.value.value
                        else -> (-value.value.value.toInt()).toLong()
                    }
                    ValueRef.Constant(value.type, CompilerValue.Integral(negated))
                } else if (node.SUB() != null && value.type == MCFPPNBTType.Double.typeId &&
                    value is ValueRef.Constant && value.value is CompilerValue.DoubleBits)
                    ValueRef.Constant(value.type, CompilerValue.DoubleBits(value.value.bits xor Long.MIN_VALUE))
                else if (node.SUB() != null && value.type == float && value is ValueRef.Constant && value.value is CompilerValue.FloatBits)
                    ValueRef.Constant(float, CompilerValue.FloatBits(value.value.bits xor Int.MIN_VALUE))
                else if (node.SUB() != null && boundValue(value).type == float)
                    binary("*", ValueRef.Constant(float, CompilerValue.FloatBits((-1f).toRawBits())), value)
                else if (node.SUB() != null) binary("-", ValueRef.Constant(int, CompilerValue.Integral(0)), value)
                else binary("==", value, ValueRef.Constant(bool, CompilerValue.Bool(false)))
            }
            is Parser.RightVarExpressionContext -> expression(node.varWithSelector())
            is Parser.VarWithSelectorContext -> receiverField(node) ?: run {
                if (node.selector().any { it.SAFE_DOT() != null || it.EXCL().isNotEmpty() }) unsupported(Fallback.OPTIONAL_OPERATOR, node)
                if (initializerFields != null && node.selector().isNotEmpty()) unsupported(Fallback.MEMBER_ACCESS, node)
                val factory = staticFactory(node)
                val static = if (factory == null) staticMethod(node) else null
                val leading = factory?.let { (owner, syntax) -> call(syntax, owner) }
                    ?: static?.let { (owner, syntax) -> call(syntax, staticOwner = owner) }
                    ?: enumMember(node) ?: staticField(node)
                val value = leading ?: literalEntityReceiver(node) ?: expression(node.jvmAccessExpression())
                val selectors = if (leading == null) node.selector() else node.selector().drop(1)
                selectors.fold(value) { receiver, selector ->
                    referenceRead(receiver, selector, selector.inlineLambda())?.let { return@fold it }
                    if (selector.memberKeyword()?.text == "set" && types[receiver.type] is MCFPPReferenceType)
                        return@fold member(receiver, KeywordMemberCalls.call(selector) ?: unsupported(Fallback.MEMBER_ACCESS, selector))
                    val selected = selector.`var`() ?: unsupported(Fallback.MEMBER_ACCESS, selector)
                    if (selected.functionCall() != null) member(receiver, selected.functionCall())
                    else projection(receiver, selected.varWithSuffix() ?: unsupported(Fallback.MEMBER_ACCESS, selected))
                }
            }
            is Parser.JvmAccessExpressionContext -> expression(node.propertyOperator())
            is Parser.PropertyOperatorContext -> if (node.propertyOperatorExpression().isNotEmpty()) unsupported(Fallback.MEMBER_ACCESS, node) else expression(node.primary())
            is Parser.PrimaryContext -> when {
                node.THIS() != null -> read(receiver ?: unsupported(Fallback.MEMBER_ACCESS, node), node)
                node.inlineLambda() != null -> expression(node.inlineLambda())
                node.value() != null -> expression(node.value())
                node.`var`() != null -> expression(node.`var`())
                node.range() != null -> rangeValue(node.range())
                else -> unsupported(Fallback.UNSUPPORTED_CONSTRUCT, node)
            }
            is Parser.InlineLambdaContext -> {
                val entries = TemplateLiteralSupport.ambiguousObjectEntries(node) ?: unsupported(Fallback.TEMPLATE_LITERAL, node)
                objectLiteral(node, entries)
            }
            is Parser.VarContext -> when {
                node.bucketExpression() != null -> expression(node.bucketExpression().expression() ?: unsupported(Fallback.UNSUPPORTED_CONSTRUCT, node))
                node.varWithSuffix() != null -> expression(node.varWithSuffix())
                node.functionCall() != null -> call(node.functionCall())
                else -> unsupported(Fallback.UNSUPPORTED_CONSTRUCT, node)
            }
            is Parser.VarWithSuffixContext -> indexed(node)
            is Parser.ValueContext -> if (node.LineString() != null) ValueRef.Constant(MCFPPBaseType.String.typeId,
                CompilerValue.Text((Tag.toNBT(node.LineString().text) as StringTag).value))
                else expression(node.nbtValue() ?: unsupported(Fallback.UNSUPPORTED_CONSTRUCT, node))
            is Parser.NbtValueContext -> when {
                node.nbtByte() != null -> ValueRef.Constant(MCFPPNBTType.Byte.typeId, CompilerValue.Integral(node.nbtByte().text.toNBTByte().toLong()))
                node.nbtShort() != null -> ValueRef.Constant(MCFPPNBTType.Short.typeId, CompilerValue.Integral(node.nbtShort().text.toNBTShort().toLong()))
                node.nbtLong() != null -> ValueRef.Constant(MCFPPNBTType.Long.typeId, CompilerValue.Integral(node.nbtLong().text.toNBTLong()))
                node.nbtDouble() != null -> ValueRef.Constant(MCFPPNBTType.Double.typeId, CompilerValue.DoubleBits(node.nbtDouble().text.toNBTDouble().toRawBits()))
                node.nbtInt() != null -> ValueRef.Constant(int, CompilerValue.Integral(node.nbtInt().text.toIntOrNull()?.toLong()
                    ?: unsupported(Fallback.UNSUPPORTED_CONSTRUCT, node)))
                node.nbtFloat() != null -> {
                    register(MCFPPBaseType.Float)
                    val value = node.nbtFloat().text.toNBTFloat()
                    if (!value.isFinite()) invalid("Float values require finite input")
                    ValueRef.Constant(float, CompilerValue.FloatBits(value.toRawBits()))
                }
                node.nbtBool() != null -> ValueRef.Constant(bool, CompilerValue.Bool(node.nbtBool().TRUE() != null))
                node.LineString() != null -> ValueRef.Constant(MCFPPBaseType.String.typeId, CompilerValue.Text((Tag.toNBT(node.LineString().text) as StringTag).value))
                node.nbtList() != null -> {
                    val expected = expectedLiteral?.takeIf { it.first == node.start.tokenIndex }?.second
                    val element = (expected as? MCFPPTypeWithGeneric)?.takeIf {
                        it is MCFPPListType || it is MCFPPImmutableListType
                    }?.generic?.single()
                    val parts = node.nbtList().expression().mapIndexed { index, part ->
                        val previous = expectedLiteral
                        expectedLiteral = element?.let { literalToken(part)?.let { token -> token to it } }
                        val value = try { expression(part) } finally { expectedLiteral = previous }
                        PathSegment.Index(index) as PathSegment to boundValue(value)
                    }.toMap()
                    construct(node, parts, true)
                }
                node.nbtCompound() != null -> {
                    val entries = try { TemplateLiteralSupport.compoundEntries(node.nbtCompound()) }
                        catch (failure: DeclarationBinding.Failure) { invalid(failure.message.orEmpty()) }
                    objectLiteral(node, entries)
                }
                node.nbtByteArray() != null -> array(node, MCFPPNBTType.ByteArray, node.nbtByteArray().nbtByte().map {
                    integralLiteral(it)?.value?.value ?: unsupported(Fallback.UNSUPPORTED_CONSTRUCT, it)
                })
                node.nbtIntArray() != null -> array(node, MCFPPNBTType.IntArray, node.nbtIntArray().nbtInt().map {
                    integralLiteral(it)?.value?.value ?: unsupported(Fallback.UNSUPPORTED_CONSTRUCT, it)
                })
                node.nbtLongArray() != null -> array(node, MCFPPNBTType.LongArray, node.nbtLongArray().nbtLong().map {
                    integralLiteral(it)?.value?.value ?: unsupported(Fallback.UNSUPPORTED_CONSTRUCT, it)
                })
                else -> unsupported(Fallback.UNSUPPORTED_CONSTRUCT, node)
            }
            else -> unsupported(Fallback.UNSUPPORTED_CONSTRUCT, node)
            }
        }

        private fun referenceLambdaCall(node: Parser.LambdaCallExpressionContext): ValueRef {
            val operand = node.jvmAccessExpression() ?: unsupported(Fallback.LAMBDA_CALL, node)
            val selector = node.selector().singleOrNull() ?: unsupported(Fallback.LAMBDA_CALL, node)
            if (selector.SAFE_DOT() != null || selector.EXCL().isNotEmpty() || !isReferenceReadMember(selector))
                unsupported(Fallback.LAMBDA_CALL, node)
            return referenceRead(expression(operand), selector, node.inlineLambda()) ?: unsupported(Fallback.LAMBDA_CALL, node)
        }

        private fun isReferenceReadMember(selector: Parser.SelectorContext): Boolean {
            val selected = selector.`var`() ?: return false
            val name = selected.varWithSuffix()?.Identifier()?.text ?: selected.functionCall()?.namespaceID()?.text
            return name == "tryRead"
        }

        private fun referenceRead(receiver: ValueRef, selector: Parser.SelectorContext,
                                  trailing: Parser.InlineLambdaContext?): ValueRef? {
            val reference = types[receiver.type] as? MCFPPReferenceType ?: return null
            if (!isReferenceReadMember(selector)) return null
            val callback = preparedBodies.referenceCallback(function, selector, reference, trailing,
                visible.mapValues { (_, symbol) -> types.getValue(symbol.declaredType) })
                ?: unsupported(Fallback.LAMBDA_CALL, selector)
            val target = callback.target
            calls[target.declarationId] = target
            val captures = callback.captures.map { capture -> read(lookup(capture.name), selector) }
            val result = nextResult++
            runtimeResults.add(result)
            instructions += Instruction.ReferenceRead(result, receiver, target.declarationId, captures)
            knowledge.replaceAll { _, _ -> TypeKnowledge.Unknown }
            return ValueRef.Result(bool, result)
        }

        private fun literalEntityReceiver(node: Parser.VarWithSelectorContext): ValueRef.Constant? {
            val member = node.selector().firstOrNull()?.`var`()?.functionCall() ?: return null
            if (member.namespaceID().text !in entityInspectionNames) return null
            val syntax = singleExpression<Parser.ValueContext>(node.jvmAccessExpression()) ?: return null
            if (syntax.TargetSelector() == null) return null
            return commandLiteral(syntax)
        }
    }

}
