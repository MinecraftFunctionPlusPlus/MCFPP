package top.mcfpp.optimization.mir

import top.mcfpp.model.function.Function
import top.mcfpp.optimization.FrameValues
import top.mcfpp.optimization.MinecraftInstruction
import top.mcfpp.optimization.OptimizationConfig
import top.mcfpp.optimization.PassIds
import top.mcfpp.optimization.hasRequiredFrameStorage

internal data class NbtReadCallback(
    val body: String,
    val parameter: String,
    val temporary: String,
    val source: MirLocation.Nbt,
)

internal object MirFramePlanning {
    private val exit = MirInstruction.Frame(false)
    private val system = MirLocation.NbtTarget.Storage(SYSTEM_STORAGE)
    private val staticFrames = MirLocation.NbtTarget.Storage("mcfpp:frames")

    private fun MirInstruction.pushed() = (this as? MirInstruction.Frame)?.takeIf { it.enter }
    private fun MirInstruction.DataModify.literal() = (source as? DataSource.Value)?.takeIf { mode == DataModifyMode.SET }

    private fun localWrite(op: MirInstruction): Pair<MirLocation.FrameSlot, String>? {
        val write = op as? MirInstruction.DataModify ?: return null
        val slot = write.target.frameSlot() ?: return null
        if (slot.frame != 0 || slot.tail.fixedFieldChain()?.singleOrNull()?.isSimpleNbtField() != true) return null
        return slot to (write.literal()?.snbt ?: return null)
    }

    fun run(input: List<MirStatement>, removeLocalWrites: Boolean = false, inlineStoredText: Boolean = false): List<MirStatement> {
        val program = LinkedMirProgram.fromBodies(mapOf("mcfpp:entry" to input))
        planEntry(program, "mcfpp:entry", removeLocalWrites, inlineStoredText)
        return program.bodies.getValue("mcfpp:entry")
    }

    fun planEntry(program: LinkedMirProgram, id: String, removeLocalWrites: Boolean, inlineStoredText: Boolean) {
        val body = program.bodies.getValue(id)
        val (first, last) = outerFrame(body) ?: return
        if (body[first].op != MirInstruction.Frame(true)) return
        val locals = mutableMapOf<NbtPath, String>()
        val work = buildList {
            for (statement in body.subList(first + 1, last)) {
                val op = statement.op
                if (op is MirInstruction.Frame) return
                val write = if (removeLocalWrites) localWrite(op) else null
                if (write != null) locals[write.first.address().path] = write.second
                else {
                    val replacement = if (inlineStoredText) inlineText(op, locals) else op
                    add(if (replacement === op) statement else statement.copy(op = replacement))
                }
            }
        }
        // This early pass has only generated bodies. Leave call-dependent decisions to linking.
        if (work.any { program.analysis.effects(it.op).calledTargets.isNotEmpty() }) return
        val replacement = body.take(first) + work + body.drop(last + 1)
        if (program.analysis.checkFrameIsolation(id, replacements = mapOf(id to replacement), allowContextModifiers = true))
            program.replace(id, replacement)
    }

    fun elideScheduler(program: LinkedMirProgram, scheduler: String) {
        val body = program.bodies[scheduler] ?: return
        if (body.firstOrNull()?.op == MirInstruction.Frame(true) && body.lastOrNull()?.op == exit)
            stripIfIsolated(program, scheduler, body.drop(1).dropLast(1))
    }

    fun link(program: LinkedMirProgram, writable: Set<String>, functions: List<Function>, config: OptimizationConfig) {
        if (config.enabled(PassIds.COPIES)) for (function in functions) {
            val callback = function.nbtReadCallback ?: continue
            val entry = function.namespaceID.toString()
            if (entry in writable && program.analysis.exactlyCalls(entry, 1)) moveRead(program, writable, entry, callback)
        }

        val legacy = program.legacyBodies().mapValuesTo(linkedMapOf()) { (_, body) ->
            body.filterNot { it is MinecraftInstruction.Opaque && it.text.isBlank() }
        }
        val original = legacy.toMap()
        FrameValues.run(legacy, writable, config) { id, member ->
            // FrameValues may be testing a speculative rewrite of the active body.
            program.analysis.checkFrameIsolation(id, unusedMember = member) { call ->
                legacy[call]?.takeUnless { it === original[call] }?.let(program.legacy::raiseAll)
            }
        }
        program.updateLegacy(legacy.filter { (id, body) -> id in writable && body != original[id] })

        if (!config.enabled(PassIds.FRAMES)) return
        val required = functions.filter { it.hasRequiredFrameStorage() }.mapTo(hashSetOf()) { it.namespaceID.toString() }
        for (id in writable - required) {
            val body = program.bodies.getValue(id)
            val (first, last) = outerFrame(body) ?: continue
            var depth = 0
            val work = forwardCallerLiterals(body.subList(first + 1, last)).filter { statement ->
                val op = statement.op
                val local = depth == 0 && localWrite(op) != null
                if (op is MirInstruction.Frame) depth += if (op.enter) 1 else -1
                !local
            }
            stripIfIsolated(program, id, body.take(first) + work + body.drop(last + 1))
        }
    }

    private fun outerFrame(body: List<MirStatement>): Pair<Int, Int>? {
        val first = body.indexOfFirst { it.op.executable() }
        val last = body.indexOfLast { it.op.executable() }
        if (first < 0 || first >= last || body[first].op.pushed() == null || body[last].op != exit) return null
        return first to last
    }

    private fun MirInstruction.executable() = this !is MirInstruction.Comment && !(this is MirInstruction.Opaque && text.isBlank())

    private fun stripIfIsolated(program: LinkedMirProgram, id: String, replacement: List<MirStatement>) {
        if (program.analysis.checkFrameIsolation(id, replacements = mapOf(id to replacement))) program.replace(id, replacement)
    }

    private fun moveRead(program: LinkedMirProgram, writable: Set<String>, entry: String, callback: NbtReadCallback) {
        val transferBody = program.bodies.getValue(entry)
        val transfers = transferBody.filter { it.op.executable() }
        if (transfers.firstOrNull()?.op?.pushed() == null || transfers.lastOrNull()?.op != exit ||
            transfers.getOrNull(transfers.lastIndex - 1)?.op != MirInstruction.Call(callback.body)) return
        val temporary = frameMember(0, callback.temporary)
        val transfer = MirInstruction.DataModify(frameMember(0, callback.parameter), DataModifyMode.SET,
            source = DataSource.From(temporary.copy(frame = 1)))
        val arguments = transfers.drop(1).dropLast(2)
        if (arguments.count { it.op == transfer } != 1 || arguments.any {
                val data = it.op as? MirInstruction.DataModify
                data?.mode != DataModifyMode.SET || data.target.frameSlot()?.frame != 0 ||
                    data.source !is DataSource.Value && data.source !is DataSource.From
            }) return

        val call = MirInstruction.Call(entry)
        val owner = program.analysis.directCallers(entry).singleOrNull()?.takeIf { it in writable } ?: return
        val commands = program.bodies.getValue(owner)
        val executable = commands.withIndex().filter { it.value.op.executable() }
        if (executable.firstOrNull()?.value?.op?.pushed() == null) return
        val at = executable.indexOfFirst { (it.value.op as? MirInstruction.Execute)?.body == call }
        if (at < 4) return
        val branch = executable[at].value.op as MirInstruction.Execute
        val test = branch.clauses.singleOrNull() as? ExecuteClause.IfScoreMatches ?: return
        if (test.negated || test.range != "1" || test.score.isSelectorOrWildcard) return
        val remove = MirInstruction.DataRemove(temporary)
        val read = MirInstruction.DataModify(temporary, DataModifyMode.SET, source = DataSource.From(callback.source))
        val sequence = executable.subList(at - 4, at)
        val save = ExecuteClause.StoreScore(StoreKind.SUCCESS, test.score)
        if (sequence.map { it.value.op } != listOf(remove, MirInstruction.ScoreSet(test.score, 0),
                MirInstruction.Execute(listOf(save), read), MirInstruction.Execute(listOf(test.copy(range = "0")), remove))) return

        val analysis = program.analysis
        val scoreUsed = analysis.exactScoreHolderCounts[test.score.player] != 4 || analysis.hasBroadScoreAccess(test.score.objective)
        val condition = ExecuteClause.IfData(false, callback.source.target, callback.source.path)
        val removed = sequence.mapTo(hashSetOf()) { it.index }
        val rewritten = buildList {
            for ((index, statement) in commands.withIndex()) {
                if (index in removed) continue
                if (index != executable[at].index) add(statement)
                else if (scoreUsed) {
                    add(MirStatement(MirInstruction.Execute(listOf(save, condition), MirInstruction.ConditionResult)))
                    add(statement)
                } else add(statement.copy(op = branch.copy(clauses = listOf(condition))))
            }
        }
        val newTransfer = transferBody.map {
            if (it.op == transfer) it.copy(op = transfer.copy(source = DataSource.From(callback.source))) else it
        }
        val replacements = mapOf(owner to rewritten, entry to newTransfer)
        if (analysis.checkFrameIsolation(owner, unusedMember = callback.temporary, checkFrameDepth = false, replacements = replacements))
            program.replaceAll(replacements)
    }

    /** Seed a freshly allocated frame from adjacent writes to distinct fields. */
    fun seedLiterals(input: List<MirStatement>): List<MirStatement> = buildList {
        var index = 0
        while (index < input.size) {
            val seed = input[index++]
            val enter = seed.op == MirInstruction.Frame(true)
            val frame = if (enter) MirLocation.FrameSlot(0, NbtPath(segments = emptyList())).address() else staticFrame(seed.op)
            if (frame == null) {
                add(seed)
                continue
            }

            val literals = mutableListOf<String>()
            val copies = mutableListOf<MirStatement>()
            val seen = hashSetOf<String>()
            while (index < input.size) {
                val statement = input[index]
                val write = statement.op as? MirInstruction.DataModify ?: break
                if (write.mode != DataModifyMode.SET) break
                val key = childField(frame, write.target) ?: break
                if (!seen.add(key)) break
                when (val source = write.source) {
                    is DataSource.Value -> literals += "$key:${source.snbt}"
                    is DataSource.From -> {
                        val address = source.location.nbtAddress() ?: break
                        if (address.target !is MirLocation.NbtTarget.Storage) break
                        val otherFrame = source.location.frameSlot()
                        if (address.target == frame.target && !(enter && otherFrame?.frame == 1 && otherFrame.tail.firstField() != null)) break
                        copies += statement
                    }
                    else -> break
                }
                index++
            }
            if (literals.isEmpty()) add(seed) else {
                val payload = literals.joinToString(",", "{", "}")
                val op = if (enter) MirInstruction.Frame(true, payload)
                    else MirInstruction.DataModify(frame, DataModifyMode.SET, source = DataSource.Value(payload))
                add(seed.copy(op = op))
            }
            addAll(copies)
        }
    }

    private fun staticFrame(op: MirInstruction): MirLocation.Nbt? {
        val seed = op as? MirInstruction.DataModify ?: return null
        val target = seed.target as? MirLocation.Nbt ?: return null
        return target.takeIf { it.target == staticFrames && it.path.fixedFieldChain()?.size == 1 && seed.literal()?.snbt == "{}" }
    }

    private fun childField(parent: MirLocation.Nbt, location: MirLocation): String? {
        val child = location.nbtAddress() ?: return null
        if (child.target != parent.target || child.path.segments.size != parent.path.segments.size + 1 ||
            child.path.segments.dropLast(1) != parent.path.segments || child.path.rootFilter != null) return null
        return (child.path.segments.last() as? NbtSegment.Field)?.name?.takeIf(String::isSimpleNbtField)
    }

    private fun forwardCallerLiterals(body: List<MirStatement>): List<MirStatement> = buildList {
        var index = 0
        var depth = 0
        while (index < body.size) {
            val statement = body[index]
            val op = statement.op
            if (op is MirInstruction.Frame) depth += if (op.enter) 1 else -1
            val write = if (depth == 0) localWrite(op) else null
            val reset = body.getOrNull(index + 1)?.op?.let(::staticFrame)
            val copy = body.getOrNull(index + 2)?.op as? MirInstruction.DataModify
            if (write != null && reset != null && copy?.mode == DataModifyMode.SET && copy.source == DataSource.From(write.first)) {
                val field = childField(reset, copy.target)
                if (field != null) {
                    add(statement.copy(op = MirInstruction.DataModify(reset, DataModifyMode.SET,
                        source = DataSource.Value("{$field:${write.second}}"))))
                    index += 3
                    continue
                }
            }
            add(statement)
            index++
        }
    }

    private fun inlineText(op: MirInstruction, locals: Map<NbtPath, String>): MirInstruction = when (op) {
        is MirInstruction.Execute -> {
            val body = inlineText(op.body, locals)
            if (body === op.body) op else op.copy(body = body)
        }
        is MirInstruction.Tellraw -> {
            val wrapper = MirJsonInspectors.parseObject(op.payload)
            if (wrapper?.keys != setOf("type", "nbt", "storage", "interpret") ||
                wrapper["type"] != "nbt" || wrapper["interpret"] != true) op else {
                val source = MirJsonInspectors.references(wrapper).storage.singleOrNull()
                val value = source?.takeIf { it.target == system }?.let { locals[it.path] }
                if (value == null || !MirJsonInspectors.isLiteralText(value)) op else op.copy(payload = value)
            }
        }
        else -> op
    }

    /** FrameValues and StoragePresence still read legacy instructions. */
    fun pushedLiteral(instruction: MinecraftInstruction): String? {
        if (instruction == MinecraftInstruction.Frame(true)) return "{}"
        val data = instruction as? MinecraftInstruction.Data ?: return null
        if (data.operation != "modify" || data.target != legacyStack ||
            data.suffix.size != 3 || data.suffix.take(2) != listOf("prepend", "value")) return null
        val value = data.suffix[2]
        return value.takeIf { "$(" !in it && MirJsonInspectors.parseObject(it) != null }
    }

    private val legacyStack = top.mcfpp.optimization.MinecraftLocation.Nbt("storage", SYSTEM_STORAGE, "stack_frame")
}
