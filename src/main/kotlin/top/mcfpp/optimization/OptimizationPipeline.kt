package top.mcfpp.optimization

import top.mcfpp.Project
import top.mcfpp.analysis.*
import top.mcfpp.backend.SchedulerRuntime
import top.mcfpp.command.Command
import top.mcfpp.command.CommandTag
import top.mcfpp.command.Comment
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
import java.util.Collections
import java.util.IdentityHashMap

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
            body.parameters.size != function.normalParams.size
        }.mapTo(hashSetOf()) { it.declarationId }
        val scalar = graph.filter { (id, ir) -> id !in stackFrames && analysis.effects[id]?.unknown == false &&
            (id !in analysis.recursive || !Project.config.debugInfo && ir.externalRoots.isEmpty()) &&
            ir.declarations.values.all { it.declaredType in scalars } && ir.blocks.all { block -> block.instructions.all {
                it is Instruction.Declare || it is Instruction.Read || it is Instruction.Write || it is Instruction.Binary ||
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

    /** One prepared module owns these summaries; scalar passes only replace their local IR. */
    class Module(
        val graph: Map<SymbolId, TypedIR>,
        val targets: Map<SymbolId, Function>,
        val summarize: (Instruction.Call, List<FlowAnalysis.Snapshot>) -> ReturnTypeAnalysis.Summary,
    ) {
        val program by lazy { ProgramAnalysis(graph) }
        val estimator by lazy { TypedMinecraftCost(graph, targets) }
    }

    fun optimize(function: Function, ir: TypedIR, initial: FlowFacts,
                 observable: Set<SymbolId>, shared: Module): TypedIR {
        val config = Project.config.optimization.let {
            if (top.mcfpp.CompileSettings.foldIRConstants) it else it.copy(disabledPasses = it.disabledPasses + PassIds.CONSTANTS)
        }
        val analyses = AnalysisManager()
        val names = if (Project.config.irOutputPath == null) emptyMap() else
            FunctionInventory.all().associate { it.declarationId to it.namespaceID.toString() }
        val module = shared.graph
        val context = PassContext(config, initial, module, analyses, trace = { id, before, after ->
            if (Project.config.irOutputPath != null) function.optimizationTrace += buildString {
                appendLine("pass $id | changed=${before != after}")
                appendLine("before\n${IrTextDump.render(before, names)}")
                appendLine("after\n${IrTextDump.render(after, names)}")
            }
        }).apply {
            callSummary = shared.summarize
            resolveTarget = shared.targets::get
        }
        val inline = config.enabled(PassIds.INLINE, 2)
        val passes = scalarPasses(observable)
        val foldClosedCalls = inline && canEvaluateConstantCalls(config)
        val manager = PassManager(passes)
        // A closed record call can be evaluated before inlining gives its parameters runtime storage.
        var result = if (foldClosedCalls) PassManager(passes + ConstantScalarCalls(beforeInlining = true)).simplify(ir, context)
            else manager.simplify(ir, context)
        if (inline) {
            val pass = AutomaticInlining(module, observable, shared.estimator, names, shared.program)
            val before = result
            result = pass.run(result, context)
            if (result != before) context.analyses.invalidate(pass.invalidates)
            context.trace(pass.id, before, result)
            result = if (foldClosedCalls) PassManager(passes + ConstantScalarCalls()).simplify(result, context)
                else manager.simplify(result, context)
        }
        // Provider selection must see the final use counts and cannot precede inlining.
        result = PassManager(listOf(NumberProviderFusion())).run(result, context)
        IRVerifier.verify(result)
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
            if (invalid.isNotEmpty()) do {
                var changed = false
                for (function in functions) if (function.declarationId !in invalid && function.typedIR?.blocks?.any { block ->
                    block.instructions.any {
                        when (it) {
                            is Instruction.Call -> it.declaration in invalid
                            is Instruction.ReferenceRead -> it.callback in invalid
                            else -> false
                        }
                    }
                } == true) changed = invalid.add(function.declarationId) || changed
            } while (changed)
            pending.forEach { function ->
                val generate = function.pendingBackend!!
                function.pendingBackend = null
                if (function.declarationId !in invalid) generate()
            }
        }
    }

    /** Command text is the cache key because stage hooks can mutate commands in place. */
    class LoweredCommands {
        private val instructions = hashMapOf<String, MinecraftInstruction>()
        fun lower(text: String): MinecraftInstruction = instructions.getOrPut(text) { MinecraftLowering.lower(text) }
    }

    /** Publish the region and native result rewrites that determine runtime dependencies. */
    fun prepareRuntimeLink(): LoweredCommands = LoweredCommands().also { optimizeCommands(it, cleanup = false) }

    /** Last common boundary, including bodies and commands added by initialization or stage hooks. */
    fun finish(commands: LoweredCommands = LoweredCommands()) {
        emitPendingBodies()
        optimizeCommands(commands, cleanup = true)
    }

    private fun optimizeCommands(commands: LoweredCommands, cleanup: Boolean) {
        // Local declarations are discovered first. One runtime target owns one command body.
        val functions = FunctionInventory.all().distinctBy { it.namespaceID.toString() }
        val config = Project.config.optimization
        val contextOptimization = !Project.config.debugInfo && config.enabled(PassIds.CONTEXTS)
        val original = functions.associate { function -> function.namespaceID.toString() to
            function.commands.map { commands.lower(it.analyze()) }
        }
        val lowered = if (!Project.config.debugInfo && cleanup && config.enabled(PassIds.DEAD)) {
            val descriptors = functions.mapNotNull { function ->
                val indices = function.commands.indices.filter {
                    function.commands[it].hasTag(CommandTag.REFERENCE_DESCRIPTOR_ASSIGNMENT)
                }.toSet()
                if (indices.isEmpty()) null else function.namespaceID.toString() to indices
            }.toMap()
            DeadReferenceDescriptors.run(original, Project.macroFunction, descriptors)
        } else original
        val deadResults = !Project.config.debugInfo && config.enabled(PassIds.DEAD) && functions.any { it.nativeResultSlots.isNotEmpty() }
        val independentCalls = if (deadResults) MinecraftFrameObservations(lowered, lower = commands::lower)
            .frameIndependentCalls() else emptySet()
        val inputs = functions.associate { function ->
            val id = function.namespaceID.toString()
            id to if (deadResults) DeadCommandResults.run(lowered.getValue(id), function.nativeResultSlots, independentCalls) else lowered.getValue(id)
        }
        val fusion = if (contextOptimization) ContextRegionFusion.run(functions, inputs, commands::lower)
            else ContextFusionResult(inputs, Project.macroFunction.toMap())
        val regions = if (!Project.config.debugInfo && cleanup && config.enabled(PassIds.COMMANDS)) {
            val nativeProviders = FloatProviders.enabled && config.enabled(PassIds.PROVIDERS)
            val copies = TemporaryCopies.module(fusion.functions, fusion.macros.values, scalarReturns(functions),
                nativeProviders = nativeProviders,
                staticFloatFrames = if (nativeProviders) staticFloatFrames(functions) else emptyMap())
            ScoreReadCallbacks.forward(functions, copies, fusion.macros.values)
        } else fusion.functions
        if (contextOptimization) Project.macroFunction.putAll(fusion.macros)
        if (Project.config.irOutputPath != null) functions.forEach { function ->
            val id = function.namespaceID.toString()
            if (regions[id] != inputs[id]) function.optimizationTrace += buildString {
                appendLine("pass ${PassIds.CONTEXTS} | changed=true")
                appendLine("before\n${inputs.getValue(id).joinToString("\n") { it.render() }}")
                appendLine("after\n${regions.getValue(id).joinToString("\n") { it.render() }}")
            }
        }
        val pruned = contextOptimization && ContextRegionFusion.prune(functions, regions, commands::lower)
        val loopBodies = if (!Project.config.debugInfo && cleanup && config.enabled(PassIds.CONTROL))
            LoopReturns.inlineTerminalBranches(functions, regions, fusion.macros.values) else regions
        val forwarded = if (!Project.config.debugInfo && cleanup && config.enabled(PassIds.COMMANDS))
            TemporaryCopies.afterLoopInlining(loopBodies, regions, fusion.macros) else loopBodies
        val scheduler = if (!Project.config.debugInfo && cleanup && config.enabled(PassIds.FRAMES) &&
            Project.config.resourceOverrides.none { it.endsWith(".mcfunction") }) SchedulerRuntime.current.nativeTickBody() else null
        val framePlanned = if (scheduler != null) SchedulerFrameElision.run(forwarded, scheduler) else forwarded
        // Both SNBT command text and direct NBT text interpretation arrived with heterogeneous lists.
        val nativeTextComponents = TargetCapabilities.forVersion(Project.config.version)?.heterogeneousLists == true
        val textCalls = if (cleanup && config.enabled(PassIds.COMMANDS) && canEvaluateConstantCalls(config) && nativeTextComponents) {
            val builders = functions.filter { it.returnType == MCFPPBaseType.JsonText && it.backendValid != false }
                .mapTo(hashSetOf()) { it.namespaceID.toString() }
            LiteralTextCalls(forwarded, builders)
        } else null
        val retained = if (pruned || loopBodies.size < regions.size) Collections.newSetFromMap(IdentityHashMap<Function, Boolean>()).apply {
            addAll(FunctionInventory.all())
        } else null
        for (function in functions) {
            if (retained != null && function !in retained) continue
            val body = framePlanned.getValue(function.namespaceID.toString())
            val input = textCalls?.run(body) ?: body
            val planned = if (cleanup && config.enabled(PassIds.FRAMES)) MinecraftFramePlanning.run(input,
                removeLocalWrites = !Project.config.debugInfo && config.enabled(PassIds.DEAD) &&
                    !function.hasRequiredFrameStorage(),
                inlineStoredText = nativeTextComponents && config.enabled(PassIds.COMMANDS) && config.enabled(PassIds.CONSTANTS) &&
                    top.mcfpp.CompileSettings.foldIRConstants) else input
            val output = if (cleanup && config.enabled(PassIds.COMMANDS)) {
                val cleaned = MinecraftCleanup.run(planned)
                if (Project.config.debugInfo) cleaned else FrameLiterals.run(cleaned)
            } else planned
            function.minecraftIR = output
            if (Project.config.debugInfo) continue
            // Preserve comment levels and the provenance of surviving literal assignments for the linker.
            val annotatedCommands = function.commands.filter {
                it is Comment || it.hasTag(CommandTag.SCORE_LITERAL_ASSIGNMENT) ||
                    it.hasTag(CommandTag.REFERENCE_DESCRIPTOR_ASSIGNMENT)
            }
                .associateBy { it.toString() }
            function.commands.clear()
            output.forEach { function.commands.add(annotatedCommands[it.render()] ?: Command(it.render())) }
        }
        Project.macroFunction.replaceAll { _, body ->
            val ir = body.lines().map(commands::lower)
            (if (cleanup && Project.config.optimization.enabled(PassIds.COMMANDS)) MinecraftCleanup.run(ir) else ir).joinToString("\n") { it.render() }
        }
    }

    private fun scalarReturns(functions: List<Function>): Map<String, MinecraftLocation.Score> = buildMap {
        for (function in functions) {
            if (!function.optimizedScalar || !function.bodyCompiled || function.backendValid != true) continue
            val objective = when (function.returnType) {
                MCFPPBaseType.Int -> "mcfpp_default"
                MCFPPBaseType.Bool -> "mcfpp_boolean"
                else -> continue
            }
            val binding = function.returnVar.storageBinding ?: continue
            if (binding.data.facts.read(binding.place)?.state != ValueState.INITIALIZED) continue
            put(function.namespaceID.toString(), MinecraftLocation.Score(scoreName(function, "\$return"), objective))
        }
    }

    private fun staticFloatFrames(functions: List<Function>): Map<String, MinecraftLocation.Nbt> = buildMap {
        for (function in functions) {
            if (function.returnType != MCFPPBaseType.Float || function.backendValid != true) continue
            val frame = staticFrame(function) ?: continue
            val storage = (frame.source as StorageSource).storage
            put(function.namespaceID.toString(), MinecraftLocation.Nbt("storage", storage, frame.pathToCommandPart().toString()))
        }
    }
}

/** Provisional lowering uses the same Minecraft cost classifier as emitted command IR. */
internal class TypedMinecraftCost(
    private val functions: Map<SymbolId, TypedIR>,
    private val targets: Map<SymbolId, Function> = emptyMap(),
) : InlineCostEstimator {
    private val calls = functions.mapValues { (_, body) -> body.blocks.flatMap { block ->
        block.instructions.filterIsInstance<Instruction.Call>().map { it.declaration }
    } }
    private val recursive = graphComponents(functions.keys) { calls[it].orEmpty() }
        .filter { it.size > 1 || it.single() in calls[it.single()].orEmpty() }.flatten().toSet()

    override fun cost(ir: TypedIR, model: CommandCostModel): Double {
        val estimator = MinecraftCostEstimator(model)
        val completed = hashMapOf<SymbolId, Double>()
        lateinit var estimate: (TypedIR) -> Double
        estimate = { body ->
            val macroFunction = body.blocks.any { block -> block.instructions.any {
                it is Instruction.RawCommand && it.literal?.trimStart()?.startsWith('$') == true
            } }
            fun ordinary(weight: Double = model.command, count: Int = 1) =
                count * (weight + if (macroFunction) model.macroFunctionCommand else 0.0)
            fun command(text: String) = estimator.cost(MinecraftLowering.lower(text)) +
                if (macroFunction && !text.trimStart().startsWith('$')) model.macroFunctionCommand else 0.0
            fun instruction(i: Instruction): Double = when (i) {
            is Instruction.Declare, is SourceMark -> 0.0
            is Instruction.Read -> if (i.type in setOf(MCFPPBaseType.Int.typeId, MCFPPBaseType.Bool.typeId)) command("scoreboard players operation result temporary = source temporary") else ordinary(model.storage)
            is Instruction.Write -> if (i.value.type in setOf(MCFPPBaseType.Int.typeId, MCFPPBaseType.Bool.typeId)) ordinary() else ordinary(model.storage)
            is Instruction.Binary -> ordinary(count = if (i.operation in setOf("+", "-", "*", "&&")) 2 else 3)
            is Instruction.EnumProjection -> {
                val descriptor = body.boundTypes[i.value.type] as top.mcfpp.type.MCFPPEnumType
                val commands = if (i.field == EnumField.DATA) 1 else 2 + 3 * descriptor.enum.members.size
                ordinary(model.storage, commands)
            }
            is Instruction.StaticRead, is Instruction.StaticWrite -> ordinary(model.storage)
            is Instruction.TextStyleRead, is Instruction.Elvis -> ordinary(model.storage, 2)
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
