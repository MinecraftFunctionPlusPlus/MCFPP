package top.mcfpp.backend

import top.mcfpp.Project
import top.mcfpp.analysis.*
import top.mcfpp.analysis.PrimitiveTypes.any
import top.mcfpp.analysis.PrimitiveTypes.bool
import top.mcfpp.analysis.PrimitiveTypes.int
import top.mcfpp.analysis.PrimitiveTypes.nbt
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.Var
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.type.*
import top.mcfpp.util.TempPool
import top.mcfpp.util.LogProcessor

/** Call ABI, native invocation, and scoped command emission. */
internal abstract class PrimitiveCallCommands(
    function: Function,
    bindings: PrimitiveBackendBindings,
    ir: TypedIR,
    facts: FlowAnalysis.Result,
    typeFacts: FlowAnalysis.Result,
    graph: Map<SymbolId, TypedIR>,
    resolveFunction: (SymbolId) -> Function,
) : PrimitiveCommandValues(function, bindings, ir, facts, typeFacts, graph, resolveFunction) {
    private fun mayUseReturnRegister(
        instruction: Instruction.Call, block: BasicBlock, position: Int, returned: Score,
    ): Boolean {
        val result = instruction.result ?: return false
        if (!optimizeCopies || Project.config.debugInfo || resultUses[result] != 1) return false
        val reference = ValueRef.Result(instruction.returnType!!, result)
        return when (val consumer = nextExecutable(block, position)) {
            is Instruction.Binary -> {
                val destination = scoreDestinations[consumer.result] ?: reusableParameterScores[consumer.result]
                consumer.operation in destructiveArithmetic && (consumer.left == reference || consumer.right == reference &&
                    (destination != returned || consumer.operation in commutativeArithmetic))
            }
            null -> function.optimizedScalar && (block.terminator as? Terminator.Return)?.value == reference
            else -> false
        }
    }

    private fun callScalar(
        instruction: Instruction.Call, target: Function, block: BasicBlock, position: Int,
        immediateArgument: Pair<Int, ScoreArgument>?,
    ) {
        val arguments = instruction.arguments.map { value ->
            immediateArgument?.takeIf { value is ValueRef.Result && value.instruction == it.first }?.second
                ?: ScoreArgument(score(value))
        }
        val saved = if (program.reaches(instruction.declaration, function.declarationId))
            preservedRegisters(position).keys.withIndex().associate { (index, score) ->
                score to NBTPath.stack.intIndex(0).memberIndex("spill_$index")
            } else emptyMap()
        if (saved.isNotEmpty()) {
            // Reentry can overwrite this invocation's registers. Keep the spill in its own stack frame.
            emit(Commands.stackIn())
            storeRegisters(saved)
        }
        val parameters = target.normalParams.map { physical(target.scope.getVar(it.identifier)!!)!! }
        val transfers = parameters.zip(arguments).filter { (destination, argument) ->
            destination != argument.source || argument.delta != null
        }
        val written = hashSetOf<Score>()
        val snapshots = hashMapOf<Score, Score>()
        for ((destination, argument) in transfers) {
            val source = argument.source
            if (source in written) snapshots.getOrPut(source) {
                Score(TempPool.getVarIdentify(), source.objective).also {
                    commands += "scoreboard players operation $it = $source"
                }
            }
            written.add(destination)
        }
        for ((destination, argument) in transfers)
            assignScore(destination, snapshots[argument.source] ?: argument.source, argument.delta)
        commands += "function ${target.namespaceID}"
        val resultPlace = instruction.resultPlace?.takeIf {
            !optimizeCopies || Project.config.debugInfo || it in storagePlaces
        }
        instruction.result?.let { result ->
            val returned = returnScore(target)
            val destination = if (resultPlace == null && returned !in saved && mayUseReturnRegister(instruction, block, position, returned))
                returned else temporary(instruction.returnType!!)
            if (destination != returned) commands += "scoreboard players operation $destination = $returned"
            results[result] = destination
        }
        if (saved.isNotEmpty()) {
            restoreRegisters(saved)
            emit(Commands.stackOut())
        }
        if (resultPlace != null && instruction.result != null) {
            commands += "scoreboard players operation ${place(resultPlace)} = ${results.getValue(instruction.result)}"
            scorePlaces.add(resultPlace); initialized.add(resultPlace); materializedPlaces.add(resultPlace)
        }
    }

    protected fun callUsesScratch(instruction: Instruction.Call, fromBlock: Int): Boolean =
        instruction.result != null || instruction.arguments.any { runtime(it, fromBlock) } ||
            instruction.receiver?.let { runtime(it, fromBlock) } == true ||
            callTarget(instruction) !is NativeFunction

    protected fun call(instruction: Instruction.Call, block: BasicBlock, position: Int, immediateArgument: Pair<Int, ScoreArgument>?): Boolean {
        check(!instruction.provisional) { "An unresolved call cannot reach command generation" }
        val target = callTarget(instruction)
        if (target is NativeFunction) return callNative(instruction, target)
        check(instruction.nativeReadonly.isEmpty()) { "An ordinary call cannot carry native readonly arguments" }
        if (target.typedIR == null && target.hasBody && !target.bodyCompiled && !target.bodyBeingCompiled)
            target.compileBody()
        if (target.backendValid == false) return false
        function.recordCall(target)
        if (target.optimizedScalar) {
            callScalar(instruction, target, block, position, immediateArgument)
            return true
        }
        val id = callNumber++
        // Read snapshots and earlier argument results already live in the current frame.
        instruction.arguments.forEachIndexed { index, value -> encode(internal("arg_${id}_$index"), value) }
        instruction.receiver?.let { encode(internal("receiver_$id"), it) }
        val clobbered = !optimizeSaves || program.effects[instruction.declaration]?.unknown != false ||
            program.reaches(instruction.declaration, function.declarationId)
        val saved = if (clobbered) preservedRegisters(position).entries.withIndex().associate { (index, entry) ->
            entry.key to (entry.value?.let(::path) ?: internal("spill_${id}_$index"))
        } else emptyMap()
        storeRegisters(saved)
        val staticTarget = top.mcfpp.optimization.OptimizationPipeline.staticFrame(target)
        if (staticTarget == null) emit(Commands.stackIn())
        else emit(Commands.dataSetValue(staticTarget, top.mcfpp.nbt.tags.CompoundTag()))
        instruction.receiver?.let {
            check(staticTarget == null) { "An instance call requires its own stack frame" }
            emit(Commands.dataSetFrom(calleeFrame(target).memberIndex("this"), internal("receiver_$id", 1)))
        }
        target.normalParams.forEachIndexed { index, parameter ->
            val destination = calleeFrame(target).memberIndex(parameter.identifier)
            emit(Commands.dataSetFrom(destination, internal("arg_${id}_$index", if (staticTarget == null) 1 else 0)))
            physical(target.scope.getVar(parameter.identifier)!!)?.let { score ->
                commands += "execute store result score $score run data get ${destination.toCommandPart()} 1"
            }
        }
        commands += "function ${target.namespaceID}"
        // Unknown implementations may use registers from an independently compiled pack.
        // Recreate literals on demand instead of spilling their cached registers to NBT.
        if (program.effects[instruction.declaration]?.unknown != false) constants.clear()
        instruction.result?.let {
            val destination = internal("result_$id", if (staticTarget == null) 1 else 0)
            emit(Commands.dataSetFrom(destination, calleeFrame(target).memberIndex("return")))
        }
        instruction.receiverDestination?.let { destination ->
            emit(Commands.dataSetFrom(address(Location(destination, frameOffset = 1)), calleeFrame(target).memberIndex("this")))
            initialized.add(destination)
            materializedPlaces.add(destination)
        }
        if (staticTarget == null) emit(Commands.stackOut())
        restoreRegisters(saved)
        if (instruction.result != null) bindCallResult(instruction, internal("result_$id"))
        return true
    }

    private fun callNative(instruction: Instruction.Call, target: NativeFunction): Boolean {
        val id = callNumber++
        val reference = instruction.returnType?.let(types::get) as? top.mcfpp.type.MCFPPNBTRefType
        val invocationTarget = if (reference != null && reference.typeId != target.returnType.typeId) {
            val parameter = target.readOnlyParams.single()
            target.replaceGenericParams(mapOf(parameter.identifier to reference.valueType), preserveReadonlyParameters = true)
                .apply { returnType = reference }
        } else target
        check(target.readOnlyParams.size == instruction.nativeReadonly.size)
        val readonly = linkedMapOf<String, Var<*>>()
        target.readOnlyParams.zip(instruction.nativeReadonly).forEach { (parameter, value) ->
            check(parameter.type.typeId == value.type)
            val literal = StorageAccess.literal(parameter.type, value.value, types = types)
            readonly[parameter.identifier] = requireNotNull(StorageAccess.freezeReadonly(literal, parameter.identifier))
        }
        val receiver = instruction.receiver?.let { nativeArgument(target.caller, it, "native_receiver_$id") }
        val arguments = linkedMapOf<String, Var<*>>()
        val ordinary = instruction.arguments.iterator()
        target.normalParams.forEachIndexed { index, parameter ->
            arguments[parameter.identifier] = instruction.borrowedArguments[index]?.let(bindings.contextBorrows::get)
                ?.adapter(parameter.identifier, parameter.type)
                ?: nativeArgument(parameter.type, ordinary.next(), "native_arg_${id}_${parameter.identifier}")
        }
        val resultPath = instruction.result?.let { internal("native_result_$id") }
        val errors = Project.errorCount
        val result = emitInDestination {
            val returned = invocationTarget.invokeCompleteArguments(readonly, arguments, receiver)
            if (resultPath != null && !returned.isError) StorageAccess.encodeTo(resultPath, returned)
            returned
        }
        if (result.isError || Project.errorCount != errors) return false
        if (instruction.effect == Effect.Unknown) constants.clear()
        if (resultPath != null) bindCallResult(instruction, resultPath)
        return true
    }

    private fun nativeArgument(type: MCFPPType, value: ValueRef, name: String): Var<*> {
        if (PrimitiveTypes.closedCommandOperand(type)) {
            check(value is ValueRef.Constant) { "A compile-time command operand requires a complete snapshot" }
            return closedCommandValue(type, value, name)
        }
        val adapter = type.buildUnConcrete(TempPool.getVarIdentify()).apply { isTemp = true }
        val known = constant(value)
        if (known != null && !runtime(value)) {
            StorageAccess.initializeLiteral(adapter, known, types)
        } else if (!Project.config.debugInfo && (type == MCFPPBaseType.Int || type == MCFPPBaseType.Bool)) {
            val reg = score(value)
            if (adapter is top.mcfpp.core.lang.MCInt) {
                adapter.sbObject = top.mcfpp.lib.SbObject(reg.objective)
                StorageAccess.publishScore(adapter, StorageLayout.Scoreboard(reg.name, reg.objective))
            } else if (adapter is top.mcfpp.core.lang.bool.ScoreBool) {
                adapter.boolObject = top.mcfpp.lib.SbObject(reg.objective)
                StorageAccess.publishBoolean(adapter, StorageLayout.Scoreboard(reg.name, reg.objective))
            }
        } else {
            adapter.nbtPath = internal(name)
            encode(adapter.nbtPath, value)
            StorageAccess.publishNbt(adapter)
            if (type is top.mcfpp.type.MCFPPReferenceType && value is ValueRef.Result)
                facts.values[blockId to value.instruction]?.reference?.let { reference ->
                    val binding = StorageAccess.ensure(adapter)
                    val fact = requireNotNull(binding.data.facts.read(binding.place))
                    binding.data.facts.refine(binding.place, fact.copy(reference = reference))
                }
        }
        return adapter
    }

    protected fun emitReferenceWrite(instruction: Instruction.ReferenceWrite): Boolean {
        val id = callNumber++
        val type = types.getValue(instruction.reference.type) as top.mcfpp.type.MCFPPReferenceType
        val reference = nativeArgument(type, instruction.reference, "reference_write_$id")
        val value = nativeArgument(type.valueType, instruction.value, "reference_value_$id")
        val errors = Project.errorCount
        val result = emitInDestination { top.mcfpp.core.lang.ref.ReferenceAccess.set(reference, value) }
        constants.clear()
        return !result.isError && Project.errorCount == errors
    }

    protected fun emitReferenceRead(instruction: Instruction.ReferenceRead): Boolean {
        val type = types.getValue(instruction.reference.type) as top.mcfpp.type.MCFPPReferenceType
        val id = callNumber++
        val reference = (instruction.reference as? ValueRef.Result)?.instruction?.let(entityAddresses::remove)
            ?: nativeArgument(type, instruction.reference, "reference_read_$id")
        val callback = bindings.calls[instruction.callback] ?: resolveFunction(instruction.callback)
        check(callback.normalParams.size == instruction.captures.size + 1)
        val captures = callback.normalParams.drop(1).zip(instruction.captures).mapIndexed { index, (parameter, value) ->
            nativeArgument(parameter.type, value, "reference_capture_${id}_$index")
        }
        val errors = Project.errorCount
        val discard = !Project.config.debugInfo && resultUses.getOrDefault(instruction.result, 0) == 0
        val success = emitInDestination { top.mcfpp.core.lang.ref.ReferenceReadCallbacks.emitOwned(reference, callback, captures, discard) }
        if (success.isError || Project.errorCount != errors) return false
        if (!discard) results[instruction.result] = Score(success.name, success.boolObject.toString())
        constants.clear()
        return true
    }

    private val entityAddresses = mutableMapOf<Int, Var<*>>()

    private fun entityOperand(operand: EntityOperand): Var<*> = when (operand) {
        is EntityOperand.Literal -> closedCommandValue(operand.type, operand.value, "entity_operand")
        is EntityOperand.Borrow -> bindings.contextBorrows[operand.slot].adapter("borrowed_operand", operand.type)
    }

    protected fun emitEntityAddress(instruction: EntityAddress): Boolean {
        val target = entityOperand(instruction.target)
        val objective = instruction.objective?.let { nativeArgument(MCFPPBaseType.String, it, "entity_objective_${callNumber++}") }
        val errors = Project.errorCount
        try {
            entityAddresses[instruction.result] = emitInDestination {
                val fields = if (objective != null) mapOf("objective" to objective) else mapOf("path" to
                    StorageAccess.literal(MCFPPBaseType.String, CompilerValue.Text(
                        StorageAccess.quotedKey(requireNotNull(instruction.field)))))
                top.mcfpp.core.lang.ref.ReferenceValues.create(instruction.type,
                    if (objective == null) top.mcfpp.core.lang.ref.ReferenceKind.NBT_ENTITY
                    else top.mcfpp.core.lang.ref.ReferenceKind.SCORE_ENTITY, fields, target)
            }
        } catch (failure: top.mcfpp.core.lang.context.ContextAccessException) {
            LogProcessor.error(failure.message.orEmpty())
        }
        return Project.errorCount == errors
    }

    protected fun emitContextRegion(instruction: ContextRegion, position: Int): Boolean = emitContextBoundary(position) {
        top.mcfpp.core.lang.context.ContextCallbackLowering.invokePrepared(
            instruction.receiver?.let(::entityOperand) ?: top.mcfpp.core.lang.Void,
            bindings.contextCallbacks[instruction.callback], instruction.operands.map(::entityOperand))
    }

    protected fun emitBorrowedContextCall(instruction: BorrowedContextCall, position: Int): Boolean = emitContextBoundary(position) {
        top.mcfpp.core.lang.context.ContextParameters.withExplicit(instruction.arguments.mapValues { entityOperand(it.value) }) {
            bindings.calls.getValue(instruction.target).invoke(emptyList(), null)
        }
    }

    private fun emitContextBoundary(position: Int, action: () -> Var<*>): Boolean {
        val errors = Project.errorCount
        val saved = preservedRegisters(position).entries.withIndex().associate { (index, entry) ->
            entry.key to (entry.value?.let(::path) ?: frame().memberIndex("\$context_spill_${callNumber}_$index"))
        }
        callNumber++
        storeRegisters(saved)
        val returned = emitInDestination(action)
        restoreRegisters(saved)
        constants.clear()
        return !returned.isError && Project.errorCount == errors
    }

    private fun bindCallResult(instruction: Instruction.Call, location: NBTPath) {
        val result = requireNotNull(instruction.result)
        val returnType = requireNotNull(instruction.returnType)
        if (nbt(returnType)) nbtResults[result] = location
        else results[result] = temporary(returnType).also {
            commands += "execute store result score $it run data get ${location.toCommandPart()} 1"
        }
        instruction.resultPlace?.let { place ->
            emit(Commands.dataSetFrom(path(place), location))
            if (!nbt(returnType)) {
                commands += "scoreboard players operation ${place(place)} = ${results.getValue(result)}"
                scorePlaces.add(place)
            }
            initialized.add(place)
            materializedPlaces.add(place)
        }
    }

    protected fun search(instruction: Instruction.ListMember, position: Int) {
        val type = if (instruction.operation == ListOperation.CONTAINS) bool else int
        if (instruction.operation.query && !runtime(ValueRef.Result(type, instruction.result!!))) return
        val workspace = internal("list_search_${callNumber++}")
        emit(Commands.dataSetValue(workspace, top.mcfpp.nbt.tags.CompoundTag()))
        emit(Commands.dataSetFrom(workspace.memberIndex("source"), address(instruction.receiver)))
        encode(workspace.memberIndex("needle"), instruction.argument!!)
        val state = typeFacts.beforeWrites.getValue(blockId to position)
        val needle = (instruction.argument as? ValueRef.Result)?.let { typeFacts.values[blockId to it.instruction]?.type as? TypeKnowledge.Exact }?.type
            ?: instruction.argument.type
        val scope = ListFacts.matchScope(state, instruction, needle)
        check(scope != ListMatchScope.Unknown) { "Unbound list comparison reached command generation" }
        val index = ListSearch.find(workspace, (scope as? ListMatchScope.Indices)?.values,
            instruction.operation == ListOperation.LAST_INDEX_OF, ::emit)
        if (instruction.operation == ListOperation.REMOVE) {
            ListSearch.remove(workspace, index, ::emit)
            emit(Command("execute if score ${ListSearch.key(index)} matches 0.. run")
                .build(Commands.dataSetFrom(address(instruction.receiver), workspace.memberIndex("output"))))
        } else if (instruction.operation == ListOperation.CONTAINS) {
            val result = temporary(bool)
            commands += "scoreboard players set $result 0"
            commands += "execute if score ${ListSearch.key(index)} matches 0.. run scoreboard players set $result 1"
            results[instruction.result!!] = result
        } else results[instruction.result!!] = Score(index.name, index.sbObject.toString())
    }

    fun prepareLayout() {
        val reachable = ir.blocks.filter { it.id in facts.entries }
        for (parameter in function.normalParams) {
            val symbol = bindings.symbols[parameter.identifier] ?: continue
            if (symbol.declaredType == int || symbol.declaredType == bool) scorePlaces.add(Place(symbol.id))
        }
        if (reachable.any { block -> block.terminator is Terminator.ScoreBranch ||
                block.instructions.any {
                    it is Instruction.RawCommand && (it.effect == Effect.Unknown || Project.config.debugInfo) ||
                        it is Instruction.Call && it.effect == Effect.Unknown || it is Instruction.ReferenceWrite ||
                        it is Instruction.ReferenceRead || it.isContextBoundary()
                } }) {
            // Source commands can observe physical registers.
            storagePlaces.addAll(symbols.values.map { Place(it.id) })
        }
        // Values read without a full constant, and values crossing a conditional write,
        // need locations. Unchanged unrelated constants remain unmaterialized.
        for (block in reachable) for (instruction in block.instructions) {
            if (instruction is Instruction.Read && ((facts.values[block.id to instruction.result]?.value !is ValueKnowledge.Constant) || instruction.result in backendRuntime)) storagePlaces.add(instruction.place)
            if (block.id != 0 && instruction is Instruction.Write) storagePlaces.add(instruction.place)
            if (instruction is Instruction.Call && instruction.effect is Effect.Writes) {
                storagePlaces.addAll(instruction.effect.places)
                instruction.receiverDestination?.let(storagePlaces::add)
            }
        }
        for (block in reachable) for (instruction in block.instructions.filterIsInstance<Instruction.Write>()) {
            if (instruction.place.root in unmaterializedFloats) continue
            if (nbt(symbols.getValue(instruction.place.root).declaredType) || instruction.place.path.isNotEmpty() ||
                instruction.place in storagePlaces || runtime(instruction.value) || symbols.getValue(instruction.place.root).forceRuntime) {
                materializedPlaces.add(instruction.place)
                if (!nbt(symbols.getValue(instruction.place.root).declaredType) && instruction.place.path.isEmpty()) scorePlaces.add(instruction.place)
            }
        }
    }
}
