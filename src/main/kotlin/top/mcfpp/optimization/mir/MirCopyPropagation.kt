package top.mcfpp.optimization.mir

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.command.CommandTag
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.StringTag

/** Forward one-use NBT and score transports through structured MIR addresses. */
internal object MirCopyPropagation {
    private val insertions = setOf(DataModifyMode.APPEND, DataModifyMode.PREPEND)

    fun run(input: List<MirStatement>, externallyObserved: Set<String> = emptySet(),
            storageIndependentCalls: Set<String>? = null): List<MirStatement> {
        val body = mapOf("mcfpp:entry" to input)
        val analysis = MirAnalysis(body)
        return forwardTransport(input, analysis, externallyObserved, storageIndependentCalls)
    }

    fun module(
        functions: Map<String, List<MirStatement>>,
        macros: Collection<String>,
        scalarReturns: Map<String, MirLocation.Score> = emptyMap(),
        nativeProviders: Boolean = false,
        staticFloatFrames: Map<String, MirLocation.Nbt> = emptyMap(),
    ): Map<String, List<MirStatement>> {
        if (functions.isEmpty()) return functions
        val macroBodies = macros.mapIndexed { index, text -> "mcfpp:dynamic/$index" to text }
            .toMap()
        var bodies = functions.toMap()
        var analysis = MirAnalysis(bodies, macroBodies)
        val deadCleaned = bodies.mapValues { (_, body) ->
            MirDeadStoreAndLoad.compact(MirDeadStoreAndLoad.removeDeadLoads(body, analysis))
        }
        if (deadCleaned != bodies) {
            bodies = deadCleaned
            analysis = MirAnalysis(bodies, macroBodies)
        }
        val shared = sharedSlots(analysis, bodies.keys, macros.size)
        val independent = analysis.frameIndependentCalls()
        val transported = bodies.mapValues { (_, body) ->
            inlineTextConversions(forwardTransport(body, analysis, shared, independent), shared)
        }
        if (transported != bodies) {
            bodies = transported
            analysis = MirAnalysis(bodies, macroBodies)
        }
        val stored = MirCopyPropagationStorage.forwardStorageWrites(bodies, macros, scalarReturns, nativeProviders, analysis)
        var changedAfterStorage = stored != bodies
        bodies = stored
        if (nativeProviders && staticFloatFrames.isNotEmpty()) {
            val floated = MirCopyPropagationFloat.forwardStaticFloatReturns(bodies, macros, staticFloatFrames)
            if (floated != bodies) {
                bodies = floated
                changedAfterStorage = true
            }
        }
        if (nativeProviders) {
            val sunk = MirCopyPropagationFloat.sinkEntityComputations(bodies, macros)
            if (sunk != bodies) {
                bodies = sunk
                changedAfterStorage = true
            }
        }
        if (changedAfterStorage) analysis = MirAnalysis(bodies, macroBodies)
        val returned = MirFrameReturnCopies.forwardProvenReturns(bodies, macroBodies, analysis)
        if (returned !== bodies) {
            bodies = returned
            analysis = MirAnalysis(bodies, macroBodies)
        }
        val scored = bodies.mapValues { (_, body) ->
            MirCopyPropagationScores.forwardScoreCopies(body, analysis, scalarReturns)
        }
        if (scored != bodies) {
            bodies = scored
            analysis = MirAnalysis(bodies, macroBodies)
        }
        return bodies.mapValues { (_, body) -> MirDeadStoreAndLoad.removeDeadLoads(body, analysis) }
    }

    fun forwardLoopCopies(program: LinkedMirProgram, before: Map<String, List<MirStatement>>) {
        if (program.bodies.size >= before.size) return
        val independent = program.ids - program.analysis.frameObservers(SYSTEM_STORAGE)
        for ((id, body) in program.bodies.toMap()) if (body !== before[id]) {
            program.replace(id, forwardTransport(body, program.analysis, storageIndependentCalls = independent))
        }
    }

    private fun sharedSlots(analysis: MirAnalysis, functionIds: Set<String>, macroCount: Int): Set<String> {
        val owners = mutableMapOf<String, MutableSet<String>>()
        fun record(owner: String, effects: List<MirEffects>) {
            for (effect in effects) {
                for (location in effect.nbtReads + effect.nbtWrites) {
                    val slot = location.frameSlot() ?: continue
                    val field = slot.tail.firstField()?.takeIf { it.startsWith("temp_") } ?: continue
                    owners.getOrPut(field) { linkedSetOf() }.add(owner)
                }
            }
        }
        for (id in functionIds) {
            record(id, analysis.instructionEffects[StorageId.normalize(id)].orEmpty())
        }
        for (index in 0 until macroCount) {
            record("(macro:$index)", analysis.instructionEffects["mcfpp:dynamic/$index"].orEmpty())
        }
        return owners.filterValues { it.size > 1 || it.any { owner -> owner.startsWith("(macro:") } }.keys
    }

    private fun forwardTransport(
        input: List<MirStatement>,
        analysis: MirAnalysis,
        externallyObserved: Set<String> = emptySet(),
        storageIndependentCalls: Set<String>? = null,
    ): List<MirStatement> {
        val commands = input.toMutableList()
        var index = 0
        while (index < commands.size) {
            val copy = commands[index].op as? MirInstruction.DataModify
            val slot = copy?.target?.frameSlot()
            val source = (copy?.source as? DataSource.From)?.location
            if (copy?.mode != DataModifyMode.SET || slot == null || source == null || slot.frame < 0 ||
                slot.tail.fixedFieldChain()?.singleOrNull()?.startsWith("temp_") != true ||
                slot.tail.fixedFieldChain()?.singleOrNull()?.let { name -> name in externallyObserved || ".$name" in externallyObserved } == true ||
                slot.tail.firstField() == null) {
                index++
                continue
            }
            val mentions = mentionPositions(commands, index, slot)
            if (mentions.isEmpty() || mentions.first() <= index) { index++; continue }
            if (analysis.exactFrameFieldCounts[slot.tail.firstField()] != mentions.size + 1) { index++; continue }
            val sourceFrame = source.frameSlot()
            if (mentions.size > 1) {
                val rewrites = storageIndependentCalls?.let {
                    sourceFrame?.let { frame -> guardedReads(commands, index, mentions, slot, frame, it) }
                } ?: sourceFrame?.let { frame -> forwardVectorReads(commands, index, mentions, slot, frame, analysis) }
                if (rewrites == null) { index++; continue }
                rewrites.forEach { (position, replacement) -> commands[position] = replacement }
                val firstUse = rewrites.keys.minOrNull() ?: run { index++; continue }
                commands[firstUse] = mergeMetadata(commands[firstUse], commands[index])
                commands.removeAt(index)
                if (index > 0) index--
                continue
            }
            val use = mentions.single()
            var delta = 0
            var safe = true
            for (position in index + 1 until use) {
                val op = commands[position].op
                if (op is MirInstruction.Frame) {
                    delta += if (op.enter) 1 else -1
                    if (slot.frame + delta < 0 || sourceFrame?.let { it.frame + delta < 0 } == true) { safe = false; break }
                } else if (!independent(op, rebase(source, delta), analysis,
                        storageIndependentCalls)) {
                    safe = false
                    break
                }
            }
            if (!safe) { index++; continue }
            val from = slot.copy(frame = slot.frame + delta)
            val to = rebase(source, delta)
            val rewritten = replaceRead(commands[use], from, to) ?: run { index++; continue }
            commands[use] = mergeMetadata(rewritten, commands[index])
            commands.removeAt(index)
            if (index > 0) index--
        }
        return commands
    }

    private fun forwardVectorReads(
        body: List<MirStatement>, copy: Int, uses: List<Int>, slot: MirLocation.FrameSlot,
        source: MirLocation.FrameSlot, analysis: MirAnalysis,
    ): Map<Int, MirStatement>? {
        if (slot.frame != source.frame || !fixedPath(source.tail) || source.tail.overlaps(slot.tail)) return null
        val scoped = MirStorageDefinitions(body, analysis)
        val origin = source.address()
        var previous = body.previousExecutable(copy)
        while (previous >= 0) {
            val write = body[previous].op as? MirInstruction.DataModify
            val target = write?.target?.frameSlot()
            if (write != null && target == source) {
                val seed = write.source as? DataSource.Value ?: return null
                if (write.mode != DataModifyMode.SET ||
                    runCatching { NbtEncoding.parse(seed.snbt) as? ListTag }.getOrNull() == null) return null
                break
            }
            val component = target?.takeIf { it.frame == source.frame && source.tail.isPrefixOf(it.tail) }
                ?.tail?.segments?.drop(source.tail.segments.size)?.singleOrNull() as? NbtSegment.Index
            if ((component == null || component.index < 0 || write?.mode != DataModifyMode.SET) &&
                !scoped.canCross(previous, listOf(origin))) return null
            previous = body.previousExecutable(previous)
        }
        if (previous < 0) return null
        return uses.associateWith { index ->
            val op = body[index].op as? MirInstruction.DataModify ?: return null
            if (op.source !is DataSource.Compute) return null
            val inputs = MirJsonInspectors.extractProviderStorageRefs(op.source.expr).mapNotNull { read ->
                val path = read.frameSlot()?.takeIf { it.frame == slot.frame && slot.tail.isPrefixOf(it.tail) }?.tail
                    ?: return@mapNotNull null
                if (!MirStorageDefinitions.fixed(path)) return null
                origin.copy(path = origin.path.copy(segments = origin.path.segments + path.segments.drop(slot.tail.segments.size)))
            }
            if (inputs.isEmpty() || (copy + 1 until index).any { !scoped.canCross(it, inputs) }) return null
            val updated = replaceRead(body[index], slot, source) ?: return null
            if (referencesSlot(updated.op, slot, includeSubpaths = true)) return null
            updated
        }
    }

    private fun rebase(location: MirLocation, delta: Int): MirLocation = location.frameSlot()?.let {
        it.copy(frame = it.frame + delta)
    } ?: location

    private fun guardedReads(
        body: List<MirStatement>,
        copyIndex: Int,
        uses: List<Int>,
        slot: MirLocation.FrameSlot,
        source: MirLocation.FrameSlot,
        independentCalls: Set<String>,
    ): Map<Int, MirStatement>? {
        if (source.frame != slot.frame || source.tail.segments.lastOrNull() !is NbtSegment.Index || !fixedPath(source.tail)) return null
        val guard = body.getOrNull(copyIndex - 1)?.op as? MirInstruction.Execute ?: return null
        if (guard.clauses != listOf(ExecuteClause.IfData(true, SYSTEM_STORAGE_TARGET, source.address().path)) ||
            guard.body != MirInstruction.Return(0)) return null
        for (position in copyIndex + 1 until uses.last()) when (val op = body[position].op) {
            is MirInstruction.Comment, is MirInstruction.ScoreSet, is MirInstruction.ScoreAdd, is MirInstruction.ScoreOp -> Unit
            is MirInstruction.Execute -> if (position !in uses || !op.loadsStorageScore()) return null
            is MirInstruction.DataGet -> Unit
            is MirInstruction.Call -> if (op.returning || op.withClause != null || StorageId.normalize(op.target) !in independentCalls) return null
            else -> return null
        }
        val result = linkedMapOf<Int, MirStatement>()
        val from = slot
        for (position in uses) {
            val rewritten = replaceRead(body[position], from, source) ?: return null
            if (referencesSlot(rewritten.op, slot)) return null
            result[position] = rewritten
        }
        return result
    }

    private fun independent(
        op: MirInstruction,
        source: MirLocation,
        analysis: MirAnalysis,
        independentCalls: Set<String>?,
    ): Boolean {
        when (op) {
            is MirInstruction.Comment, is MirInstruction.ScoreSet, is MirInstruction.ScoreAdd, is MirInstruction.ScoreOp,
            is MirInstruction.ScoreGet, is MirInstruction.DataGet -> return true
            is MirInstruction.Call -> return !op.returning && op.withClause == null &&
                independentCalls?.contains(StorageId.normalize(op.target)) == true
            is MirInstruction.DataRemove, is MirInstruction.DataModify, is MirInstruction.Execute -> Unit
            else -> return false
        }
        val effect = analysis.effects(op)
        if (effect.unknown || effect.calledTargets.isNotEmpty() || effect.dynamicCallPrefixes.isNotEmpty()) return false
        val address = source.nbtAddress() ?: return true
        return effect.nbtWrites.none { written ->
            val write = written.frameSlot()?.address() ?: written.nbtAddress() ?: return@none false
            write.target == address.target && (write.path.isPrefixOf(address.path) || address.path.isPrefixOf(write.path))
        }
    }

    private fun replaceRead(
        statement: MirStatement,
        from: MirLocation.FrameSlot,
        to: MirLocation,
    ): MirStatement? {
        if (CommandTag.MACRO_ARGUMENT_CAPTURE in statement.tags) return null
        val rewritten = replaceRead(statement.op, from, to) ?: return null
        return if (rewritten == statement.op) null else statement.copy(op = rewritten)
    }

    private fun replaceRead(op: MirInstruction, from: MirLocation.FrameSlot, to: MirLocation): MirInstruction? = when (op) {
        is MirInstruction.DataModify -> {
            val source = op.source
            val targetAddress = op.target.nbtAddress()
            val forwardedAddress = to.nbtAddress()
            if (op.mode in insertions && source is DataSource.From && targetAddress != null && forwardedAddress != null &&
                targetAddress.target == forwardedAddress.target && targetAddress.path.overlaps(forwardedAddress.path)) return null
            when {
                source is DataSource.Compute -> {
                    val expression = MirJsonInspectors.parse(source.expr)
                    val replacement = providerRead(expression, from, to) ?: return null
                    op.copy(source = source.copy(expr = MirJsonInspectors.renderProvider(replacement)))
                }
                op.mode == DataModifyMode.SET && source is DataSource.From && sameLocation(source.location, from) ->
                    op.copy(source = DataSource.From(to))
                op.mode == DataModifyMode.SET && source is DataSource.StringSlice && sameLocation(source.location, from) && fixedPath(to.nbtAddress()?.path ?: return null) ->
                    op.copy(source = source.copy(location = to))
                op.mode in insertions && source is DataSource.From && sameLocation(source.location, from) &&
                    fixedPath(to.nbtAddress()?.path ?: return null) ->
                    op.copy(source = source.copy(location = to))
                op.mode in insertions && source is DataSource.From && source.location.nbtAddress()?.let { address ->
                    val slotAddress = from.address()
                    address.target == slotAddress.target && address.path.segments == slotAddress.path.segments + NbtSegment.AllElements
                } == true && fixedPath(to.nbtAddress()?.path ?: return null) -> {
                    val address = to.nbtAddress() ?: return null
                    op.copy(source = source.copy(location = MirLocation.Nbt(address.target,
                        NbtPath(segments = address.path.segments + NbtSegment.AllElements))))
                }
                else -> null
            }
        }
        is MirInstruction.DataGet -> if (sameLocation(op.target, from)) op.copy(target = to) else null
        is MirInstruction.Execute -> {
            val clauses = op.clauses.map { clause ->
                if (!clauseReferences(clause, from)) clause
                else {
                    val predicate = clause as? ExecuteClause.IfPredicate ?: return null
                    val replacement = providerRead(predicate.parsed, from, to) ?: return null
                    val raw = MirJsonInspectors.renderProvider(replacement)
                    predicate.copy(raw = raw, parsed = MirJsonInspectors.parseObject(raw))
                }
            }
            val nested = replaceRead(op.body, from, to) ?: op.body
            op.copy(clauses = clauses, body = nested).takeUnless { it == op || referencesSlot(it, from, includeSubpaths = true) }
        }
        is MirInstruction.Tellraw -> replaceTellraw(op, from, to)
        else -> null
    }

    private fun providerRead(expression: Any?, from: MirLocation.FrameSlot, to: MirLocation): Any? {
        val destination = to.nbtAddress() ?: return null
        if (destination.target !is MirLocation.NbtTarget.Storage || !fixedPath(destination.path)) return null
        val replacement = MirJsonInspectors.rebaseProviderStorage(expression, from.address(), destination)
        return replacement.takeUnless { it == expression }
    }

    private fun replaceTellraw(op: MirInstruction.Tellraw, from: MirLocation.FrameSlot, to: MirLocation): MirInstruction? {
        val destination = to.nbtAddress() ?: return null
        if (!fixedPath(from.tail) || !fixedPath(destination.path) || destination.target !is MirLocation.NbtTarget.Storage) return null
        val payload = MirJsonInspectors.parseObject(op.payload) ?: return null
        val allowed = setOf("type", "nbt", "storage", "interpret")
        val plain = setOf("type", "nbt", "storage", "plain")
        if (payload.keys != allowed && payload.keys != plain || payload["type"] != "nbt" ||
            payload["storage"] != SYSTEM_STORAGE || (payload["nbt"] as? String)?.let(NbtPathParser::parse) != from.address().path ||
            payload["interpret"] != true && payload["plain"] != true) return null
        val next = JSONObject(payload)
        next["storage"] = destination.target.storage
        next["nbt"] = destination.path.renderOperand()
        return op.copy(payload = JSON.toJSONString(next))
    }

    private fun referencesSlot(op: MirInstruction, slot: MirLocation.FrameSlot, includeSubpaths: Boolean = false): Boolean {
        fun location(value: MirLocation): Boolean = value.frameSlot()?.let {
            it.frame == slot.frame && (it.tail == slot.tail || includeSubpaths &&
                (it.tail.isPrefixOf(slot.tail) || slot.tail.isPrefixOf(it.tail)))
        } == true
        return when (op) {
            is MirInstruction.DataGet -> location(op.target)
            is MirInstruction.DataRemove -> location(op.target)
            is MirInstruction.DataModify -> location(op.target) || when (val source = op.source) {
                is DataSource.From -> location(source.location)
                is DataSource.StringSlice -> location(source.location)
                is DataSource.Value -> MirJsonInspectors.references(MirJsonInspectors.parse(source.snbt)).storage.any(::location)
                is DataSource.Compute -> MirJsonInspectors.extractProviderStorageRefs(source.expr).any(::location)
            }
            is MirInstruction.Execute -> op.clauses.any { clauseReferences(it, slot) } || referencesSlot(op.body, slot, includeSubpaths)
            is MirInstruction.ReturnRun -> referencesSlot(op.body, slot, includeSubpaths)
            is MirInstruction.Call -> op.withClause?.let(MirCodec::callSource)?.let(::location) == true
            is MirInstruction.Tellraw -> MirJsonInspectors.extractNbtStorageRefs(op.payload).any(::location)
            is MirInstruction.Compute -> MirJsonInspectors.extractProviderStorageRefs(op.value.expr).any(::location)
            is MirInstruction.Frame -> false
            is MirInstruction.Opaque -> op.isMacro && op.macroBody?.let { referencesSlot(it, slot, includeSubpaths) } != false
            is MirInstruction.ScoreSet, is MirInstruction.ScoreAdd, is MirInstruction.ScoreOp, is MirInstruction.ScoreGet,
            is MirInstruction.Return, is MirInstruction.Comment, MirInstruction.ConditionResult -> false
        }
    }

    private fun mentionPositions(
        body: List<MirStatement>, start: Int, slot: MirLocation.FrameSlot,
    ): List<Int> {
        var delta = 0
        return buildList {
            for (position in start + 1..body.lastIndex) {
                val op = body[position].op
                if (op is MirInstruction.Frame) {
                    delta += if (op.enter) 1 else -1
                    continue
                }
                val frame = slot.frame + delta
                if (frame >= 0 && referencesSlot(op, slot.copy(frame = frame), includeSubpaths = true)) add(position)
            }
        }
    }

    private fun clauseReferences(clause: ExecuteClause, slot: MirLocation.FrameSlot): Boolean = when (clause) {
        is ExecuteClause.IfData -> MirLocation.Nbt(clause.target, clause.path).frameSlot()?.let { it == slot } == true
        is ExecuteClause.IfPredicate -> MirJsonInspectors.references(clause.parsed).storage.any {
            it.target == slot.address().target && slot.address().path.isPrefixOf(it.path)
        }
        is ExecuteClause.StoreNbt -> clause.location.frameSlot()?.let { it == slot } == true
        else -> false
    }

    private fun sameLocation(left: MirLocation, right: MirLocation) = left.nbtAddress() == right.nbtAddress()

    private fun mergeMetadata(replacement: MirStatement, removed: MirStatement) = replacement.withMetadataFrom(removed)

    private fun fixedPath(path: NbtPath) = MirStorageDefinitions.fixed(path)

    private val SYSTEM_STORAGE_TARGET = MirLocation.NbtTarget.Storage(SYSTEM_STORAGE)

    /** Move a private score read into the caller's result slot when every transport is isolated. */
    fun forwardScoreReadCallbacks(program: LinkedMirProgram, functions: List<Function>) {
        for (function in functions) {
            val callback = function.scoreReadCallback ?: continue
            val entryId = function.namespaceID.toString()
            if (!program.analysis.exactlyCalls(entryId, 1) || !program.analysis.exactlyCalls(callback.body, 1)) continue
            val entry = program.bodies[entryId] ?: continue
            val body = program.bodies[StorageId.normalize(callback.body)] ?: continue
            val executable = entry.withIndex().filterNot { it.value.op is MirInstruction.Comment }
            if (executable.firstOrNull()?.value?.op != MirInstruction.Frame(true) ||
                executable.lastOrNull()?.value?.op != MirInstruction.Frame(false) ||
                (executable.getOrNull(executable.lastIndex - 1)?.value?.op as? MirInstruction.Call)?.target != callback.body) continue
            val param = frameMember(0, callback.parameter)
            val temp = frameMember(0, callback.temporary)
            val transfer = MirInstruction.DataModify(param, DataModifyMode.SET, source = DataSource.From(temp.copy(frame = 1)))
            if (executable.drop(1).dropLast(2).count { it.value.op == transfer } != 1 ||
                executable.drop(1).dropLast(2).any { !frameArgument(it.value.op) }) continue

            val loadEntry = body.withIndex().firstOrNull { it.value.op !is MirInstruction.Comment } ?: continue
            val fetch = loadEntry.value.op as? MirInstruction.Execute ?: continue
            val data = fetch.body as? MirInstruction.DataGet ?: continue
            val store = fetch.clauses.singleOrNull() as? ExecuteClause.StoreScore ?: continue
            if (store.kind != StoreKind.RESULT || data.target != param || data.scale !in listOf(null, "1") ||
                !store.score.player.isTemporaryHolder() || store.score.objective !in setOf("mcfpp_temp", "mcfpp_default")) continue

            val owner = program.analysis.directCallers(entryId).singleOrNull() ?: continue
            val commands = program.bodies.getValue(owner)
            val ownerOps = commands.withIndex().filterNot { it.value.op is MirInstruction.Comment }
            val branchAt = ownerOps.indexOfFirst { (it.value.op as? MirInstruction.Execute)?.body == MirInstruction.Call(entryId) }
            if (branchAt < 2) continue
            val branch = ownerOps[branchAt].value.op as? MirInstruction.Execute ?: continue
            val test = branch.clauses.singleOrNull() as? ExecuteClause.IfScoreMatches ?: continue
            if (test.negated || test.range != "1" || test.score.isSelectorOrWildcard) continue
            val read = ownerOps[branchAt - 2]
            val success = read.value.op as? MirInstruction.Execute ?: continue
            val numeric = success.body as? MirInstruction.Execute ?: continue
            val scoreSave = success.clauses.singleOrNull() as? ExecuteClause.StoreScore
            val nbtSave = numeric.clauses.singleOrNull() as? ExecuteClause.StoreNbt
            val get = numeric.body as? MirInstruction.ScoreGet ?: continue
            if (scoreSave != ExecuteClause.StoreScore(StoreKind.SUCCESS, test.score) ||
                nbtSave != ExecuteClause.StoreNbt(StoreKind.RESULT, temp, "int", "1") || get.target.isSelectorOrWildcard) continue
            val clear = ownerOps[branchAt - 1].value.op as? MirInstruction.Execute ?: continue
            if (clear.clauses != listOf(test.copy(range = "0")) || clear.body != MirInstruction.DataRemove(temp)) continue

            val analysis = program.analysis
            val ownerBody = commands.toMutableList()
            val readIndex = ownerOps[branchAt - 2].index
            val clearIndex = ownerOps[branchAt - 1].index
            val valueIsUnused = analysis.exactScoreHolderCounts[store.score.player] == 1 &&
                !analysis.hasBroadScoreAccess(store.score.objective)
            val rewrittenRead = if (valueIsUnused) MirInstruction.Execute(
                listOf(scoreSave, ExecuteClause.IfScoreMatches(false, get.target, "${Int.MIN_VALUE}..${Int.MAX_VALUE}")),
                MirInstruction.ConditionResult,
            ) else success.copy(body = numeric.copy(clauses = fetch.clauses))
            val newOwner = buildList {
                for ((index, statement) in ownerBody.withIndex()) when {
                    index == readIndex -> add(statement.copy(op = rewrittenRead))
                    index == clearIndex -> Unit
                    else -> add(statement)
                }
            }
            val newEntry = entry.filterNot { it.op == transfer }
            val newBody = body.filterIndexed { index, _ -> index != loadEntry.index }
            val replacements = mapOf(owner to newOwner, entryId to newEntry, StorageId.normalize(callback.body) to newBody)
            if (analysis.checkFrameIsolation(owner, unusedMember = callback.temporary, checkFrameDepth = false, replacements = replacements) &&
                analysis.checkFrameIsolation(entryId, unusedMember = callback.parameter, checkFrameDepth = false, replacements = replacements))
                program.replaceAll(replacements)
        }
    }

    private fun frameArgument(op: MirInstruction): Boolean {
        val write = op as? MirInstruction.DataModify ?: return false
        val slot = write.target.frameSlot() ?: return false
        if (slot.frame != 0 || write.mode != DataModifyMode.SET) return false
        return write.source is DataSource.Value || write.source is DataSource.From
    }

    /** Convert a private text leaf directly into the component list that consumes it. */
    fun inlineTextConversions(body: List<MirStatement>, shared: Set<String>): List<MirStatement> = buildList {
        val analysis = MirAnalysis(mapOf("mcfpp:entry" to body))
        var position = 0
        while (position < body.size) {
            val folded = inlineTextConversion(body, position, shared, analysis)
            if (folded == null) add(body[position++]) else {
                addAll(folded)
                position += 4
            }
        }
    }

    private fun inlineTextConversion(
        body: List<MirStatement>, start: Int, shared: Set<String>, analysis: MirAnalysis,
    ): List<MirStatement>? {
        val initialStatement = body.getOrNull(start) ?: return null
        val initial = initialStatement.op as? MirInstruction.DataModify ?: return null
        val leaf = initial.target.frameSlot() ?: return null
        val leafName = leaf.tail.fixedFieldChain()?.singleOrNull() ?: return null
        if (leafName in shared || !leafName.startsWith("temp_") || initial.mode != DataModifyMode.SET ||
            initial.source !is DataSource.Value || initialStatement.comment != null) return null
        val convertStatement = body.getOrNull(start + 1) ?: return null
        val convert = convertStatement.op as? MirInstruction.DataModify ?: return null
        val stringSource = convert.source as? DataSource.StringSlice ?: return null
        if (convert.mode != DataModifyMode.SET || convert.target.frameSlot() != leaf.child(0, "text") ||
            stringSource.location.nbtAddress() == null || !fixedPath(stringSource.location.nbtAddress()!!.path) ||
            referencesSlot(convert, leaf) || convertStatement.comment != null) return null
        val seedStatement = body.getOrNull(start + 2) ?: return null
        val seed = seedStatement.op as? MirInstruction.DataModify ?: return null
        val result = seed.target.frameSlot() ?: return null
        val resultName = result.tail.fixedFieldChain()?.singleOrNull() ?: return null
        if (result == leaf || result.frame != leaf.frame || !resultName.startsWith("temp_") || seed.mode != DataModifyMode.SET ||
            seed.source !is DataSource.Value || !independent(seed, leaf, analysis, null)) return null
        val appendStatement = body.getOrNull(start + 3) ?: return null
        val append = appendStatement.op as? MirInstruction.DataModify ?: return null
        val insertion = append.mode.takeIf { it in insertions } ?: return null
        val listSource = append.source as? DataSource.From ?: return null
        if (append.target.frameSlot() != result.child(0, "extra") || listSource.location.frameSlot() != leaf.copy(
                tail = leaf.tail.append(NbtSegment.AllElements)) || appendStatement.comment != null ||
            analysis.exactFrameFieldCounts[leafName] != 3) return null
        val leafRoot = textRoot((initial.source as DataSource.Value).snbt)?.second ?: return null
        if ((leafRoot["type"] as? StringTag)?.value != "text" || leafRoot["text"] !is StringTag) return null
        val (list, root) = textRoot((seed.source as DataSource.Value).snbt) ?: return null
        val original = root["extra"] as? ListTag ?: return null
        val index = if (insertion == DataModifyMode.PREPEND) 0 else original.size
        root.put("extra", ListTag().apply {
            if (index == 0) add(leafRoot)
            original.forEach(::add)
            if (index != 0) add(leafRoot)
        })
        return listOf(
            seedStatement.copy(op = seed.copy(source = DataSource.Value(NbtEncoding.snbt(list))))
                .withMetadataFrom(initialStatement),
            convertStatement.copy(op = convert.copy(target = result.copy(tail = result.tail.append(NbtSegment.Index(0))
                .append(NbtSegment.Field("extra")).append(NbtSegment.Index(index)).append(NbtSegment.Field("text")))))
                .withMetadataFrom(appendStatement),
        )
    }

    private fun textRoot(value: String): Pair<ListTag, CompoundTag>? {
        val list = runCatching { NbtEncoding.parse(value) as? ListTag }.getOrNull() ?: return null
        return list to (list.singleOrNull() as? CompoundTag ?: return null)
    }

    private fun MirLocation.FrameSlot.child(index: Int, field: String) = copy(tail = tail.append(NbtSegment.Index(index)).append(NbtSegment.Field(field)))
    private fun MirLocation.FrameSlot.child(field: String) = copy(tail = tail.append(NbtSegment.Field(field)))
    private fun NbtPath.append(segment: NbtSegment) = copy(segments = segments + segment)

}
