package top.mcfpp.optimization.mir

/** Inline a static-frame predicate that only tests one projected argument. */
internal object MirStaticPredicates {
    private val storage = MirLocation.NbtTarget.Storage("mcfpp:frames")
    private data class Site(val owner: String, val index: Int)
    private data class Predicate(val frame: String, val test: ExecuteClause.IfData)
    private data class Rewrite(val frame: String, val site: Site, val removed: List<Int>, val result: MirStatement)

    fun run(program: LinkedMirProgram, writable: Set<String>, staticFrames: Map<String, String>) {
        val predicates = staticFrames.mapNotNull { (id, frame) ->
            summarize(program.bodies[id].orEmpty(), frame)?.let { id to it }
        }.toMap()
        if (predicates.isEmpty()) return
        val frames = predicates.values.mapTo(hashSetOf()) { it.frame }
        val analysis = program.analysis
        val readers = mutableMapOf<String, MutableSet<Site>>()
        for ((id, effects) in analysis.instructionEffects) for ((index, effect) in effects.withIndex()) {
            if (effect.unknown && storage.storage in MirCodec.render(program.bodies.getValue(id)[index])) return
            for (location in effect.nbtReads) {
                val address = location.nbtAddress()?.takeIf { it.target == storage } ?: continue
                val frame = address.path.firstField() ?: return
                if (frame != staticFrames[id] && frame in frames)
                    readers.getOrPut(frame) { hashSetOf() }.add(Site(id, index))
            }
        }
        if (analysis.resourceEffects.any { effect -> effect.nbtReads.any { it.nbtAddress()?.target == storage } }) return

        val rewrites = arrayListOf<Rewrite>()
        for (id in writable) {
            val code = program.bodies.getValue(id).withIndex().filter { it.value.isExecutable() }
            for ((index, row) in code.withIndex()) {
                val call = (row.value.op as? MirInstruction.Call)?.takeIf(MirReferenceCalls::plainCall) ?: continue
                val summary = predicates[call.target] ?: continue
                val before = code.getOrNull(index - 2)?.value?.op as? MirInstruction.DataModify ?: continue
                if (before.mode != DataModifyMode.SET || before.source != DataSource.Value("{}") ||
                    before.target.nbtAddress() != location(summary.frame)) continue
                val copy = code[index - 1].value.op as? MirInstruction.DataModify ?: continue
                val argument = (copy.source as? DataSource.From)?.location?.nbtAddress() ?: continue
                val target = copy.target.nbtAddress() ?: continue
                if (copy.mode != DataModifyMode.SET || target.target != storage ||
                    target.path.fixedFieldChain()?.size != 2 ||
                    !target.path.isPrefixOf(summary.test.path) ||
                    argument.target !is MirLocation.NbtTarget.Storage || argument.target == storage ||
                    argument.path.rootFilter != null ||
                    argument.path.segments.any { it !is NbtSegment.Field && it !is NbtSegment.Index }) continue
                val suffix = summary.test.path.segments.drop(target.path.segments.size)
                if (suffix.firstOrNull() is NbtSegment.Filter && argument.path.segments.lastOrNull() !is NbtSegment.Field) continue
                val rowAfter = code.getOrNull(index + 1) ?: continue
                val load = rowAfter.value.op as? MirInstruction.Execute ?: continue
                val store = load.clauses.singleOrNull() as? ExecuteClause.StoreScore ?: continue
                val get = load.body as? MirInstruction.DataGet ?: continue
                if (store.kind != StoreKind.RESULT || get.scale !in listOf(null, "1") ||
                    get.target.nbtAddress() != location(summary.frame, "return")) continue
                val condition = summary.test.copy(target = argument.target,
                    path = NbtPath(segments = argument.path.segments + suffix))
                val removed = code.subList(index - 2, index + 1)
                val result = rowAfter.value.copy(op = MirInstruction.Execute(
                    listOf(store.copy(kind = StoreKind.SUCCESS), condition), MirInstruction.ConditionResult))
                    .withMetadataFrom(*removed.map { it.value }.toTypedArray())
                rewrites += Rewrite(summary.frame, Site(id, rowAfter.index), removed.map { it.index }, result)
            }
        }
        val covered = rewrites.groupBy { it.frame }.mapValues { (_, items) -> items.mapTo(hashSetOf()) { it.site } }
        for ((id, plans) in rewrites.filter { covered[it.frame] == readers[it.frame] }.groupBy { it.site.owner }) {
            val body = program.bodies.getValue(id).toMutableList<MirStatement?>()
            for (plan in plans) {
                plan.removed.forEach { body[it] = null }
                body[plan.site.index] = plan.result
            }
            program.replace(id, body.filterNotNull())
        }
    }

    private fun summarize(body: List<MirStatement>, frame: String): Predicate? {
        val code = body.filter(MirStatement::isExecutable).map { it.op }
            .dropLastWhile { it is MirInstruction.Return }
        val (score, tests) = MirCopyPropagationScores.storedCondition(code.getOrNull(code.size - 2)) ?: return null
        if (!score.player.isTemporaryHolder()) return null
        val test = tests.singleOrNull() as? ExecuteClause.IfData ?: return null
        if (test.target != storage || test.path.firstField() != frame || test.path.segments.size < 3) return null
        if (code.size != 2) {
            val scratch = code.firstOrNull() as? MirInstruction.DataModify ?: return null
            if (code.size != 3 || scratch.mode != DataModifyMode.SET || scratch.source != DataSource.Value("{}") ||
                scratch.target.nbtAddress() != location(frame, "\$ir")) return null
        }
        val write = code.last() as? MirInstruction.Execute ?: return null
        val output = write.clauses.singleOrNull() as? ExecuteClause.StoreNbt ?: return null
        if (output.kind != StoreKind.RESULT || output.valueType != "byte" || output.scale != "1" ||
            output.location.nbtAddress() != location(frame, "return") || write.body != MirInstruction.ScoreGet(score)) return null
        return Predicate(frame, test)
    }

    private fun location(vararg fields: String) = MirLocation.Nbt(storage,
        NbtPath(segments = fields.map(NbtSegment::Field)))
}
