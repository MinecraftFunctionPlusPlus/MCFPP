package top.mcfpp.backend

import top.mcfpp.Project
import top.mcfpp.analysis.*
import top.mcfpp.analysis.PrimitiveTypes.any
import top.mcfpp.analysis.PrimitiveTypes.bool
import top.mcfpp.analysis.PrimitiveTypes.float
import top.mcfpp.analysis.PrimitiveTypes.int
import top.mcfpp.analysis.PrimitiveTypes.nbt
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.FloatProviders
import top.mcfpp.core.lang.MCFloat
import top.mcfpp.core.lang.MCInt
import top.mcfpp.debug.PrimitiveDebugSite
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NoStackFunction
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.optimization.PassIds
import top.mcfpp.command.CommandTag
import top.mcfpp.optimization.references
import top.mcfpp.optimization.resultReferences
import top.mcfpp.optimization.successors
import top.mcfpp.type.*
import top.mcfpp.util.TempPool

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
        fun containsFunction(declaration: Function): Boolean = declaration === function || declaration.compiledFunctions.values.any(::containsFunction)
        fun contains(template: top.mcfpp.model.compound.DataTemplate): Boolean {
            if (template.constructors.any(::containsFunction) || template.scope.functions.values.flatten().any(::containsFunction)) return true
            return template is top.mcfpp.model.compound.GenericDataTemplate && template.compiledTemplates.values.any(::contains)
        }
        val helperScope = (if (function.bodyHandle != null) function.declarationFile?.namespace?.scope else null)
            ?: GlobalScope.getNamespace(function.namespace)?.scope ?: (
            GlobalScope.localNamespaces.values + GlobalScope.libNamespaces.values + GlobalScope.stdNamespaces.values
        ).firstOrNull { namespace ->
            var found = namespace.scope.functions.values.flatten().any(::containsFunction)
            namespace.scope.forEachTemplate { if (contains(it)) found = true }
            namespace.scope.forEachObject { if (it is top.mcfpp.model.compound.DataTemplate && contains(it)) found = true }
            found
        }?.scope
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
            literalAssignments.clear()
            val comparison = branchComparison(block)
            var branchClause: String? = null
            var immediateArgument: Pair<Int, ScoreArgument>? = null
            val debugCommands = linkedMapOf<Int, top.mcfpp.debug.DebugPoint?>()
            if (block.id == 0 && hasControlFlow && !supportsReturn) commands.add("execute unless data storage mcfpp:system ir_branch_stack run data modify storage mcfpp:system ir_branch_stack set value []")
            results.clear()
            nbtResults.clear()
            viewResults.clear()
            constants.clear() // Literals must be initialized on every reachable entry.
            initialized.clear()
            initialized.addAll(storagePlaces.filter { facts.entries.getValue(block.id).read(it)?.state == ValueState.INITIALIZED })
            if (!function.optimizedScalar && block.id == 0 && ((!FloatProviders.enabled && function.returnVar is MCFloat) || reachable.any { candidate -> candidate.instructions.any {
                it is Instruction.Call && callUsesScratch(it, candidate.id) ||
                it is Instruction.Construct || it is Instruction.Promote || it is Instruction.Convert ||
                it is Instruction.ReferenceWrite || it is Instruction.ReferenceRead ||
                it is EntityAddress && it.objective?.let { ref -> runtime(ref, candidate.id) } == true ||
                it is Instruction.StaticRead || it is Instruction.StaticWrite ||
                it is Instruction.EnumProjection || it is Instruction.TextStyleRead || it is Instruction.Elvis ||
                it is Instruction.RawCommand && it.arguments.isNotEmpty() &&
                    (it.effect == Effect.Unknown || commandNeedsMacro(it, candidate.id)) ||
                it is Instruction.Binary && (it.left.type == float || it.right.type == float) ||
                it is Instruction.Read && nbt(symbols.getValue(it.place.root).declaredType) ||
                it is Instruction.Write && storageNames.getValue(it.place.root).startsWith("$") && nbt(symbols.getValue(it.place.root).declaredType) } })) {
                scratchInitialization = function.commands.size + commands.size
                emit(Commands.dataSetValue(scratch(), top.mcfpp.nbt.tags.CompoundTag()))
            }
            var debugSite: PrimitiveDebugSite? = null
            for ((position, instruction) in block.instructions.withIndex()) {
                if (instruction is SourceMark) {
                    debugSite = instruction.site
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
                    else internal("read_${instruction.result}").also { emit(Commands.dataSetFrom(it, source)) }
                } else if (runtime(ValueRef.Result(instruction.type, instruction.result))) {
                    val source = place(instruction.place)
                    val snapshot = if (mayReuseRead(instruction, block, position, comparison)) source else temporary(instruction.type)
                    if (snapshot != source) commands += "scoreboard players operation $snapshot = $source"
                    results[instruction.result] = snapshot
                }
                is Instruction.Write -> {
                    if (instruction.place.root in unmaterializedFloats) continue
                    if (instruction.removesField) {
                        materializedPlaces.add(instruction.place)
                        initialized.remove(instruction.place)
                        emit(Command("data remove").build(address(instruction.location).toCommandPart()))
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
                    if (known != null && (instruction.value !is ValueRef.Result || instruction.value.instruction !in backendRuntime)) commands += "scoreboard players set $destination ${number(known)}"
                    else {
                        val source = score(instruction.value)
                        if (!optimizeCopies || source != destination) commands += "scoreboard players operation $destination = $source"
                    }
                    initialized.add(instruction.place)
                    scorePlaces.add(instruction.place)
                }
                is Instruction.Binary -> {
                    if (instruction.result in ir.fusedFloatResults) continue
                    if (!runtime(ValueRef.Result(instruction.type, instruction.result))) continue
                    if (instruction === comparison) {
                        branchClause = if (instruction.left.type == float)
                            FloatProviders.comparisonClause(floatProvider(instruction.left), floatProvider(instruction.right), instruction.operation)
                        else scoreComparison(instruction)
                        continue
                    }
                    if (instruction.left.type == float && instruction.right.type == float) {
                        if (FloatProviders.enabled) {
                            val left = floatProvider(instruction.left)
                            val right = floatProvider(instruction.right)
                            if (instruction.type == float) computeFloat(instruction.result,
                                FloatProviders.arithmeticProvider(left, right, instruction.operation))
                            else {
                                val result = temporary(bool)
                                commands += "execute store success score $result ${FloatProviders.comparisonClause(left, right, instruction.operation)}"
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
                        commands += "scoreboard players set $result 0"
                        commands += "execute $condition run scoreboard players set $result 1"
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
                            if (!optimizeCopies || result != initial) commands += "scoreboard players operation $result = $initial"
                            val operation = if (instruction.operation == "&&") "*" else instruction.operation
                            commands += "scoreboard players operation $result $operation= $operand"
                        }
                        "||" -> {
                            commands += "scoreboard players set $result 0"
                            commands += "execute if score $left matches 1 run scoreboard players set $result 1"
                            commands += "execute if score $right matches 1 run scoreboard players set $result 1"
                        }
                        else -> error("Unsupported score operation ${instruction.operation}")
                    }
                }
                is Instruction.Promote -> {
                    if (!runtime(ValueRef.Result(instruction.type, instruction.result))) continue
                    val source = score(instruction.value)
                    floatFromInt(instruction.result, source)
                }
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
                is Instruction.CaptureKey -> {
                    val destination = internal("map_key_${instruction.result}")
                    emit(Commands.dataSetValue(destination, top.mcfpp.nbt.tags.CompoundTag()))
                    encode(destination.memberIndex("key"), instruction.value)
                }
                is Instruction.MapMember -> map(instruction)
                is Instruction.MapProjection -> projection(instruction, position)
                is Instruction.ListMember -> {
                    if (instruction.operation.search) { search(instruction, position); continue }
                    val destination = address(instruction.receiver)
                    val id = callNumber++
                    val source = internal("list_value_$id")
                    instruction.argument?.let { encode(source, it) }
                    val index = instruction.index?.let { value ->
                        instruction.knownIndex?.let(::MCInt) ?: MCInt("list_index_$id").apply {
                            nbtPath = internal(identifier); isDataOnly = true
                            encode(nbtPath, value)
                            StorageAccess.publishNbt(this)
                        }
                    }
                    when (instruction.operation) {
                        ListOperation.CLEAR -> emit(Commands.dataSetValue(destination, ListTag()))
                        ListOperation.REMOVE_AT -> emit(Command("data remove").build(destination.intIndex(index!!).toCommandPart()))
                        else -> {
                            val command = Command("data modify").build(destination.toCommandPart())
                            when (instruction.operation) {
                                ListOperation.APPEND, ListOperation.APPEND_ALL -> command.build("append")
                                ListOperation.PREPEND, ListOperation.PREPEND_ALL -> command.build("prepend")
                                ListOperation.INSERT -> {
                                    command.build("insert")
                                    if (instruction.knownIndex != null) command.build(instruction.knownIndex.toString()) else command.buildMacro(index!!)
                                }
                                else -> error("Not an insertion")
                            }
                            emit(command.build("from").build((if (instruction.operation.bulk) source.iteratorIndex() else source).toCommandPart()))
                        }
                    }
                }
                is Instruction.DictionaryMember -> {
                    val destination = address(instruction.receiver)
                    when (instruction.operation) {
                        DictionaryOperation.CLEAR -> emit(Commands.dataSetValue(destination, top.mcfpp.nbt.tags.CompoundTag()))
                        DictionaryOperation.REMOVE -> emit(Command("data remove").build(destination.memberIndex(StorageAccess.quotedKey(instruction.key!!)).toCommandPart()))
                        DictionaryOperation.MERGE -> {
                            val source = internal("merge_${callNumber++}")
                            encode(source, instruction.argument!!)
                            emit(Command("data modify").build(destination.toCommandPart()).build("merge from").build(source.toCommandPart()))
                        }
                        DictionaryOperation.CONTAINS_KEY -> {
                            val result = temporary(bool)
                            emit(Command("execute store success score $result if data")
                                .build(destination.memberIndex(StorageAccess.quotedKey(instruction.key!!)).toCommandPart()))
                            results[instruction.result!!] = result
                        }
                    }
                }
                is Instruction.CaptureIndex -> {
                    val index = temporary(int)
                    val length = temporary(int)
                    commands += "scoreboard players operation $index = ${score(instruction.value)}"
                    emit(Command("execute store result score $length run data get")
                        .build(address(instruction.container).toCommandPart()).build("1"))
                    commands += "execute if score $index matches ..-1 run scoreboard players operation $index += $length"
                    commands += "execute store result ${internal("index_${instruction.result}").toCommandPart()} int 1 run scoreboard players get $index"
                }
                is Instruction.Construct -> {
                    val destination = path(instruction.place)
                    val literal = constant(ValueRef.Result(instruction.type, instruction.result))?.takeUnless { instruction.result in backendRuntime }
                        ?.let { StorageAccess.snapshotTag(it, instruction.type, types) }
                    if (literal != null) emit(Commands.dataSetValue(destination, literal))
                    else if (instruction.sequence) {
                        val empty = if (TypeRelations.arrayElementType(instruction.type) != null)
                            types.getValue(instruction.type).defaultValue() as Tag<*> else ListTag()
                        emit(Commands.dataSetValue(destination, empty))
                        for ((segment, value) in instruction.parts) {
                            val source = internal("part_${instruction.result}_${(segment as PathSegment.Index).index}")
                            encode(source, value)
                            commands += "data modify ${destination.toCommandPart()} append from ${source.toCommandPart()}"
                        }
                    } else {
                        emit(Commands.dataSetValue(destination, top.mcfpp.nbt.tags.CompoundTag()))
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
                else -> error("Unsupported primitive instruction")
            }
            }
            if (Project.config.debugInfo) debugCommands[commands.size] =
                if (block.terminator is Terminator.Jump) null
                else debugPoint(debugSite, block.id, block.instructions.size)
            fun jump(target: Int) {
                val prefix = if (supportsReturn) "return run function" else "function"
                commands += "$prefix ${destinations.getValue(target).namespaceID}"
            }
            fun guardedBranch(condition: Score, whenTrue: Int, whenFalse: Int) {
                // Each recursive branch owns a guard so loops cannot change the caller's choice.
                commands += "data modify storage mcfpp:system ir_branch_stack prepend value {condition:0b}"
                commands += "execute store result storage mcfpp:system ir_branch_stack[0].condition byte 1 run scoreboard players get $condition"
                commands += "execute if data storage mcfpp:system ir_branch_stack[0]{condition:1b} run function ${destinations.getValue(whenTrue).namespaceID}"
                commands += "execute unless data storage mcfpp:system ir_branch_stack[0]{condition:1b} run function ${destinations.getValue(whenFalse).namespaceID}"
                commands += "data remove storage mcfpp:system ir_branch_stack[0]"
            }
            when (val terminator = block.terminator) {
                is Terminator.Jump -> jump(terminator.block)
                is Terminator.Branch -> {
                    val known = constant(terminator.condition) as? CompilerValue.Bool
                    if (known != null && (terminator.condition !is ValueRef.Result || terminator.condition.instruction !in backendRuntime)) jump(if (known.value) terminator.whenTrue else terminator.whenFalse)
                    else if (!supportsReturn) guardedBranch(score(terminator.condition), terminator.whenTrue, terminator.whenFalse)
                    else {
                        val clause = branchClause ?: "if score ${score(terminator.condition)} matches 1"
                        commands += "execute $clause run return run function ${destinations.getValue(terminator.whenTrue).namespaceID}"
                        jump(terminator.whenFalse)
                    }
                }
                is Terminator.PresenceBranch -> {
                    val present = terminator.whenPresent
                    val absent = terminator.whenAbsent
                    when {
                        present !in destinations -> jump(absent)
                        absent !in destinations -> jump(present)
                        block.id in inlineLoopBodies -> emit(Command("execute unless data").build(path(terminator.source).toCommandPart())
                            .build("run return run function ${destinations.getValue(absent).namespaceID}"))
                        supportsReturn -> {
                            emit(Command("execute if data").build(path(terminator.source).toCommandPart())
                                .build("run return run function ${destinations.getValue(present).namespaceID}"))
                            jump(absent)
                        }
                        else -> {
                            val condition = temporary(bool)
                            commands += "scoreboard players set $condition 0"
                            emit(Command("execute if data").build(path(terminator.source).toCommandPart())
                                .build("run scoreboard players set $condition 1"))
                            guardedBranch(condition, present, absent)
                        }
                    }
                }
                is Terminator.ScoreBranch -> {
                    check(supportsReturn) { "Raw scoreboard loop control requires function return commands" }
                    commands += "execute ${terminator.clause} run return run function ${destinations.getValue(terminator.whenTrue).namespaceID}"
                    jump(terminator.whenFalse)
                }
                is Terminator.Return -> {
                    terminator.value?.let { value ->
                        val destination = frame().memberIndex("return")
                        if (function.optimizedScalar) {
                            val destinationScore = returnScore(function)
                            val known = constant(value)
                            if (known != null && (value !is ValueRef.Result || value.instruction !in backendRuntime))
                                commands += "scoreboard players set $destinationScore ${number(known)}"
                            else {
                                val source = score(value)
                                if (!optimizeCopies || source != destinationScore) commands += "scoreboard players operation $destinationScore = $source"
                            }
                        }
                        else if (!FloatProviders.enabled && function.returnVar is MCFloat)
                            emit(Commands.dataSetFrom(destination, legacyFloat(value)))
                        else encode(destination, value)
                    }
                    if ((hasControlFlow || terminator.value != null || terminator.commandStatus != null) && supportsReturn) {
                        commands += "return ${terminator.commandStatus ?: 0}"
                        val destination = destinations.getValue(block.id)
                        exits.add(Function.FrameExit(destination, destination.commands.size + commands.size - 1))
                    }
                }
                Terminator.Unreachable -> error("Reachable block without terminator")
            }
            val destination = destinations.getValue(block.id)
            destination.runInFunction { commands.forEachIndexed { index, command ->
                if (command.toString() in literalAssignments) command.tagged(CommandTag.SCORE_LITERAL_ASSIGNMENT)
                if (Project.config.debugInfo) {
                    command.debugPointCaptured = true
                    command.debugPoint = debugCommands.entries.lastOrNull { it.key <= index }?.value
                }
                Function.addCommand(command)
            } }
        }
        for ((header, body) in inlineLoopBodies) {
            val absorbed = destinations.getValue(body)
            destinations.getValue(header).commands.addAll(absorbed.commands)
            requireNotNull(helperScope).removeFunction(absorbed)
        }
        // Use the generated addresses across every block, including macro arguments. A raw
        // observer may address the scratch compound even when the typed body does not use it.
        val unusedInitialization = scratchInitialization?.takeIf {
            !scratchReferenced && !Project.config.debugInfo && Project.config.optimization.enabled(PassIds.DEAD) &&
                program.effects[function.declarationId]?.unknown == false
        }
        if (unusedInitialization != null) function.commands.removeAt(unusedInitialization)
        function.frameExits.addAll(exits.map { exit ->
            if (unusedInitialization != null && exit.function === function) exit.copy(commandIndex = exit.commandIndex - 1)
            else exit
        })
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
                is Instruction.MapProjection, is EntityAddress -> true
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
