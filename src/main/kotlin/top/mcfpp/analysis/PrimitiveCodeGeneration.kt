package top.mcfpp.analysis

import top.mcfpp.Project
import top.mcfpp.analysis.PrimitiveTypes.any
import top.mcfpp.analysis.PrimitiveTypes.bool
import top.mcfpp.analysis.PrimitiveTypes.float
import top.mcfpp.analysis.PrimitiveTypes.int
import top.mcfpp.analysis.PrimitiveTypes.nbt
import top.mcfpp.analysis.PrimitiveTypes.obj
import top.mcfpp.analysis.PrimitiveTypes.types
import top.mcfpp.backend.PrimitiveBackend
import top.mcfpp.backend.PrimitiveBackendBindings
import top.mcfpp.command.FloatProviders
import top.mcfpp.core.lang.MCAny
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.MCObject
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.type.*

internal fun generatePrimitiveBody(entry: PreparedPrimitiveBody, module: top.mcfpp.optimization.OptimizationPipeline.Module) {
    val function = entry.function
    val lowering = entry.lowering
    val diagnostics = entry.diagnostics.toMutableList()
    val graph = module.graph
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
                    rebindsDeclaration = instruction.mode == WriteMode.REBIND)
                val symbol = instruction.declaration ?: symbols[instruction.place.root]
                if (symbol?.mutable == false && lowering.declarationSites.containsKey(symbol.id) &&
                    instruction.mode == WriteMode.REBIND && before.read(instruction.place)?.state == ValueState.UNINITIALIZED) {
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
    val optimized = if (valid) top.mcfpp.optimization.OptimizationPipeline.optimize(function, ir,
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
        lowering.contextBorrows, lowering.contextCallbacks)
    val backend = PrimitiveBackend(function, bindings, optimized, generationFacts, generationTypes, graph) { id ->
        requireNotNull(module.targets[id]) { "Missing bound call target $id in '${function.namespaceID}'" }
    }
    backend.prepareLayout()
    if (valid) function.pendingBackend = { function.runInFunction { backend.generate() } }
    lowering.warnings.forEach(top.mcfpp.util.LogProcessor::warn)
    lowering.expandedMacros.forEach {
        top.mcfpp.mni.expand.CompilerCommitBackend.emitWarnings(it.changes.warnings)
        top.mcfpp.mni.expand.MacroCallSession.publishDump(it)
    }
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
        lowering.closedEntityLocals[symbol.id]?.let { closed ->
            val type = lowering.types.getValue(closed.type)
            val adapter = requireNotNull(StorageAccess.restore(type, CompilerValue.Typed(closed.type, closed.value),
                symbol.name, lowering.types))
            adapter.symbol = symbol
            adapter.isConst = !symbol.mutable
            function.scope.putVar(symbol.name, adapter, true)
            lowering.declarationSites[symbol.id]?.let { StructuredBindings.publish(it, function, adapter) }
            continue
        }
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
        adapter.nullable = lowering.declarationSites[symbol.id]?.QUEST() != null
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
