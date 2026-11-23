package top.mcfpp.optimization.mir

internal data class MirEffects(
    val scoreReads: Set<MirLocation.Score> = emptySet(),
    val scoreWrites: Set<MirLocation.Score> = emptySet(),
    val nbtReads: Set<MirLocation> = emptySet(),
    val nbtWrites: Set<MirLocation> = emptySet(),
    val wholeFrameEscapes: Set<MirLocation> = emptySet(),
    val wildcardScoreObjectives: Set<String> = emptySet(),
    val calledTargets: Set<String> = emptySet(),
    val dynamicCallPrefixes: Set<String> = emptySet(),
    val unknown: Boolean = false,
)

/** Per-program facts from one structured walk of the commands and linked resources. */
internal class MirAnalysis(
    functions: Map<String, List<MirStatement>>,
    macros: Map<String, String> = emptyMap(),
    jsonResources: Map<String, String> = emptyMap(),
) {
    private val bodies = macros.mapKeys { (id, _) ->
        if (':' in id) id else "mcfpp:dynamic/$id"
    }.mapValues { (_, body) -> body.lineSequence().map { MirCodec.parse(it) }.toList() } +
        functions.entries.associate { (id, body) -> StorageId.normalize(id) to body.toList() }

    private val resources = jsonResources.mapValues { (_, text) -> MirJsonInspectors.parse(text) }
    private val predicates = resources.entries.mapNotNull { (key, node) ->
        predicateId(key)?.let { it to node }
    }.toMap()

    private class Counts {
        val scores = mutableMapOf<String, Int>()
        val fields = mutableMapOf<String, Int>()
        val functions = mutableMapOf<String, Int>()

        fun score(name: String) = add(scores, name)
        fun field(name: String) = add(fields, name)
        fun function(id: String) = add(functions, id)

        private fun add(counts: MutableMap<String, Int>, key: String) {
            counts[key] = counts.getOrDefault(key, 0) + 1
        }
    }

    val instructionEffects: Map<String, List<MirEffects>>
    val exactScoreHolderCounts: Map<String, Int>
    val exactFrameFieldCounts: Map<String, Int>
    val functionReferenceCounts: Map<String, Int>
    private val callers: Map<String, Set<String>>

    init {
        val counts = Counts()
        instructionEffects = bodies.mapValues { (_, body) -> body.map { summarize(it.op, counts) } }
        for ((key, resource) in resources) {
            val collector = Collector(counts)
            collector.references(MirJsonInspectors.references(resource), record = true)
            if (key.contains("/tags/function/") || key.contains("/tags/functions/")) {
                val values = (resource as? Map<*, *>)?.get("values") as? List<*>
                for (value in values.orEmpty()) {
                    val id = (if (value is Map<*, *>) value["id"] else value) as? String ?: continue
                    // A known target has already been counted in the generic resource walk.
                    if (resourceId(id) !in bodies) resourceId(id)?.let(counts::function)
                }
            }
        }
        exactScoreHolderCounts = counts.scores.toMap()
        exactFrameFieldCounts = counts.fields.toMap()
        functionReferenceCounts = counts.functions.toMap()
        val incoming = bodies.keys.associateWith { mutableSetOf<String>() }
        instructionEffects.forEach { (id, effects) ->
            effects.forEach { effect -> effect.calledTargets.forEach { target -> incoming[target]?.add(id) } }
        }
        callers = incoming
    }

    fun effects(op: MirInstruction): MirEffects = summarize(op, null)

    private fun summarize(op: MirInstruction, counts: Counts?): MirEffects =
        Collector(counts).apply { inspect(op) }.result()

    fun frameObservers(storage: String): Set<String> = observers(StorageId.normalize(storage), frameOnly = false)

    fun frameIndependentCalls(): Set<String> = bodies.keys - observers(SYSTEM_STORAGE, frameOnly = true)

    private fun observers(storage: String, frameOnly: Boolean): Set<String> {
        val observed = mutableSetOf<String>()
        val pending = ArrayDeque<String>()
        fun mark(id: String) {
            if (observed.add(id)) pending.addLast(id)
        }
        fun observes(location: MirLocation): Boolean {
            val address = location.address() ?: return false
            return address.target == MirLocation.NbtTarget.Storage(storage) &&
                (!frameOnly || address.path.rootFilter != null || address.path.overlaps(frameRoot))
        }
        instructionEffects.forEach { (id, instructions) ->
            instructions.forEachIndexed { index, effect ->
                val frameSetup = frameOnly && bodies.getValue(id)[index].op is MirInstruction.Frame
                if (effect.unknown || effect.dynamicCallPrefixes.isNotEmpty() ||
                    effect.calledTargets.any { it !in bodies } || effect.nbtReads.any(::observes) ||
                    !frameSetup && effect.nbtWrites.any(::observes)) mark(id)
            }
        }
        while (pending.isNotEmpty()) callers[pending.removeFirst()].orEmpty().forEach(::mark)
        return observed
    }

    fun checkFrameIsolation(
        entry: String,
        framedTarget: String? = null,
        unusedMember: String? = null,
        checkFrameDepth: Boolean = true,
    ): Boolean {
        val requiredFrame = framedTarget?.let(StorageId::normalize)
        val trackDepth = checkFrameDepth || requiredFrame != null
        val visited = mutableSetOf<Pair<String, Int>>()
        val pending = ArrayDeque(listOf(StorageId.normalize(entry) to 0))

        fun safeAccess(location: MirLocation, depth: Int): Boolean {
            val path = location.address()?.takeIf { it.target == systemStorage }?.path ?: return true
            if (path.rootFilter == null && !path.overlaps(frameRoot)) return true
            val slot = path.asFrameSlot()
            if (checkFrameDepth && (slot == null || slot.first >= depth)) return false
            if (unusedMember == null) return true
            val member = slot?.second?.firstField() ?: return false
            return member != unusedMember
        }

        while (pending.isNotEmpty()) {
            val call = pending.removeFirst()
            if (!visited.add(call)) continue
            val (id, incoming) = call
            // Same-depth recursion shares a proof. Recursion opening frames can expose ancestors.
            if (incoming > 32 || id == requiredFrame && incoming == 0) return false
            val body = bodies[id] ?: return false
            val summaries = instructionEffects.getValue(id)
            var depth = incoming
            for ((index, statement) in body.withIndex()) {
                val op = statement.op
                val effect = summaries[index]
                if (effect.unknown || effect.dynamicCallPrefixes.isNotEmpty()) return false
                if (effect.nbtReads.any { !safeAccess(it, depth) }) return false
                if (op is MirInstruction.Frame) {
                    if (trackDepth) {
                        if (!op.enter && depth <= incoming) return false
                        depth += if (op.enter) 1 else -1
                    }
                    continue
                }
                if (effect.nbtWrites.any { !safeAccess(it, depth) } ||
                    !validControl(op, depth == incoming)) return false
                effect.calledTargets.forEach { pending.addLast(it to depth) }
            }
            if (depth != incoming) return false
        }
        return true
    }

    private fun validControl(op: MirInstruction, balanced: Boolean): Boolean = when (op) {
        is MirInstruction.Execute -> op.clauses.all { clause ->
            when (clause) {
                is ExecuteClause.As -> clause.target == "@s" || isUuid(clause.target)
                is ExecuteClause.OpaqueClause -> false
                else -> true
            }
        } && validControl(op.body, balanced)
        is MirInstruction.Call -> op.withClause == null && (!op.returning || balanced)
        is MirInstruction.Tellraw -> !op.returning || balanced
        is MirInstruction.Return, is MirInstruction.ReturnRun ->
            balanced && (op !is MirInstruction.ReturnRun || validControl(op.body, balanced))
        is MirInstruction.Frame -> false // An execute or return may skip the matching push or pop.
        else -> true
    }

    private inner class Collector(private val counts: Counts?) {
        private val scoreReads = mutableSetOf<MirLocation.Score>()
        private val scoreWrites = mutableSetOf<MirLocation.Score>()
        private val nbtReads = mutableSetOf<MirLocation>()
        private val nbtWrites = mutableSetOf<MirLocation>()
        private val wholeFrameEscapes = mutableSetOf<MirLocation>()
        private val wildcardObjectives = mutableSetOf<String>()
        private val calledTargets = mutableSetOf<String>()
        private val dynamicPrefixes = mutableSetOf<String>()
        private var unknown = false

        fun result() = MirEffects(scoreReads, scoreWrites, nbtReads, nbtWrites, wholeFrameEscapes,
            wildcardObjectives, calledTargets, dynamicPrefixes, unknown)

        private fun score(location: MirLocation.Score, read: Boolean, write: Boolean = false, record: Boolean = true) {
            if (read) scoreReads += location
            if (write) scoreWrites += location
            if (location.isSelectorOrWildcard) wildcardObjectives += location.objective
            if ("$(" in location.player || "$(" in location.objective) unknown = true
            else if (record) counts?.score(location.player)
        }

        private fun nbt(location: MirLocation, read: Boolean, write: Boolean = false, record: Boolean = true) {
            val address = location.address() ?: error("Expected an NBT location")
            val slot = if (address.target == systemStorage) address.path.asFrameSlot() else null
            val canonical = when {
                location is MirLocation.FrameSlot -> location
                slot != null -> MirLocation.FrameSlot(slot.first, slot.second)
                else -> address
            }
            if (read) nbtReads += canonical
            if (write) nbtWrites += canonical
            val target = address.target as? MirLocation.NbtTarget.Storage ?: return
            if ("$(" in target.storage) unknown = true
            if (target != systemStorage) return
            val path = address.path
            if (path.rootFilter == null && !path.overlaps(frameRoot)) return
            val member = slot?.second?.firstField()
            if (member == null) wholeFrameEscapes += canonical
            else if (record) counts?.field(member)
        }

        private fun call(raw: String) {
            val interpolation = raw.indexOf("$(")
            if (interpolation >= 0) {
                dynamicPrefixes += raw.substring(0, interpolation).removePrefix("#")
                return
            }
            val id = resourceId(raw)
            if (id == null) {
                unknown = true
                return
            }
            counts?.function(id)
            if (raw.startsWith('#')) unknown = true else calledTargets += id
        }

        private fun embeddedFunction(raw: String) {
            if (counts == null) return
            val id = resourceId(raw)
            if (id != null && id in bodies) counts.function(id)
        }

        fun references(refs: MirJsonInspectors.References, record: Boolean) {
            refs.storage.forEach { nbt(it, read = true, record = record) }
            refs.scores.forEach { score(it, read = true, record = record) }
            if (record) refs.strings.forEach(::embeddedFunction)
            if (refs.unresolved) unknown = true
        }

        private fun literal(value: String) {
            if (value.startsWith('{') || value.startsWith('[') || value.startsWith('"') || value.startsWith('\'')) {
                val node = MirJsonInspectors.parse(value)
                if (node == null) unknown = true
                references(MirJsonInspectors.references(node), record = true)
            } else embeddedFunction(value)
        }

        private fun provider(value: DataSource.Compute) {
            val node = MirJsonInspectors.parse(value.expr)
            references(MirJsonInspectors.references(node), record = true)
            if (!MirJsonInspectors.isContextFreeProvider(node)) unknown = true
        }

        fun inspect(op: MirInstruction) {
            when (op) {
                is MirInstruction.ScoreSet -> score(op.target, read = false, write = true)
                is MirInstruction.ScoreAdd -> score(op.target, read = true, write = true)
                is MirInstruction.ScoreGet -> score(op.target, read = true)
                is MirInstruction.ScoreOp -> {
                    score(op.target, read = op.op != "=", write = true)
                    score(op.source, read = true, write = op.op == "><")
                }
                is MirInstruction.DataGet -> nbt(op.target, read = true)
                is MirInstruction.DataRemove -> nbt(op.target, read = false, write = true)
                is MirInstruction.DataModify -> {
                    nbt(op.target, read = op.mode != DataModifyMode.SET, write = true)
                    when (val source = op.source) {
                        is DataSource.From -> nbt(source.location, read = true)
                        is DataSource.StringSlice -> nbt(source.location, read = true)
                        is DataSource.Value -> literal(source.snbt)
                        is DataSource.Compute -> provider(source)
                    }
                }
                is MirInstruction.Compute -> provider(op.value)
                is MirInstruction.Execute -> {
                    op.clauses.forEach(::inspectClause)
                    inspect(op.body)
                }
                is MirInstruction.Call -> {
                    call(op.target)
                    op.withClause?.let { args ->
                        val source = MirCodec.callSource(args)
                        if (source != null) nbt(source, read = true)
                        else if (args.startsWith('{')) literal(args) else unknown = true
                    }
                }
                is MirInstruction.ReturnRun -> inspect(op.body)
                is MirInstruction.Tellraw -> {
                    val node = MirJsonInspectors.parse(op.payload)
                    references(MirJsonInspectors.references(node), record = true)
                    if (!MirJsonInspectors.isInspectableText(node)) unknown = true
                }
                is MirInstruction.Frame -> {
                    nbtWrites += if (op.enter) MirLocation.Nbt(systemStorage, frameRoot)
                        else MirLocation.FrameSlot(0, NbtPath(segments = emptyList()))
                    if (op.enter) {
                        if (!op.initialCompound.startsWith('{')) unknown = true
                        literal(op.initialCompound)
                    }
                }
                is MirInstruction.Opaque -> opaque(op)
                MirInstruction.ConditionResult, is MirInstruction.Comment, is MirInstruction.Return -> Unit
            }
        }

        private fun inspectClause(clause: ExecuteClause) {
            when (clause) {
                is ExecuteClause.IfScoreMatches -> score(clause.score, read = true)
                is ExecuteClause.IfScoreCompare -> {
                    score(clause.left, read = true)
                    score(clause.right, read = true)
                }
                is ExecuteClause.IfData -> nbt(MirLocation.Nbt(clause.target, clause.path), read = true)
                is ExecuteClause.IfPredicate -> {
                    val inline = clause.parsed != null
                    val node = clause.parsed ?: predicates[resourceId(clause.raw)]
                    references(MirJsonInspectors.references(node), record = inline)
                    if (!MirJsonInspectors.isContextFreePredicate(node)) unknown = true
                }
                is ExecuteClause.StoreScore -> score(clause.score, read = false, write = true)
                is ExecuteClause.StoreNbt -> nbt(clause.location, read = false, write = true)
                is ExecuteClause.OpaqueClause -> {
                    unknown = true
                    if (clause.tokens.firstOrNull() in setOf("if", "unless") && clause.tokens.getOrNull(1) == "function")
                        clause.tokens.getOrNull(2)?.let(::call)
                }
                is ExecuteClause.As, is ExecuteClause.IfEntity -> Unit
            }
        }

        private fun opaque(op: MirInstruction.Opaque) {
            if (op.isMacro) {
                val raw = op.text.trimStart().drop(1)
                val body = MirCodec.parse(raw).op
                if (body !is MirInstruction.Opaque || !body.isMacro) inspect(body)
                unknown = true
                return
            }
            val tokens = MirCodec.tokenize(op.text)
            val first = tokens.firstOrNull()
            if (first == null || first == "say") return
            if (first == "scoreboard" && tokens.size in 5..6 &&
                tokens[1] == "objectives" && tokens[2] == "add" && tokens[4] == "dummy") return
            unknown = true
            if (first == "schedule") {
                when (tokens.getOrNull(1)) {
                    "function", "clear" -> tokens.getOrNull(2)?.let(::call)
                }
            }
        }
    }

    private companion object {
        val systemStorage = MirLocation.NbtTarget.Storage(SYSTEM_STORAGE)
        val frameRoot = NbtPath(segments = listOf(NbtSegment.Field("stack_frame")))

        fun MirLocation.address(): MirLocation.Nbt? = when (this) {
            is MirLocation.FrameSlot -> address()
            is MirLocation.Nbt -> {
                val storage = target as? MirLocation.NbtTarget.Storage
                if (storage == null) this else copy(target = MirLocation.NbtTarget.Storage(StorageId.normalize(storage.storage)))
            }
            is MirLocation.Score -> null
        }

        fun predicateId(key: String): String? {
            if (!key.startsWith("data/")) return resourceId(key)
            val namespace = key.substringAfter("data/").substringBefore('/')
            val path = key.removePrefix("data/$namespace/")
            val prefix = when {
                path.startsWith("predicate/") -> "predicate/"
                path.startsWith("predicates/") -> "predicates/"
                else -> return null
            }
            return resourceId("$namespace:${path.removePrefix(prefix).removeSuffix(".json")}")
        }

        fun resourceId(raw: String): String? {
            val id = StorageId.normalize(raw.removePrefix("#"))
            val split = id.indexOf(':')
            if (split == 0 || split == id.lastIndex) return null
            return id.takeIf {
                id.indices.all { i -> val char = id[i]; i == split || char in 'a'..'z' || char in '0'..'9' ||
                    char in "_.-" || i > split && char == '/' }
            }
        }

        fun isUuid(value: String): Boolean = value.length == 36 &&
            value.indices.all { i -> if (i in listOf(8, 13, 18, 23)) value[i] == '-' else value[i].digitToIntOrNull(16) != null }
    }
}
