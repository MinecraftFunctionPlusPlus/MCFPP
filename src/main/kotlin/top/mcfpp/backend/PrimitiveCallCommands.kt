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
import top.mcfpp.core.lang.context.BoundPositionVar
import top.mcfpp.core.lang.context.ContextBorrowPayload
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.core.lang.context.ContextTypes
import top.mcfpp.core.lang.ref.NbtAddressProjection
import top.mcfpp.core.lang.ref.NbtHostAddresses
import top.mcfpp.core.lang.ref.NbtSchemaResolver
import top.mcfpp.core.lang.ref.ReferenceNbtMutations
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.optimization.mir.*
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
        val reference = ValueRef.Result(instruction.returnType, result)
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
            emit(MirInstruction.Frame(true))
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
                    scoreOp(it, "=", source)
                }
            }
            written.add(destination)
        }
        for ((destination, argument) in transfers)
            assignScore(destination, snapshots[argument.source] ?: argument.source, argument.delta)
        emit(MirInstruction.Call(target.namespaceID.toString()))
        val resultPlace = instruction.resultPlace?.takeIf {
            !optimizeCopies || Project.config.debugInfo || it in storagePlaces
        }
        instruction.result?.let { result ->
            val returned = returnScore(target)
            val destination = if (resultPlace == null && returned !in saved && mayUseReturnRegister(instruction, block, position, returned))
                returned else temporary(instruction.returnType)
            if (destination != returned) scoreOp(destination, "=", returned)
            results[result] = destination
        }
        if (saved.isNotEmpty()) {
            restoreRegisters(saved)
            emit(MirInstruction.Frame(false))
        }
        if (resultPlace != null && instruction.result != null) {
            scoreOp(place(resultPlace), "=", results.getValue(instruction.result))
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
        if (staticTarget == null) emit(MirInstruction.Frame(true))
        else dataSetValue(staticTarget, top.mcfpp.nbt.tags.CompoundTag())
        instruction.receiver?.let {
            check(staticTarget == null) { "An instance call requires its own stack frame" }
            dataSetFrom(calleeFrame(target).memberIndex("this"), internal("receiver_$id", 1))
        }
        target.normalParams.forEachIndexed { index, parameter ->
            val destination = calleeFrame(target).fieldIndex(parameter.identifier)
            dataSetFrom(destination, internal("arg_${id}_$index", if (staticTarget == null) 1 else 0))
            physical(target.scope.getVar(parameter.identifier)!!)?.let { score ->
                loadScore(score, destination)
            }
        }
        emit(MirInstruction.Call(target.namespaceID.toString()))
        // Unknown implementations may use registers from an independently compiled pack.
        // Recreate literals on demand instead of spilling their cached registers to NBT.
        if (program.effects[instruction.declaration]?.unknown != false) constants.clear()
        instruction.result?.let {
            val destination = internal("result_$id", if (staticTarget == null) 1 else 0)
            dataSetFrom(destination, calleeFrame(target).memberIndex("return"))
        }
        instruction.receiverDestination?.let { destination ->
            dataSetFrom(address(Location(destination, frameOffset = 1)), calleeFrame(target).memberIndex("this"))
            initialized.add(destination)
            materializedPlaces.add(destination)
        }
        if (staticTarget == null) emit(MirInstruction.Frame(false))
        restoreRegisters(saved)
        if (instruction.result != null) bindCallResult(instruction, internal("result_$id"))
        return true
    }

    private fun callNative(instruction: Instruction.Call, target: NativeFunction): Boolean {
        val id = callNumber++
        val reference = types[instruction.returnType] as? top.mcfpp.type.MCFPPNBTRefType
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
        (value as? ValueRef.Result)?.instruction?.let(nbtAddresses::get)?.let { return it }
        if (PrimitiveTypes.closedCommandOperand(type)) {
            check(value is ValueRef.Constant) { "A compile-time command operand requires a complete snapshot" }
            return closedCommandValue(type, value, name)
        }
        val adapter = type.buildUnConcrete(TempPool.getVarIdentify()).apply { isTemp = true }
        val constant = constant(value)?.takeUnless { runtime(value) }
        val known = if (type is MCFPPUnionType && constant != null) {
            val producer = (constant as? CompilerValue.Typed)?.type ?: (value as? ValueRef.Result)?.let {
                (facts.values[blockId to it.instruction]?.type as? TypeKnowledge.Exact)?.type
            } ?: value.type
            when {
                producer == type.typeId && constant is CompilerValue.Typed && constant.payload is CompilerValue.Typed -> constant
                type.types.any { it.typeId == producer } ->
                    if (constant is CompilerValue.Typed) constant else CompilerValue.Typed(producer, constant)
                else -> null
            }
        } else constant
        if (known != null) {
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

    private val nbtAddresses = mutableMapOf<Int, Var<*>>()

    protected fun emitNbtAddress(instruction: NbtAddress): Boolean {
        val errors = Project.errorCount
        val id = instruction.result
        val inputs = instruction.inputs.mapIndexed { index, input ->
            nativeArgument(types.getValue(input.type), input, "nbt_address_${id}_$index")
        }
        val result = try {
            val destination = internal("nbt_address_$id")
            emitInDestination {
                val address = when (instruction.operation) {
                    NbtAddressOperation.BLOCK_AT -> NbtHostAddresses.blockAt(inputs)
                    NbtAddressOperation.BOUND_BLOCK -> NbtHostAddresses.block(requireNotNull(instruction.borrow)
                        .adapter("block_position", ContextTypes.Position) as BoundPositionVar)
                    NbtAddressOperation.DAT -> {
                        val borrow = instruction.borrow
                        val receiver = when (borrow) {
                            is ContextBorrowPayload.CustomPayload ->
                                borrow.adapter("dat_host", borrow.borrowType ?: top.mcfpp.type.MCFPPEntityType.NormalSelector)
                            null -> inputs.single()
                            else -> borrow.adapter("dat_host", top.mcfpp.type.MCFPPEntityType.NormalSelector)
                        }
                        NbtHostAddresses.view(receiver, instruction.type.valueType, null)
                    }
                    NbtAddressOperation.FIELD -> {
                        val receiver = inputs.single()
                        val declaration = requireNotNull(NbtSchemaResolver.field(receiver.type, requireNotNull(instruction.field)))
                        NbtAddressProjection.field(receiver, declaration)
                    }
                    NbtAddressOperation.INDEX -> NbtAddressProjection.index(inputs[0], inputs[1])
                    NbtAddressOperation.PATH -> NbtAddressProjection.path(inputs[0], instruction.type.valueType, inputs[1])
                    NbtAddressOperation.VIEW -> NbtAddressProjection.view(inputs.single(), instruction.type.valueType)
                }
                if (!address.isError) StorageAccess.encodeTo(destination, address)
                address
            }.also { if (!it.isError) nbtResults[id] = destination }
        } catch (failure: ContextAccessException) {
            LogProcessor.error(failure.message.orEmpty())
            return false
        } catch (failure: IllegalArgumentException) {
            LogProcessor.error(failure.message.orEmpty())
            return false
        }
        if (result.isError || Project.errorCount != errors) return false
        nbtAddresses[id] = result
        return true
    }

    protected fun emitNbtCopy(instruction: NbtCopy): Boolean {
        val id = callNumber++
        val type = types.getValue(instruction.destination.type)
        val destination = nativeArgument(type, instruction.destination, "nbt_copy_target_$id")
        val source = nativeArgument(type, instruction.source, "nbt_copy_source_$id")
        val errors = Project.errorCount
        emitInDestination { ReferenceNbtMutations.copyFrom(destination, source) }
        constants.clear()
        return Project.errorCount == errors
    }

    protected fun emitReferenceWrite(instruction: Instruction.ReferenceWrite): Boolean {
        val id = callNumber++
        val type = types.getValue(instruction.reference.type) as top.mcfpp.type.MCFPPReferenceType
        val reference = nativeArgument(type, instruction.reference, "reference_write_$id")
        val value = nativeArgument(types.getValue(instruction.value.type), instruction.value, "reference_value_$id")
        val errors = Project.errorCount
        val result = emitInDestination { top.mcfpp.core.lang.ref.ReferenceAccess.set(reference, value) }
        constants.clear()
        return !result.isError && Project.errorCount == errors
    }

    protected fun enumProjection(instruction: Instruction.EnumProjection) {
        if (!runtime(ValueRef.Result(instruction.type, instruction.result))) return
        val descriptor = top.mcfpp.type.TypeCompositions.runtimeBase(types.getValue(instruction.value.type)) as top.mcfpp.type.MCFPPEnumType
        val input = (instruction.value as? ValueRef.Result)?.let { nbtResults[it.instruction] }
            ?: internal("enum_input_${instruction.result}").also { encode(it, instruction.value) }
        val destination = path(instruction.place)
        val lookup = EnumLookup(::emit)
        if (instruction.field == EnumField.DATA)
            lookup.copyData(descriptor.enum, input, destination, instruction.type == MCFPPNBTType.NBT.typeId) {
                dataSetFrom(destination, input)
            }
        else lookup.project(descriptor.enum, input, destination, instruction.field)
        nbtResults[instruction.result] = destination
        initialized.add(instruction.place)
        materializedPlaces.add(instruction.place)
    }

    protected fun compareTags(instruction: Instruction.Binary) {
        val negated = instruction.operation == "!="
        fun condition(variable: ValueRef, literal: ValueRef): ExecuteClause.IfData? {
            if (literal.type is TypeId.Union || literal is ValueRef.Result && literal.instruction in backendRuntime) return null
            val value = constant(literal) ?: return null
            val tag = StorageAccess.snapshotTag(value, literal.type, types) ?: return null
            val source = (variable as? ValueRef.Result)?.let { nbtResults[it.instruction] }
                ?: return null
            val location = storageLocation(source)?.nbtAddress() ?: return null
            val path = location.path.matchingScalar(tag) ?: return null
            return ExecuteClause.IfData(negated, location.target, path)
        }
        if (optimizeCopies && !Project.config.debugInfo) {
            val direct = condition(instruction.left, instruction.right) ?: condition(instruction.right, instruction.left)
            if (direct != null) {
                val result = temporary(bool)
                storeSuccess(result, direct)
                results[instruction.result] = result
                return
            }
        }
        val probe = internal("compare_left_${instruction.result}")
        val other = internal("compare_right_${instruction.result}")
        encode(probe, instruction.left)
        encode(other, instruction.right)
        val changed = temporary(bool)
        val copy = MirInstruction.DataModify(requireNotNull(storageLocation(probe)), DataModifyMode.SET,
            source = DataSource.From(requireNotNull(storageLocation(other))))
        execute(ExecuteClause.StoreScore(StoreKind.SUCCESS, changed.mir), copy)
        results[instruction.result] = if (instruction.operation == "!=") changed else temporary(bool).also {
            storeSuccess(it, ExecuteClause.IfScoreMatches(false, changed.mir, "0"))
        }
    }

    protected fun emitScoreValue(instruction: Instruction.ScoreValue): Boolean {
        val reference = (instruction.reference as? ValueRef.Result)?.instruction?.let(entityAddresses::remove)
            ?: nativeArgument(MCFPPScoreRefType, instruction.reference, "score_read_${callNumber++}")
        val result = emitInDestination { top.mcfpp.core.lang.ref.ReferenceAccess.scoreValue(reference) }
        if (result !is top.mcfpp.core.lang.MCInt || result.isError) return false
        results[instruction.result] = Score(result.name, result.sbObject.toString())
        return true
    }

    protected fun emitScoreUpdate(instruction: ScoreUpdate): Boolean {
        val id = callNumber++
        val reference = (instruction.reference as? ValueRef.Result)?.instruction?.let(entityAddresses::remove)
            ?: nativeArgument(MCFPPScoreRefType, instruction.reference, "score_target_$id")
        val input = (instruction.value as? ValueRef.Result)?.instruction?.let(entityAddresses::remove)
            ?: nativeArgument(types.getValue(instruction.value.type), instruction.value, "score_operand_$id")
        val errors = Project.errorCount
        val result = emitInDestination { top.mcfpp.core.lang.ref.ReferenceAccess.operateScore(reference, input, instruction.operation) }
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
        val returnType = instruction.returnType
        if (nbt(returnType)) nbtResults[result] = location
        else results[result] = temporary(returnType).also {
            loadScore(it, location)
        }
        instruction.resultPlace?.let { place ->
            dataSetFrom(path(place), location)
            if (!nbt(returnType)) {
                scoreOp(place(place), "=", results.getValue(result))
                scorePlaces.add(place)
            }
            initialized.add(place)
            materializedPlaces.add(place)
        }
    }

    protected fun search(instruction: Instruction.ListMember, position: Int, action: ListAction.Search) {
        val type = if (action is ListAction.Contains) bool else int
        val output = action.output
        if (output != null && !runtime(ValueRef.Result(type, output.result))) return
        val workspace = internal("list_search_${callNumber++}")
        dataSetValue(workspace, top.mcfpp.nbt.tags.CompoundTag())
        dataSetFrom(workspace.memberIndex("source"), address(instruction.receiver))
        encode(workspace.memberIndex("needle"), action.operand.value)
        val state = typeFacts.beforeWrites.getValue(blockId to position)
        val needle = (action.operand.value as? ValueRef.Result)?.let { typeFacts.values[blockId to it.instruction]?.type as? TypeKnowledge.Exact }?.type
            ?: action.operand.value.type
        val scope = ListFacts.matchScope(state, instruction, needle)
        check(scope != ListMatchScope.Unknown) { "Unbound list comparison reached command generation" }
        val index = ListSearch.find(workspace, (scope as? ListMatchScope.Indices)?.values,
            action is ListAction.LastIndexOf, ::emit)
        when (action) {
            is ListAction.Remove -> {
                ListSearch.remove(workspace, index, ::emit)
                emit(Command("execute if score ${ListSearch.key(index)} matches 0.. run")
                    .build(Commands.dataSetFrom(address(instruction.receiver), workspace.memberIndex("output"))))
            }
            is ListAction.Contains -> {
                val result = temporary(bool)
                scoreSet(result, 0)
                execute(ExecuteClause.IfScoreMatches(false, MirLocation.Score(index.name, index.sbObject.toString()), "0.."),
                    MirInstruction.ScoreSet(result.mir, 1))
                results[action.output.result] = result
            }
            is ListAction.IndexOf -> results[action.output.result] = Score(index.name, index.sbObject.toString())
            is ListAction.LastIndexOf -> results[action.output.result] = Score(index.name, index.sbObject.toString())
        }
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
                        it is Instruction.Call && it.effect == Effect.Unknown || it is Instruction.ReferenceWrite || it is NbtCopy ||
                        it is Instruction.ReferenceRead || it is ScoreUpdate || it.isContextBoundary()
                } }) {
            // Source commands can observe physical registers.
            storagePlaces.addAll(symbols.values.map { Place(it.id) })
        }
        // Values read without a full constant, and values crossing a conditional write,
        // need locations. Unchanged unrelated constants remain unmaterialized.
        for (block in reachable) for (instruction in block.instructions) {
            if (instruction is SourceMark) instruction.site?.variables?.forEach {
                if (it.mutable) storagePlaces.add(Place(it.id))
            }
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
