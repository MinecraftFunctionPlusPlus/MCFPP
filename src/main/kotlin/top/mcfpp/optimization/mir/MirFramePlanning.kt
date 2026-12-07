package top.mcfpp.optimization.mir

import top.mcfpp.backend.isSimpleNbtField
import com.alibaba.fastjson2.JSON
import top.mcfpp.CompileSettings
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.InternalFunction
import top.mcfpp.model.function.NoStackFunction
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.optimization.OptimizationConfig
import top.mcfpp.optimization.PassIds

/** A source declaration can require its runtime location even when no generated command reads it. */
internal fun Function.hasRequiredFrameStorage(): Boolean = requiredFramePaths().any()

private fun Function.requiredFramePaths(): Sequence<String> = scope.vars.values.asSequence().mapNotNull { value ->
    val binding = value.storageBinding ?: return@mapNotNull null
    val requiresStorage = value.symbol?.forceRuntime == true || binding.data.declarations[binding.place]?.forceRuntime == true
    if (!requiresStorage || binding.data.layoutAt(binding.place) !is top.mcfpp.analysis.StorageLayout.Nbt) return@mapNotNull null
    val prefix = "storage mcfpp:system stack_frame[0]."
    val address = binding.path.toCommandPart().analyze()
    address.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)
}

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

    fun link(
        program: LinkedMirProgram, writable: Set<String>, functions: List<Function>, config: OptimizationConfig,
        privateHelpers: Set<String> = emptySet(),
    ) {
        if (config.enabled(PassIds.COPIES)) for (function in functions) {
            val callback = function.nbtReadCallback ?: continue
            val entry = function.namespaceID.toString()
            if (entry in writable && program.analysis.exactlyCalls(entry, 1)) moveRead(program, writable, entry, callback)
        }

        val constructors = functions.filterIsInstance<top.mcfpp.model.function.DataTemplateConstructor>()
            .mapTo(hashSetOf()) { it.namespaceID.toString() }
        MirFrameElision.run(program, writable, config, constructors)

        if (!config.enabled(PassIds.FRAMES)) return
        if (config.enabled(PassIds.COPIES)) {
            val framed = runtimeFrameEntries(functions)
            for (id in writable) MirCopyPropagationStorage.forwardLocalReads(program, id, id in framed)
            MirSummonResults.forward(program, writable, privateHelpers)
        }
        if (CompileSettings.foldIRConstants && config.enabled(PassIds.CONSTANTS)) {
            val analysis = program.analysis
            for (id in writable) program.replace(id, MirRecordFolding.fold(program.bodies.getValue(id), analysis))
            if (config.enabled(PassIds.COPIES)) MirSummonResults.foldPayloads(program, writable, privateHelpers)
        }
        if (config.enabled(PassIds.DEAD)) {
            val fields = functions.asSequence().flatMap { it.requiredFramePaths() }
                .map { NbtPathParser.parse(it)?.firstField() }.toSet()
            if (null !in fields) {
                val requiredFields = fields.filterNotNull().toSet()
                for (id in writable) MirRecordFolding.removeDeadLocals(program, id, requiredFields)
                if ("\$ir" !in requiredFields) MirRecordFolding.removeDeadIrFields(program, writable)
            }
        }
        val inline = config.enabled(PassIds.INLINE, 2)
        if (inline) inlineTextReaders(program, writable, privateHelpers)
        removeEmptyCallFrames(program, writable)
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

    /** Ordinary runtime calls allocate a fresh argument frame before entering the body. */
    fun runtimeFrameEntries(functions: List<Function>): Set<String> = functions.asSequence()
        .filter { it !is NoStackFunction && it !is InternalFunction && it.optimizedStaticFrame == null && !it.optimizedScalar }
        .mapTo(hashSetOf()) { it.namespaceID.toString() }

    /** An empty argument frame is redundant when the callee and its dependencies never use the stack. */
    private fun removeEmptyCallFrames(program: LinkedMirProgram, writable: Set<String>) {
        val analysis = program.analysis
        val changesDepth = program.bodies.filterValues { body -> body.any { it.op is MirInstruction.Frame } }.keys
        val independent = analysis.frameIndependentCalls() - analysis.callersOf(changesDepth)
        for (id in writable) {
            val body = program.bodies.getValue(id)
            val rewritten = buildList {
                var index = 0
                while (index < body.size) {
                    val enter = body[index]
                    val dispatch = body.getOrNull(index + 1)
                    val call = dispatch?.op as? MirInstruction.Call
                    val leave = body.getOrNull(index + 2)
                    if (enter.op == MirInstruction.Frame(true) && leave?.op == exit &&
                        call != null && !call.returning && call.withClause == null &&
                        StorageId.normalize(call.target) in independent) {
                        add(dispatch.withMetadataFrom(enter, leave))
                        index += 3
                    } else add(body[index++])
                }
            }
            if (rewritten.size != body.size) program.replace(id, rewritten)
        }
    }

    private fun inlineTextReaders(program: LinkedMirProgram, writable: Set<String>, privateHelpers: Set<String>) {
        val analysis = program.analysis
        for (entry in privateHelpers) {
            if (!analysis.exactlyCalls(entry, 1)) continue
            val owner = analysis.directCallers(entry).singleOrNull()?.takeIf { it in writable && it != entry } ?: continue
            val wrapper = program.bodies[entry]?.filter { it.op.executable() } ?: continue
            if (wrapper.size != 4 || wrapper.first().op != MirInstruction.Frame(true) || wrapper.last().op != exit) continue
            val transfer = wrapper[1].op as? MirInstruction.DataModify ?: continue
            val slot = transfer.target.frameSlot()?.takeIf { it.frame == 0 && it.tail.fixedFieldChain()?.size == 1 } ?: continue
            val source = (transfer.source as? DataSource.From)?.location?.nbtAddress() ?: continue
            val storage = source.target as? MirLocation.NbtTarget.Storage ?: continue
            if (transfer.mode != DataModifyMode.SET || source.path.fixedFieldChain()?.size != 1 ||
                storage == system && source.path.firstField() == "stack_frame") continue
            val call = wrapper[2].op as? MirInstruction.Call ?: continue
            val target = StorageId.normalize(call.target)
            if (call.returning || call.withClause != null || target == owner || target !in privateHelpers ||
                !analysis.exactlyCalls(target, 1)) continue
            val action = program.bodies[target]?.singleOrNull { it.op.executable() } ?: continue
            val display = action.op as? MirInstruction.Tellraw ?: continue
            if (display.returning || display.kind != DisplayKind.TELLRAW) continue
            val text = MirJsonInspectors.parseObject(display.payload) ?: continue
            if (text["type"] != "nbt" || text["interpret"] == true ||
                text.keys.any { it !in setOf("type", "nbt", "storage", "plain", "interpret") } ||
                MirJsonInspectors.references(text).storage.singleOrNull() != slot.address()) continue
            text["storage"] = storage.storage
            text["nbt"] = source.path.renderOperand()
            val direct = display.copy(payload = JSON.toJSONString(text))
            val caller = program.bodies.getValue(owner)
            val rewritten = caller.map { statement ->
                val op = replaceReadCall(statement.op, entry, direct)
                if (op === statement.op) statement else statement.copy(op = op)
                    .withMetadataFrom(*(wrapper + action).toTypedArray())
            }
            program.replace(owner, rewritten)
        }
    }

    private fun replaceReadCall(op: MirInstruction, entry: String, display: MirInstruction.Tellraw): MirInstruction =
        when (op) {
            is MirInstruction.Call -> if (!op.returning && op.withClause == null && StorageId.normalize(op.target) == entry)
                display else op
            is MirInstruction.Execute -> {
                // Store clauses can observe the wrapper's command result.
                if (op.clauses.any { it is ExecuteClause.StoreNbt || it is ExecuteClause.StoreScore }) op
                else {
                    val body = replaceReadCall(op.body, entry, display)
                    if (body === op.body) op else op.copy(body = body)
                }
            }
            else -> op
        }

    private fun outerFrame(body: List<MirStatement>): Pair<Int, Int>? {
        val first = body.indexOfFirst { it.op.executable() }
        val last = body.indexOfLast { it.op.executable() }
        if (first < 0 || first >= last || body[first].op.pushed() == null || body[last].op != exit) return null
        return first to last
    }

    private fun MirInstruction.executable() = this !is MirInstruction.Comment && !(this is MirInstruction.Opaque && text.isBlank())

    private fun stripIfIsolated(program: LinkedMirProgram, id: String, replacement: List<MirStatement>) {
        val replacements = mapOf(id to replacement)
        val analysis = program.analysis
        if (analysis.checkFrameIsolation(id, replacements = replacements, allowContextModifiers = true, allowKnownMacroArguments = true) ||
            analysis.checkFrameIsolation(id, replacements = replacements, allowCalleeUnknown = true))
            program.replace(id, replacement)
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
                    add(statement.copy(op = MirInstruction.Execute(listOf(save, condition), MirInstruction.ConditionResult)))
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

    /** Seed a freshly allocated frame from adjacent literal writes. */
    fun seedLiterals(input: List<MirStatement>, seedStaticFrames: Boolean = true): List<MirStatement> = buildList {
        var index = 0
        while (index < input.size) {
            val seed = input[index++]
            val enter = seed.op == MirInstruction.Frame(true)
            if (enter && input.getOrNull(index)?.op == exit) {
                index++
                continue
            }
            val frame = if (enter) MirLocation.FrameSlot(0, NbtPath(segments = emptyList())).address()
                else seed.op.takeIf { seedStaticFrames }?.let(::staticFrame)
            if (frame == null) {
                add(seed)
                continue
            }

            val compound = CompoundTag()
            val literals = mutableListOf<String>()
            val consumed = mutableListOf<MirStatement>()
            val copies = mutableListOf<MirStatement>()
            val copied = hashSetOf<String>()
            var nested = false
            while (index < input.size) {
                val statement = input[index]
                val write = statement.op as? MirInstruction.DataModify ?: break
                if (write.mode != DataModifyMode.SET) break
                val fields = childFields(frame, write.target) ?: break
                val key = fields.first()
                if (key in copied) break
                when (val source = write.source) {
                    is DataSource.Value -> {
                        val value = runCatching { NbtEncoding.parse(source.snbt) }.getOrNull() ?: break
                        val parent = if (fields.size == 1) compound else when (val previous = compound.value[key]) {
                            null -> CompoundTag().also { compound.put(key, it) }
                            is CompoundTag -> previous
                            else -> break
                        }
                        if (fields.last() in parent.value) break
                        parent.put(fields.last(), value)
                        if (fields.size == 1) literals += "$key:${source.snbt}"
                        nested = nested || fields.size > 1 || !key.isSimpleNbtField()
                        consumed += statement
                    }
                    is DataSource.From -> {
                        if (fields.size != 1 || key in compound.value) break
                        val address = source.location.nbtAddress() ?: break
                        if (address.target !is MirLocation.NbtTarget.Storage) break
                        val otherFrame = source.location.frameSlot()
                        if (address.target == frame.target && !(enter && otherFrame?.frame == 1 && otherFrame.tail.firstField() != null)) break
                        copied += key
                        copies += statement
                    }
                    else -> break
                }
                index++
            }
            if (consumed.isEmpty()) add(seed) else {
                val payload = if (nested) NbtEncoding.snbt(compound) else literals.joinToString(",", "{", "}")
                val op = if (enter) MirInstruction.Frame(true, payload)
                    else MirInstruction.DataModify(frame, DataModifyMode.SET, source = DataSource.Value(payload))
                add(seed.copy(op = op).withMetadataFrom(*consumed.toTypedArray()))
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
        return childFields(parent, location)?.singleOrNull()?.takeIf(String::isSimpleNbtField)
    }

    private fun childFields(parent: MirLocation.Nbt, location: MirLocation): List<String>? {
        val child = location.nbtAddress() ?: return null
        if (child.target != parent.target || child.path.rootFilter != null ||
            child.path.segments.take(parent.path.segments.size) != parent.path.segments) return null
        val fields = child.path.segments.drop(parent.path.segments.size).map { (it as? NbtSegment.Field)?.name ?: return null }
        return fields.takeIf { it.size == 1 || it.size == 2 && it.first() == "\$ir" }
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

}
