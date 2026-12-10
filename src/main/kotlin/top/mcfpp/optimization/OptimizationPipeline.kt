package top.mcfpp.optimization

import top.mcfpp.Project
import top.mcfpp.analysis.*
import top.mcfpp.backend.SchedulerRuntime
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.command.FloatProviders
import top.mcfpp.command.TargetCapabilities
import top.mcfpp.io.FunctionInventory
import top.mcfpp.io.IrTextDump
import top.mcfpp.lib.NBTPath
import top.mcfpp.lib.StorageSource
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.Function.Companion.OwnerType
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.optimization.mir.*

internal object OptimizationPipeline {
    private val scalars get() = setOf(MCFPPBaseType.Int.typeId, MCFPPBaseType.Bool.typeId)

    /** Resource overrides may replace a generated branch helper as well as a declared function. */
    fun canEvaluateConstantCalls(config: OptimizationConfig = Project.config.optimization): Boolean =
        !Project.config.debugInfo && top.mcfpp.CompileSettings.foldIRConstants &&
            config.enabled(PassIds.CONSTANTS) && config.enabled(PassIds.INLINE, 2) &&
            Project.config.resourceOverrides.none { it.endsWith(".mcfunction") }

    fun conventions(module: Module, functions: Collection<Function>) {
        val config = Project.config.optimization
        if (!config.enabled(PassIds.FRAMES)) return
        val graph = module.graph
        val analysis = module.program
        // Bound context parameters use the existing callback frame without a runtime slot.
        val stackFrames = functions.filter { function ->
            val body = graph[function.declarationId] ?: return@filter false
            body.parameters.size != function.normalParams.size ||
                (function.scope as? top.mcfpp.analysis.lambda.LambdaCaptureScope)?.usesParentEnvironment() == true
        }.mapTo(hashSetOf()) { it.declarationId }
        val scalar = graph.filter { (id, ir) -> id !in stackFrames && analysis.effects[id]?.unknown == false &&
            (id !in analysis.recursive || !Project.config.debugInfo && ir.externalRoots.isEmpty()) &&
            ir.declarations.values.all { it.declaredType in scalars } && ir.blocks.all { block -> block.instructions.all {
                    it is SourceMark || it is Instruction.Declare || it is Instruction.Read || it is Instruction.Write || it is Instruction.Binary ||
                    it is Instruction.Call && (it.returnType in scalars || it.returnType == MCFPPPrivateType.Void.typeId) ||
                    it is Instruction.RawCommand && it.effect != Effect.Unknown
            } } }.keys.toMutableSet()
        do {
            val changed = scalar.removeAll { id -> analysis.calls[id].orEmpty().any { it !in scalar } }
        } while (changed)
        for (function in functions) if (function.declarationId in graph) {
            function.optimizedRegisters = analysis.effects[function.declarationId]?.unknown == false
            function.optimizedScalar = function.declarationId in scalar &&
                (function.returnType.typeId in scalars || function.returnType == MCFPPPrivateType.Void)
            function.optimizedStaticFrame = if (function.declarationId !in stackFrames &&
                function.ownerType == OwnerType.NONE && !function.optimizedScalar &&
                function.declarationId !in analysis.recursive &&
                analysis.effects[function.declarationId]?.unknown == false) function.namespaceID.toString() else null
        }
    }

    fun staticFrame(function: Function): NBTPath? = function.optimizedStaticFrame?.let {
        NBTPath(StorageSource("mcfpp:frames")).memberIndex(StorageAccess.quotedKey(it))
    }

    private val scoreNameUnsafe = Regex("[^\\p{L}\\p{Nd}_]")
    private val inlineName = Regex("""^\${'$'}inline_[0-9]+_""")

    private fun scoreLabel(name: String, limit: Int): String =
        name.replace(scoreNameUnsafe, "_").take(limit).dropLastWhile(Char::isHighSurrogate).ifEmpty { "_" }

    /** Keep the source label visible and reserve room for the full owner and declaration IDs. */
    fun scoreName(function: Function, name: String, symbol: Symbol? = null): String {
        if (!function.optimizedRegisters) return function.prefix + name
        val owner = function.declarationId.value.toULong().toString(36)
        val suffix = if (symbol == null) owner else "$owner.${symbol.id.value.toULong().toString(36)}"
        val label = (symbol?.name?.replaceFirst(inlineName, "") ?: name).removePrefix("$")
        val available = 40 - suffix.length - 2
        val scope = scoreLabel(function.identifier, minOf(16, available / 2))
        return "$scope.${scoreLabel(label, available - scope.length)}.$suffix"
    }

    /** Score slots belonging to compiler-generated declarations, including inlined macro locals. */
    fun privateLocalScores(functions: List<Function>): Set<MirLocation.Score> = buildSet {
        for (function in functions) {
            val ir = function.optimizedIR ?: continue
            for (symbol in ir.declarations.values) {
                if (!symbol.compilerTemporary || symbol.id in ir.externalRoots || symbol.id in ir.parameters) continue
                val objective = when (symbol.declaredType) {
                    MCFPPBaseType.Int.typeId -> "mcfpp_default"
                    MCFPPBaseType.Bool.typeId -> "mcfpp_boolean"
                    else -> continue
                }
                add(MirLocation.Score(scoreName(function, symbol.name, symbol), objective))
            }
        }
    }

    /** One prepared module owns these summaries; scalar passes only replace their local IR. */
    class Module(
        val graph: Map<SymbolId, TypedIR>,
        val targets: Map<SymbolId, Function>,
        val summarize: (Instruction.Call, List<FlowAnalysis.Snapshot>) -> ReturnTypeAnalysis.Summary,
    ) {
        val program by lazy { ProgramAnalysis(graph) }
        val estimator by lazy { TypedMinecraftCost(graph, targets) }
        val providerBodies by lazy {
            NumberProviderBodies(Project.config.resourceOverrides.none { it.endsWith(".mcfunction") })
        }
        val functionNames by lazy { targets.mapValues { it.value.namespaceID.toString() } }
    }

    fun optimize(function: Function, ir: TypedIR, initial: FlowFacts,
                 observable: Set<SymbolId>, shared: Module): TypedIR {
        val config = Project.config.optimization.let {
            if (top.mcfpp.CompileSettings.foldIRConstants) it else it.copy(disabledPasses = it.disabledPasses + PassIds.CONSTANTS)
        }
        val names = if (Project.config.irOutputPath == null) emptyMap() else
            shared.functionNames
        val module = shared.graph
        val context = PassContext(config, initial, module, trace = { id, before, after ->
            if (Project.config.irOutputPath != null) function.optimizationTrace += buildString {
                appendLine("pass $id | changed=${before != after}")
                appendLine("before\n${IrTextDump.render(before, names)}")
                appendLine("after\n${IrTextDump.render(after, names)}")
            }
        }, resolveTarget = shared.targets::get, callSummary = shared.summarize)
        val inline = config.enabled(PassIds.INLINE, 2)
        val passes = scalarPasses(observable)
        val foldClosedCalls = inline && canEvaluateConstantCalls(config)
        val manager = PassManager(passes)
        val providers = NumberProviderFusion(shared.providerBodies)
        // A closed record call can be evaluated before inlining gives its parameters runtime storage.
        var result = if (foldClosedCalls) PassManager(passes + ConstantScalarCalls(beforeInlining = true)).simplify(ir, context)
            else manager.simplify(ir, context)
        if (FloatProviders.enabled && !Project.config.debugInfo &&
            config.enabled(PassIds.PROVIDERS) && config.enabled(PassIds.COPIES)) {
            val before = result
            val preFused = NumberProviderConditionals(result, context, shared.providerBodies).run()
            if (preFused !== result) {
                result = if (config.enabled(PassIds.CONTROL)) ControlFlowSimplification().run(preFused, context) else preFused
                context.invalidateAnalyses()
                context.trace(PassIds.PROVIDERS, before, result)
            }
        }
        if (inline) {
            val pass = AutomaticInlining(module, observable, shared.estimator, names, shared.program)
            val before = result
            result = pass.run(result, context)
            if (result != before) context.invalidateAnalyses()
            context.trace(pass.id, before, result)
            result = if (foldClosedCalls) PassManager(passes + ConstantScalarCalls()).simplify(result, context)
                else manager.simplify(result, context)
        }
        if (!Project.config.debugInfo && config.enabled(PassIds.LIST_FUSION, 2)) {
            // Exported scope adapters also include ordinary source locals. Opaque operations can
            // observe their frame addresses; otherwise only explicit runtime bindings escape.
            val exposed = if (result.blocks.any { it.instructions.any(::opaqueToListFusion) }) observable
                else observable.filterTo(hashSetOf()) { result.declarations[it]?.forceRuntime == true }
            val fusion = PassManager(listOf(ListFusion(exposed)))
            while (true) {
                val next = fusion.run(result, context)
                if (next === result) break
                result = manager.simplify(next, context)
            }
        }
        // Ordinary provider selection uses the final arithmetic and value-use counts.
        result = PassManager(listOf(providers)).run(result, context)
        IRVerifier.verify(result, function.returnType)
        function.optimizedIR = result
        return result
    }

    fun emitPendingBodies() {
        while (true) {
            val functions = FunctionInventory.all()
            val pending = functions.filter { it.pendingBackend != null }
            if (pending.isEmpty()) break
            // Validation completes for the module before deferred bodies are emitted. Inlining
            // may have cloned a forward target before its diagnostic was published; inspect the
            // semantic call graph so that this cannot lower an invalid body into its callers.
            val invalid = functions.filter { it.backendValid == false }.mapTo(hashSetOf()) { it.declarationId }
            if (invalid.isNotEmpty()) {
                val callers = hashMapOf<SymbolId, MutableSet<SymbolId>>()
                for (function in functions) for (block in function.typedIR?.blocks.orEmpty()) {
                    for (instruction in block.instructions) {
                        val callee = when (instruction) {
                            is Instruction.Call -> instruction.declaration
                            is Instruction.ReferenceRead -> instruction.callback
                            else -> continue
                        }
                        callers.getOrPut(callee, ::hashSetOf).add(function.declarationId)
                    }
                }
                val pendingInvalid = ArrayDeque(invalid)
                while (pendingInvalid.isNotEmpty()) for (caller in callers[pendingInvalid.removeFirst()].orEmpty()) {
                    if (invalid.add(caller)) pendingInvalid.addLast(caller)
                }
            }
            pending.forEach { function ->
                val generate = function.pendingBackend!!
                function.pendingBackend = null
                if (function.declarationId !in invalid) generate()
            }
        }
    }

    /** Publish the region and native result rewrites that determine runtime dependencies. */
    fun prepareRuntimeLink(): LinkedMirProgram.Lowering = CompilationSession.currentState.mirLowering.also {
        optimizeCommands(it, cleanup = false)
    }

    /** Last common boundary, including bodies and commands added by initialization or stage hooks. */
    fun finish(lowering: LinkedMirProgram.Lowering = CompilationSession.currentState.mirLowering) {
        emitPendingBodies()
        optimizeCommands(lowering, cleanup = true)
    }

    private fun optimizeCommands(lowering: LinkedMirProgram.Lowering, cleanup: Boolean) {
        val functions = FunctionInventory.all().distinctBy { it.namespaceID.toString() }
        val config = Project.config.optimization
        val debug = Project.config.debugInfo
        val contexts = !debug && config.enabled(PassIds.CONTEXTS)
        val dead = !debug && config.enabled(PassIds.DEAD)
        val commands = cleanup && config.enabled(PassIds.COMMANDS)
        val frames = config.enabled(PassIds.FRAMES)
        val hasResults = dead && functions.any { it.nativeResultSlots.isNotEmpty() }
        if (!cleanup && !contexts && !hasResults) return
        val macros = Project.macroFunction.keys.associateWith { top.mcfpp.command.macroResourceId(it) }
        val macroIds = macros.values.toSet()
        val program = LinkedMirProgram.fromResources(buildMap {
            functions.forEach { put(LinkedMirProgram.functionPath(it.namespaceID.toString()), lowering.function(it)) }
            macros.forEach { (name, id) -> put(LinkedMirProgram.functionPath(id), lowering.macro(Project.macroFunction.getValue(name))) }
        })
        if (hasResults) {
            val analysis = program.analysis
            val independent = analysis.frameIndependentCalls()
            for (function in functions) if (function.nativeResultSlots.isNotEmpty()) {
                val id = function.namespaceID.toString()
                program.replace(id, MirDeadCommandResults.run(program.bodies.getValue(id), function.nativeResultSlots, analysis, independent))
            }
        }
        val traceInput = if (Project.config.irOutputPath != null) program.bodies.toMap() else emptyMap()
        if (contexts && config.enabled(PassIds.COPIES)) {
            val externalInputs = Project.config.dataPath?.let { java.nio.file.Files.isDirectory(it) } == true ||
                Project.config.includes.isNotEmpty() || Project.config.packs.isNotEmpty()
            MirBranchConditions.run(program, functions, externalInputs, macroIds)
        }
        if (contexts) MirContextRegionFusion.run(functions, program, frames)
        fun macroText() = macroIds.map { id ->
            (program.resource(LinkedMirProgram.functionPath(id)) as LinkedMirProgram.Resource.FunctionBody).render()
        }
        if (commands && !debug) {
            val nativeProviders = FloatProviders.enabled && config.enabled(PassIds.PROVIDERS)
            val original = program.bodies.filterKeys { it !in macroIds }
            val macroBodies = macroText()
            val copies = MirCopyPropagation.module(original, macroBodies, scalarReturns(functions),
                nativeProviders = nativeProviders,
                staticFloatFrames = if (nativeProviders) staticFloatFrames(functions) else emptyMap())
            program.replaceAll(copies)
            MirCopyPropagation.forwardScoreReadCallbacks(program, functions)
            MirScoreReadStores.combine(program)
            if (config.enabled(PassIds.INLINE, 2) && frames) MirReferenceCalls.run(program, functions)
        }
        if (dead && cleanup) MirDeadReferenceDescriptors.run(program)
        for (function in functions) {
            val id = function.namespaceID.toString()
            val before = traceInput[id] ?: continue
            val after = program.bodies.getValue(id)
            if (before != after) function.optimizationTrace += buildString {
                appendLine("pass ${PassIds.CONTEXTS} | changed=true")
                appendLine("before\n${before.joinToString("\n", transform = MirCodec::render)}")
                appendLine("after\n${after.joinToString("\n", transform = MirCodec::render)}")
            }
        }
        if (contexts) MirContextRegionFusion.prune(functions, program)
        val regions = if (!debug && cleanup && config.enabled(PassIds.CONTROL)) program.bodies.toMap() else emptyMap()
        if (regions.isNotEmpty()) {
            MirLoopReturns.inlineTerminalBranches(functions, program)
            if (commands) forwardLoopCopies(program, regions)
        }
        val scheduler = if (!debug && cleanup && frames && Project.config.resourceOverrides.none { it.endsWith(".mcfunction") })
            SchedulerRuntime.current.nativeTickBody() else null
        if (scheduler != null) MirFramePlanning.elideScheduler(program, scheduler)
        val nativeText = TargetCapabilities.forVersion(Project.config.version)?.heterogeneousLists == true
        for (function in functions) {
            val id = function.namespaceID.toString()
            if (id !in program.bodies) continue
            if (cleanup && frames) MirFramePlanning.planEntry(program, id, dead && !function.hasRequiredFrameStorage(),
                nativeText && commands && config.enabled(PassIds.CONSTANTS) && top.mcfpp.CompileSettings.foldIRConstants)
            if (commands) MirDeadStoreAndLoad.run(program, setOf(id))
            val planned = program.bodies.getValue(id)
            val output = if (commands && !debug) MirFramePlanning.seedLiterals(planned,
                seedStaticFrames = top.mcfpp.CompileSettings.foldIRConstants && config.enabled(PassIds.CONSTANTS)) else planned
            function.mirBody = output
            if (!debug) {
                function.commands.clear()
                output.forEach { function.commands.add(lowering.publish(it)) }
            }
        }
        for ((name, id) in macros) {
            if (commands) MirDeadStoreAndLoad.run(program, setOf(id))
            val body = program.resource(LinkedMirProgram.functionPath(id)) as LinkedMirProgram.Resource.FunctionBody
            Project.macroFunction[name] = lowering.publishMacro(body)
        }
    }

    fun forwardLoopCopies(program: LinkedMirProgram, before: Map<String, List<MirStatement>>) {
        if (program.bodies.size >= before.size) return
        MirCopyPropagation.forwardLoopCopies(program, before)
    }

    private fun scalarReturns(functions: List<Function>): Map<String, MirLocation.Score> = buildMap {
        for (function in functions) {
            if (!function.optimizedScalar || !function.bodyCompiled || function.backendValid != true) continue
            val objective = when (function.returnType) {
                MCFPPBaseType.Int -> "mcfpp_default"
                MCFPPBaseType.Bool -> "mcfpp_boolean"
                else -> continue
            }
            val binding = function.returnVar.storageBinding ?: continue
            if (binding.data.facts.read(binding.place)?.state != ValueState.INITIALIZED) continue
            put(function.namespaceID.toString(), MirLocation.Score(scoreName(function, "\$return"), objective))
        }
    }

    private fun staticFloatFrames(functions: List<Function>): Map<String, MirLocation.Nbt> = buildMap {
        for (function in functions) {
            if (function.returnType != MCFPPBaseType.Float || function.backendValid != true) continue
            val frame = staticFrame(function) ?: continue
            val storage = (frame.source as StorageSource).storage
            val path = frame.toMirPath() ?: continue
            put(function.namespaceID.toString(), MirLocation.Nbt(MirLocation.NbtTarget.Storage(StorageId.normalize(storage)), path))
        }
    }
}

/** Provisional lowering uses the same Minecraft cost classifier as emitted command IR. */
internal class TypedMinecraftCost(
    private val functions: Map<SymbolId, TypedIR>,
    private val targets: Map<SymbolId, Function> = emptyMap(),
) : InlineCostEstimator {
    private val parsedCommands = hashMapOf<String, MirInstruction>()
    private val calls = functions.mapValues { (_, body) -> body.blocks.flatMap { block ->
        block.instructions.filterIsInstance<Instruction.Call>().map { it.declaration }
    } }
    private val recursive = graphComponents(functions.keys) { calls[it].orEmpty() }
        .filter { it.size > 1 || it.single() in calls[it.single()].orEmpty() }.flatten().toSet()

    override fun cost(ir: TypedIR, model: CommandCostModel): Double {
        val estimator = MirCostEstimator(model)
        val completed = hashMapOf<SymbolId, Double>()
        lateinit var estimate: (TypedIR) -> Double
        estimate = { body ->
            val macroFunction = body.blocks.any { block -> block.instructions.any {
                it is Instruction.RawCommand && it.literal?.trimStart()?.startsWith('$') == true
            } }
            fun ordinary(weight: Double = model.command, count: Int = 1) =
                count * (weight + if (macroFunction) model.macroFunctionCommand else 0.0)
            fun command(text: String) = estimator.cost(parsedCommands.getOrPut(text) { MirCodec.parse(text).op }) +
                if (macroFunction && !text.trimStart().startsWith('$')) model.macroFunctionCommand else 0.0
            fun instruction(i: Instruction): Double = when (i) {
            is Instruction.Declare, is SourceMark -> 0.0
            is Instruction.Read -> if (i.type in setOf(MCFPPBaseType.Int.typeId, MCFPPBaseType.Bool.typeId)) command("scoreboard players operation result temporary = source temporary") else ordinary(model.storage)
            is Instruction.Write -> if (i.value.type in setOf(MCFPPBaseType.Int.typeId, MCFPPBaseType.Bool.typeId)) ordinary() else ordinary(model.storage)
            is Instruction.Binary -> ordinary(count = if (i.operation in setOf("+", "-", "*", "&&")) 2 else 3)
            is Instruction.EnumProjection -> {
                val descriptor = top.mcfpp.type.TypeCompositions.runtimeBase(body.boundTypes.getValue(i.value.type)) as top.mcfpp.type.MCFPPEnumType
                val commands = if (i.field == EnumField.DATA) 1 else 2 + 3 * descriptor.enum.members.size
                ordinary(model.storage, commands)
            }
            is Instruction.StaticRead, is Instruction.StaticWrite -> ordinary(model.storage)
            is Instruction.TextStyleRead, is Instruction.Elvis -> ordinary(model.storage, 2)
            is VectorOperation -> when (i.operator) {
                "==", "!=" -> ordinary()
                "length" -> ordinary(model.storage)
                else -> ordinary(model.storage, 1 + i.vector.dimension)
            }
            is Instruction.Call -> {
                val callee = functions[i.declaration]
                // Recursive iteration counts are unknown, just like loop iteration counts below.
                // Count dispatch/transfers, never enumerate paths through a recursive component.
                val body = if (callee != null && i.declaration !in recursive)
                    completed.getOrPut(i.declaration) { estimate(callee) } else 0.0
                val target = targets[i.declaration]
                val transfers = if (target?.optimizedScalar == true)
                    ordinary(count = i.arguments.size + if (i.result != null) 1 else 0)
                else ordinary(model.storage, i.arguments.size * 2 + (if (i.result != null) 3 else 0) +
                    (if (target?.optimizedStaticFrame == null) 2 else 0) + (if (i.receiver != null) 2 else 0) +
                    (if (i.receiverDestination != null) 1 else 0))
                ordinary() + transfers + body
            }
            is Instruction.RawCommand -> i.literal?.let(::command)
                ?: ordinary(model.storage, i.arguments.size) + ordinary(model.macroFunctionCommand)
            else -> ordinary(model.storage)
        }
            val blocks = body.blocks.associateBy { it.id }
            val components = graphComponents(blocks.keys) { blocks.getValue(it).terminator.successors() }
            val componentOf = components.flatMapIndexed { index, ids -> ids.map { it to index } }.toMap()
            val costs = DoubleArray(components.size)
            // Components arrive dependency-first. Charge one static copy of each loop block
            // so calls repeated inside a loop still have a cost when its trip count is unknown.
            components.forEachIndexed { index, ids ->
                val own = ids.sumOf { id ->
                    val block = blocks.getValue(id)
                    val returned = (block.terminator as? Terminator.Return)?.value
                    val exitCost = if (returned == null) 0.0 else
                        if (returned.type in setOf(MCFPPBaseType.Int.typeId, MCFPPBaseType.Bool.typeId)) ordinary() else ordinary(model.storage)
                    val dispatch = when (val terminator = block.terminator) {
                        is Terminator.Jump -> ordinary()
                        is Terminator.Branch, is Terminator.PresenceBranch, is Terminator.ScoreBranch -> ordinary(count = 2)
                        is Terminator.Return -> if (returned != null || terminator.commandStatus != null) ordinary() else 0.0
                        else -> 0.0
                    }
                    block.instructions.sumOf(::instruction) + exitCost + dispatch
                }
                val tail = ids.asSequence().flatMap { blocks.getValue(it).terminator.successors().asSequence() }
                    .map { componentOf.getValue(it) }.filter { it != index }.maxOfOrNull { costs[it] } ?: 0.0
                costs[index] = own + tail
            }
            costs[componentOf.getValue(body.entry)]
        }
        return estimate(ir)
    }
}
