package top.mcfpp.optimization.mir

import top.mcfpp.backend.NbtEncoding
import top.mcfpp.backend.appendNbtStrings
import top.mcfpp.nbt.tags.CompoundTag

/** Capture a summon helper's result in the caller's destination in the same frame. */
internal object MirSummonResults {
    private val executorUuid = MirLocation.Nbt(MirLocation.NbtTarget.Entity("@s"),
        NbtPath(segments = listOf(NbtSegment.Field("UUID"))))

    /** Linked constructor folding can make a runtime summon payload constant. */
    fun foldPayloads(program: LinkedMirProgram, writable: Set<String>, privateHelpers: Set<String>) {
        val analysis = program.analysis
        for (id in writable) {
            val output = mutableListOf<MirStatement>()
            for (statement in program.bodies.getValue(id)) {
                val helper = summonTarget(statement.op)?.takeIf {
                    it != id && it in writable && it in privateHelpers && analysis.exactlyCalls(it, 1)
                }
                val at = output.previousExecutable()
                val write = output.getOrNull(at)?.op as? MirInstruction.DataModify
                val slot = write?.target?.frameSlot()
                val field = slot?.rootField()?.takeIf(String::isTemporaryHolder)
                val value = (write?.source as? DataSource.Value)?.snbt
                if (helper == null || slot == null || field == null || write.mode != DataModifyMode.SET ||
                    value == null || analysis.exactFrameFieldCounts[field] != 2 ||
                    !foldPayload(program, helper, slot, value)) {
                    output += statement
                    continue
                }
                output += statement.withMetadataFrom(output.removeAt(at))
            }
            program.replace(id, output)
        }
    }

    private fun foldPayload(program: LinkedMirProgram, helper: String, slot: MirLocation.FrameSlot, value: String): Boolean {
        val body = program.bodies.getValue(helper)
        val merge = MirCodec.parse("data modify entity @s {} merge from ${slot.render()}").op
        val work = body.withIndex().filterNot { it.value.op is MirInstruction.Comment }
        if (work.firstOrNull()?.value?.op != merge) return false
        val literal = runCatching { NbtEncoding.parse(value) as? CompoundTag }.getOrNull() ?: return false
        val prefix = "tag @s add "
        val tags = work.drop(1).map { entry ->
            entry.index to (entry.value.op as? MirInstruction.Opaque)?.text.orEmpty()
        }.takeWhile { (_, command) -> command.startsWith(prefix + "mcfpp.entity.") }
        val removed = if (literal.appendNbtStrings("Tags", tags.map { it.second.removePrefix(prefix) }))
            tags.map { it.first }.toSet() else emptySet()
        val direct = MirInstruction.Opaque("data merge entity @s ${NbtEncoding.snbt(literal)}")
        program.replace(helper, body.mapIndexedNotNull { index, item ->
            when {
                index in removed -> null
                index == work.first().index -> item.copy(op = direct)
                else -> item
            }
        })
        return true
    }

    fun forward(program: LinkedMirProgram, writable: Set<String>, privateHelpers: Set<String>) {
        val analysis = program.analysis
        for (id in writable) {
            val body = program.bodies.getValue(id)
            val output = mutableListOf<MirStatement>()
            for (statement in body) {
                val copy = statement.op as? MirInstruction.DataModify
                val source = (copy?.source as? DataSource.From)?.location?.frameSlot()
                val temporary = source?.rootField()?.takeIf(String::isTemporaryHolder)
                val destination = copy?.target?.frameSlot()?.takeIf { it.rootField() != null }
                val at = output.previousExecutable()
                val helper = summonTarget(output.getOrNull(at)?.op)
                if (copy?.mode != DataModifyMode.SET || temporary == null || destination == null ||
                    destination == source || helper == null || helper == id ||
                    helper !in writable || helper !in privateHelpers || !analysis.exactlyCalls(helper, 1)) {
                    output += statement
                    continue
                }
                val before = output.previousExecutable(at)
                val init = output.getOrNull(before)?.op as? MirInstruction.DataModify
                val initialized = init?.target?.frameSlot() == source && init.mode == DataModifyMode.SET &&
                    (init.source as? DataSource.Value)?.snbt == "[I;]"
                if (analysis.exactFrameFieldCounts[temporary] != if (initialized) 3 else 2) {
                    output += statement
                    continue
                }
                val helperBody = program.bodies.getValue(helper)
                val store = helperBody.indexOfFirst { item ->
                    val write = item.op as? MirInstruction.DataModify
                    write?.mode == DataModifyMode.SET && write.target.frameSlot() == source &&
                        guaranteedSource(write.source)
                }
                if (store < 0 || helperBody.any { !safeInHelper(it.op, destination, analysis) }) {
                    output += statement
                    continue
                }
                val rewritten = helperBody.toMutableList()
                val producer = rewritten[store]
                rewritten[store] = producer.copy(op = (producer.op as MirInstruction.DataModify).copy(target = destination))
                program.replace(helper, rewritten)
                val dispatch = output[at].withMetadataFrom(statement)
                output[at] = if (initialized) dispatch.withMetadataFrom(output[before]) else dispatch
                if (initialized) output.removeAt(before)
            }
            program.replace(id, output)
        }
    }

    private fun summonTarget(op: MirInstruction?): String? {
        val execute = op as? MirInstruction.Execute ?: return null
        val summon = execute.clauses.singleOrNull() as? ExecuteClause.OpaqueClause ?: return null
        if (summon.tokens.size != 2 || summon.tokens.first() != "summon" || "$(" in summon.tokens.last()) return null
        val call = execute.body as? MirInstruction.Call ?: return null
        if (call.returning || call.withClause != null || call.target.startsWith('#')) return null
        return StorageId.normalize(call.target)
    }

    private fun guaranteedSource(source: DataSource): Boolean = when (source) {
        is DataSource.From -> source.location.nbtAddress() == executorUuid
        is DataSource.Value -> runCatching { top.mcfpp.backend.NbtEncoding.parse(source.snbt) }.isSuccess
        else -> false
    }

    private fun safeInHelper(op: MirInstruction, destination: MirLocation.FrameSlot, analysis: MirAnalysis): Boolean {
        when (op) {
            is MirInstruction.Frame, is MirInstruction.Return, is MirInstruction.ReturnRun, is MirInstruction.Call -> return false
            is MirInstruction.Execute -> if (!safeInHelper(op.body, destination, analysis)) return false
            is MirInstruction.Tellraw -> if (op.returning) return false
            else -> Unit
        }
        val effect = analysis.effects(op)
        val address = destination.address()
        return !effect.unknown && effect.calledTargets.isEmpty() && effect.dynamicCallPrefixes.isEmpty() &&
            (effect.nbtReads + effect.nbtWrites).none { location ->
                val access = location.nbtAddress()
                access?.target == address.target && (access.path.rootFilter != null ||
                    access.path.firstField() == "stack_frame" && location.frameSlot() == null ||
                    access.path.overlaps(address.path))
            }
    }

    private fun MirLocation.FrameSlot.rootField(): String? =
        tail.fixedFieldChain()?.singleOrNull()?.takeIf { frame == 0 }
}
