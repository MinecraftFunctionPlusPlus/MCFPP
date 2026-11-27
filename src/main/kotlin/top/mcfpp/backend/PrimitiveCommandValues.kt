package top.mcfpp.backend

import top.mcfpp.Project
import top.mcfpp.analysis.*
import top.mcfpp.analysis.PrimitiveTypes.any
import top.mcfpp.analysis.PrimitiveTypes.bool
import top.mcfpp.analysis.PrimitiveTypes.float
import top.mcfpp.analysis.PrimitiveTypes.int
import top.mcfpp.analysis.PrimitiveTypes.nbt
import top.mcfpp.command.Command
import top.mcfpp.command.CommandList
import top.mcfpp.command.FloatProviders
import top.mcfpp.command.ScoreComparison
import top.mcfpp.core.lang.MCFloat
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.Var
import top.mcfpp.lib.NBTPath
import top.mcfpp.lib.StorageSource
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.optimization.PassIds
import top.mcfpp.optimization.mir.*
import top.mcfpp.optimization.RuntimeValues
import top.mcfpp.optimization.references
import top.mcfpp.optimization.resultReferences
import top.mcfpp.type.*
import top.mcfpp.util.TempPool

/** Value locations, registers, and command operands used during backend emission. */
internal abstract class PrimitiveCommandValues(
    val function: Function,
    protected val bindings: PrimitiveBackendBindings,
    val ir: TypedIR,
    val facts: FlowAnalysis.Result,
    val typeFacts: FlowAnalysis.Result,
    val graph: Map<SymbolId, TypedIR>,
    protected val resolveFunction: (SymbolId) -> Function,
) : PrimitiveMirCommands() {
    protected var blockId = 0
    protected val mirLowering get() = top.mcfpp.compiler.CompilationSession.currentState.mirLowering
    protected var scratchReferenced = false
    val materializedPlaces = hashSetOf<Place>()
    protected data class ScoreArgument(val source: Score, val delta: Int? = null)
    protected val results = mutableMapOf<Int, Score>()
    protected val nbtResults = mutableMapOf<Int, NBTPath>()
    private val fusedFloats = ir.blocks.flatMap { it.instructions }.filterIsInstance<Instruction.Binary>()
        .filter { it.result in ir.fusedFloatResults }.associateBy { it.result }
    private val conditionalFloats = ir.blocks.flatMap { it.instructions }.filterIsInstance<NumberProvider>()
        .filter { it.type == float }.associateBy { it.result }
    protected val viewResults = mutableMapOf<Int, ValueRef.TypedView>()
    protected val constants = mutableMapOf<Pair<TypeId, CompilerValue>, Score>()
    protected val symbols = bindings.symbols.values.associateBy { it.id } + ir.declarations
    protected val storageNames = ir.declarations.mapValues { it.value.name } + bindings.symbols.entries.associate { it.value.id to it.key }
    protected val types = bindings.types + ir.boundTypes
    protected val destinations = mutableMapOf(0 to function)
    protected val storagePlaces = hashSetOf<Place>()
    protected val initialized = hashSetOf<Place>()
    protected val scorePlaces = hashSetOf<Place>()
    private val liveAtCalls = top.mcfpp.optimization.ResultLiveness.atCalls(ir, facts.entries.keys)
    private val livePlacesAtCalls = top.mcfpp.optimization.StorageLiveness.atCalls(ir)
    protected val unmaterializedFloats = if (!Project.config.debugInfo && FloatProviders.enabled &&
        Project.config.optimization.enabled(PassIds.DEAD)) top.mcfpp.optimization.StorageLiveness.unobservedFloatConstants(ir)
    else emptySet()
    protected var callNumber = 0
    protected val program = top.mcfpp.optimization.ProgramAnalysis(graph)
    protected val optimizeSaves = Project.config.optimization.enabled(top.mcfpp.optimization.PassIds.SAVES)
    protected val staticFrame = top.mcfpp.optimization.OptimizationPipeline.staticFrame(function)
    protected val backendRuntime = ir.runtimeValues
    protected val optimizeCopies = Project.config.optimization.enabled(PassIds.COPIES)
    private val fuseBranchComparisons = !Project.config.debugInfo && Project.config.optimization.enabled(PassIds.COMMANDS) &&
        top.mcfpp.command.TargetCapabilities.forVersion(Project.config.version)?.functionReturnRun == true
    protected val comparisons = setOf("<", "<=", ">", ">=", "==", "!=")
    protected val destructiveArithmetic = setOf("+", "-", "*", "/", "%", "&&")
    protected val commutativeArithmetic = setOf("+", "*", "&&")
    protected val resultUses = ir.blocks.flatMap { block ->
        block.instructions.flatMap { it.references() } + when (val exit = block.terminator) {
            is Terminator.Return -> exit.value?.resultReferences().orEmpty()
            is Terminator.Branch -> exit.condition.resultReferences()
            else -> emptySet()
        }
    }.groupingBy { it }.eachCount()

    protected val scoreDestinations: Map<Int, Score> = buildMap {
        if (optimizeCopies) for (block in ir.blocks) for ((index, instruction) in block.instructions.withIndex()) {
            val (result, type) = when (instruction) {
                is Instruction.Binary -> instruction.result to instruction.type
                is NumberProvider -> instruction.result to instruction.type
                else -> continue
            }
            if (type !in setOf(int, bool) || resultUses[result] != 1) continue
            val next = nextExecutable(block, index)
            if (next is Instruction.Write && next.value == ValueRef.Result(type, result) &&
                top.mcfpp.optimization.RuntimeValues.scalarRoot(next.location, symbols)) put(result, place(next.place))
            val exit = block.terminator
            if (next == null && function.optimizedScalar && exit is Terminator.Return &&
                exit.value == ValueRef.Result(type, result)) put(result, returnScore(function))
        }
    }
    protected val reusableParameterScores: Map<Int, Score> = if (optimizeCopies && !Project.config.debugInfo &&
        function.optimizedScalar && function.isDerivedImplementation) {
        val liveAfter = top.mcfpp.optimization.StorageLiveness.afterArithmetic(ir)
        buildMap {
            for (block in ir.blocks) for ((index, instruction) in block.instructions.withIndex()) {
                if (instruction !is Instruction.Binary || instruction.operation !in destructiveArithmetic ||
                    instruction.result in scoreDestinations || resultUses[instruction.result] != 1) continue
                val previous = (index - 1 downTo 0).firstOrNull { block.instructions[it] !is SourceMark } ?: continue
                val read = block.instructions[previous] as? Instruction.Read ?: continue
                if (instruction.left != ValueRef.Result(read.type, read.result) || instruction.type != read.type ||
                    resultUses[read.result] != 1 || read.place.root !in ir.parameters || read.place.root in ir.externalRoots ||
                    symbols[read.place.root]?.forceRuntime != false || !RuntimeValues.scalarRoot(read.location, symbols)) continue
                if (liveAfter.getValue(block.id to index).any { it.overlaps(read.place) }) continue
                // The result borrows the parameter until the next consumer, before that slot can be written again.
                val next = nextExecutable(block, index) ?: continue
                val source = place(read.place)
                if (next is Instruction.Binary && scoreDestinations[next.result] == source) continue
                if (instruction.result in next.references()) put(instruction.result, source)
            }
        }
    } else emptyMap()
    protected fun frame(offset: Int = 0) = staticFrame ?: NBTPath.stack.intIndex(offset)
    protected fun calleeFrame(target: Function) = top.mcfpp.optimization.OptimizationPipeline.staticFrame(target) ?: NBTPath.stack.intIndex(0)
    protected fun returnScore(target: Function) = Score(top.mcfpp.optimization.OptimizationPipeline.scoreName(target, "\$return"), objective(target.returnType.typeId))

    protected fun nextExecutable(block: BasicBlock, position: Int): Instruction? {
        for (index in position + 1..block.instructions.lastIndex) {
            val instruction = block.instructions[index]
            if (instruction !is Instruction.Declare && instruction !is SourceMark) return instruction
        }
        return null
    }

    protected fun branchComparison(block: BasicBlock): Instruction.Binary? {
        if (!fuseBranchComparisons) return null
        val exit = block.terminator as? Terminator.Branch ?: return null
        val binary = block.instructions.lastOrNull { it !is Instruction.Declare && it !is SourceMark }
            as? Instruction.Binary ?: return null
        if (binary.operation !in comparisons || exit.condition != ValueRef.Result(bool, binary.result) ||
            resultUses[binary.result] != 1 || !runtime(exit.condition)) return null
        val type = binary.left.type
        return binary.takeIf { type == binary.right.type && (type == int || type == bool || type == float && FloatProviders.enabled) }
    }

    protected fun scoreComparison(instruction: Instruction.Binary): ExecuteClause {
        val left = instruction.left
        val right = instruction.right
        val operation = instruction.operation
        if (optimizeCopies && left.type == int && right.type == int) {
            val literalRight = ((right as? ValueRef.Constant)?.value as? CompilerValue.Integral)?.value?.toInt()
            val literalLeft = ((left as? ValueRef.Constant)?.value as? CompilerValue.Integral)?.value?.toInt()
            if (literalRight != null) ScoreComparison.matches(operation, literalRight) { score(left).mir }?.let { return it }
            if (literalLeft != null) ScoreComparison.matches(operation, literalLeft, literalOnLeft = true) {
                score(right).mir
            }?.let { return it }
        }
        val relation = if (operation == "==" || operation == "!=") "=" else operation
        return ExecuteClause.IfScoreCompare(operation == "!=", score(left).mir, relation, score(right).mir)
    }

    protected fun mayReuseRead(instruction: Instruction.Read, block: BasicBlock, position: Int, comparison: Instruction.Binary?): Boolean {
        if (!optimizeCopies || !RuntimeValues.scalarRoot(instruction.location, symbols)) return false
        val uses = resultUses[instruction.result] ?: return false
        if (uses > 1) return mayReuseRepeatedRead(instruction, block, position, uses)
        if (comparison != null && instruction.result in comparison.references()) {
            // Consecutive scalar reads do not change either operand before the branch.
            for (index in position + 1..block.instructions.lastIndex) {
                val next = block.instructions[index]
                if (next === comparison) return true
                if (next is Instruction.Declare || next is SourceMark) continue
                if (next !is Instruction.Read || !RuntimeValues.scalarRoot(next.location, symbols)) break
            }
        }
        val reference = ValueRef.Result(instruction.type, instruction.result)
        return when (val next = nextExecutable(block, position)) {
            is Instruction.Binary -> instruction.result in next.references() &&
                (scoreDestinations[next.result] != place(instruction.place) ||
                    next.left == reference && next.operation in setOf("+", "-", "*", "&&"))
            is Instruction.Write -> next.value == reference && top.mcfpp.optimization.RuntimeValues.scalarRoot(next.location, symbols)
            is NumberProvider -> instruction.result in next.references()
            is Instruction.Read -> {
                val provider = ((position + 1)..block.instructions.lastIndex).asSequence().map { block.instructions[it] }
                    .firstOrNull { it !is Instruction.Read && it !is SourceMark } as? NumberProvider
                provider?.inputs?.contains(reference) == true
            }
            is Instruction.ListMember -> next.argument == reference &&
                (next.operation == ListOperation.APPEND || next.operation == ListOperation.PREPEND)
            null -> (block.terminator as? Terminator.Return)?.value == reference
            else -> false
        }
    }

    private fun mayReuseRepeatedRead(read: Instruction.Read, block: BasicBlock, position: Int, uses: Int): Boolean {
        val declaration = symbols.getValue(read.place.root)
        if (Project.config.debugInfo || read.place !in initialized || declaration.forceRuntime ||
            declaration.id in ir.externalRoots) return false
        val source = place(read.place)
        var remaining = uses
        for (index in position + 1..block.instructions.lastIndex) {
            val next = block.instructions[index]
            when (next) {
                is SourceMark -> continue
                is Instruction.Declare -> if (next.symbol.id == declaration.id) return false
                is Instruction.Read -> if (!RuntimeValues.scalarRoot(next.location, symbols)) return false
                is Instruction.Write -> if (!RuntimeValues.scalarRoot(next.location, symbols) || place(next.place) == source) return false
                is Instruction.Binary -> {
                    if (next.left.type !in setOf(int, bool) || next.right.type !in setOf(int, bool)) return false
                    // A binary can write directly to a local before the corresponding IR Write.
                    if (scoreDestinations[next.result] == source || reusableParameterScores[next.result] == source) return false
                }
                is Instruction.Call -> {
                    // Scalar reentry preserves live result registers, including a borrowed local score.
                    if (next.effect != Effect.Pure || !callTarget(next).optimizedScalar ||
                        next.resultPlace?.overlaps(read.place) == true) return false
                }
                else -> return false
            }
            if (read.result in next.references() && --remaining == 0) return true
        }
        return false
    }

    protected fun immediateScoreArgument(instruction: Instruction.Binary): ScoreArgument? {
        if (!optimizeCopies || instruction.type != int || instruction.operation !in setOf("+", "-")) return null
        var operand = instruction.left
        var value = ((instruction.right as? ValueRef.Constant)?.value as? CompilerValue.Integral)?.value?.toInt()
        if (value == null && instruction.operation == "+") {
            value = ((instruction.left as? ValueRef.Constant)?.value as? CompilerValue.Integral)?.value?.toInt()
            operand = instruction.right
        }
        if (value == null || value == Int.MIN_VALUE) return null
        val delta = if (instruction.operation == "-") -value else value
        return ScoreArgument(score(operand), delta)
    }

    protected fun assignScore(destination: Score, source: Score, delta: Int?) {
        if (destination != source) scoreOp(destination, "=", source)
        if (delta != null) emit(MirInstruction.ScoreAdd(destination.mir, kotlin.math.abs(delta), delta < 0))
    }

    protected fun canPassImmediateArgument(instruction: Instruction.Binary, block: BasicBlock, position: Int): Boolean {
        if (Project.config.debugInfo || resultUses[instruction.result] != 1) return false
        val call = nextExecutable(block, position) as? Instruction.Call ?: return false
        return ValueRef.Result(int, instruction.result) in call.arguments &&
            call.arguments.count { instruction.result in it.resultReferences() } == 1 && callTarget(call).optimizedScalar
    }
    protected fun objective(type: TypeId) = if (type == int) "mcfpp_default" else "mcfpp_boolean"
    protected fun arithmeticDestination(instruction: Instruction.Binary): Score =
        scoreDestinations[instruction.result] ?: reusableParameterScores[instruction.result] ?: temporary(instruction.type)
    protected fun temporary(type: TypeId) = Score(TempPool.getVarIdentify(), objective(type))
    protected fun place(place: Place): Score {
        val symbol = symbols.getValue(place.root)
        return Score(top.mcfpp.optimization.OptimizationPipeline.scoreName(function, storageNames.getValue(place.root), symbol), objective(symbol.declaredType))
    }
    fun address(place: Place): NBTPath = address(Location(place))
    fun address(location: Location): NBTPath {
        val place = location.place
        val name = storageNames.getValue(place.root)
        var path = if (name.startsWith("$")) internal(name, location.frameOffset)
            else frame(location.frameOffset).memberIndex(name)
        for ((position, segment) in place.path.withIndex()) path = when (segment) {
            is PathSegment.Field -> path.memberIndex(StorageAccess.quotedKey(segment.name))
            is PathSegment.Index -> path.intIndex(segment.index)
            PathSegment.UnknownIndex -> {
                val key = location.keys[position]
                if (key != null) {
                    val predicate = if (key is ValueRef.Constant) top.mcfpp.core.lang.nbt.NBTBasedData(
                        top.mcfpp.nbt.tags.CompoundTag().apply { put("key", StringTag(MapFacts.text(key.value)!!)) })
                    else top.mcfpp.core.lang.nbt.NBTBasedData("map_key_${(key as ValueRef.Result).instruction}").apply {
                        nbtPath = internal(identifier, location.frameOffset)
                        StorageAccess.publishNbt(this)
                    }
                    path.nbtIndex(predicate)
                } else {
                    val id = "index_${location.indices.getValue(position)}"
                    path.intIndex(MCInt(id).apply {
                        isDataOnly = true
                        nbtPath = internal(id, location.frameOffset)
                        StorageAccess.publishNbt(this)
                    })
                }
            }
        }
        return path
    }
    protected fun path(place: Place) = address(place)
    fun layout(place: Place): StorageLayout = if (place in scorePlaces) {
        val score = place(place)
        StorageLayout.Scoreboard(score.name, score.objective)
    } else StorageLayout.Nbt(address(place).source.toString(), address(place).pathToCommandPart().toString())
    protected fun scratch(frame: Int = 0) = frame(frame).memberIndex("\$ir")
    protected fun internal(name: String, frame: Int = 0): NBTPath {
        scratchReferenced = true
        return scratch(frame).memberIndex(name)
    }
    private fun legacyComponents(value: MCFloat) = LegacyFloatComparison.Components(
        "${value.sign.name} ${value.sign.sbObject}", "${value.int0.name} ${value.int0.sbObject}",
        "${value.int1.name} ${value.int1.sbObject}", "${value.exp.name} ${value.exp.sbObject}")
    protected fun legacyFloat(value: ValueRef): NBTPath {
        top.mcfpp.Project.enableModulePackage("math.float", "stdlib")
        return (value as? ValueRef.Result)?.let { nbtResults[it.instruction] }
            ?: internal("float_operand_${callNumber++}").also { encode(it, value) }
    }
    protected fun floatFromInt(result: Int, source: Score) {
        if (FloatProviders.enabled) {
            computeFloat(result, "{type:\"minecraft:from_int\",input:${FloatProviders.scoreProvider(source.name, source.objective)}}")
        } else {
            top.mcfpp.Project.enableModulePackage("math.float", "stdlib")
            val destination = internal("float_$result")
            LegacyFloatCommands.fromInt(source.toString(), destination, ::emit)
            nbtResults[result] = destination
        }
    }
    protected fun floatProvider(value: ValueRef): String {
        (value as? ValueRef.Result)?.let { conditionalFloats[it.instruction] }?.let { return providerExpression(it) }
        val fused = (value as? ValueRef.Result)?.let { fusedFloats[it.instruction] }
        if (fused != null) return FloatProviders.arithmeticProvider(
            floatProvider(fused.left), floatProvider(fused.right), fused.operation)
        val stored = (value as? ValueRef.Result)?.let { nbtResults[it.instruction] }
        if (stored != null) return FloatProviders.storageProvider((stored.source as top.mcfpp.lib.StorageSource).storage,
            stored.pathToCommandPart().toString())
        val known = constant(value) as? CompilerValue.FloatBits ?: error("Unmaterialized float $value")
        return Float.fromBits(known.bits).toString()
    }
    protected fun computeFloat(result: Int, provider: String) {
        val destination = internal("float_$result")
        computeFloat(destination, provider)
        nbtResults[result] = destination
    }
    protected fun computeFloat(destination: NBTPath, provider: String) {
        val location = storageLocation(destination)
        if (location == null)
            emit(Command("data modify").build(destination.toCommandPart()).build("set compute default float $provider"))
        else emit(MirInstruction.DataModify(location, DataModifyMode.SET, source = DataSource.Compute("float", provider)))
    }
    private fun providerExpression(instruction: NumberProvider): String {
        val operands = instruction.inputs.map { value ->
            if (value.type == float) floatProvider(value)
            else constant(value)?.takeUnless { value is ValueRef.Result && value.instruction in backendRuntime }
                ?.let { number(it).toString() } ?: score(value).let { FloatProviders.scoreProvider(it.name, it.objective) }
        }
        return FloatProviders.render(instruction.expression, operands::get)
    }
    protected fun numberProvider(instruction: NumberProvider) {
        // Float consumers immediately encode the result to the destination NBT slot.
        if (instruction.type == float) return
        val destination = scoreDestinations[instruction.result] ?: temporary(int)
        execute(ExecuteClause.StoreScore(StoreKind.RESULT, destination.mir),
            MirInstruction.Compute(DataSource.Compute("integer", providerExpression(instruction))))
        results[instruction.result] = destination
    }
    protected fun convert(instruction: Instruction.Convert) {
        val value = instruction.value
        val destination = instruction.place?.let(::path) ?: internal("convert_${instruction.result}")
        val result = ValueRef.Result(instruction.type, instruction.result)
        when {
            instruction.type == MCFPPNBTType.NBT.typeId || instruction.type == value.type -> encode(destination, value)
            !runtime(result) -> dataSetValue(destination, StorageAccess.snapshotTag(constant(result)!!, instruction.type, types)!!)
            value.type == MCFPPNBTType.Long.typeId && instruction.type == MCFPPNBTType.Double.typeId -> {
                val input = internal("convert_input_${instruction.result}")
                encode(input, value)
                val operand = top.mcfpp.core.lang.nbt.MCLong("convert_input_${instruction.result}").apply {
                    nbtPath = input
                    StorageAccess.publishNbt(this)
                }
                emit(Command("data modify").build(destination.toCommandPart()).build("set value")
                    .buildMacro(operand).build("d", false))
            }
            instruction.type == float && value.type in setOf(MCFPPNBTType.Long.typeId, MCFPPNBTType.Double.typeId) -> {
                val input = internal("convert_input_${instruction.result}")
                encode(input, value)
                val provider = FloatProviders.storageProvider((input.source as top.mcfpp.lib.StorageSource).storage,
                    input.pathToCommandPart().toString())
                computeFloat(destination, provider)
            }
            instruction.type == float -> {
                val input = score(value)
                floatFromInt(instruction.result, input)
                dataSetFrom(destination, nbtResults.getValue(instruction.result))
            }
            else -> {
                val source = if (value.type == float) temporary(int).also {
                    if (FloatProviders.enabled)
                        execute(ExecuteClause.StoreScore(StoreKind.RESULT, it.mir), MirInstruction.Compute(
                            DataSource.Compute("integer", "{type:\"minecraft:from_float\",input:${floatProvider(value)}}")))
                    else LegacyFloatCommands.toInt(legacyFloat(value), it.toString(), ::emit)
                } else if (value.type in setOf(MCFPPNBTType.Long.typeId, MCFPPNBTType.Double.typeId)) {
                    // Even literals use the target data-get rule, never a host numeric cast.
                    val input = internal("convert_input_${instruction.result}")
                    encode(input, value)
                    temporary(int).also { loadScore(it, input) }
                } else score(value)
                val encoded = if (instruction.type in setOf(MCFPPNBTType.Byte.typeId, MCFPPNBTType.Short.typeId)) {
                    val period = if (instruction.type == MCFPPNBTType.Byte.typeId) 256 else 65536
                    val modulus = score(ValueRef.Constant(int, CompilerValue.Integral(period.toLong())))
                    temporary(int).also {
                        scoreOp(it, "=", source)
                        scoreOp(it, "%=", modulus)
                        execute(ExecuteClause.IfScoreMatches(false, it.mir, "..-1"), MirInstruction.ScoreOp(it.mir, "+=", modulus.mir))
                        execute(ExecuteClause.IfScoreMatches(false, it.mir, "${period / 2}.."), MirInstruction.ScoreOp(it.mir, "-=", modulus.mir))
                    }
                } else source
                val tag = when (instruction.type) {
                    MCFPPNBTType.Byte.typeId -> "byte"
                    MCFPPNBTType.Short.typeId -> "short"
                    MCFPPNBTType.Long.typeId -> "long"
                    MCFPPNBTType.Double.typeId -> "double"
                    else -> "int"
                }
                storeScore(destination, encoded, tag)
                if (instruction.type == int) results[instruction.result] = encoded
            }
        }
        nbtResults[instruction.result] = destination
        instruction.place?.let { initialized.add(it); materializedPlaces.add(it) }
    }
    override fun emit(command: Command): MirStatement {
        // Every dynamic address parameter belongs to this frame's IR slots.
        if (command.isMacro) scratchReferenced = true
        val emitted = command.buildMacroFunction(scratch())
        if (currentSources.isNotEmpty()) emitted.sources = currentSources
        return mirLowering.lower(emitted).also { commands.add(it) }
    }
    protected fun encode(destination: NBTPath, value: ValueRef) {
        val existing = (value as? ValueRef.Result)?.let { nbtResults[it.instruction] }
        if (existing != null) { dataSetFrom(destination, existing); return }
        if (value is ValueRef.Result && (value.instruction in fusedFloats || value.instruction in conditionalFloats) && runtime(value)) {
            computeFloat(destination, floatProvider(value))
            return
        }
        val known = constant(value)
        if (known != null && (value !is ValueRef.Result || value.instruction !in backendRuntime)) {
            val tag = StorageAccess.snapshotTag(known, value.type, types) ?: error("Unsupported constant encoding")
            dataSetValue(destination, tag)
        } else {
            val tag = if (value.type == bool) "byte" else "int"
            storeScore(destination, score(value), tag)
        }
    }

    protected fun rawCommand(instruction: Instruction.RawCommand) {
        // Raw observers see the current assigned values, including score-backed locals.
        for (location in initialized.filter { it.path.isEmpty() && it in scorePlaces &&
            (!Project.config.optimization.enabled(PassIds.FRAMES) || instruction.effect == Effect.Unknown) }) {
            val type = symbols.getValue(location.root).declaredType
            if (type == int || type == bool)
                storeScore(address(location), place(location), if (type == bool) "byte" else "int")
        }
        val command = Command(instruction.text.first())
        val arguments = instruction.arguments.iterator()
        for (index in 0 until instruction.text.lastIndex) {
            val borrow = instruction.borrowedArguments[index]?.let(bindings.contextBorrows::get)
            if (borrow != null) {
                val type = if (borrow is top.mcfpp.core.lang.context.ContextBorrowPayload.Executor)
                    MCFPPEntityType.NormalSelector else top.mcfpp.core.lang.context.ContextTypes.Position
                val operand = emitInDestination { borrow.adapter("command_borrow", type).toCommandPart() }
                command.build(operand, false)
                command.build(instruction.text[index + 1], false)
                continue
            }
            val value = arguments.next()
            val known = constant(value)
            when {
                value.type == bool -> command.build("score ${score(value)} matches 1", false)
                value is ValueRef.Constant && PrimitiveTypes.closedCommandOperand(types[value.type]) ->
                    command.build(closedCommandValue(types.getValue(value.type), value, "command_literal").toCommandPart(), false)
                known != null && !runtime(value) -> command.build(
                    StorageAccess.literal(types.getValue(value.type), known, types = types).toCommandPart(), false)
                else -> {
                    val name = "command_arg_${callNumber++}"
                    encode(internal(name), value)
                    command.buildMacro(types.getValue(value.type).buildUnConcrete(name), false)
                }
            }
            command.build(instruction.text[index + 1], false)
        }
        val emitted = emit(command)
        if (!command.isMacro) refreshWrittenRegister(emitted.op)
        constants.clear()
    }

    protected fun closedCommandValue(type: MCFPPType, value: ValueRef.Constant, name: String): Var<*> =
        requireNotNull(StorageAccess.restore(type, CompilerValue.Typed(type.typeId, value.value), name, types))

    protected fun <T> emitInDestination(action: () -> T): T {
        val destination = destinations.getValue(blockId)
        val previousCommands = destination.commands
        val nativeCommands = CommandList()
        destination.commands = nativeCommands
        return try {
            destination.runInFunction(action)
        } finally {
            destination.commands = previousCommands
            nativeCommands.mapTo(commands, mirLowering::lower)
        }
    }

    protected fun callTarget(instruction: Instruction.Call) =
        bindings.calls[instruction.declaration] ?: resolveFunction(instruction.declaration)

    private fun refreshWrittenRegister(op: MirInstruction) {
        val data = op as? MirInstruction.DataModify ?: return
        val slot = data.target.frameSlot() ?: return
        if (data.mode != DataModifyMode.SET || data.source !is DataSource.Value || slot.frame != 0) return
        val written = initialized.firstOrNull { place ->
            place.path.isEmpty() && place in scorePlaces &&
                NbtPathParser.parse(address(place).pathToCommandPart().toString())?.asFrameSlot() == (slot.frame to slot.tail)
        } ?: return
        emit(MirInstruction.Execute(listOf(ExecuteClause.StoreScore(StoreKind.RESULT, place(written).mir)),
            MirInstruction.DataGet(slot, "1")))
    }

    protected fun staticAddress(storage: StorageLayout.Nbt): NBTPath =
        NBTPath(StorageSource(storage.source)).memberIndex(storage.path)

    protected fun readStatic(instruction: Instruction.StaticRead) {
        val destination = path(instruction.place)
        dataSetFrom(destination, staticAddress(instruction.storage))
        nbtResults[instruction.result] = destination
        initialized.add(instruction.place)
        materializedPlaces.add(instruction.place)
    }

    protected fun enumProjection(instruction: Instruction.EnumProjection) {
        if (!runtime(ValueRef.Result(instruction.field.type, instruction.result))) return
        val descriptor = types.getValue(instruction.value.type) as MCFPPEnumType
        val input = (instruction.value as? ValueRef.Result)?.let { nbtResults[it.instruction] }
            ?: internal("enum_input_${instruction.result}").also { encode(it, instruction.value) }
        val destination = path(instruction.place)
        if (instruction.field == EnumField.DATA) dataSetFrom(destination, input)
        else EnumLookup(::emit).project(descriptor.enum, input, destination) { member ->
            when (instruction.field) {
                EnumField.ORDINAL -> top.mcfpp.nbt.tags.primitive.IntTag(member.value)
                EnumField.IDENTIFIER -> StringTag(member.identifier)
                EnumField.DATA -> error("Enum payload uses a direct storage copy")
            }
        }
        nbtResults[instruction.result] = destination
        initialized.add(instruction.place)
        materializedPlaces.add(instruction.place)
    }

    protected fun readTextStyle(instruction: Instruction.TextStyleRead) {
        val type = instruction.style.type.typeId
        if (!runtime(ValueRef.Result(type, instruction.result))) return
        val input = (instruction.value as? ValueRef.Result)?.let { nbtResults[it.instruction] }
            ?: internal("text_style_input_${instruction.result}").also { encode(it, instruction.value) }
        val destination = path(instruction.place)
        encode(destination, ValueRef.Constant(type, instruction.style.default))
        dataSetFrom(destination, input.intIndex(0).memberIndex(instruction.style.key))
        nbtResults[instruction.result] = destination
        initialized.add(instruction.place)
        materializedPlaces.add(instruction.place)
    }

    protected fun elvis(instruction: Instruction.Elvis) {
        if (!runtime(ValueRef.Result(instruction.alternative.type, instruction.result))) return
        val source = address(instruction.source)
        val destination = path(instruction.place)
        encode(destination, instruction.alternative)
        // A copy from an absent optional field leaves the seeded default in place.
        dataSetFrom(destination, source)
        nbtResults[instruction.result] = destination
        initialized.add(instruction.place)
        materializedPlaces.add(instruction.place)
    }

    protected fun projection(instruction: Instruction.MapProjection, position: Int) {
        val destination = path(instruction.place)
        val entries = address(instruction.receiver).memberIndex("entries")
        if (instruction.dictionary) {
            val state = typeFacts.beforeWrites.getValue(blockId to position)
            val source = MapFacts.resolve(state, instruction.receiver).field("entries")
            val names = MapFacts.keys(state, source)!!
            dataSetValue(destination, top.mcfpp.nbt.tags.CompoundTag())
            names.forEachIndexed { index, name ->
                dataSetFrom(destination.memberIndex(StorageAccess.quotedKey(name)), entries.intIndex(index).memberIndex("value"))
            }
        } else {
            val workspace = internal("map_keys_${callNumber++}")
            dataSetValue(workspace, top.mcfpp.nbt.tags.CompoundTag())
            dataSetFrom(workspace.memberIndex("source"), entries)
            top.mcfpp.backend.MapCommands.keys(workspace, ::emit)
            dataSetFrom(destination, workspace.memberIndex("output"))
        }
        nbtResults[instruction.result] = destination
        initialized.add(instruction.place)
        materializedPlaces.add(instruction.place)
    }
    protected fun map(instruction: Instruction.MapMember) {
        val destination = address(instruction.receiver).memberIndex("entries")
        if (instruction.operation.query && constant(ValueRef.Result(
                if (instruction.operation == MapOperation.SIZE) int else bool, instruction.result!!)) != null &&
            instruction.result !in backendRuntime) return
        if (instruction.operation == MapOperation.CLEAR) {
            dataSetValue(destination, ListTag())
            return
        }
        if (instruction.operation == MapOperation.SIZE || instruction.operation == MapOperation.IS_EMPTY) {
            val count = temporary(int)
            loadScore(count, destination, scale = null)
            results[instruction.result!!] = if (instruction.operation == MapOperation.SIZE) count else temporary(bool).also {
                storeSuccess(it, ExecuteClause.IfScoreMatches(false, count.mir, "0"))
            }
            return
        }
        val workspace = internal("map_${callNumber++}")
        dataSetValue(workspace, top.mcfpp.nbt.tags.CompoundTag())
        dataSetFrom(workspace.memberIndex("source"), destination)
        when (instruction.operation) {
            MapOperation.CONTAINS_KEY -> {
                encode(workspace.memberIndex("needle"), instruction.key!!)
                val found = top.mcfpp.backend.MapCommands.contains(workspace, ::emit)
                results[instruction.result!!] = Score(found.name, found.sbObject.toString())
            }
            MapOperation.MERGE -> {
                encode(workspace.memberIndex("map"), instruction.argument!!)
                dataSetFrom(workspace.memberIndex("rows"), workspace.memberIndex("map").memberIndex("entries"))
                top.mcfpp.backend.MapCommands.merge(workspace, ::emit)
                dataSetFrom(destination, workspace.memberIndex("output"))
            }
            MapOperation.PUT, MapOperation.REMOVE -> {
                val incoming = workspace.memberIndex("incoming")
                dataSetValue(incoming, top.mcfpp.nbt.tags.CompoundTag())
                encode(incoming.memberIndex("key"), instruction.key!!)
                instruction.argument?.let { encode(incoming.memberIndex("value"), it) }
                top.mcfpp.backend.MapCommands.overlay(workspace, instruction.operation == MapOperation.REMOVE, ::emit)
                dataSetFrom(destination, workspace.memberIndex("output"))
            }
            else -> error("Unsupported map operation")
        }
    }
    protected fun constant(value: ValueRef, fromBlock: Int = blockId): CompilerValue? = when (value) {
        is ValueRef.Constant -> value.value
        is ValueRef.Result -> (facts.values[fromBlock to value.instruction]?.value as? ValueKnowledge.Constant)?.value
        else -> null
    }
    protected fun runtime(value: ValueRef, fromBlock: Int = blockId) =
        value is ValueRef.Result && value.instruction in backendRuntime || constant(value, fromBlock) == null

    protected fun commandNeedsMacro(instruction: Instruction.RawCommand, fromBlock: Int): Boolean =
        instruction.arguments.any { it.type != bool && runtime(it, fromBlock) }
    protected fun number(value: CompilerValue): Int = when (value) {
        is CompilerValue.Integral -> value.value.toInt()
        is CompilerValue.Bool -> if (value.value) 1 else 0
        is CompilerValue.Typed -> number(value.payload)
        else -> error("Unsupported constant")
    }
    protected fun score(value: ValueRef): Score {
        if (value is ValueRef.Result && value.instruction in results) return results.getValue(value.instruction)
        if (value is ValueRef.Result && value.instruction in viewResults) {
            val view = viewResults.getValue(value.instruction)
            val sourcePath = (view.source as? ValueRef.Result)?.let { nbtResults[it.instruction] } ?: address(view.location)
            if (!nbt(symbols.getValue(view.place.root).declaredType) && view.place.path.isEmpty()) encode(sourcePath, view.source)
            return temporary(value.type).also {
                loadScore(it, sourcePath)
                results[value.instruction] = it
            }
        }
        if (value is ValueRef.Result && value.instruction in nbtResults) {
            return temporary(value.type).also {
                loadScore(it, nbtResults.getValue(value.instruction))
                results[value.instruction] = it
            }
        }
        val known = constant(value) ?: error("Unmaterialized result $value")
        return constants.getOrPut(value.type to known) {
            temporary(value.type).also {
                val tags = if (value.type == int) setOf(top.mcfpp.command.CommandTag.SCORE_LITERAL_ASSIGNMENT) else emptySet()
                commands.add(MirStatement(MirInstruction.ScoreSet(it.mir, number(known)), tags))
            }
        }
    }

    protected fun physical(value: Var<*>): Score? {
        val binding = StorageAccess.ensure(value)
        val layout = binding.data.layoutAt(binding.place) as? StorageLayout.Scoreboard ?: return null
        return Score(layout.player, layout.objective)
    }

    protected fun preservedRegisters(position: Int): Map<Score, Place?> = buildMap {
        val livePlaces = livePlacesAtCalls[blockId to position].orEmpty()
        for (location in storagePlaces) if (location in initialized && location in scorePlaces &&
            (!optimizeSaves || livePlaces.any { it.overlaps(location) })) put(place(location), location)
        val liveResults = liveAtCalls[blockId to position].orEmpty()
        for ((id, score) in results) if (id in liveResults && score !in this) put(score, null)
    }

    protected fun storeRegisters(saved: Map<Score, NBTPath>) {
        for ((score, location) in saved) storeScore(location, score, "int")
    }

    protected fun restoreRegisters(saved: Map<Score, NBTPath>) {
        for ((score, location) in saved) loadScore(score, location)
    }

}
