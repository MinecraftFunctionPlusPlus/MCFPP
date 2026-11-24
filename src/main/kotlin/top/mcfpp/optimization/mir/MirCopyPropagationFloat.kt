package top.mcfpp.optimization.mir

import com.alibaba.fastjson2.JSONObject
import top.mcfpp.command.FloatProviders

/** Forward float parameters, provider references, and proven float return values. */
internal object MirCopyPropagationFloat {
    private val staticFrames = MirLocation.NbtTarget.Storage("mcfpp:frames")
    private val floatCompute = "float"

    fun forwardStaticFloatArguments(
        program: LinkedMirProgram,
        callbacks: Set<String>,
        floatParameters: Map<String, Set<String>>,
    ) {
        if (callbacks.isEmpty() || floatParameters.isEmpty()) return
        for (id in callbacks) {
            val original = program.bodies[id] ?: continue
            val parent = program.analysis.directCallers(id).singleOrNull() ?: continue
            if (!program.analysis.exactlyCalls(id, 1)) continue
            val body = original.toMutableList()
            var index = 3
            while (index < body.size) {
                val call = body[index].op as? MirInstruction.Call
                if (call == null) { index++; continue }
                val fields = floatParameters[call.target] ?: run { index++; continue }
                if (call.returning || call.withClause != null) { index++; continue }
                val reset = body.getOrNull(index - 2)?.op as? MirInstruction.DataModify
                val frame = reset?.target?.nbtAddress()
                if (reset == null || frame?.target != staticFrames || reset.mode != DataModifyMode.SET ||
                    reset.source != DataSource.Value("{}") || frame.path.fixedFieldChain() == null || frame.path.segments.size != 1) {
                    index++
                    continue
                }
                val parameter = body.getOrNull(index - 1)?.op as? MirInstruction.DataModify
                val target = parameter?.target?.nbtAddress()
                val field = target?.path?.segments?.drop(frame.path.segments.size)
                    ?.let { NbtPath(segments = it).fixedFieldChain()?.singleOrNull() }
                val producer = body.getOrNull(index - 3)?.op as? MirInstruction.DataModify
                val producerSlot = producer?.target?.frameSlot()
                val provider = (producer?.source as? DataSource.Compute)?.takeIf { it.valueType == floatCompute }
                    ?: run { index++; continue }
                val copied = parameter?.source as? DataSource.From
                if (field == null || field !in fields || parameter == null || target == null || target.target != frame.target ||
                    target.path.segments.dropLast(1) != frame.path.segments || parameter.mode != DataModifyMode.SET ||
                    copied?.location?.frameSlot() != producerSlot || producerSlot?.frame != 0 ||
                    producerSlot.tail.fixedFieldChain()?.singleOrNull() == null ||
                    !MirJsonInspectors.isContextFreeProvider(MirJsonInspectors.parse(provider.expr)) ||
                    MirJsonInspectors.extractProviderStorageRefs(provider.expr).any { it.target == staticFrames }) {
                    index++
                    continue
                }
                val rewritten = body.toMutableList().apply {
                    removeAt(index - 3)
                    this[index - 2] = merge(body[index - 1].copy(op = parameter.copy(source = provider)), body[index - 3])
                }
                if (program.analysis.checkFrameIsolation(parent, framedTarget = id,
                        unusedMember = producerSlot.tail.firstField(), replacements = mapOf(id to rewritten))) {
                    program.replace(id, rewritten)
                    body.clear()
                    body.addAll(rewritten)
                    continue
                }
                index++
            }
        }
    }

    fun forwardStaticFloatReturns(
        functions: Map<String, List<MirStatement>>,
        macros: Collection<String>,
        frames: Map<String, MirLocation.Nbt>,
    ): Map<String, List<MirStatement>> {
        if (frames.isEmpty()) return functions
        val proven = frames.filter { (entry, frame) -> writesStaticFloat(entry, frame, functions) }
        if (proven.isEmpty()) return functions
        val analysis = analysis(functions, macros)
        return functions.mapValues { (_, body) -> buildList {
            for (statement in body) {
                val call = getOrNull(lastIndex - 1)?.op as? MirInstruction.Call
                val frame = call?.takeIf { !it.returning && it.withClause == null }?.let { proven[it.target] }
                val snapshotStatement = lastOrNull()
                val snapshot = snapshotStatement?.op as? MirInstruction.DataModify
                val slot = snapshot?.target?.frameSlot()
                val use = statement.op as? MirInstruction.DataModify
                val from = snapshot?.source as? DataSource.From
                val slotName = slot?.tail?.firstField()
                val resultSlot = frame?.let { MirLocation.Nbt(it.target, it.path.appendField("return")) }
                if (frame != null && slot?.frame == 0 && slotName != null && analysis.exactFrameFieldCounts[slotName] == 2 &&
                    snapshot.mode == DataModifyMode.SET && from?.location?.nbtAddress() == resultSlot &&
                    use?.mode == DataModifyMode.SET && (use.source as? DataSource.Compute)?.valueType == floatCompute) {
                    val input = providerStorage(SYSTEM_STORAGE, slot.address().path.renderOperand())
                    val expression = MirJsonInspectors.parse((use.source as DataSource.Compute).expr)
                    if (contains(expression, input) && hasStaticFrameSetup(this, frame)) {
                        val result = providerStorage((frame.target as MirLocation.NbtTarget.Storage).storage,
                            "${frame.path.renderOperand()}.return")
                        val updated = replace(expression, input, result) ?: run { add(statement); continue }
                        removeAt(lastIndex)
                        add(merge(statement.copy(op = use.copy(source = DataSource.Compute(floatCompute,
                            MirJsonInspectors.renderProvider(updated)))), snapshotStatement!!))
                        continue
                    }
                }
                add(statement)
            }
        } }
    }

    private fun hasStaticFrameSetup(caller: List<MirStatement>, frame: MirLocation.Nbt): Boolean {
        for (index in caller.lastIndex - 2 downTo 0) {
            val op = caller[index].op
            if (op is MirInstruction.Frame || op is MirInstruction.Comment) continue
            val write = op as? MirInstruction.DataModify ?: return false
            if (write.target.nbtAddress() == frame && write.mode == DataModifyMode.SET && write.source == DataSource.Value("{}")) return true
            if (!setsStaticFrameMember(write, frame)) return false
        }
        return false
    }

    private fun setsStaticFrameMember(write: MirInstruction.DataModify, frame: MirLocation.Nbt): Boolean {
        val target = write.target.nbtAddress() ?: return false
        val base = frame.path.segments
        return write.mode == DataModifyMode.SET && target.target == frame.target &&
            target.path.rootFilter == frame.path.rootFilter && target.path.segments.size > base.size &&
            target.path.segments.take(base.size) == base && fixedPath(NbtPath(segments = target.path.segments.drop(base.size)))
    }

    private fun writesStaticFloat(entry: String, frame: MirLocation.Nbt, functions: Map<String, List<MirStatement>>): Boolean {
        val resultSlot = MirLocation.Nbt(frame.target, frame.path.appendField("return"))
        val visited = mutableMapOf<String, Boolean>()
        fun writes(id: String): Boolean {
            visited[id]?.let { return it }
            visited[id] = false
            val body = functions[id]?.filterNot { it.op is MirInstruction.Comment } ?: return false
            val exit = body.lastOrNull()?.op ?: return false
            if (!body.dropLast(1).all { statement ->
                    when (val op = statement.op) {
                        is MirInstruction.DataModify -> setsStaticFrameMember(op, frame)
                        is MirInstruction.Execute -> staticFloatBranch(op.clauses) && terminalCall(op.body)?.let { call ->
                            call.returning && call.withClause == null && writes(call.target)
                        } == true
                        else -> false
                    }
                }) return false
            val preceding = body.getOrNull(body.lastIndex - 1)?.op as? MirInstruction.DataModify
            val published = when (exit) {
                is MirInstruction.Return -> preceding?.target?.nbtAddress() == resultSlot &&
                    ((preceding.source as? DataSource.Compute)?.valueType == floatCompute ||
                        (preceding.source as? DataSource.Value)?.snbt?.let(::finiteFloatLiteral) == true)
                is MirInstruction.ReturnRun -> terminalCall(exit.body)?.let { call ->
                    call.returning && call.withClause == null && writes(call.target)
                } == true
                is MirInstruction.Call -> exit.returning && exit.withClause == null && writes(exit.target)
                else -> false
            }
            visited[id] = published
            return published
        }
        return writes(StorageId.normalize(entry)) || writes(entry)
    }

    private fun staticFloatBranch(clauses: List<ExecuteClause>): Boolean = when (clauses.firstOrNull()) {
        is ExecuteClause.IfPredicate, is ExecuteClause.IfScoreMatches, is ExecuteClause.IfScoreCompare,
        is ExecuteClause.IfData, is ExecuteClause.IfEntity -> true
        else -> false
    }

    private fun terminalCall(op: MirInstruction): MirInstruction.Call? = when (op) {
        is MirInstruction.Call -> op
        is MirInstruction.ReturnRun -> op.body as? MirInstruction.Call
        else -> null
    }

    private fun finiteFloatLiteral(value: String): Boolean = value.endsWith('f', ignoreCase = true) &&
        value.dropLast(1).toFloatOrNull()?.isFinite() == true

    fun sinkEntityComputations(
        functions: Map<String, List<MirStatement>>,
        macros: Collection<String>,
    ): Map<String, List<MirStatement>> {
        val analysis = analysis(functions, macros)
        val helpers = linkedMapOf<String, List<MirStatement>>()
        val callers = functions.mapValues { (_, body) -> buildList<MirStatement> {
            for (statement in body) {
                val producerStatement = lastOrNull()
                val producer = producerStatement?.op as? MirInstruction.DataModify
                val slot = producer?.target?.frameSlot()
                val execution = statement.op as? MirInstruction.Execute
                val call = execution?.body as? MirInstruction.Call
                val executor = (execution?.clauses?.singleOrNull() as? ExecuteClause.As)?.target
                val name = slot?.tail?.firstField()
                val provider = (producer?.source as? DataSource.Compute)?.takeIf { it.valueType == floatCompute }
                if (slot?.frame == 0 && name != null && analysis.exactFrameFieldCounts[name] == 2 && provider != null &&
                    executor != null && (executor == "@s" || isUuid(executor)) && call != null && !call.returning &&
                    call.withClause == null && analysis.exactlyCalls(StorageId.normalize(call.target), 1)) {
                    val helperBody = functions[call.target] ?: functions[StorageId.normalize(call.target)]
                    val code = helperBody?.filterNot { it.op is MirInstruction.Comment }
                    val tail = code?.lastOrNull()?.op as? MirInstruction.DataModify
                    val target = tail?.target?.nbtAddress()
                    val guard = code?.firstOrNull()?.op as? MirInstruction.Execute
                    val guardData = guard?.clauses?.singleOrNull() as? ExecuteClause.IfData
                    val mergeTokens = (guard?.body as? MirInstruction.Opaque)?.text?.let(MirCodec::tokenize)
                    val initializes = guardData?.negated == true && guardData.target == MirLocation.NbtTarget.Entity("@s") &&
                        target?.target == MirLocation.NbtTarget.Entity("@s") && guardData.path.isPrefixOf(target.path) &&
                        mergeTokens?.take(4) == listOf("data", "merge", "entity", "@s") && mergeTokens.size >= 5
                    val copiedFrom = (tail?.source as? DataSource.From)?.location?.frameSlot()
                    if (tail != null && target?.target == MirLocation.NbtTarget.Entity("@s") && tail.mode == DataModifyMode.SET &&
                        copiedFrom == slot && (code?.size == 1 || code?.size == 2 && initializes) &&
                        MirJsonInspectors.isContextFreeProvider(MirJsonInspectors.parse(provider.expr))) {
                        removeAt(lastIndex)
                        helpers[call.target] = helperBody!!.map { item ->
                            if (item === code!!.last()) merge(item.copy(op = tail.copy(source = provider)), producerStatement!!) else item
                        }
                        add(statement)
                        continue
                    }
                }
                add(statement)
            }
        } }
        return callers + helpers
    }

    private fun analysis(functions: Map<String, List<MirStatement>>, macros: Collection<String>) =
        MirAnalysis(functions, macros.mapIndexed { index, text -> "mcfpp:dynamic/$index" to text }.toMap())

    private fun providerStorage(storage: String, path: String): Any? = MirJsonInspectors.parse(
        FloatProviders.storageProvider(StorageId.normalize(storage), path))

    private fun contains(node: Any?, target: Any?): Boolean = when (node) {
        null -> false
        target -> true
        is Map<*, *> -> node.values.any { contains(it, target) }
        is List<*> -> node.any { contains(it, target) }
        else -> false
    }

    private fun replace(node: Any?, from: Any?, to: Any?): Any? {
        if (node == from) return to
        return when (node) {
            is JSONObject -> JSONObject().apply { node.forEach { (key, value) -> put(key, replace(value, from, to)) } }
            is Map<*, *> -> node.entries.associate { it.key to replace(it.value, from, to) }
            is List<*> -> node.map { replace(it, from, to) }
            else -> node
        }
    }

    private fun fixedPath(path: NbtPath) = path.rootFilter == null && path.segments.all {
        it is NbtSegment.Field || it is NbtSegment.Index
    }

    private fun isUuid(value: String) = value.length == 36 && value.indices.all { index ->
        if (index in setOf(8, 13, 18, 23)) value[index] == '-' else value[index].digitToIntOrNull(16) != null
    }

    private fun merge(replacement: MirStatement, removed: MirStatement) = MirStatement(
        replacement.op, replacement.tags + removed.tags, replacement.comment ?: removed.comment)

    private fun NbtPath.appendField(name: String) = copy(segments = segments + NbtSegment.Field(name))
}
