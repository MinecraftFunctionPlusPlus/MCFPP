package top.mcfpp.backend

import top.mcfpp.Project
import top.mcfpp.analysis.*
import top.mcfpp.analysis.PrimitiveTypes.any
import top.mcfpp.analysis.PrimitiveTypes.bool
import top.mcfpp.analysis.PrimitiveTypes.float
import top.mcfpp.analysis.PrimitiveTypes.int
import top.mcfpp.analysis.PrimitiveTypes.nbt
import top.mcfpp.command.Command
import top.mcfpp.command.FloatProviders
import top.mcfpp.core.lang.MCFloat
import top.mcfpp.core.lang.MCInt
import top.mcfpp.debug.PrimitiveDebugSite
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NoStackFunction
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.lib.NBTPath
import top.mcfpp.lib.StorageSource
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.optimization.PassIds
import top.mcfpp.optimization.mir.*
import top.mcfpp.optimization.references
import top.mcfpp.optimization.resultReferences
import top.mcfpp.optimization.successors
import top.mcfpp.type.*
import top.mcfpp.util.TempPool

private val legacyBranchGuardPath = checkNotNull(NbtPathParser.parse("ir_branch_stack[0].guard{condition:1b}"))

/**
 * 将已绑定的 Typed IR 降低为 Minecraft 命令。语义诊断和优化在创建本对象之前完成。
 * 布局准备先发布地址适配器，实际命令生成仍由原有 pendingBackend 边界触发。
 */
internal class PrimitiveBackend(
    function: Function,
    bindings: PrimitiveBackendBindings,
    ir: TypedIR,
    facts: FlowAnalysis.Result,
    typeFacts: FlowAnalysis.Result,
    graph: Map<SymbolId, TypedIR>,
    resolveFunction: (SymbolId) -> Function,
) : PrimitiveCallCommands(function, bindings, ir, facts, typeFacts, graph, resolveFunction) {
    fun generate() {
        val reachable = ir.blocks.filter { it.id in facts.entries }
        val supportsReturn = top.mcfpp.command.TargetCapabilities.forVersion(Project.config.version)?.functionReturnRun == true
        if (top.mcfpp.command.TargetCapabilities.forVersion(Project.config.version)?.functionMacros != true &&
            reachable.any { block ->
                block.instructions.filterIsInstance<Instruction.RawCommand>().any { command ->
                    commandNeedsMacro(command, block.id)
                }
            }) {
            top.mcfpp.util.LogProcessor.error("Target '${Project.config.version}' cannot interpolate runtime values without function macros")
            function.backendValid = false
            return
        }
        val helperScope = (if (function.bodyHandle != null) function.declarationFile?.namespace?.scope else null)
            ?: GlobalScope.getUnsolvedImportNamespace(function.namespace)?.scope
            ?: function.owner?.let { GlobalScope.getUnsolvedImportNamespace(it.namespace)?.scope }
            ?: function.declarationFile?.namespace?.scope
        if (reachable.any { it.id != 0 } && helperScope == null) {
            top.mcfpp.util.LogProcessor.error("Cannot resolve declaration scope for '${function.namespaceID}'")
            return
        }
        for (block in reachable.filter { it.id != 0 }) {
            val destination = NoStackFunction(TempPool.getFunctionIdentify("ir_block"), function)
            destination.namespace = function.namespace
            destination.bodyCompiled = true
            destinations[block.id] = destination
            helperScope!!.addFunction(destination, false)
        }
        val hasControlFlow = ir.blocks.size > 1
        val system = MirLocation.NbtTarget.Storage(SYSTEM_STORAGE)
        val branchStack = MirLocation.Nbt(system, NbtPath(segments = listOf(NbtSegment.Field("ir_branch_stack"))))
        val inlineLoopBodies = if (supportsReturn && !Project.config.debugInfo &&
            Project.config.optimization.enabled(PassIds.CONTROL)) {
            val blocks = reachable.associateBy { it.id }
            val predecessors = reachable.flatMap { it.terminator.successors() }.groupingBy { it }.eachCount()
            reachable.mapNotNull { header ->
                val condition = header.terminator as? Terminator.PresenceBranch ?: return@mapNotNull null
                if (condition.source.path.singleOrNull() != PathSegment.Index(0) || condition.whenAbsent !in blocks)
                    return@mapNotNull null
                val body = blocks[condition.whenPresent] ?: return@mapNotNull null
                if (body.id == header.id || predecessors[body.id] != 1 || body.terminator != Terminator.Jump(header.id) ||
                    body.instructions.any { it is Instruction.RawCommand }) return@mapNotNull null
                header.id to body.id
            }.toMap()
        } else emptyMap()
        val exits = mutableListOf<Function.FrameExit>()
        var scratchInitialization: Int? = null
        scratchReferenced = false
        for (block in reachable) {
            blockId = block.id
            commands.clear()
            currentSources = emptyList()
            val comparison = branchComparison(block)
            var branchClause: ExecuteClause? = null
            var immediateArgument: Pair<Int, ScoreArgument>? = null
            val debugCommands = linkedMapOf<Int, top.mcfpp.debug.DebugPoint?>()
            if (block.id == 0 && hasControlFlow && !supportsReturn)
                execute(ExecuteClause.IfData(true, system, branchStack.path),
                    MirInstruction.DataModify(branchStack, DataModifyMode.SET, source = DataSource.Value("[]")))
            results.clear()
            nbtResults.clear()
            viewResults.clear()
            constants.clear() // Literals must be initialized on every reachable entry.
            initialized.clear()
            initialized.addAll(storagePlaces.filter { facts.entries.getValue(block.id).read(it)?.state == ValueState.INITIALIZED })
            if (!function.optimizedScalar && block.id == 0 && ((!FloatProviders.enabled && function.returnVar is MCFloat) || reachable.any { candidate -> candidate.instructions.any {
                it is Instruction.Call && callUsesScratch(it, candidate.id) ||
                it is Instruction.Construct || it is Instruction.Promote || it is Instruction.Convert || it is VectorOperation ||
                it is Instruction.ReferenceWrite || it is Instruction.ReferenceRead || it is NbtCopy || it is NbtAddress ||
                it is Instruction.ScoreValue || it is ScoreUpdate ||
                it is EntityAddress && it.objective?.let { ref -> runtime(ref, candidate.id) } == true ||
                it is Instruction.StaticRead || it is Instruction.StaticWrite ||
                it is Instruction.EnumProjection || it is Instruction.TextStyleRead || it is Instruction.Elvis ||
                it is Instruction.RawCommand && it.arguments.isNotEmpty() &&
                    (it.effect == Effect.Unknown || commandNeedsMacro(it, candidate.id)) ||
                it is Instruction.Binary && (it.left.type == float || it.right.type == float || it.comparesNbtTags()) ||
                it is Instruction.Read && nbt(symbols.getValue(it.place.root).declaredType) ||
                it is Instruction.Write && storageNames.getValue(it.place.root).startsWith("$") && nbt(symbols.getValue(it.place.root).declaredType) } })) {
                scratchInitialization = function.commands.size + commands.size
                dataSetValue(scratch(), top.mcfpp.nbt.tags.CompoundTag())
            }
            var debugSite: PrimitiveDebugSite? = null
            for ((position, instruction) in block.instructions.withIndex()) {
                if (instruction is SourceMark) {
                    debugSite = instruction.site
                    currentSources = listOfNotNull(instruction.text)
                    continue
                }
                if (Project.config.debugInfo) debugCommands[commands.size] = debugPoint(debugSite, block.id, position)
                when (instruction) {
                is Instruction.Declare -> {
                    val root = Place(instruction.symbol.id)
                    initialized.removeAll { it.root == root.root }
                    materializedPlaces.removeAll { it.root == root.root }
                    scorePlaces.removeAll { it.root == root.root }
                }
                is Instruction.Read -> if (nbt(symbols.getValue(instruction.place.root).declaredType) || instruction.place.path.isNotEmpty()) {
                    val source = address(instruction.location)
                    nbtResults[instruction.result] = if (instruction.result in ir.borrowedFloatReads || mayBorrowNbtRead(instruction, block, position)) source
                    else internal("read_${instruction.result}").also { dataSetFrom(it, source) }
                } else if (runtime(ValueRef.Result(instruction.type, instruction.result))) {
                    val source = place(instruction.place)
                    val snapshot = if (mayReuseRead(instruction, block, position, comparison)) source else temporary(instruction.type)
                    if (snapshot != source) scoreOp(snapshot, "=", source)
                    results[instruction.result] = snapshot
                }
                is Instruction.Write -> {
                    if (instruction.place.root in unmaterializedFloats) continue
                    if (instruction.removesField) {
                        materializedPlaces.add(instruction.place)
                        initialized.remove(instruction.place)
                        dataRemove(address(instruction.location))
                        continue
                    }
                    if (nbt(symbols.getValue(instruction.place.root).declaredType) || instruction.place.path.isNotEmpty()) {
                        materializedPlaces.add(instruction.place)
                        encode(address(instruction.location), instruction.value)
                        initialized.add(instruction.place)
                        continue
                    }
                    if (instruction.place !in storagePlaces && !runtime(instruction.value) && !symbols.getValue(instruction.place.root).forceRuntime) continue
                    materializedPlaces.add(instruction.place)
                    val destination = place(instruction.place)
                    val known = constant(instruction.value)
                    if (known != null && (instruction.value !is ValueRef.Result || instruction.value.instruction !in backendRuntime)) scoreSet(destination, number(known))
                    else {
                        val source = score(instruction.value)
                        if (!optimizeCopies || source != destination) scoreOp(destination, "=", source)
                    }
                    initialized.add(instruction.place)
                    scorePlaces.add(instruction.place)
                }
                is Instruction.Binary -> {
                    if (instruction.result in ir.fusedFloatResults) continue
                    if (!runtime(ValueRef.Result(instruction.type, instruction.result))) continue
                    if (instruction.comparesNbtTags()) {
                        compareTags(instruction)
                        continue
                    }
                    if (instruction === comparison) {
                        branchClause = if (instruction.left.type == float)
                            FloatProviders.comparisonPredicate(floatProviderObject(instruction.left), floatProviderObject(instruction.right), instruction.operation)
                        else scoreComparison(instruction)
                        continue
                    }
                    if (instruction.left.type == float && instruction.right.type == float) {
                        if (FloatProviders.enabled) {
                            val left = floatProviderObject(instruction.left)
                            val right = floatProviderObject(instruction.right)
                            if (instruction.type == float) computeFloat(instruction.result,
                                top.mcfpp.optimization.mir.MirJsonInspectors.renderProvider(
                                    FloatProviders.arithmeticObject(left, right, instruction.operation)))
                            else {
                                val result = temporary(bool)
                                storeSuccess(result, FloatProviders.comparisonPredicate(left, right, instruction.operation))
                                results[instruction.result] = result
                            }
                        } else {
                            val left = legacyFloat(instruction.left)
                            val right = legacyFloat(instruction.right)
                            if (instruction.type == float) {
                                val destination = internal("float_${instruction.result}")
                                LegacyFloatCommands.arithmetic(left, right, instruction.operation, destination, ::emit)
                                nbtResults[instruction.result] = destination
                            } else {
                                val result = temporary(bool)
                                LegacyFloatCommands.comparison(left, right, instruction.operation,
                                    temporary(int).toString(), result.toString(), ::emit)
                                results[instruction.result] = result
                            }
                        }
                        continue
                    }
                    val immediate = immediateScoreArgument(instruction)
                    if (immediate != null) {
                        if (canPassImmediateArgument(instruction, block, position)) immediateArgument = instruction.result to immediate
                        else {
                            val destination = arithmeticDestination(instruction)
                            results[instruction.result] = destination
                            assignScore(destination, immediate.source, immediate.delta)
                        }
                        continue
                    }
                    val condition = if (instruction.operation in comparisons) scoreComparison(instruction) else null
                    if (condition != null) {
                        val result = scoreDestinations[instruction.result] ?: temporary(instruction.type)
                        results[instruction.result] = result
                        scoreSet(result, 0)
                        execute(condition, MirInstruction.ScoreSet(result.mir, 1))
                        continue
                    }
                    val left = score(instruction.left)
                    val right = score(instruction.right)
                    val result = arithmeticDestination(instruction)
                    results[instruction.result] = result
                    when (instruction.operation) {
                        in destructiveArithmetic -> {
                            val swap = optimizeCopies && result == right && instruction.operation in commutativeArithmetic
                            val initial = if (swap) right else left
                            val operand = if (swap) left else right
                            if (!optimizeCopies || result != initial) scoreOp(result, "=", initial)
                            val operation = if (instruction.operation == "&&") "*" else instruction.operation
                            scoreOp(result, "$operation=", operand)
                        }
                        "||" -> {
                            scoreSet(result, 0)
                            execute(ExecuteClause.IfScoreMatches(false, left.mir, "1"), MirInstruction.ScoreSet(result.mir, 1))
                            execute(ExecuteClause.IfScoreMatches(false, right.mir, "1"), MirInstruction.ScoreSet(result.mir, 1))
                        }
                        else -> error("Unsupported score operation ${instruction.operation}")
                    }
                }
                is Instruction.Promote -> {
                    if (!runtime(ValueRef.Result(instruction.type, instruction.result))) continue
                    val source = score(instruction.value)
                    floatFromInt(instruction.result, source)
                }
                is NumberProvider -> numberProvider(instruction)
                is VectorOperation -> vectorOperation(instruction)
                is Instruction.Convert -> convert(instruction)
                is Instruction.EnumProjection -> enumProjection(instruction)
                is Instruction.StaticRead -> readStatic(instruction)
                is Instruction.StaticWrite -> encode(staticAddress(instruction.storage), instruction.value)
                is Instruction.TextStyleRead -> readTextStyle(instruction)
                is Instruction.Elvis -> elvis(instruction)
                is Instruction.RawCommand -> rawCommand(instruction)
                is EntityAddress -> if (!emitEntityAddress(instruction)) {
                    function.backendValid = false
                    return
                }
                is NbtAddress -> if (!emitNbtAddress(instruction)) {
                    function.backendValid = false
                    return
                }
                is NbtCopy -> if (!emitNbtCopy(instruction)) {
                    function.backendValid = false
                    return
                }
                is ContextRegion -> if (!emitContextRegion(instruction, position)) {
                    function.backendValid = false
                    return
                }
                is BorrowedContextCall -> if (!emitBorrowedContextCall(instruction, position)) {
                    function.backendValid = false
                    return
                }
                is Instruction.ReferenceWrite -> if (!emitReferenceWrite(instruction)) {
                    function.backendValid = false
                    return
                }
                is Instruction.ReferenceRead -> if (!emitReferenceRead(instruction)) {
                    function.backendValid = false
                    return
                }
                is Instruction.ScoreValue -> if (!emitScoreValue(instruction)) {
                    function.backendValid = false
                    return
                }
                is ScoreUpdate -> if (!emitScoreUpdate(instruction)) {
                    function.backendValid = false
                    return
                }
                is Instruction.CaptureKey -> {
                    val destination = internal("map_key_${instruction.result}")
                    dataSetValue(destination, top.mcfpp.nbt.tags.CompoundTag())
                    encode(destination.memberIndex("key"), instruction.value)
                }
                is Instruction.MapMember -> map(instruction)
                is Instruction.MapProjection -> projection(instruction, position)
                is Instruction.ListMember -> {
                    val action = instruction.action
                    if (action is ListAction.Search) { search(instruction, position, action); continue }
                    val destination = address(instruction.receiver)
                    if (action is ListAction.Size) {
                        if (runtime(ValueRef.Result(int, action.output.result)))
                            results[action.output.result] = temporary(int).also { loadScore(it, destination, scale = null) }
                        continue
                    }
                    val id = callNumber++
                    fun source(operand: ListOperand): NBTPath = (operand.value as? ValueRef.Result)?.let { nbtResults[it.instruction] }
                        ?: internal("list_value_$id").also { target -> encode(target, operand.value) }
                    fun index(operand: ListIndex): MCInt = operand.known?.let(::MCInt) ?: MCInt("list_index_$id").apply {
                            nbtPath = internal(identifier); isDataOnly = true
                            encode(nbtPath, operand.value)
                            StorageAccess.publishNbt(this)
                    }
                    when (action) {
                        ListAction.Clear -> dataSetValue(destination, ListTag())
                        is ListAction.RemoveAt -> dataRemove(destination.intIndex(index(action.index)))
                        is ListAction.Append -> dataModifyFrom(destination, DataModifyMode.APPEND, source(action.operand))
                        is ListAction.Prepend -> dataModifyFrom(destination, DataModifyMode.PREPEND, source(action.operand))
                        is ListAction.AppendAll -> dataModifyFrom(destination, DataModifyMode.APPEND, source(action.operand).iteratorIndex())
                        is ListAction.PrependAll -> dataModifyFrom(destination, DataModifyMode.PREPEND, source(action.operand).iteratorIndex())
                        is ListAction.Insert -> {
                            val input = source(action.operand)
                            if (action.index.known == null) emit(Command("data modify").build(destination.toCommandPart())
                                .build("insert").buildMacro(index(action.index)).build("from").build(input.toCommandPart()))
                            else dataModifyFrom(destination, DataModifyMode.INSERT, input, action.index.known)
                        }
                    }
                }
                is Instruction.DictionaryMember -> {
                    val destination = address(instruction.receiver)
                    when (val action = instruction.action) {
                        DictionaryAction.Clear -> dataSetValue(destination, top.mcfpp.nbt.tags.CompoundTag())
                        is DictionaryAction.Remove -> dataRemove(destination.memberIndex(StorageAccess.quotedKey(requireNotNull(action.key.known))))
                        is DictionaryAction.Merge -> {
                            val source = internal("merge_${callNumber++}")
                            encode(source, action.argument)
                            dataModifyFrom(destination, DataModifyMode.MERGE, source)
                        }
                        is DictionaryAction.ContainsKey -> {
                            val result = temporary(bool)
                            val key = destination.memberIndex(StorageAccess.quotedKey(requireNotNull(action.key.known)))
                            val location = storageLocation(key)?.nbtAddress()
                            if (location == null) emit(Command("execute store success score $result if data").build(key.toCommandPart()))
                            else storeSuccess(result, ExecuteClause.IfData(false, location.target, location.path))
                            results[action.output.result] = result
                        }
                    }
                }
                is Instruction.CaptureIndex -> {
                    val target = internal("index_${instruction.result}")
                    if (!instruction.normalizeNegative) encode(target, instruction.value)
                    else {
                        val index = temporary(int)
                        val length = temporary(int)
                        scoreOp(index, "=", score(instruction.value))
                        loadScore(length, address(instruction.container), scale = null)
                        execute(ExecuteClause.IfScoreMatches(false, index.mir, "..-1"), MirInstruction.ScoreOp(index.mir, "+=", length.mir))
                        storeScore(target, index, "int")
                    }
                }
                is Instruction.Construct -> {
                    val destination = path(instruction.place)
                    val vector = vectorRepresentation(types[instruction.type])
                    val literal = constant(ValueRef.Result(instruction.type, instruction.result))?.takeUnless { instruction.result in backendRuntime }
                        ?.let { StorageAccess.snapshotTag(it, instruction.type, types) }
                    if (literal != null) dataSetValue(destination, literal)
                    else if (vector != null && instruction.sequence) {
                        dataSetValue(destination, VectorCommands.zeros(vector))
                        for ((segment, value) in instruction.parts)
                            encode(destination.intIndex((segment as PathSegment.Index).index), value)
                    }
                    else if (instruction.sequence) {
                        val empty = if (TypeRelations.arrayElementType(instruction.type) != null)
                            types.getValue(instruction.type).defaultValue() as Tag<*> else ListTag()
                        dataSetValue(destination, empty)
                        for ((segment, value) in instruction.parts) {
                            val source = internal("part_${instruction.result}_${(segment as PathSegment.Index).index}")
                            encode(source, value)
                            dataModifyFrom(destination, DataModifyMode.APPEND, source)
                        }
                    } else {
                        dataSetValue(destination, top.mcfpp.nbt.tags.CompoundTag())
                        instruction.parts.forEach { (segment, value) ->
                            encode(destination.memberIndex(StorageAccess.quotedKey((segment as PathSegment.Field).name)), value)
                        }
                    }
                    nbtResults[instruction.result] = destination
                    initialized.add(instruction.place)
                    materializedPlaces.add(instruction.place)
                }
                is Instruction.View -> {
                    if (nbt(instruction.value.type)) {
                        nbtResults[instruction.result] = (instruction.value.source as? ValueRef.Result)?.let { nbtResults[it.instruction] }
                            ?: address(instruction.value.location)
                    } else {
                        viewResults[instruction.result] = instruction.value
                        score(ValueRef.Result(instruction.value.type, instruction.result))
                    }
                }
                is Instruction.Call -> {
                    if (!call(instruction, block, position, immediateArgument)) {
                        function.backendValid = false
                        return
                    }
                    immediateArgument = null
                }
            }
            }
            if (Project.config.debugInfo) debugCommands[commands.size] =
                if (block.terminator is Terminator.Jump) null
                else debugPoint(debugSite, block.id, block.instructions.size)
            fun jump(target: Int) {
                emit(MirInstruction.Call(destinations.getValue(target).namespaceID.toString(), returning = supportsReturn))
            }
            fun guardedBranch(condition: Score, whenTrue: Int, whenFalse: Int) {
                // Each recursive branch owns a guard so loops cannot change the caller's choice.
                val top = NBTPath(StorageSource(SYSTEM_STORAGE)).memberIndex("ir_branch_stack").intIndex(0)
                emit(MirInstruction.DataModify(branchStack, DataModifyMode.PREPEND, source = DataSource.Value("{guard:{condition:0b}}")))
                storeScore(top.memberIndex("guard").memberIndex("condition"), condition, "byte")
                val guard = ExecuteClause.IfData(false, system, legacyBranchGuardPath)
                execute(guard, MirInstruction.Call(destinations.getValue(whenTrue).namespaceID.toString()))
                execute(guard.copy(negated = true), MirInstruction.Call(destinations.getValue(whenFalse).namespaceID.toString()))
                dataRemove(top)
            }
            when (val terminator = block.terminator) {
                is Terminator.Jump -> jump(terminator.block)
                is Terminator.Branch -> {
                    val known = constant(terminator.condition) as? CompilerValue.Bool
                    if (known != null && (terminator.condition !is ValueRef.Result || terminator.condition.instruction !in backendRuntime)) jump(if (known.value) terminator.whenTrue else terminator.whenFalse)
                    else if (!supportsReturn) guardedBranch(score(terminator.condition), terminator.whenTrue, terminator.whenFalse)
                    else {
                        val clause = branchClause ?: ExecuteClause.IfScoreMatches(false, score(terminator.condition).mir, "1")
                        execute(clause, MirInstruction.Call(destinations.getValue(terminator.whenTrue).namespaceID.toString(), returning = true))
                        jump(terminator.whenFalse)
                    }
                }
                is Terminator.PresenceBranch -> {
                    val present = terminator.whenPresent
                    val absent = terminator.whenAbsent
                    when {
                        present !in destinations -> jump(absent)
                        absent !in destinations -> jump(present)
                        block.id in inlineLoopBodies -> execute(ifData(path(terminator.source), negated = true),
                            MirInstruction.Call(destinations.getValue(absent).namespaceID.toString(), returning = true))
                        supportsReturn -> {
                            execute(ifData(path(terminator.source)),
                                MirInstruction.Call(destinations.getValue(present).namespaceID.toString(), returning = true))
                            jump(absent)
                        }
                        else -> {
                            val condition = temporary(bool)
                            scoreSet(condition, 0)
                            execute(ifData(path(terminator.source)), MirInstruction.ScoreSet(condition.mir, 1))
                            guardedBranch(condition, present, absent)
                        }
                    }
                }
                is Terminator.ScoreBranch -> {
                    check(supportsReturn) { "Raw scoreboard loop control requires function return commands" }
                    val score = MirLocation.Score(terminator.score.player, terminator.score.objective)
                    execute(ExecuteClause.IfScoreMatches(terminator.negated, score, terminator.range),
                        MirInstruction.Call(destinations.getValue(terminator.whenTrue).namespaceID.toString(), returning = true))
                    jump(terminator.whenFalse)
                }
                is Terminator.Return -> {
                    terminator.value?.let { value ->
                        val destination = frame().memberIndex("return")
                        if (function.optimizedScalar) {
                            val destinationScore = returnScore(function)
                            val known = constant(value)
                            if (known != null && (value !is ValueRef.Result || value.instruction !in backendRuntime))
                                scoreSet(destinationScore, number(known))
                            else {
                                val source = score(value)
                                if (!optimizeCopies || source != destinationScore) scoreOp(destinationScore, "=", source)
                            }
                        }
                        else if (!FloatProviders.enabled && function.returnVar is MCFloat)
                            dataSetFrom(destination, legacyFloat(value))
                        else encode(destination, value)
                    }
                    if ((hasControlFlow || terminator.value != null || terminator.commandStatus != null) && supportsReturn) {
                        emit(MirInstruction.Return(terminator.commandStatus ?: 0))
                        val destination = destinations.getValue(block.id)
                        exits.add(Function.FrameExit(destination, destination.commands.size + commands.size - 1))
                    }
                }
                Terminator.Unreachable -> error("Reachable block without terminator")
            }
            val destination = destinations.getValue(block.id)
            val prefix = mirLowering.function(destination).body
            destination.runInFunction { commands.forEachIndexed { index, statement ->
                val command = mirLowering.publish(statement)
                if (Project.config.debugInfo) {
                    command.debugPointCaptured = true
                    command.debugPoint = debugCommands.entries.lastOrNull { it.key <= index }?.value
                }
                Function.addCommand(command)
            } }
            destination.mirBody = prefix + commands
        }
        for ((header, body) in inlineLoopBodies) {
            val absorbed = destinations.getValue(body)
            val destination = destinations.getValue(header)
            destination.commands.addAll(absorbed.commands)
            destination.mirBody = destination.mirBody.orEmpty() + absorbed.mirBody.orEmpty()
            requireNotNull(helperScope).removeFunction(absorbed)
        }
        // Use the generated addresses across every block, including macro arguments. A raw
        // observer in an instrumented body may address the scratch compound directly.
        val dispatchOnly = reachable.singleOrNull()?.instructions?.all {
            it is SourceMark || it is Instruction.Call && it.result == null && it.arguments.isEmpty() && it.receiver == null
        } == true
        val unusedInitialization = scratchInitialization?.takeIf {
            !scratchReferenced && !Project.config.debugInfo && Project.config.optimization.enabled(PassIds.DEAD) &&
                (dispatchOnly || program.effects[function.declarationId]?.unknown == false)
        }
        if (unusedInitialization != null) {
            function.commands.removeAt(unusedInitialization)
            function.mirBody = mirLowering.function(function).body
        }
        function.frameExits.addAll(exits.map { exit ->
            if (unusedInitialization != null && exit.function === function) exit.copy(commandIndex = exit.commandIndex - 1)
            else exit
        })
    }

    private fun vectorOperation(instruction: VectorOperation) {
        val vector = instruction.vector
        val operands = instruction.operands.mapIndexed { index, value ->
            val existing = (value as? ValueRef.Result)?.let { nbtResults[it.instruction] }
            val path = existing?.takeIf { it.source is top.mcfpp.lib.StorageSource && !it.pathToCommandPart().isMacro }
                ?: internal("vector_${instruction.result}_operand_$index").also { encode(it, value) }
            val descriptor = types[value.type] as? top.mcfpp.type.MCFPPVectorType
            VectorCommands.Operand(path, descriptor != null, descriptor?.floating ?: (value.type == float))
        }
        when (val operator = instruction.operator) {
            "==", "!=" -> {
                val result = temporary(bool)
                storeSuccess(result, VectorCommands.equality(vector, operands, operator == "!="))
                results[instruction.result] = result
            }
            "length" -> {
                val destination = internal("float_${instruction.result}")
                computeFloat(destination, VectorCommands.length(vector, operands.single()))
                nbtResults[instruction.result] = destination
            }
            else -> {
                val destination = internal("vector_${instruction.result}")
                dataSetValue(destination, VectorCommands.zeros(vector))
                repeat(vector.dimension) { index ->
                    computeInto(destination.intIndex(index), VectorCommands.mode(vector),
                        VectorCommands.componentExpression(operator, vector, operands, index))
                }
                nbtResults[instruction.result] = destination
            }
        }
    }

    private fun mayBorrowNbtRead(instruction: Instruction.Read, block: BasicBlock, position: Int): Boolean {
        if (!optimizeCopies || Project.config.debugInfo || instruction.location.frameOffset != 0 ||
            instruction.location.indices.isNotEmpty() || instruction.location.keys.isNotEmpty() ||
            instruction.location.captured.isNotEmpty()) return false
        val usedInExit = when (val exit = block.terminator) {
            is Terminator.Return -> exit.value?.let { instruction.result in it.resultReferences() } == true
            is Terminator.Branch -> instruction.result in exit.condition.resultReferences()
            else -> false
        }
        val lastUse = if (usedInExit) block.instructions.size
        else ((position + 1)..block.instructions.lastIndex).lastOrNull { instruction.result in block.instructions[it].references() }
            ?: return true
        val target = instruction.place
        for (index in (position + 1) until lastUse) {
            val between = block.instructions[index]
            val preserves = when (between) {
                is Instruction.Declare, is SourceMark, is Instruction.Read, is Instruction.Binary,
                is Instruction.Promote, is Instruction.Convert, is Instruction.EnumProjection,
                is Instruction.StaticRead, is Instruction.TextStyleRead, is Instruction.Elvis,
                is Instruction.View, is Instruction.CaptureKey, is Instruction.CaptureIndex,
                is Instruction.MapProjection, is VectorOperation, is EntityAddress, is NbtAddress -> true
                is NumberProvider -> between.type == float
                is Instruction.Write -> !between.place.overlaps(target)
                is Instruction.Construct -> !between.place.overlaps(target)
                is Instruction.ListMember -> between.operation.query || !between.receiver.place.overlaps(target)
                is Instruction.MapMember -> between.operation.query || !between.receiver.place.overlaps(target)
                is Instruction.DictionaryMember -> between.operation == DictionaryOperation.CONTAINS_KEY ||
                    !between.receiver.place.overlaps(target)
                is Instruction.Call -> between.effect != Effect.Unknown &&
                    between.receiverDestination?.overlaps(target) != true &&
                    between.resultPlace?.overlaps(target) != true &&
                    (between.effect !is Effect.Writes || between.effect.places.none { it.overlaps(target) })
                is Instruction.RawCommand -> between.effect != Effect.Unknown
                else -> false
            }
            if (!preserves) return false
        }
        if (lastUse < block.instructions.size) {
            when (val consumer = block.instructions[lastUse]) {
                is Instruction.Construct -> if (consumer.place.overlaps(target)) return false
                is Instruction.Write -> if (consumer.place.overlaps(target) && consumer.place != target) return false
                is Instruction.EnumProjection -> if (consumer.place.overlaps(target)) return false
                is Instruction.TextStyleRead -> if (consumer.place.overlaps(target)) return false
                is Instruction.Elvis -> if (consumer.place.overlaps(target)) return false
                else -> Unit
            }
        }
        return true
    }

    private fun debugPoint(site: PrimitiveDebugSite?, block: Int, position: Int): top.mcfpp.debug.DebugPoint? {
        site ?: return null
        val state = typeFacts.beforeWrites[block to position] ?: typeFacts.entries[block]
        val variables = site.variables.map { symbol ->
            val place = Place(symbol.id)
            val type = types[symbol.declaredType]?.typeName ?: symbol.declaredType.toString()
            val constant = if (!symbol.mutable) state?.read(place)?.value as? ValueKnowledge.Constant else null
            if (constant != null) top.mcfpp.debug.DebugVariable(symbol.name, type, "constant",
                value = top.mcfpp.debug.DebugMetadata.constantJson(constant.value))
            else {
                val address = address(bindings.location(symbol))
                val layout = layout(place).let { if (it is StorageLayout.Nbt) StorageLayout.Nbt(address.source.toCommand().toString(), address.pathToCommandPart().toString()) else it }
                top.mcfpp.debug.DebugMetadata.variable(symbol.name, type, layout, address.toCommandPart().toString())
            }
        }
        return top.mcfpp.debug.DebugMetadata.source(site.owner, site.context, variables)
    }
}
