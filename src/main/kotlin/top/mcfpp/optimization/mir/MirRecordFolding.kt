package top.mcfpp.optimization.mir

import top.mcfpp.backend.NbtEncoding
import top.mcfpp.backend.mergeNbtFields
import top.mcfpp.backend.setNbtField
import top.mcfpp.command.CommandTag
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag

/** Forward literal frame values and combine adjacent updates to the same record. */
internal object MirRecordFolding {
    private val system = MirLocation.NbtTarget.Storage(SYSTEM_STORAGE)
    private val stack = NbtPath(segments = listOf(NbtSegment.Field("stack_frame")))
    private const val ir = "\$ir"

    fun fold(body: List<MirStatement>, analysis: MirAnalysis): List<MirStatement> = buildList {
        val constants = mutableMapOf<String, Tag<*>>()
        for (statement in body) {
            val op = statement.op
            if (op is MirInstruction.Frame && op.enter) {
                constants.clear()
                val initial = parse(DataSource.Value(op.initialCompound)) as? CompoundTag
                if (initial != null) constants.putAll(initial.value)
                add(statement)
                continue
            }
            val write = op as? MirInstruction.DataModify
            val fields = write?.target?.currentFields()
            val member = fields?.firstOrNull()
            if (write == null || fields == null || member == null) {
                invalidate(constants, op, analysis)
                add(statement)
                continue
            }
            val value = when (val source = write.source) {
                is DataSource.Value -> parse(source)
                is DataSource.From -> source.location.currentFields()?.let { read(constants, it) }
                else -> null
            }
            val previous = constants[member]
            invalidate(constants, op, analysis)
            val updated = value?.let { update(previous, fields.drop(1), write.mode, it) }
            if (updated != null) constants[member] = updated

            val last = previousExecutable()
            val seed = getOrNull(last)?.op as? MirInstruction.DataModify
            if (previous != null && updated != null && seed?.target?.currentFields() == listOf(member) &&
                seed.mode == DataModifyMode.SET && seed.source is DataSource.Value) {
                val base = this[last]
                this[last] = base.copy(op = seed.copy(source = literal(updated))).withMetadataFrom(statement)
            } else add(if (value != null && write.source is DataSource.From)
                statement.copy(op = write.copy(source = literal(value))) else statement)
        }
    }

    private fun invalidate(constants: MutableMap<String, Tag<*>>, op: MirInstruction, analysis: MirAnalysis) {
        if (constants.isEmpty()) return
        if (op is MirInstruction.Frame || op is MirInstruction.Return || op is MirInstruction.ReturnRun) {
            constants.clear()
            return
        }
        val writes = mutableSetOf<String>()
        val known = analysis.allEffectsMatch(op) { effects ->
            for (location in effects.nbtWrites) {
                val address = location.nbtAddress() ?: continue
                if (address.target != system || address.path.rootFilter == null && !address.path.overlaps(stack)) continue
                val slot = location.frameSlot() ?: return@allEffectsMatch false
                if (slot.frame != 0) continue
                writes += slot.tail.firstField() ?: return@allEffectsMatch false
            }
            true
        }
        if (known) constants.keys.removeAll(writes) else constants.clear()
    }

    private fun update(previous: Tag<*>?, path: List<String>, mode: DataModifyMode, value: Tag<*>): Tag<*>? {
        if (mode == DataModifyMode.SET && path.isEmpty()) return value
        val copy = (previous as? CompoundTag)?.copy() ?: return null
        val replacement = when (mode) {
            DataModifyMode.SET -> value
            DataModifyMode.MERGE -> {
                val old = read(copy, path)
                val incoming = value as? CompoundTag ?: return null
                val target = when (old) {
                    null -> CompoundTag()
                    is CompoundTag -> old.copy()
                    else -> return null
                }
                target.apply { mergeNbtFields(incoming) }
            }
            else -> return null
        }
        return if (path.isEmpty()) replacement else copy.takeIf { it.setNbtField(path, replacement) }
    }

    private fun read(constants: Map<String, Tag<*>>, path: List<String>): Tag<*>? {
        val root = constants[path.first()] ?: return null
        return read(root, path.drop(1))
    }

    private fun read(root: Tag<*>, path: List<String>): Tag<*>? =
        path.fold(root as Tag<*>?) { parent, field -> (parent as? CompoundTag)?.get(field) }

    private fun parse(source: DataSource.Value): Tag<*>? =
        runCatching { NbtEncoding.parse(source.snbt) }.getOrNull()

    private fun literal(value: Tag<*>) = DataSource.Value(NbtEncoding.snbt(value))

    private fun MirLocation.currentFields(): List<String>? =
        frameSlot()?.takeIf { it.frame == 0 }?.tail?.fixedFieldChain()?.takeIf { it.isNotEmpty() }

    /** The only occurrences of a dead local are its writes, and callees cannot observe its slot. */
    fun removeDeadLocals(program: LinkedMirProgram, id: String, required: Set<String>) {
        val analysis = program.analysis
        val body = program.bodies.getValue(id)
        val writes = mutableMapOf<String, MutableSet<Int>>()
        var depth = 0
        for ((index, statement) in body.withIndex()) {
            val op = statement.op
            if (op is MirInstruction.Frame) depth += if (op.enter) 1 else -1
            if (depth != 0 || statement.tags.any { it != CommandTag.REFERENCE_DESCRIPTOR_ASSIGNMENT } ||
                op !is MirInstruction.DataModify ||
                op.mode !in setOf(DataModifyMode.SET, DataModifyMode.MERGE) ||
                op.source !is DataSource.Value && op.source !is DataSource.From) continue
            val field = op.target.currentFields()?.first() ?: continue
            if (field == "return" || field == "this" || field in required) continue
            writes.getOrPut(field) { mutableSetOf() }.add(index)
        }
        val dead = mutableSetOf<Int>()
        for ((field, indices) in writes) {
            if (analysis.exactFrameFieldCounts[field] != indices.size ||
                analysis.resourceEffects.any { it.wholeFrameEscapes.isNotEmpty() }) continue
            val remaining = body.filterIndexed { index, _ -> index !in indices }
            if (analysis.checkFrameIsolation(id, unusedMember = field, checkFrameDepth = false,
                    replacements = mapOf(id to remaining), allowContextModifiers = true,
                    allowCalleeUnknown = true)) dead += indices
        }
        if (dead.isNotEmpty()) program.replace(id, body.filterIndexed { index, _ -> index !in dead })
    }

    /** Compiler IR temporaries have distinct subkeys, even when their users share a frame. */
    fun removeDeadIrFields(program: LinkedMirProgram, writable: Set<String>) {
        val analysis = program.analysis
        val used = mutableSetOf<String>()
        fun observe(location: MirLocation): Boolean {
            val address = location.nbtAddress() ?: return true
            if (address.target != system || !address.path.overlaps(stack)) return true
            val path = location.frameSlot()?.tail ?: return false
            return when (path.firstField()) {
                ir -> (path.segments.getOrNull(1) as? NbtSegment.Field)?.let { used.add(it.name); true } ?: false
                null -> false
                else -> true
            }
        }
        val effects = analysis.instructionEffects.values.asSequence().flatten() + analysis.resourceEffects.asSequence()
        if (!effects.all { it.nbtReads.all(::observe) }) return

        for (id in writable) {
            val body = program.bodies.getValue(id)
            program.replace(id, body.filterNot { statement ->
                val write = statement.op as? MirInstruction.DataModify ?: return@filterNot false
                val path = write.target.currentFields() ?: return@filterNot false
                path.size == 2 && path[0] == ir && path[1] !in used && statement.tags.isEmpty() &&
                    write.mode == DataModifyMode.SET && (write.source is DataSource.Value || write.source is DataSource.From)
            })
        }
        fun irAccesses(effect: MirEffects) = (effect.nbtReads + effect.nbtWrites).mapNotNull { location ->
            location.frameSlot()?.takeIf { it.tail.firstField() == ir }
        }
        // A callee can access the same frame as its caller. Ancestor accesses and resource
        // references cannot be tied to one frame seed.
        if (analysis.resourceEffects.any { irAccesses(it).isNotEmpty() }) return
        val needed = mutableSetOf<String>()
        for ((id, body) in analysis.instructionEffects) for (effect in body) {
            val accesses = irAccesses(effect)
            if (accesses.any { it.frame != 0 }) return
            if (accesses.isNotEmpty()) needed += id
        }
        val pending = ArrayDeque(needed)
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (analysis.mayCallDynamically(id)) return
            analysis.directCallers(id).filterTo(pending, needed::add)
        }
        for (id in writable - needed) program.replace(id, program.bodies.getValue(id).map { statement ->
            val frame = statement.op as? MirInstruction.Frame ?: return@map statement
            if (!frame.enter || ir !in frame.initialCompound) return@map statement
            val initial = parse(DataSource.Value(frame.initialCompound)) as? CompoundTag ?: return@map statement
            if ((initial[ir] as? CompoundTag)?.value?.isEmpty() != true) return@map statement
            val fields = CompoundTag().apply { initial.value.filterKeys { it != ir }.forEach { (key, value) -> put(key, value) } }
            statement.copy(op = frame.copy(initialCompound = NbtEncoding.snbt(fields)))
        })
    }
}
