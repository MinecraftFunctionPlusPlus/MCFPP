package top.mcfpp.optimization.mir

import top.mcfpp.command.CommandTag
import top.mcfpp.command.Comment
import top.mcfpp.analysis.Presence
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.optimization.OptimizationConfig
import top.mcfpp.optimization.PassIds

/** Inline straight-line framed callees and move single-use values to their consumers. */
internal object MirFrameElision {
    private val returned = frameMember(0, "return")
    private val pop = MirInstruction.Frame(false)
    private val numericTypes = setOf("byte", "short", "int", "long", "float", "double")

    private data class Slot(val frame: Int, val fields: List<String>) {
        val location: MirLocation.FrameSlot get() = MirLocation.FrameSlot(frame, NbtPath(segments = fields.map(NbtSegment::Field)))
        fun overlaps(other: Slot) = frame == other.frame &&
            (fields == other.fields.take(fields.size) || other.fields == fields.take(other.fields.size))
    }

    private sealed interface Value {
        data object Absent : Value
        data class Literal(val tag: Tag<*>) : Value
        data class Read(val source: Slot) : Value
        data class WithDefault(val read: Read, val fallback: Literal) : Value
        data class Record(val fields: Map<String, Value>) : Value
    }

    private sealed interface Step {
        data class Write(val target: Slot, val value: Value) : Step
        data class LoadScore(val instruction: MirStatement, val input: Slot) : Step
        data class UpdateScore(val instruction: MirStatement) : Step
    }

    private data class ScoreStore(
        val instruction: MirStatement, val target: Slot, val score: MirLocation.Score, val valueType: String,
    ) {
        fun at(destination: MirLocation): MirInstruction {
            val op = instruction.op as MirInstruction.Execute
            return op.copy(clauses = op.clauses.map { clause ->
                if (clause is ExecuteClause.StoreNbt) clause.copy(location = destination) else clause
            })
        }
    }

    private data class Callee(
        val steps: List<Step>,
        val scoreResult: ScoreStore?,
        val codeSize: Int,
        val cost: Double,
        val tags: Set<CommandTag>,
        val comment: Comment?,
    )
    private data class Rewrite(val end: Int, val commands: List<MirStatement>)

    fun run(program: LinkedMirProgram, writable: Set<String>, config: OptimizationConfig) {
        val local = writable.intersect(program.ids)
        val cost = MirCostEstimator(config.costs)
        val callees = if (config.enabled(PassIds.INLINE, 2) && config.enabled(PassIds.FRAMES)) {
            local.mapNotNull { id -> program.bodies[id]?.let { summarize(it, cost)?.let { summary -> id to summary } } }.toMap()
        } else emptyMap()
        if (callees.isNotEmpty()) {
            val input = program.bodies.toMap()
            for (id in local) {
                val body = input[id] ?: continue
                program.replace(id, inline(body, callees, cost, if (config.enabled(PassIds.CONTROL))
                    MirStorageFacts(input, id) else null))
            }
        }
        if (config.enabled(PassIds.COPIES)) for (id in local) sinkValues(program, id)
        if (config.enabled(PassIds.CONTROL)) {
            val input = program.bodies.toMap()
            for (id in local) program.replace(id, MirStorageFacts(input, id).simplify(input.getValue(id)))
            if (config.enabled(PassIds.COPIES)) {
                collapseScoreTransports(program, local)
                for (id in local) forwardStoredScores(program, id)
            }
        }
    }

    fun collapseScoreTransports(program: LinkedMirProgram, writable: Set<String>) {
        val analysis = program.analysis
        val usage = analysis.temporaryStorageUsage()
        for (id in writable) {
            val body = program.bodies[id] ?: continue
            val rewritten = buildList<MirStatement> {
                for (statement in body) {
                    val last = previousExecutable()
                    val save = scoreStore(getOrNull(last))
                    val load = statement.op as? MirInstruction.Execute
                    val read = load?.body as? MirInstruction.DataGet
                    if (save == null || read == null || !temporary(save.target) || !load.loadsStorageScore() ||
                        read.scale !in listOf(null, "1") || read.target.nbtAddress() != save.target.address() ||
                        save.valueType != "int" ||
                        !usage.hasOnlyStoreAndLoad(save.target.location) ||
                        !hasScore(this, last, save.score)) {
                        add(statement)
                        continue
                    }
                    val target = (load.clauses.single() as ExecuteClause.StoreScore).score
                    add(merge(statement.copy(op = MirInstruction.ScoreOp(target, "=", save.score)), removeAt(last)))
                }
            }
            program.replace(id, rewritten)
        }
    }

    private fun summarize(body: List<MirStatement>, cost: MirCostEstimator): Callee? {
        val commands = body.filterNot { it.op is MirInstruction.Comment }
        val exit = commands.lastOrNull()?.op as? MirInstruction.Return ?: return null
        val score = scoreStore(commands.getOrNull(commands.lastIndex - 1))
        if (score != null && score.target != slot(returned)) return null
        val steps = commands.dropLast(if (score == null) 1 else 2).map { step(it) ?: return null }
        if (score == null && (steps.lastOrNull() as? Step.Write)?.target != slot(returned)) return null
        val operations = commands.map { it.op }
        return Callee(steps, score, commands.sumOf { MirCodec.render(it).length }, cost.cost(operations),
            commands.flatMapTo(linkedSetOf()) { it.tags }, commands.firstNotNullOfOrNull { it.comment })
    }

    private fun step(statement: MirStatement): Step? = when (val op = statement.op) {
        is MirInstruction.DataModify -> write(statement)?.takeIf {
            it.target.frame == 0 && ((it.value as? Value.Read)?.source?.frame ?: 0) == 0
        }
        is MirInstruction.Execute -> {
            val get = op.body as? MirInstruction.DataGet
            val target = get?.target?.frameSlot()
            val store = op.clauses.singleOrNull() as? ExecuteClause.StoreScore
            if (target?.frame == 0 && store?.kind == StoreKind.RESULT && fixedScore(store.score) && get?.scale in listOf(null, "1"))
                slot(target)?.let { Step.LoadScore(statement, it) }
            else null
        }
        is MirInstruction.ScoreSet -> statement.takeIf { fixedScore(op.target) }?.let { Step.UpdateScore(it) }
        is MirInstruction.ScoreAdd -> statement.takeIf { fixedScore(op.target) }?.let { Step.UpdateScore(it) }
        is MirInstruction.ScoreOp -> statement.takeIf { fixedScore(op.target) && fixedScore(op.source) }?.let { Step.UpdateScore(it) }
        else -> null
    }

    private fun inline(
        body: List<MirStatement>, callees: Map<String, Callee>, cost: MirCostEstimator, facts: MirStorageFacts?,
    ): List<MirStatement> = buildList {
        var index = 0
        while (index < body.size) {
            val rewrite = inlineCall(body, index, callees, cost, facts)
            val commands = rewrite?.commands ?: listOf(body[index])
            addAll(commands)
            if (facts != null) commands.forEach(facts::advance)
            index = rewrite?.end ?: index + 1
        }
    }

    private fun inlineCall(
        body: List<MirStatement>, start: Int, callees: Map<String, Callee>, cost: MirCostEstimator, facts: MirStorageFacts?,
    ): Rewrite? {
        val enter = body.getOrNull(start)?.op as? MirInstruction.Frame ?: return null
        if (!enter.enter) return null
        var state = parseRecord(enter.initialCompound) ?: return null
        var index = start + 1
        while (true) {
            val input = write(body.getOrNull(index)) ?: break
            if (input.target.frame != 0 || input.target.fields.size != 1) break
            val read = input.value as? Value.Read
            val value = if (read == null) input.value else {
                if (read.source.frame == 0) return null
                Value.Read(read.source.copy(frame = read.source.frame - 1))
            }
            state = assign(state, input.target.fields, value) ?: return null
            index++
        }
        val call = body.getOrNull(index)?.op as? MirInstruction.Call ?: return null
        if (call.returning || call.withClause != null) return null
        val callee = callees[StorageId.normalize(call.target)] ?: callees[call.target] ?: return null
        val capture = write(body.getOrNull(index + 1)) ?: return null
        if (capture.target.frame != 1 || capture.value != Value.Read(slot(returned) ?: return null) ||
            body.getOrNull(index + 2)?.op != pop) return null

        val replacement = mutableListOf<MirStatement>()
        for (step in callee.steps) when (step) {
            is Step.Write -> {
                val read = step.value as? Value.Read
                val value = if (read == null) step.value else resolve(state, read.source.fields) ?: return null
                state = assign(state, step.target.fields, value) ?: return null
            }
            is Step.LoadScore -> {
                val source = resolve(state, step.input.fields) as? Value.Read ?: return null
                val execute = step.instruction.op as MirInstruction.Execute
                val get = execute.body as MirInstruction.DataGet
                replacement += step.instruction.copy(op = execute.copy(body = get.copy(target = source.source.location)))
            }
            is Step.UpdateScore -> replacement += step.instruction
        }
        val end = index + 3
        val original = body.subList(start, end)
        val destination = capture.target.location.copy(frame = 0)
        if (callee.scoreResult != null) {
            val carried = body[index + 1]
            replacement += carried.copy(op = callee.scoreResult.at(destination))
        }
        else {
            val budget = original.sumOf { MirCodec.render(it).length } + callee.codeSize
            val value = state.fields["return"] ?: Value.Absent
            val generated = materialize(destination, value, budget, facts) ?: return null
            replacement += generated
        }
        val carried = carryMetadata(replacement, original, callee.tags, callee.comment)
        if (carried.isEmpty() && (original.any { it.tags.isNotEmpty() } || callee.tags.isNotEmpty())) return null
        return Rewrite(end, carried).takeIf { cost.cost(it.commands.map(MirStatement::op)) <
            cost.cost(original.map(MirStatement::op)) + callee.cost }
    }

    private fun sinkValues(program: LinkedMirProgram, id: String) {
        var index = program.bodies.getValue(id).lastIndex
        while (index >= 0) {
            val body = program.bodies.getValue(id)
            val statement = body[index]
            val score = scoreStore(statement)?.takeIf { temporary(it.target) }
            val record = (statement.op as? MirInstruction.DataModify)?.takeIf { it.target.frameSlot()?.let(::temporary) == true }
                ?.let { write(statement) }?.takeIf { temporary(it.target) && it.value is Value.Record }
            val member = score?.target?.fields?.singleOrNull() ?: record?.target?.fields?.singleOrNull()
            val replacement = when {
                score != null -> sinkScore(body, index, score)
                record != null -> sinkRecord(body, index, record)
                else -> null
            }
            if (replacement == null || member == null) { index--; continue }
            val next = body.take(index) + replacement.commands + body.drop(replacement.end)
            if (program.analysis.checkFrameIsolation(id, unusedMember = member, replacements = mapOf(id to next))) {
                program.replace(id, next)
                index = minOf(index - 1, program.bodies.getValue(id).lastIndex)
            } else index--
        }
    }

    private fun sinkScore(body: List<MirStatement>, start: Int, score: ScoreStore): Rewrite? {
        val next = write(body.getOrNull(start + 1)) ?: return null
        val seed = next.takeIf { it.value !is Value.Read && !it.target.overlaps(score.target) }
        val end = start + if (seed == null) 2 else 3
        val consumer = if (seed == null) next else write(body.getOrNull(end - 1)) ?: return null
        if (consumer.value != Value.Read(score.target) || consumer.target.overlaps(score.target) ||
            seed != null && !seed.target.overlaps(consumer.target)) return null
        val prefix = if (seed == null) emptyList() else listOf(body[start + 1])
        val consumerStatement = body.getOrNull(end - 1) ?: return null
        return Rewrite(end, prefix + merge(score.instruction.copy(op = score.at(consumer.target.location)), consumerStatement))
    }

    private fun sinkRecord(body: List<MirStatement>, start: Int, seed: Step.Write): Rewrite? {
        var state = seed.value as Value.Record
        var index = start + 1
        while (true) {
            val part = write(body.getOrNull(index)) ?: return null
            if (!part.target.overlaps(seed.target) || part.target == seed.target) break
            val read = part.value as? Value.Read
            if (read != null && read.source.overlaps(seed.target)) return null
            state = assign(state, part.target.fields.drop(1), part.value) ?: return null
            index++
        }
        val consumer = write(body.getOrNull(index)) ?: return null
        if (consumer.value != Value.Read(seed.target) || consumer.target.overlaps(seed.target)) return null
        val original = body.subList(start, index + 1)
        val generated = materialize(consumer.target.location, state, original.sumOf { MirCodec.render(it).length }, null) ?: return null
        return Rewrite(index + 1, carryMetadata(generated, original)).takeIf { generated.size < original.size }
    }

    private fun forwardStoredScores(program: LinkedMirProgram, id: String) {
        val input = program.bodies.getValue(id)
        val facts = MirStorageFacts(program.bodies, id)
        var index = 0
        while (index < input.size) {
            val statement = input[index]
            val store = scoreStore(statement)
            if (store != null && store.target.frame == 0 && store.valueType == "int" &&
                facts.hasCompoundParent(store.target.location) && hasScore(input, index, store.score)) {
                var loadIndex = index + 1
                val copy = write(input.getOrNull(loadIndex))?.takeIf { it.value == Value.Read(store.target) &&
                    temporary(it.target) && !it.target.overlaps(store.target) && facts.hasCompoundParent(it.target.location) }
                if (copy != null) loadIndex++
                val load = input.getOrNull(loadIndex)?.op as? MirInstruction.Execute
                if (load?.loadsStorageScore() == true) {
                    val get = load.body as MirInstruction.DataGet
                    val target = (load.clauses.single() as ExecuteClause.StoreScore).score
                    if (get.target.nbtAddress() == (copy?.target?.location ?: store.target.location).address() &&
                        get.scale in listOf(null, "1") && fixedScore(target)) {
                        forwardScore(program, id, input, index, loadIndex, store, copy, target)
                        return forwardStoredScores(program, id)
                    }
                }
            }
            facts.advance(statement)
            index++
        }
    }

    private fun hasScore(body: List<MirStatement>, before: Int, score: MirLocation.Score): Boolean {
        for (index in before - 1 downTo 0) when (val op = body[index].op) {
            is MirInstruction.ScoreSet -> if (op.target == score) return true
            is MirInstruction.ScoreAdd -> if (op.target == score) return true
            is MirInstruction.ScoreOp -> if (op.target == score && fixedScore(op.source)) return true
            is MirInstruction.Comment -> Unit
            is MirInstruction.DataModify -> if (op.source !is DataSource.Value) return false
            is MirInstruction.Execute -> {
                if (!op.loadsStorageScore()) return false
                val store = op.clauses.singleOrNull() as ExecuteClause.StoreScore
                if (store.score == score) return true
            }
            else -> return false
        }
        return false
    }

    private fun forwardScore(
        program: LinkedMirProgram,
        id: String,
        body: List<MirStatement>,
        storeIndex: Int,
        loadIndex: Int,
        store: ScoreStore,
        copy: Step.Write?,
        target: MirLocation.Score,
    ) {
        val commands = body.toMutableList()
        val displayStatement = body.getOrNull(loadIndex + 1)
        val display = displayStatement?.let { statement ->
            MirCopyPropagationScores.forwardDisplay(statement.op, target, store.score)?.let { statement.copy(op = it) }
        }
        val seedIndex = body.previousExecutable(storeIndex)
        val seed = write(body.getOrNull(seedIndex))
        val member = store.target.fields.first()
        val start = if (seed?.value is Value.Record && seed.target == Slot(0, listOf(member))) seedIndex else storeIndex
        val analysis = program.analysis
        val canForwardDisplay = display != null && analysis.exactScoreHolderCounts[target.player] == 2 &&
            !analysis.hasBroadScoreAccess(target.objective)
        val movedMetadata = body.subList(start, loadIndex + if (canForwardDisplay) 1 else 0)
        if (canForwardDisplay && display != null) {
            commands[loadIndex + 1] = mergeMetadata(display, movedMetadata + body[loadIndex])
            commands.removeAt(loadIndex)
        } else commands[loadIndex] = mergeMetadata(
            body[loadIndex].copy(op = MirInstruction.ScoreOp(target, "=", store.score)), movedMetadata,
        )
        program.replace(id, commands)
        if (copy != null) discard(program, id, storeIndex + 1, storeIndex + 2, copy.target.fields.single())
        discard(program, id, start, storeIndex + 1, member)
    }

    private fun discard(program: LinkedMirProgram, id: String, start: Int, end: Int, member: String) {
        val body = program.bodies.getValue(id)
        val next = body.take(start) + body.subList(start, end).filter { it.op is MirInstruction.Comment } + body.drop(end)
        if (program.analysis.checkFrameIsolation(id, unusedMember = member, replacements = mapOf(id to next))) program.replace(id, next)
        else program.replace(id, body)
    }

    private fun write(statement: MirStatement?): Step.Write? {
        val data = statement?.op as? MirInstruction.DataModify ?: return null
        val target = data.target.frameSlot()?.let(::slot) ?: return null
        if (data.mode != DataModifyMode.SET) return null
        val value = when (val source = data.source) {
            is DataSource.Value -> parseValue(source.snbt)
            is DataSource.From -> source.location.frameSlot()?.let(::slot)?.let(Value::Read)
            else -> null
        } ?: return null
        return Step.Write(target, value)
    }

    private fun scoreStore(statement: MirStatement?): ScoreStore? {
        val execute = statement?.op as? MirInstruction.Execute ?: return null
        val store = execute.clauses.singleOrNull() as? ExecuteClause.StoreNbt ?: return null
        if (store.kind != StoreKind.RESULT || store.valueType !in numericTypes || store.scale != "1") return null
        val target = store.location.frameSlot()?.let(::slot) ?: return null
        val get = execute.body as? MirInstruction.ScoreGet ?: return null
        if (!fixedScore(get.target)) return null
        return ScoreStore(statement, target, get.target, store.valueType)
    }

    private fun parseValue(text: String): Value? = runCatching { fromTag(NbtEncoding.parse(text)) }.getOrNull()
    private fun parseRecord(text: String): Value.Record? = parseValue(text) as? Value.Record
    private fun fromTag(tag: Tag<*>): Value = if (tag is CompoundTag) Value.Record(tag.value.mapValues { fromTag(it.value) }) else Value.Literal(tag)

    private fun assign(record: Value.Record, path: List<String>, value: Value): Value.Record? {
        if (path.isEmpty()) return null
        if (value == Value.Absent) return record
        val key = path.first()
        val old = record.fields[key]
        val updated = if (path.size == 1) {
            if (old != null && value is Value.Read) Value.WithDefault(value, old as? Value.Literal ?: return null) else value
        } else assign(old as? Value.Record ?: return null, path.drop(1), value) ?: return null
        return Value.Record(record.fields + (key to updated))
    }

    private fun resolve(value: Value, path: List<String>): Value? {
        if (path.isEmpty()) return value
        return when (value) {
            is Value.Record -> resolve(value.fields[path.first()] ?: Value.Absent, path.drop(1))
            is Value.Read -> Value.Read(value.source.copy(fields = value.source.fields + path))
            Value.Absent, is Value.Literal -> Value.Absent
            is Value.WithDefault -> null
        }
    }

    private fun materialize(
        target: MirLocation.FrameSlot,
        value: Value,
        budget: Int,
        facts: MirStorageFacts?,
    ): List<MirStatement>? {
        var remaining = budget
        val copies = mutableListOf<MirStatement>()
        var valid = true
        fun copyFrom(destination: MirLocation.FrameSlot, read: Value.Read) {
            if (read.source.overlaps(slot(target) ?: return)) valid = false
            copies += MirStatement(MirInstruction.DataModify(destination, DataModifyMode.SET,
                source = DataSource.From(read.source.location)))
        }
        fun seed(destination: MirLocation.FrameSlot, current: Value): Tag<*>? {
            if (!valid || --remaining < 0) { valid = false; return null }
            return when (current) {
                Value.Absent -> null
                is Value.Literal -> current.tag
                is Value.Record -> CompoundTag().apply {
                    for ((field, child) in current.fields) seed(destination.child(field), child)?.let { put(field, it) }
                }
                is Value.Read -> { copyFrom(destination, current); null }
                is Value.WithDefault -> {
                    val presence = facts?.presence(current.read.source.location) ?: Presence.Unknown
                    if (presence != Presence.Absent) copyFrom(destination, current.read)
                    if (presence != Presence.Present) current.fallback.tag else null
                }
            }
        }
        val initial = seed(target, value)
        if (!valid) return null
        if (initial == null) return copies
        val text = NbtEncoding.snbt(initial)
        if (text.length > budget) return null
        return listOf(MirStatement(MirInstruction.DataModify(target, DataModifyMode.SET, source = DataSource.Value(text)))) + copies
    }

    private fun slot(location: MirLocation.FrameSlot): Slot? =
        location.tail.fixedFieldChain()?.takeIf { it.isNotEmpty() }?.let { Slot(location.frame, it) }

    private fun temporary(slot: Slot) = slot.frame == 0 && slot.fields.singleOrNull()?.isTemporaryHolder() == true
    private fun temporary(location: MirLocation.FrameSlot) = slot(location)?.let(::temporary) == true

    private fun fixedScore(score: MirLocation.Score) = !score.isSelectorOrWildcard && "$(" !in score.player && "$(" !in score.objective

    private fun MirInstruction.Execute.loadsStorageScore(): Boolean {
        val store = clauses.singleOrNull() as? ExecuteClause.StoreScore ?: return false
        val get = body as? MirInstruction.DataGet ?: return false
        return store.kind == StoreKind.RESULT && fixedScore(store.score) &&
            get.target.nbtAddress()?.target is MirLocation.NbtTarget.Storage
    }

    private fun fixedStorage(location: MirLocation): Boolean {
        val address = location.nbtAddress() ?: return false
        return address.target is MirLocation.NbtTarget.Storage && address.path.rootFilter == null &&
            address.path.segments.all { it is NbtSegment.Field || it is NbtSegment.Index }
    }

    private fun MirLocation.FrameSlot.child(field: String) = copy(tail = tail.copy(
        segments = tail.segments + NbtSegment.Field(field)))

    private fun MirLocation.address(): MirLocation.Nbt? = nbtAddress()

    private fun merge(replacement: MirStatement, other: MirStatement) = replacement.withMetadataFrom(other)

    private fun mergeMetadata(replacement: MirStatement, removed: List<MirStatement>) =
        replacement.withMetadataFrom(*removed.toTypedArray())

    private fun carryMetadata(
        generated: List<MirStatement>,
        original: List<MirStatement>,
        additionalTags: Set<CommandTag> = emptySet(),
        additionalComment: Comment? = null,
    ): List<MirStatement> {
        if (generated.isEmpty() || original.isEmpty()) return generated
        val tags = original.flatMapTo(linkedSetOf()) { it.tags } + additionalTags
        val comment = original.firstNotNullOfOrNull { it.comment } ?: additionalComment
        return generated.mapIndexed { index, statement -> if (index == 0) statement.copy(tags = statement.tags + tags,
            comment = statement.comment ?: comment, sources = (original.flatMap { it.sources } + statement.sources).distinct())
            else statement }
    }

    private fun Slot.address(): MirLocation.Nbt = location.address()!!
}
