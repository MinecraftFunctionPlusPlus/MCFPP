package top.mcfpp.optimization.mir

import com.alibaba.fastjson2.JSONObject
import top.mcfpp.analysis.Presence
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.command.FloatProviders

/** NBT transport forwarding, provider substitution, and callee return transports. */
internal object MirCopyPropagationStorage {
    private val numericTypes = setOf("byte", "short", "int", "long", "float", "double")
    private val returnSlot = frameMember(0, "return")

    private data class ScoreSave(
        val instruction: MirStatement,
        val slot: MirLocation.FrameSlot,
        val type: String,
        val score: MirLocation.Score,
    )

    /** Forward a sole consumer past independent literal writes in the same frame. */
    fun forwardLocalReads(program: LinkedMirProgram, id: String, freshIncoming: Boolean) {
        val analysis = program.analysis
        val body = program.bodies.getValue(id)
        if (body.none { statement ->
                val write = statement.op as? MirInstruction.DataModify
                write?.mode == DataModifyMode.SET && write.source is DataSource.From &&
                    write.target.frameSlot()?.tail?.firstField()?.isTemporaryHolder() == true
            }) return
        val facts = MirStorageFacts(program.bodies, id)
        val snapshots = mutableMapOf<String, Pair<Int, DataSource.From>>()
        val removed = mutableSetOf<Int>()
        val output = body.toMutableList()
        for ((index, statement) in body.withIndex()) {
            val write = statement.op as? MirInstruction.DataModify
            val from = write?.source as? DataSource.From
            val fromSlot = from?.location?.frameSlot()
            val field = fromSlot?.takeIf { it.frame == 0 }?.tail?.fixedFieldChain()?.singleOrNull()
            val snapshot = snapshots[field]
            if (write != null && field != null && snapshot != null &&
                (write.mode == DataModifyMode.MERGE || write.mode == DataModifyMode.SET) && fixedStorage(write.target)) {
                val (seed, source) = snapshot
                val proposed = statement.copy(op = write.copy(source = source)).withMetadataFrom(body[seed])
                val remaining = body.filterIndexed { at, _ -> at != seed }.map {
                    if (it === statement) proposed else it
                }
                if (analysis.checkFrameIsolation(id, unusedMember = field, checkFrameDepth = false,
                        replacements = mapOf(id to remaining))) {
                    output[index] = proposed
                    removed += seed
                    snapshots.clear()
                    facts.advance(statement)
                    continue
                }
            }

            val path = write?.target?.nbtAddress()?.path
            if (write != null && write.mode == DataModifyMode.SET && write.source is DataSource.Value &&
                fixedStorage(write.target) && path?.segments?.none { it is NbtSegment.Index && it.index < 0 } == true) {
                snapshots.values.removeAll { (_, source) -> overlaps(write.target, source.location) }
            } else if (statement.op !is MirInstruction.Comment) snapshots.clear()

            val slot = write?.target?.frameSlot()?.takeIf { it.frame == 0 }
            val temporary = slot?.tail?.fixedFieldChain()?.singleOrNull()?.takeIf(String::isTemporaryHolder)
            if (write?.mode == DataModifyMode.SET && from != null && fromSlot?.frame == 0 &&
                fromSlot.tail.fixedFieldChain() != null && temporary != null &&
                analysis.exactFrameFieldCounts[temporary] == 2 &&
                (freshIncoming || facts.presence(from.location) == Presence.Present ||
                    facts.presence(slot) == Presence.Absent)) snapshots[temporary] = index to from
            facts.advance(statement)
        }
        if (removed.isNotEmpty()) program.replace(id, output.filterIndexed { index, _ -> index !in removed })
    }

    private fun overlaps(left: MirLocation, right: MirLocation): Boolean {
        val a = left.nbtAddress() ?: return false
        val b = right.nbtAddress() ?: return false
        return a.target == b.target && a.path.overlaps(b.path)
    }

    fun forwardListScores(program: LinkedMirProgram, writable: Set<String>) {
        val usage = program.analysis.temporaryStorageUsage()
        for (id in writable) {
            val body = program.bodies[id] ?: continue
            val rewritten = buildList<MirStatement> {
                for (statement in body) {
                    val last = previousExecutable()
                    val save = getOrNull(last)?.op as? MirInstruction.Execute
                    val store = save?.clauses?.singleOrNull() as? ExecuteClause.StoreNbt
                    val score = (save?.body as? MirInstruction.ScoreGet)?.target
                    val modify = statement.op as? MirInstruction.DataModify
                    val source = (modify?.source as? DataSource.From)?.location
                    val slot = store?.location
                    if (slot != null && store.kind == StoreKind.RESULT && store.valueType == "int" && store.scale == "1" &&
                        score != null && fixedScore(score) && modify != null && fixedStorage(modify.target) &&
                        (modify.mode == DataModifyMode.APPEND || modify.mode == DataModifyMode.PREPEND) &&
                        source?.nbtAddress() == slot.nbtAddress() && privateListTransport(slot) &&
                        usage.hasOnlyStoreAndLoad(slot)) {
                        val provider = FloatProviders.scoreProvider(score.player, score.objective)
                        add(merge(statement.copy(op = modify.copy(source = DataSource.Compute("integer", provider))),
                            removeAt(last)))
                    } else add(statement)
                }
            }
            program.replace(id, rewritten)
        }
    }

    private fun privateListTransport(location: MirLocation): Boolean {
        val slot = location.frameSlot()
        val fields = if (slot != null) {
            if (slot.frame != 0) return false
            slot.tail.fixedFieldChain()
        } else {
            val address = location.nbtAddress() ?: return false
            if (address.target != MirLocation.NbtTarget.Storage("mcfpp:frames")) return false
            address.path.fixedFieldChain()?.drop(1)
        }
        val name = fields?.getOrNull(1) ?: return false
        val listValue = name.removePrefix("list_value_")
        return fields.size == 2 && fields.first() == "\$ir" &&
            (name.isTemporaryHolder() || listValue != name && listValue.isNotEmpty() && listValue.all { it in '0'..'9' })
    }

    fun forwardStorageWrites(
        functions: Map<String, List<MirStatement>>,
        macros: Collection<String>,
        scalarReturns: Map<String, MirLocation.Score>,
        nativeProviders: Boolean,
    ): Map<String, List<MirStatement>> {
        val analysis = MirAnalysis(functions, macros.mapIndexed { index, text -> "mcfpp:dynamic/$index" to text }.toMap())
        val usage by lazy(analysis::temporaryStorageUsage)
        fun fieldCount(slot: MirLocation.FrameSlot) = analysis.exactFrameFieldCounts[slot.tail.firstField()]
        return functions.mapValues { (_, body) -> buildList {
            for (statement in body) {
                val last = previousExecutable()
                val before = previousExecutable(last)
                val previous = getOrNull(last)
                val producer = getOrNull(before)
                val literalLoad = if (previous != null && statement.op is MirInstruction.Execute) {
                    val write = previous.op as? MirInstruction.DataModify
                    val slot = write?.target?.frameSlot()
                    if (write != null && slot != null && fieldCount(slot) == 2)
                        forwardLiteralScoreLoad(write, statement.op, slot)
                    else null
                } else null
                if (literalLoad != null && previous != null) {
                    val removed = removeAt(last)
                    add(merge(statement.copy(op = literalLoad), removed))
                    continue
                }
                val save = scoreSave(statement)
                val returnSave = if (save != null) forwardReturnSave(save, previous, producer, scalarReturns, analysis) else null
                if (returnSave != null && save != null) {
                    val removed = removeAt(last)
                    add(merge(returnSave, removed, save.instruction))
                    continue
                }

                val previousSave = scoreSave(previous)
                val currentWrite = statement.op as? MirInstruction.DataModify
                val start = previousExecutable(before)
                val boolSave = if (currentWrite != null && previousSave != null)
                    directBooleanSave(currentWrite, previousSave, getOrNull(start), producer,
                        fieldCount(previousSave.slot), analysis) else null
                if (boolSave != null && previousSave != null) {
                    val consumed = listOf(removeAt(last), removeAt(before), removeAt(start))
                    add(merge(statement.copy(op = boolSave), *consumed.toTypedArray()))
                    continue
                }

                val directWrite = if (previousSave != null && currentWrite != null && fieldCount(previousSave.slot) == 2)
                    writeSavedScore(previousSave, currentWrite, producer, scalarReturns, nativeProviders) else null
                if (directWrite != null && previousSave != null) {
                    val removed = removeAt(last)
                    add(merge(statement.copy(op = directWrite), removed, previousSave.instruction))
                    continue
                }

                val roundTrip = if (previousSave != null && statement.op is MirInstruction.Execute)
                    roundTrip(statement.op, previousSave, producer, fieldCount(previousSave.slot)) else null
                if (roundTrip != null && previousSave != null &&
                    (previousSave.type != "byte" || usage.hasOnlyStoreAndLoad(previousSave.slot))) {
                    val removed = removeAt(last)
                    add(merge(statement.copy(op = roundTrip), removed, previousSave.instruction))
                    continue
                }

                val prevWrite = previous?.op as? MirInstruction.DataModify
                val slot = prevWrite?.target?.frameSlot()
                val writtenField = slot?.tail?.firstField()
                val forwarded = if (prevWrite != null && slot != null && currentWrite != null && writtenField != null &&
                    analysis.hasOnlyFrameReferences(writtenField, prevWrite, currentWrite))
                    forwardStorageWrite(prevWrite, currentWrite, slot.address(), nativeProviders) else null
                if (forwarded != null) {
                    val removed = removeAt(last)
                    add(merge(statement.copy(op = forwarded), removed))
                    continue
                }

                val default = if (currentWrite != null && currentWrite.target.frameSlot() == returnSlot && slot != null &&
                    fieldCount(slot) == 3) defaultReturn(producer?.op as? MirInstruction.DataModify,
                    previous?.op as? MirInstruction.DataModify, currentWrite, slot) else null
                if (default != null) {
                    val copied = removeAt(last)
                    val initialized = removeAt(before)
                    add(merge(default[0], initialized))
                    add(merge(default[1], copied, statement))
                    continue
                }
                add(statement)
            }
        } }
    }

    private fun forwardReturnSave(
        save: ScoreSave,
        previous: MirStatement?,
        producer: MirStatement?,
        returns: Map<String, MirLocation.Score>,
        analysis: MirAnalysis,
    ): MirStatement? {
        val copy = previous?.op as? MirInstruction.ScoreOp ?: return null
        val call = producer?.op as? MirInstruction.Call ?: return null
        val source = returns[StorageId.normalize(call.target)] ?: returns[call.target] ?: return null
        if (call.returning || call.withClause != null || copy.op != "=" || copy.target != save.score || copy.source != source) return null
        val name = save.slot.tail.firstField() ?: return null
        if ((save.score.player != name && !save.score.player.endsWith("_$name")) ||
            analysis.exactScoreHolderCounts[save.score.player] != 2) return null
        return save.instruction.copy(op = storeScore(save.slot, save.type, copy.source))
    }

    private fun writeSavedScore(
        save: ScoreSave,
        next: MirInstruction.DataModify,
        producer: MirStatement?,
        returns: Map<String, MirLocation.Score>,
        nativeProviders: Boolean,
    ): MirInstruction? {
        if (!fixedStorage(next.target)) return null
        val source = next.source as? DataSource.From
        if (next.mode == DataModifyMode.SET && source?.location?.nbtAddress() == save.slot.address())
            return storeScore(next.target, save.type, save.score)
        val call = producer?.op as? MirInstruction.Call
        val scalarReturn = call?.let { returns[StorageId.normalize(it.target)] ?: returns[it.target] }
        if (!nativeProviders || save.type != "int" || save.score != scalarReturn ||
            next.mode !in setOf(DataModifyMode.APPEND, DataModifyMode.PREPEND) || source?.location?.nbtAddress() != save.slot.address()) return null
        return next.copy(source = DataSource.Compute("integer", FloatProviders.scoreProvider(save.score.player, save.score.objective)))
    }

    private fun roundTrip(
        load: MirInstruction.Execute,
        save: ScoreSave,
        producer: MirStatement?,
        fieldCount: Int?,
    ): MirInstruction.ScoreOp? {
        val transferred = scoreRoundTrip(load, save, fieldCount) ?: return null
        val boolean = save.type == "byte" && transferred.target.objective == "mcfpp_boolean" &&
            knownBoolean(producer?.op, save.score)
        return transferred.takeIf { boolean || save.type == "int" && definesScore(producer?.op, save.score) }
    }

    fun booleanRoundTrip(
        saveStatement: MirStatement?, load: MirStatement?, score: MirLocation.Score,
        analysis: MirAnalysis,
    ): MirInstruction.ScoreOp? {
        val save = scoreSave(saveStatement) ?: return null
        val execute = load?.op as? MirInstruction.Execute ?: return null
        if (save.score != score || score.objective != "mcfpp_boolean" || save.type != "byte") return null
        return scoreRoundTrip(execute, save, analysis.exactFrameFieldCounts[save.slot.tail.firstField()])
            ?.takeIf { it.target.objective == "mcfpp_boolean" }
    }

    private fun scoreRoundTrip(load: MirInstruction.Execute, save: ScoreSave, fieldCount: Int?): MirInstruction.ScoreOp? {
        val get = load.body as? MirInstruction.DataGet ?: return null
        val store = load.clauses.singleOrNull() as? ExecuteClause.StoreScore ?: return null
        if (save.slot.frame != 0 || fieldCount != 2 || !fixedScore(store.score) ||
            !save.score.player.isTemporaryHolder() || store.kind != StoreKind.RESULT || !store.score.player.isTemporaryHolder() ||
            get.target.nbtAddress() != save.slot.address() || get.scale !in listOf(null, "1")) return null
        return MirInstruction.ScoreOp(store.score, "=", save.score)
    }

    private fun knownBoolean(op: MirInstruction?, score: MirLocation.Score): Boolean =
        score.objective == "mcfpp_boolean" && (op is MirInstruction.ScoreSet && op.target == score &&
            op.value in 0..1 || MirCopyPropagationScores.storedCondition(op)?.first == score)

    private fun directBooleanSave(
        copy: MirInstruction.DataModify,
        save: ScoreSave,
        initializer: MirStatement?,
        materialization: MirStatement?,
        fieldCount: Int?,
        analysis: MirAnalysis,
    ): MirInstruction? {
        if (copy.mode != DataModifyMode.SET || !fixedStorage(copy.target)) return null
        val from = copy.source as? DataSource.From ?: return null
        if (save.type != "byte" || save.slot.frame != 0 || fieldCount != 2 ||
            !save.score.player.isTemporaryHolder() || from.location.nbtAddress() != save.slot.address()) return null
        if (analysis.exactScoreHolderCounts[save.score.player] != 3) return null
        val condition = materializedCondition(save.score, initializer?.op, materialization?.op) ?: return null
        if (condition.single() !is ExecuteClause.IfScoreMatches && condition.single() !is ExecuteClause.IfScoreCompare) return null
        val clauses = listOf(ExecuteClause.StoreNbt(StoreKind.SUCCESS, copy.target, "byte", "1")) + condition
        return MirInstruction.Execute(clauses, MirInstruction.ConditionResult)
    }

    private fun forwardLiteralScoreLoad(
        write: MirInstruction.DataModify,
        load: MirInstruction.Execute,
        slot: MirLocation.FrameSlot,
    ): MirInstruction.ScoreSet? {
        if (slot.frame != 0 || write.mode != DataModifyMode.SET) return null
        val value = write.source as? DataSource.Value ?: return null
        val store = load.clauses.singleOrNull() as? ExecuteClause.StoreScore ?: return null
        val get = load.body as? MirInstruction.DataGet ?: return null
        if (store.kind != StoreKind.RESULT || !fixedScore(store.score) ||
            get.target.nbtAddress() != slot.address() || get.scale !in listOf(null, "1")) return null
        val number = runCatching { NbtEncoding.parse(value.snbt).value as? Number }.getOrNull() ?: return null
        val double = number.toDouble()
        if (!double.isFinite() || double % 1.0 != 0.0 || double !in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()) return null
        return MirInstruction.ScoreSet(store.score, double.toInt())
    }

    private fun materializedCondition(
        score: MirLocation.Score,
        initializer: MirInstruction?,
        materialization: MirInstruction?,
    ): List<ExecuteClause>? {
        if (initializer != MirInstruction.ScoreSet(score, 0)) return null
        val guarded = materialization as? MirInstruction.Execute ?: return null
        if (guarded.body != MirInstruction.ScoreSet(score, 1)) return null
        val condition = guarded.clauses
        if (condition.size != 1 || condition.single() !is ExecuteClause.IfScoreMatches &&
            condition.single() !is ExecuteClause.IfScoreCompare && condition.single() !is ExecuteClause.IfData &&
            condition.single() !is ExecuteClause.IfPredicate && condition.single() !is ExecuteClause.IfEntity) return null
        return condition
    }

    private fun defaultReturn(
        initial: MirInstruction.DataModify?,
        copy: MirInstruction.DataModify?,
        consumer: MirInstruction.DataModify,
        slot: MirLocation.FrameSlot,
    ): List<MirStatement>? {
        val source = copy?.source as? DataSource.From ?: return null
        val consumerSource = consumer.source as? DataSource.From ?: return null
        val sourceAddress = source.location.nbtAddress() ?: return null
        val returnAddress = returnSlot.address()
        if (initial?.target?.frameSlot() != slot || initial.mode != DataModifyMode.SET || initial.source !is DataSource.Value ||
            copy.mode != DataModifyMode.SET || consumer.mode != DataModifyMode.SET ||
            consumerSource.location.nbtAddress() != slot.address() ||
            sourceAddress.target == returnAddress.target && sourceAddress.path.overlaps(returnAddress.path) ||
            !fixedPath(sourceAddress.path)) return null
        return listOf(
            MirStatement(initial.copy(target = returnSlot)),
            MirStatement(copy.copy(target = returnSlot)),
        )
    }

    private fun forwardStorageWrite(
        previous: MirInstruction.DataModify,
        next: MirInstruction.DataModify,
        slot: MirLocation.Nbt,
        nativeProviders: Boolean,
        preceding: MirInstruction.DataModify? = null,
    ): MirInstruction.DataModify? {
        val target = next.target.nbtAddress() ?: return null
        if (!fixedPath(target.path) || target.target !is MirLocation.NbtTarget.Storage &&
            target.target != MirLocation.NbtTarget.Entity("@s")) return null
        val literal = previous.mode == DataModifyMode.SET && previous.source is DataSource.Value
        val computed = previous.mode == DataModifyMode.SET && previous.source is DataSource.Compute
        if (!literal && !computed) return null
        val nextSource = next.source as? DataSource.From
        if (next.mode == DataModifyMode.SET && nextSource?.location?.nbtAddress() == slot &&
            (fixedStorage(next.target) || literal || (previous.source as? DataSource.Compute)?.let {
                MirJsonInspectors.isContextFreeProvider(it.expr)
            } == true)) return previous.copy(target = next.target)
        if (literal && next.mode in setOf(DataModifyMode.MERGE, DataModifyMode.APPEND, DataModifyMode.PREPEND) &&
            nextSource?.location?.nbtAddress() == slot) {
            return next.copy(source = previous.source)
        }
        val left = previous.source as? DataSource.Compute
        val right = next.source as? DataSource.Compute
        if (left?.valueType == "float" && right?.valueType == "float" && next.mode == DataModifyMode.SET) {
            val producer = MirJsonInspectors.parse(left.expr) ?: return null
            val expression = MirJsonInspectors.parse(right.expr)
            val storage = slot.target as? MirLocation.NbtTarget.Storage ?: return null
            val oldProvider = providerStorage(storage.storage, slot.path.renderOperand())
            val priorAddress = preceding?.target?.nbtAddress()
            val priorStorage = priorAddress?.target as? MirLocation.NbtTarget.Storage
            val prior = (preceding?.source as? DataSource.Compute)?.takeIf {
                preceding.mode == DataModifyMode.SET && it.valueType == "float" && priorStorage != null &&
                    fixedPath(priorAddress.path) && MirJsonInspectors.isContextFreeProvider(it.expr)
            }
            val known = prior?.let {
                providerStorage(priorStorage!!.storage, priorAddress!!.path.renderOperand()) to MirJsonInspectors.parse(it.expr)
            }
            val newProviderAllowed = MirJsonInspectors.isContextFreeProvider(producer) &&
                (isIntConversion(producer) || nativeProviders &&
                    (MirFloatProviderBounds.isFinite(producer, known) || previous.target.frameSlot() != null &&
                        positiveFloatScale(expression, oldProvider)))
            if (newProviderAllowed) {
                val updated = fuseProvider(expression, oldProvider, producer) ?: return null
                return next.copy(source = DataSource.Compute("float", MirJsonInspectors.renderProvider(updated)))
            }
        }
        return null
    }

    /** Consume the local transports exposed by inlining, including writes under a single executor. */
    fun forwardInlinedWrites(program: LinkedMirProgram, writable: Set<String>, staticFrames: Set<String>) {
        val analysis = program.analysis
        val staticStorage = MirLocation.NbtTarget.Storage("mcfpp:frames")
        val reads = mutableMapOf<String, Int>()
        var broadRead = false
        var broadFrameRead = false
        val frameStorage = MirLocation.NbtTarget.Storage(SYSTEM_STORAGE)
        val frameRoot = NbtPath(segments = listOf(NbtSegment.Field("stack_frame")))
        val effects = analysis.instructionEffects.values.asSequence().flatten() + analysis.resourceEffects.asSequence()
        for (effect in effects) for (location in effect.nbtReads) {
            val address = location.nbtAddress() ?: continue
            if (address.target == frameStorage && location in effect.nbtValueReads && address.path.overlaps(frameRoot) &&
                location.frameSlot()?.tail?.firstField() == null) broadFrameRead = true
            if (address.target != staticStorage) continue
            val field = address.path.firstField()
            if (field == null) broadRead = true
            else if (field in staticFrames) {
                val returnPath = NbtPath(segments = listOf(NbtSegment.Field(field), NbtSegment.Field("return")))
                if (address.path.overlaps(returnPath)) reads.merge(field, 1, Int::plus)
            }
        }

        for (id in writable.intersect(program.ids)) program.replace(id, buildList {
            for (statement in program.bodies.getValue(id)) {
                val index = previousExecutable()
                val previous = getOrNull(index)?.op as? MirInstruction.DataModify
                val source = previous?.target?.nbtAddress()
                val execute = statement.op as? MirInstruction.Execute
                val executor = (execute?.clauses?.singleOrNull() as? ExecuteClause.As)?.target
                val inner = if (executor != null && (executor == "@s" || MirCopyPropagationFloat.isUuid(executor)))
                    execute.body as? MirInstruction.DataModify else null
                val next = inner ?: statement.op as? MirInstruction.DataModify
                val slot = previous?.target?.frameSlot()
                val staticPath = source?.takeIf { it.target == staticStorage }?.path?.fixedFieldChain()
                val usable = if (slot != null) {
                    val field = slot.tail.fixedFieldChain()?.singleOrNull()
                    !broadFrameRead && slot.frame == 0 && field != null && next != null &&
                        analysis.hasOnlyFrameReferences(field, previous, statement.op)
                } else !broadRead && staticPath?.size == 2 && staticPath.last() == "return" &&
                    reads[staticPath.first()] == 1 && freshStaticFrame(this, index, source)
                val replacement = if (usable && previous != null && source != null && next != null &&
                    (inner == null || inner.target.nbtAddress()?.target == MirLocation.NbtTarget.Entity("@s"))) {
                    val preceding = getOrNull(previousExecutable(index))?.op as? MirInstruction.DataModify
                    forwardStorageWrite(previous, next, source, nativeProviders = true, preceding)
                } else null
                if (replacement == null) add(statement)
                else add(merge(statement.copy(op = if (inner == null) replacement else execute!!.copy(body = replacement)),
                    removeAt(index)))
            }
        })
    }

    private fun freshStaticFrame(body: List<MirStatement>, producer: Int, slot: MirLocation.Nbt): Boolean {
        val frame = slot.path.copy(segments = slot.path.segments.dropLast(1))
        for (i in producer - 1 downTo 0) {
            if (!body[i].isExecutable()) continue
            val write = body[i].op as? MirInstruction.DataModify ?: return false
            val target = write.target.nbtAddress() ?: return false
            if (write.mode != DataModifyMode.SET || target.target != slot.target || !frame.isPrefixOf(target.path) ||
                target.path.overlaps(slot.path) && target.path != frame) return false
            if (target.path == frame) return write.source == DataSource.Value("{}")
        }
        return false
    }

    fun forwardFrameReturns(functions: Map<String, List<MirStatement>>, macros: Collection<String>): Map<String, List<MirStatement>> {
        val producers = functions.filterValues(::writesFrameReturn).keys
        if (producers.isEmpty()) return functions
        val analysis = MirAnalysis(functions, macros.mapIndexed { index, text -> "mcfpp:dynamic/$index" to text }.toMap())
        return functions.mapValues { (_, body) -> buildList {
            for (statement in body) {
                val last = previousExecutable()
                val before = previousExecutable(last)
                val call = getOrNull(previousExecutable(before))?.op as? MirInstruction.Call
                val copy = getOrNull(before)?.op as? MirInstruction.DataModify
                val slot = copy?.target?.frameSlot()
                val name = slot?.tail?.firstField()
                if (getOrNull(last)?.op == MirInstruction.Frame(false) && call != null && !call.returning && call.withClause == null &&
                    call.target in producers && slot?.frame == 1 && name?.startsWith("temp_") == true &&
                    analysis.exactFrameFieldCounts[name] == 2 && (copy.source as? DataSource.From)?.location?.nbtAddress() == returnSlot.address()) {
                    val consumer = beforePop(statement, slot.copy(frame = 0))
                    if (consumer != null) {
                        val pop = removeAt(last)
                        val movedCopy = removeAt(before)
                        add(merge(consumer, statement, movedCopy, pop))
                        add(pop)
                        continue
                    }
                }
                add(statement)
            }
        } }
    }

    private fun beforePop(statement: MirStatement, temporary: MirLocation.FrameSlot): MirStatement? {
        val op = statement.op
        val from = temporary
        val replacement: MirInstruction = when (op) {
            is MirInstruction.DataModify -> {
                if (!fixedStorage(op.target)) return null
                val source = op.source as? DataSource.From ?: return null
                if (source.location.nbtAddress() != from.address()) return null
                val target = op.target.frameSlot()?.let { slot -> if (slot.frame == 0) slot.copy(frame = 1) else slot } ?: op.target
                op.copy(target = target, source = DataSource.From(returnSlot))
            }
            is MirInstruction.Execute -> {
                if (!op.loadsStorageScore()) return null
                val get = op.body as? MirInstruction.DataGet ?: return null
                if (get.target.nbtAddress() != from.address()) return null
                op.copy(body = get.copy(target = returnSlot))
            }
            else -> return null
        }
        return statement.copy(op = replacement)
    }

    private fun writesFrameReturn(instructions: List<MirStatement>): Boolean {
        val body = instructions.filterNot { it.op is MirInstruction.Comment }
        if ((body.lastOrNull()?.op as? MirInstruction.Return)?.value == null) return false
        val write = body.getOrNull(body.lastIndex - 1)?.op ?: return false
        val result = when (write) {
            is MirInstruction.DataModify -> write.target.nbtAddress() == returnSlot.address() && write.mode == DataModifyMode.SET &&
                write.source is DataSource.Value
            is MirInstruction.Execute -> scoreSave(MirStatement(write))?.slot == returnSlot
            else -> false
        }
        return result && body.dropLast(2).all { statement -> when (val op = statement.op) {
            is MirInstruction.ScoreSet, is MirInstruction.ScoreAdd, is MirInstruction.ScoreOp -> true
            is MirInstruction.Execute -> op.loadsStorageScore() || scoreSave(statement)?.slot?.frame == 0
            else -> false
        } }
    }

    private fun scoreSave(statement: MirStatement?): ScoreSave? {
        val execute = statement?.op as? MirInstruction.Execute ?: return null
        val store = execute.clauses.singleOrNull() as? ExecuteClause.StoreNbt ?: return null
        if (store.kind != StoreKind.RESULT || store.valueType !in numericTypes || store.scale != "1") return null
        val slot = store.location.frameSlot() ?: return null
        val get = execute.body as? MirInstruction.ScoreGet ?: return null
        if (!fixedScore(get.target)) return null
        return ScoreSave(statement, slot, store.valueType, get.target)
    }

    private fun storeScore(target: MirLocation, type: String, score: MirLocation.Score) =
        MirInstruction.Execute(listOf(ExecuteClause.StoreNbt(StoreKind.RESULT, target, type, "1")), MirInstruction.ScoreGet(score))

    private fun definesScore(op: MirInstruction?, score: MirLocation.Score): Boolean = when (op) {
        is MirInstruction.ScoreSet -> op.target == score
        is MirInstruction.ScoreAdd -> op.target == score && op.delta >= 0
        else -> false
    }

    private fun fixedScore(score: MirLocation.Score) = !score.isSelectorOrWildcard && "$(" !in score.player && "$(" !in score.objective

    private fun fixedStorage(target: MirLocation): Boolean {
        val nbt = target.nbtAddress() ?: return false
        return nbt.target is MirLocation.NbtTarget.Storage && fixedPath(nbt.path)
    }

    private fun fixedPath(path: NbtPath) = path.rootFilter == null && path.segments.all {
        it is NbtSegment.Field || it is NbtSegment.Index
    }

    private fun MirInstruction.Execute.loadsStorageScore(): Boolean {
        val store = clauses.singleOrNull() as? ExecuteClause.StoreScore ?: return false
        val get = body as? MirInstruction.DataGet ?: return false
        return store.kind == StoreKind.RESULT && fixedScore(store.score) &&
            get.target.nbtAddress()?.target is MirLocation.NbtTarget.Storage
    }

    private fun providerStorage(storage: String, path: String): Any? = MirJsonInspectors.parse(
        FloatProviders.storageProvider(StorageId.normalize(storage), path))

    private fun replaceProvider(node: Any?, from: Any?, to: Any?): Any? {
        if (node == from) return to
        return when (node) {
            is JSONObject -> JSONObject().apply { node.forEach { (key, value) -> put(key, replaceProvider(value, from, to)) } }
            is Map<*, *> -> node.entries.associate { it.key to replaceProvider(it.value, from, to) }
            is List<*> -> node.map { replaceProvider(it, from, to) }
            else -> node
        }.takeIf { node != null }
    }

    private fun isIntConversion(node: Any?): Boolean = node is Map<*, *> &&
        (node["type"] == "minecraft:from_int" || node["type"] == "from_int") &&
        MirJsonInspectors.isContextFreeProvider(node["input"])

    private fun positiveFloatScale(node: Any?, input: Any?): Boolean {
        if (node !is Map<*, *> || node["type"] !in setOf("minecraft:mul", "mul")) return false
        val operands = node["inputs"] as? List<*> ?: return false
        if (operands.size != 2 || input !in operands) return false
        val scale = operands.singleOrNull { it is Number } as? Number ?: return false
        return scale.toFloat().isFinite() && scale.toFloat() > 0f
    }

    private fun fuseProvider(expression: Any?, reference: Any?, producer: Any): Any? {
        if (reference == null) return null
        var occurrences = 0
        fun measure(node: Any?, depth: Int, expand: Boolean): Int {
            if (depth > 24) return 97
            if (expand && node == reference) {
                occurrences++
                return measure(producer, depth, false)
            }
            val children = when (node) {
                is Map<*, *> -> node.values
                is List<*> -> node
                else -> return if (node is Number) 1 else 0
            }
            var count = if (node is Map<*, *> && "type" in node) 1 else 0
            for (child in children) {
                count += measure(child, depth + 1, expand)
                if (count > 96) break
            }
            return count
        }
        if (measure(expression, 0, true) > 96 || occurrences == 0 ||
            occurrences > 1 && measure(producer, 0, false) > 4) return null
        return replaceProvider(expression, reference, producer)
    }

    private fun merge(replacement: MirStatement, vararg removed: MirStatement) = replacement.withMetadataFrom(*removed)

    private fun NbtPath.appendField(name: String) = copy(segments = segments + NbtSegment.Field(name))
}
