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
                    forwardStorageWrite(prevWrite, currentWrite, slot.address(), nativeProviders,
                        producer?.op as? MirInstruction.DataModify) else null
                if (forwarded != null) {
                    val removed = removeAt(last)
                    add(merge(statement.copy(op = forwarded), removed))
                    continue
                }

                val default = if (currentWrite != null && slot != null && writtenField?.isTemporaryHolder() == true &&
                    fieldCount(slot) == 3) forwardDefault(producer?.op as? MirInstruction.DataModify,
                    prevWrite, currentWrite, slot) else null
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

    private fun forwardDefault(
        initial: MirInstruction.DataModify?,
        producer: MirInstruction.DataModify?,
        consumer: MirInstruction.DataModify,
        slot: MirLocation.FrameSlot,
    ): List<MirStatement>? {
        val consumerSource = consumer.source as? DataSource.From ?: return null
        val target = consumer.target.nbtAddress() ?: return null
        val input = slot.address()
        if (initial?.target?.frameSlot() != slot || initial.mode != DataModifyMode.SET || initial.source !is DataSource.Value ||
            producer?.mode != DataModifyMode.SET || consumer.mode != DataModifyMode.SET ||
            consumerSource.location.nbtAddress() != input || target.target !is MirLocation.NbtTarget.Storage ||
            !fixedPath(target.path) || target.path.segments.lastOrNull() !is NbtSegment.Field ||
            overlaps(target, input)) return null
        val reads = when (val source = producer.source) {
            is DataSource.From -> listOf(source.location.nbtAddress()?.takeIf { fixedPath(it.path) } ?: return null)
            is DataSource.Compute -> {
                val value = MirJsonInspectors.parse(source.expr)
                if (!MirJsonInspectors.isInspectableProvider(value, allowExecutor = true)) return null
                MirJsonInspectors.references(value).storage
            }
            else -> return null
        }
        if (reads.any { overlaps(it, target) || overlaps(it, input) }) return null
        return listOf(
            MirStatement(initial.copy(target = consumer.target)),
            MirStatement(producer.copy(target = consumer.target)),
        )
    }

    private fun forwardStorageWrite(
        previous: MirInstruction.DataModify,
        next: MirInstruction.DataModify,
        slot: MirLocation.Nbt,
        nativeProviders: Boolean,
        preceding: MirInstruction.DataModify? = null,
        sameExecutor: Boolean = true,
    ): MirInstruction.DataModify? {
        val target = next.target.nbtAddress() ?: return null
        if (!fixedPath(target.path) || target.target !is MirLocation.NbtTarget.Storage &&
            target.target != MirLocation.NbtTarget.Entity("@s")) return null
        val literal = previous.mode == DataModifyMode.SET && previous.source is DataSource.Value
        val computed = previous.mode == DataModifyMode.SET && previous.source is DataSource.Compute
        if (!literal && !computed && nativeProviders)
            return forwardComputedCopy(previous, next, slot, preceding)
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
            val newProviderAllowed = MirJsonInspectors.isInspectableProvider(producer, allowExecutor = sameExecutor) &&
                (isIntConversion(producer) || nativeProviders && MirFloatProviderDomain.unrestricted(producer))
            if (newProviderAllowed) {
                val updated = fuseProvider(expression, oldProvider, producer) ?: return null
                return next.copy(source = DataSource.Compute("float", MirJsonInspectors.renderProvider(updated)))
            }
        }
        return null
    }

    /** Bypass a copied scalar when the preceding producer initialized its source. */
    private fun forwardComputedCopy(previous: MirInstruction.DataModify, next: MirInstruction.DataModify,
                                    slot: MirLocation.Nbt, preceding: MirInstruction.DataModify?): MirInstruction.DataModify? {
        if (previous.mode != DataModifyMode.SET || next.mode != DataModifyMode.SET ||
            preceding?.mode != DataModifyMode.SET || preceding.source !is DataSource.Compute) return null
        val original = (previous.source as? DataSource.From)?.location?.nbtAddress() ?: return null
        if (preceding.target.nbtAddress() != original || !fixedPath(original.path)) return null
        val producerStorage = original.target as? MirLocation.NbtTarget.Storage ?: return null
        val temporaryStorage = slot.target as? MirLocation.NbtTarget.Storage ?: return null
        val consumer = next.source as? DataSource.Compute ?: return null
        val replace = providerStorage(temporaryStorage.storage, slot.path.renderOperand())
        val source = providerStorage(producerStorage.storage, original.path.renderOperand()) ?: return null
        val expression = fuseProvider(MirJsonInspectors.parse(consumer.expr), replace, source) ?: return null
        return next.copy(source = consumer.copy(expr = MirJsonInspectors.renderProvider(expression)))
    }

    /** Consume the local transports exposed by inlining, including writes under a single executor. */
    fun forwardInlinedWrites(program: LinkedMirProgram, writable: Set<String>, staticFrames: Set<String>) {
        val analysis = program.analysis
        val staticStorage = MirLocation.NbtTarget.Storage("mcfpp:frames")
        val reads = mutableMapOf<String, MutableSet<Pair<String, Int>>>()
        val macroFields = hashSetOf<String>()
        var broadRead = false
        var broadFrameRead = false
        val frameStorage = MirLocation.NbtTarget.Storage(SYSTEM_STORAGE)
        val frameRoot = NbtPath(segments = listOf(NbtSegment.Field("stack_frame")))
        fun observe(owner: String?, index: Int, location: MirLocation, wholeValue: Boolean) {
            val address = location.nbtAddress() ?: return
            if (address.target == frameStorage && wholeValue && address.path.overlaps(frameRoot) &&
                location.frameSlot()?.tail?.firstField() == null) broadFrameRead = true
            if (address.target != staticStorage) return
            val field = address.path.firstField()
            if (field == null || owner == null) broadRead = true
            else if (field in staticFrames) {
                val returnPath = NbtPath(segments = listOf(NbtSegment.Field(field), NbtSegment.Field("return")))
                if (address.path.overlaps(returnPath)) reads.getOrPut(field, ::linkedSetOf).add(owner to index)
            }
        }
        for ((id, effects) in analysis.instructionEffects) for ((index, effect) in effects.withIndex()) {
            for (location in analysis.storageReads(program.bodies.getValue(id)[index].op)) {
                val macroKey = location !in effect.nbtReads
                if (macroKey) location.frameSlot()?.tail?.firstField()?.let(macroFields::add)
                observe(id, index, location, macroKey || location in effect.nbtValueReads)
            }
        }
        for (effect in analysis.resourceEffects) for (location in effect.nbtReads)
            observe(null, 0, location, location in effect.nbtValueReads)

        val bodies = program.bodies.toMap()
        val scopes = mutableMapOf<String, MirStorageDefinitions>()
        fun scoped(id: String) = scopes.getOrPut(id) { MirStorageDefinitions(bodies.getValue(id), analysis) }
        for (id in writable.intersect(program.ids)) {
            val body = bodies.getValue(id)
            val rewritten = body.map<MirStatement, MirStatement?> { it }.toMutableList()
            val facts = scoped(id)
            for ((use, statement) in body.withIndex()) {
                val execute = statement.op as? MirInstruction.Execute
                val executor = (execute?.clauses?.singleOrNull() as? ExecuteClause.As)?.target
                val inner = if (executor != null && (executor == "@s" || MirCopyPropagationFloat.isUuid(executor)))
                    execute.body as? MirInstruction.DataModify else null
                var next = inner ?: statement.op as? MirInstruction.DataModify ?: continue
                if (inner != null && inner.target.nbtAddress()?.target != MirLocation.NbtTarget.Entity("@s")) continue
                val sources = when (val value = next.source) {
                    is DataSource.From -> listOfNotNull(value.location.nbtAddress())
                    is DataSource.Compute -> MirJsonInspectors.extractProviderStorageRefs(value.expr).distinct()
                    else -> continue
                }
                for (source in sources) {
                    val slot = source.frameSlot()
                    val field = slot?.takeIf { !broadFrameRead && it.frame == 0 }?.tail?.fixedFieldChain()?.singleOrNull()
                    val staticPath = source.takeIf { !broadRead && it.target == staticStorage }?.path?.fixedFieldChain()
                    val static = staticPath?.firstOrNull()?.takeIf { it in staticFrames && staticPath.drop(1) == listOf("return") }
                    if (field == null && static == null) continue
                    val producer = facts.definitionBefore(use, source) ?: continue
                    val previous = rewritten[producer]?.op as? MirInstruction.DataModify ?: continue
                    if (field != null && (field in macroFields || !analysis.hasOnlyFrameReferences(field, previous, statement.op))) continue
                    if (static != null) {
                        val seed = facts.freshBefore(producer, source) ?: continue
                        if ((body[seed].op as MirInstruction.DataModify).source != DataSource.Value("{}")) continue
                        val frame = source.copy(path = source.path.copy(segments = source.path.segments.dropLast(1)))
                        if (reads[static].orEmpty().any { (owner, index) ->
                                (owner != id || index != use) && scoped(owner).resetBefore(index, frame).let { reset ->
                                    reset == null || owner == id && reset == seed
                                }
                            }) continue
                    }
                    val effects = analysis.effects(previous)
                    val inputs = effects.nbtReads.mapNotNull { it.nbtAddress() }
                    if (effects.unknown || (producer + 1 until use).any { gap ->
                            !facts.canCross(gap, inputs + source, unobserved = source, stableScores = effects.scoreReads)
                        }) continue
                    val preceding = (producer - 1 downTo 0).firstOrNull { body[it].isExecutable() }
                        ?.let { rewritten[it]?.op as? MirInstruction.DataModify }
                    val replacement = forwardStorageWrite(previous, next, source, nativeProviders = true, preceding,
                        sameExecutor = inner == null) ?: continue
                    rewritten[producer] = null
                    next = replacement
                    rewritten[use] = merge((rewritten[use] ?: statement).copy(
                        op = if (inner == null) replacement else execute!!.copy(body = replacement)), body[producer])
                }
            }
            program.replace(id, rewritten.filterNotNull())
        }
    }

    fun writesFrameReturn(instructions: List<MirStatement>): Boolean {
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

    internal fun replaceProvider(node: Any?, from: Any?, to: Any?): Any? {
        if (node == from) return to
        return when (node) {
            is JSONObject -> JSONObject().apply { node.forEach { (key, value) -> put(key, replaceProvider(value, from, to)) } }
            is Map<*, *> -> node.entries.associate { it.key to replaceProvider(it.value, from, to) }
            is List<*> -> node.map { replaceProvider(it, from, to) }
            else -> node
        }.takeIf { node != null }
    }

    private fun isIntConversion(node: Any?): Boolean = node is Map<*, *> &&
        (node["type"] == "minecraft:from_int" || node["type"] == "from_int")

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
