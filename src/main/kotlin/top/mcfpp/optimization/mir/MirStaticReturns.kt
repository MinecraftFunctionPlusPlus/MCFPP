package top.mcfpp.optimization.mir

import top.mcfpp.backend.NbtEncoding

/** Substitute the inputs of a straight-line function whose only operation stores its result. */
internal object MirStaticReturns {
    private val storage = MirLocation.NbtTarget.Storage("mcfpp:frames")
    private data class Return(val frame: NbtPath, val value: DataSource) {
        val result = MirLocation.Nbt(storage, frame.copy(segments = frame.segments + NbtSegment.Field("return")))
    }
    private data class Site(val owner: String, val index: Int)
    private data class Rewrite(
        val frame: String, val reset: Site, val copy: Site, val observed: Set<Site>, val remove: List<Int>, val value: MirStatement,
    )
    private data class Arguments(val reset: Int, val writes: List<Int>, val values: Map<MirLocation.Nbt, DataSource>)

    fun run(program: LinkedMirProgram, writable: Set<String>, staticFrames: Map<String, String>) {
        val summaries = staticFrames.mapNotNull { (id, name) ->
            val code = program.bodies[id].orEmpty().filter(MirStatement::isExecutable)
            if (code.size != 2 || code.last().op !is MirInstruction.Return) return@mapNotNull null
            val write = code.first().op as? MirInstruction.DataModify ?: return@mapNotNull null
            val summary = Return(NbtPath(segments = listOf(NbtSegment.Field(name))), write.source)
            if (write.target.nbtAddress() != summary.result || write.mode != DataModifyMode.SET) return@mapNotNull null
            id to summary
        }.toMap()
        val frames = staticFrames.values.toSet()
        if (frames.isEmpty()) return
        val observers = mutableMapOf<String, MutableSet<Site>>()
        val analysis = program.analysis
        for ((owner, effects) in analysis.instructionEffects) for ((index, effect) in effects.withIndex()) {
            if (effect.unknown && "mcfpp:frames" in MirCodec.render(program.bodies.getValue(owner)[index])) return
            for (read in analysis.storageReads(program.bodies.getValue(owner)[index].op)) {
                val address = read.nbtAddress()?.takeIf { it.target == storage } ?: continue
                val frame = address.path.firstField() ?: return
                if (frame != staticFrames[owner] && frame in frames) observers.getOrPut(frame) { hashSetOf() }.add(Site(owner, index))
            }
        }
        if (analysis.resourceEffects.any { effect -> effect.nbtReads.any { it.nbtAddress()?.target == storage } }) return
        val definitions = hashMapOf<String, MirStorageDefinitions>()
        fun storageIn(id: String) = definitions.getOrPut(id) { MirStorageDefinitions(program.bodies.getValue(id), analysis) }
        val plans = mutableListOf<Rewrite>()
        for (id in writable) {
            val body = program.bodies[id] ?: continue
            for ((index, row) in body.withIndex()) {
                val call = row.op as? MirInstruction.Call
                val summary = if (call == null) inlinedReturn(row.op, frames)
                    else summaries[StorageId.normalize(call.target)]?.takeIf { MirReferenceCalls.plainCall(call) }
                if (summary == null) continue
                val scoped = storageIn(id)
                val arguments = arguments(body, scoped, index, summary) ?: continue
                val next = resultUse(body, scoped, index, summary, arguments.values.values) ?: continue
                val copy = body[next].op as MirInstruction.DataModify
                val source = rewrite(summary.value, arguments.values) ?: continue
                val removed = listOf(arguments.reset) + arguments.writes + index
                val value = body[next].copy(op = copy.copy(source = source))
                    .withMetadataFrom(*removed.map(body::get).toTypedArray())
                val name = requireNotNull(summary.frame.firstField())
                val output = Site(id, next)
                val input = Site(id, index)
                val observed = if (input in observers[name].orEmpty()) setOf(input, output) else setOf(output)
                plans += Rewrite(name, Site(id, arguments.reset), output, observed, removed, value)
            }
        }
        val valid = plans.groupBy { it.frame }.flatMap { (name, candidates) ->
            val frame = MirLocation.Nbt(storage, NbtPath(segments = listOf(NbtSegment.Field(name))))
            val owned = candidates.groupBy { it.reset }.filterValues { it.size == 1 }.mapValues { it.value.single() }
            val blocked = hashSetOf<Site>()
            val covered = owned.values.flatMapTo(hashSetOf()) { it.observed }
            for (site in observers[name].orEmpty() - covered) {
                val scoped = storageIn(site.owner)
                val reset = scoped.resetBefore(site.index, frame) ?: return@flatMap emptyList()
                blocked += Site(site.owner, reset)
            }
            owned.filterKeys { it !in blocked }.values
        }
        for ((id, rewrites) in valid.groupBy { it.copy.owner }) {
            val rewritten = program.bodies.getValue(id).toMutableList<MirStatement?>()
            for (rewrite in rewrites) {
                rewritten[rewrite.copy.index] = rewrite.value
                rewrite.remove.forEach { rewritten[it] = null }
            }
            program.replace(id, rewritten.filterNotNull())
        }
    }

    private fun arguments(
        body: List<MirStatement>, scoped: MirStorageDefinitions, index: Int, summary: Return,
    ): Arguments? {
        val frame = MirLocation.Nbt(storage, summary.frame)
        val arguments = linkedMapOf<MirLocation.Nbt, DataSource>()
        val writes = arrayListOf<Int>()
        val gaps = arrayListOf<Int>()
        for (at in index - 1 downTo 0) {
            val instruction = body[at].op as? MirInstruction.DataModify
            val destination = instruction?.target?.nbtAddress()
            if (destination == frame && instruction.mode == DataModifyMode.SET && instruction.source == DataSource.Value("{}"))
                return Arguments(at, writes.asReversed(), arguments)
            if (destination != null && destination.target == storage && summary.frame.isPrefixOf(destination.path)) {
                if (instruction.mode != DataModifyMode.SET || destination.path.segments.size != summary.frame.segments.size + 1 ||
                    destination.path.segments.last() !is NbtSegment.Field || !MirStorageDefinitions.fixed(destination.path) ||
                    !plainValue(instruction.source) || arguments.keys.any { MirStorageDefinitions.overlaps(it, destination) }) return null
                val source = (instruction.source as? DataSource.From)?.location?.nbtAddress()
                if (source != null && gaps.any { !scoped.canCross(it, listOf(source)) }) return null
                arguments[destination] = instruction.source
                writes += at
            } else {
                if (!scoped.canCross(at, listOf(frame), unobserved = frame)) return null
                if (body[at].isExecutable()) gaps += at
            }
        }
        return null
    }

    private fun inlinedReturn(op: MirInstruction, frames: Set<String>): Return? {
        val write = op as? MirInstruction.DataModify ?: return null
        val target = write.target.nbtAddress()?.takeIf { it.target == storage } ?: return null
        val fields = target.path.fixedFieldChain()?.takeIf { it.size == 2 && it.last() == "return" } ?: return null
        if (fields.first() !in frames || write.mode != DataModifyMode.SET) return null
        return Return(NbtPath(segments = target.path.segments.dropLast(1)), write.source)
    }

    private fun resultUse(
        body: List<MirStatement>, scoped: MirStorageDefinitions, index: Int, summary: Return, arguments: Collection<DataSource>,
    ): Int? {
        val sources = arguments.mapNotNull { (it as? DataSource.From)?.location?.nbtAddress() }
        val stable = sources + summary.result
        val scores = (summary.value as? DataSource.Compute)?.let { MirJsonInspectors.extractProviderScoreRefs(it.expr).toSet() }.orEmpty()
        for (next in index + 1 until body.size) {
            val write = body[next].op as? MirInstruction.DataModify
            val target = write?.target?.nbtAddress()
            if (target?.target is MirLocation.NbtTarget.Storage && target.target != storage &&
                MirStorageDefinitions.fixed(target.path) && write.mode != DataModifyMode.MERGE &&
                (write.source as? DataSource.From)?.location?.nbtAddress() == summary.result) return next
            if (!scoped.canCross(next, stable, unobserved = summary.result, stableScores = scores)) return null
        }
        return null
    }

    private fun plainValue(value: DataSource): Boolean = when (value) {
        is DataSource.Value -> true
        is DataSource.From -> value.location.nbtAddress()?.let {
            it.target is MirLocation.NbtTarget.Storage && it.target != storage &&
                MirStorageDefinitions.fixed(it.path)
        } == true
        else -> false
    }

    private fun rewrite(value: DataSource, arguments: Map<MirLocation.Nbt, DataSource>): DataSource? = when (value) {
        is DataSource.Value -> value
        is DataSource.From -> value.location.nbtAddress()?.let { argument(it, arguments) }
        is DataSource.Compute -> instantiate(value, arguments)
        else -> null
    }

    private fun instantiate(value: DataSource.Compute, arguments: Map<MirLocation.Nbt, DataSource>): DataSource.Compute? {
        val expression = MirJsonInspectors.parse(value.expr) ?: return null
        if (!MirJsonInspectors.isContextFreeProvider(expression)) return null
        val rewritten = MirJsonInspectors.substituteProviderStorage(expression) { read, node ->
            when (val argument = argument(read, arguments)) {
                is DataSource.Value -> runCatching { NbtEncoding.parse(argument.snbt).value as? Number }.getOrNull()
                is DataSource.From -> MirJsonInspectors.rebaseProviderStorage(node, read, argument.location.nbtAddress()!!)
                else -> null
            }
        } ?: return null
        return value.copy(expr = MirJsonInspectors.renderProvider(rewritten))
    }

    private fun argument(read: MirLocation.Nbt, arguments: Map<MirLocation.Nbt, DataSource>): DataSource? {
        if (!MirStorageDefinitions.fixed(read.path)) return null
        val (root, value) = arguments.entries.firstOrNull { (root, _) ->
            root.target == read.target && root.path.isPrefixOf(read.path)
        } ?: return null
        val tail = read.path.segments.drop(root.path.segments.size)
        if (tail.isEmpty()) return value
        val source = (value as? DataSource.From)?.location?.nbtAddress() ?: return null
        return DataSource.From(source.copy(path = source.path.copy(segments = source.path.segments + tail)))
    }
}
