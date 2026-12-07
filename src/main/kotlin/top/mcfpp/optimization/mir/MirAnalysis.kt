package top.mcfpp.optimization.mir

internal data class MirEffects(
    val scoreReads: Set<MirLocation.Score> = emptySet(),
    val scoreWrites: Set<MirLocation.Score> = emptySet(),
    val nbtReads: Set<MirLocation> = emptySet(),
    val nbtValueReads: Set<MirLocation> = emptySet(),
    val nbtWrites: Set<MirLocation> = emptySet(),
    val wholeFrameEscapes: Set<MirLocation> = emptySet(),
    val wildcardScoreObjectives: Set<String> = emptySet(),
    val calledTargets: Set<String> = emptySet(),
    val dynamicCallPrefixes: Set<String> = emptySet(),
    val unknown: Boolean = false,
    val changesEntityAvailability: Boolean = false,
    val shiftsFrames: Boolean = false,
)

/** Per-program facts from one structured walk of the commands and linked resources. */
internal class MirAnalysis(
    functions: Map<String, List<MirStatement>>,
    macros: Map<String, String> = emptyMap(),
    jsonResources: Map<String, String> = emptyMap(),
    decodedResources: Map<String, LinkedMirProgram.Resource.Json> = emptyMap(),
) {
    private val bodies = macros.mapKeys { (id, _) ->
        if (':' in id) id else "mcfpp:dynamic/$id"
    }.mapValues { (_, body) -> body.lineSequence().map { MirCodec.parse(it) }.toList() }.toMutableMap()

    private val resources = jsonResources.mapValues { (_, text) ->
        LinkedMirProgram.Resource.Json(MirJsonInspectors.parse(text))
    } + decodedResources
    private val predicates = resources.entries.mapNotNull { (key, node) ->
        predicateId(key)?.let { it to node.value }
    }.toMap()

    private class Counts {
        val scores = mutableMapOf<String, Int>()
        val fields = mutableMapOf<String, Int>()
        val functions = mutableMapOf<String, Int>()
        val objectives = mutableMapOf<String, Int>()
        val broadScores = mutableMapOf<String, Int>()

        fun score(name: String) = add(scores, name)
        fun field(name: String) = add(fields, name)
        fun function(id: String) = add(functions, id)

        private fun add(counts: MutableMap<String, Int>, key: String) {
            counts[key] = counts.getOrDefault(key, 0) + 1
        }
    }

    private data class Summary(val effects: MirEffects, val counts: Counts)
    private val cache = java.util.IdentityHashMap<MirInstruction, Summary>()
    private val counts = Counts()
    private val indexed = mutableMapOf<String, List<MirEffects>>()
    private val incoming = mutableMapOf<String, MutableSet<String>>()
    private val macroKeys = mutableMapOf<String, Set<String>?>()
    val instructionEffects: Map<String, List<MirEffects>> get() = indexed
    val exactScoreHolderCounts: Map<String, Int> get() = counts.scores
    val exactFrameFieldCounts: Map<String, Int> get() = counts.fields
    val functionReferenceCounts: Map<String, Int> get() = counts.functions
    val resourceEffects: List<MirEffects>
    private val dynamicPrefixes = mutableMapOf<String, Int>()

    init {
        val initial = bodies.toMap() + functions.mapKeys { StorageId.normalize(it.key) }
        bodies.clear()
        initial.forEach { (id, body) -> replace(id, body) }
        resourceEffects = resources.map { (key, resource) ->
            val refs = resource.references
            val collector = Collector(counts)
            collector.references(refs, record = true)
            if (key.contains("/tags/function/") || key.contains("/tags/functions/"))
                for (target in refs.strings) if (':' !in target) resourceId(target)?.let(counts::function)
            collector.result()
        }
    }

    fun replace(id: String, body: List<MirStatement>?) {
        macroKeys.remove(id)
        val old = bodies.remove(id)
        old.orEmpty().forEach { record(it, -1) }
        indexed.remove(id).orEmpty().forEach { effect ->
            effect.calledTargets.forEach { target ->
                incoming[target]?.let { owners -> if (owners.remove(id) && owners.isEmpty()) incoming.remove(target) }
            }
        }
        if (body != null) {
            bodies[id] = body
            indexed[id] = body.map {
                record(it, 1).also { effect ->
                    effect.calledTargets.forEach { target -> incoming.getOrPut(target) { mutableSetOf() }.add(id) }
                }
            }
        }
    }

    private fun summary(op: MirInstruction): Summary = cache.getOrPut(op) {
        val own = Counts()
        Summary(summarize(op, own), own)
    }

    private fun record(statement: MirStatement, sign: Int): MirEffects {
        val (effect, own) = summary(statement.op)
        fun adjust(target: MutableMap<String, Int>, key: String, delta: Int) {
            val total = target.getOrDefault(key, 0) + delta
            if (total == 0) target.remove(key) else target[key] = total
        }
        fun merge(target: MutableMap<String, Int>, source: Map<String, Int>) {
            source.forEach { (key, count) -> adjust(target, key, sign * count) }
        }
        merge(counts.scores, own.scores)
        merge(counts.fields, own.fields)
        merge(counts.functions, own.functions)
        merge(counts.objectives, own.objectives)
        merge(counts.broadScores, own.broadScores)
        effect.dynamicCallPrefixes.forEach { adjust(dynamicPrefixes, it, sign) }
        return effect
    }

    fun exactlyCalls(target: String, count: Int): Boolean =
        functionReferenceCounts[target] == count && dynamicPrefixes.keys.none(target::startsWith)

    fun mayCallDynamically(target: String) = dynamicPrefixes.keys.any(target::startsWith)

    fun hasOnlyFrameReferences(field: String, producer: MirInstruction, consumer: MirInstruction): Boolean {
        val written = summary(producer).counts.fields[field] ?: return false
        val read = summary(consumer).counts.fields[field] ?: return false
        return counts.fields[field] == written + read
    }

    fun hasOnlyFrameReferences(field: String, instructions: List<MirInstruction>): Boolean =
        counts.fields[field] == instructions.sumOf { summary(it).counts.fields[field] ?: 0 }

    fun usesObjective(objective: String) = objective in counts.objectives

    fun hasBroadScoreAccess(objective: String) = objective in counts.broadScores || "*" in counts.broadScores

    fun directCallers(target: String): Set<String> = incoming[target].orEmpty()

    fun referencesFrom(id: String): Set<String> = bodies[id].orEmpty()
        .flatMapTo(linkedSetOf()) { summary(it.op).counts.functions.keys }

    fun scoreHolderCount(id: String, holder: String): Int =
        bodies[id].orEmpty().sumOf { summary(it.op).counts.scores.getOrDefault(holder, 0) }

    fun callersOf(entries: Set<String>): Set<String> {
        val reachable = entries.toMutableSet()
        val pending = ArrayDeque(entries)
        while (pending.isNotEmpty()) incoming[pending.removeFirst()].orEmpty().forEach {
            if (reachable.add(it)) pending.add(it)
        }
        return reachable
    }

    fun effects(op: MirInstruction): MirEffects = summary(op).effects

    /** With a known function macro, only its top-level parameters read the argument compound. */
    fun storageReads(op: MirInstruction): Set<MirLocation> = when (op) {
        is MirInstruction.Execute -> {
            val nested = storageReads(op.body)
            if (nested == effects(op.body).nbtReads) effects(op).nbtReads
            else effects(op.copy(body = MirInstruction.ConditionResult)).nbtReads + nested
        }
        is MirInstruction.ReturnRun -> effects(op).nbtReads // Preserve reads of observed command results.
        is MirInstruction.Call -> {
            val source = op.withClause?.let(MirCodec::callSource)?.nbtAddress()
            val keys = if (source == null) null else argumentKeys(op)
            if (source == null || keys.isNullOrEmpty() || !MirStorageDefinitions.fixed(source.path)) effects(op).nbtReads
            else keys.mapTo(linkedSetOf()) { key ->
                val address = source.copy(path = source.path.copy(segments = source.path.segments + NbtSegment.Field(key)))
                address.frameSlot() ?: address
            }
        }
        else -> effects(op).nbtReads
    }

    private fun argumentKeys(call: MirInstruction.Call): Set<String>? {
        val targets = call.macroTargets ?: listOf(call.target)
        val keys = linkedSetOf<String>()
        for (target in targets) {
            if (target.startsWith('#') || "$(" in target) return null
            val id = StorageId.normalize(target)
            val parameters = if (id in macroKeys) macroKeys[id] else
                bodies[id]?.let(MirMacroParameters::keys).also { macroKeys[id] = it }
            keys += parameters ?: return null
        }
        return keys
    }

    /** Check the direct command and all of its possible static callees. */
    fun allEffectsMatch(op: MirInstruction, predicate: (MirEffects) -> Boolean): Boolean {
        val pending = ArrayDeque(listOf(effects(op)))
        val visited = hashSetOf<String>()
        while (pending.isNotEmpty()) {
            val effect = pending.removeFirst()
            if (effect.unknown || effect.dynamicCallPrefixes.isNotEmpty() || !predicate(effect)) return false
            for (target in effect.calledTargets) if (visited.add(target)) {
                pending.addAll(instructionEffects[target] ?: return false)
            }
        }
        return true
    }

    fun temporaryStorageUsage() = MirTemporaryStorageUsage(
        instructionEffects.values.asSequence().flatten() + resourceEffects.asSequence(), bodies.keys,
    )

    private fun summarize(op: MirInstruction, counts: Counts?): MirEffects =
        Collector(counts).apply { inspect(op) }.result()

    fun frameObservers(storage: String, ignore: (MirInstruction) -> Boolean = { false }): Set<String> =
        observers(StorageId.normalize(storage), frameOnly = false, ignore = ignore)

    fun frameIndependentCalls(): Set<String> = bodies.keys - observers(SYSTEM_STORAGE, frameOnly = true)

    private fun observers(storage: String, frameOnly: Boolean, ignore: (MirInstruction) -> Boolean = { false }): Set<String> {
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
                val op = bodies.getValue(id)[index].op
                if (ignore(op)) return@forEachIndexed
                val frameSetup = frameOnly && op is MirInstruction.Frame
                if (effect.unknown || effect.dynamicCallPrefixes.isNotEmpty() ||
                    effect.calledTargets.any { it !in bodies } || effect.nbtReads.any(::observes) ||
                    !frameSetup && effect.nbtWrites.any(::observes)) mark(id)
            }
        }
        while (pending.isNotEmpty()) directCallers(pending.removeFirst()).forEach(::mark)
        return observed
    }

    fun checkFrameIsolation(
        entry: String,
        framedTarget: String? = null,
        unusedMember: String? = null,
        checkFrameDepth: Boolean = true,
        replacements: Map<String, List<MirStatement>> = emptyMap(),
        allowContextModifiers: Boolean = false,
        allowCalleeUnknown: Boolean = false,
        allowKnownMacroArguments: Boolean = false,
        requireBalancedFrames: Boolean = false,
        replacementBody: (String) -> List<MirStatement>? = { replacements[it] },
    ): Boolean {
        val requiredFrame = framedTarget?.let(StorageId::normalize)
        val trackDepth = requireBalancedFrames || checkFrameDepth || requiredFrame != null || allowCalleeUnknown
        data class Invocation(val id: String, val depth: Int, val base: Int = depth)
        val visited = mutableSetOf<Invocation>()
        val pending = ArrayDeque(listOf(Invocation(StorageId.normalize(entry), 0)))

        fun safeAccess(location: MirLocation, depth: Int): Boolean {
            val path = location.address()?.takeIf { it.target == systemStorage }?.path ?: return true
            if (path.rootFilter == null && !path.overlaps(frameRoot)) return true
            val slot = path.asFrameSlot()
            if (checkFrameDepth && (slot == null || slot.first >= depth)) return false
            if (unusedMember == null) return true
            // A concrete slot in another frame cannot observe the entry frame's local.
            if (allowCalleeUnknown && slot != null && slot.first != depth) return true
            val member = slot?.second?.firstField() ?: return false
            return member != unusedMember
        }

        while (pending.isNotEmpty()) {
            val call = pending.removeFirst()
            if (!visited.add(call)) continue
            val (id, incoming, base) = call
            // Same-depth recursion shares a proof. Recursion opening frames can expose ancestors.
            if (incoming > 32 || id == requiredFrame && incoming == 0) return false
            val replacement = replacementBody(id)
            val body = replacement ?: bodies[id] ?: return false
            val summaries = instructionEffects.getValue(id)
            var depth = incoming
            var tailExit = false
            val nested = allowCalleeUnknown && incoming >= 1
            for ((index, statement) in body.withIndex()) {
                val op = statement.op
                val effect = if (replacement != null) effects(op) else summaries[index]
                if (!nested && (effect.unknown || effect.dynamicCallPrefixes.isNotEmpty())) return false
                if (allowCalleeUnknown && checkFrameDepth && depth == 0 && effect.calledTargets.isNotEmpty()) return false
                val reads = if (allowKnownMacroArguments) storageReads(op) else effect.nbtReads
                if (reads.any { !safeAccess(it, depth) }) return false
                if (op is MirInstruction.Frame) {
                    if (trackDepth) {
                        if (!op.enter && depth <= base) return false
                        depth += if (op.enter) 1 else -1
                    }
                    continue
                }
                val tail = returningTarget(op)?.let(StorageId::normalize)
                if (effect.nbtWrites.any { !safeAccess(it, depth) } ||
                    !validControl(op, depth == base, tail != null, allowContextModifiers ||
                        allowCalleeUnknown && depth > 0, nested || allowKnownMacroArguments)) return false
                for (target in effect.calledTargets) {
                    if (target !in bodies && nested && (target != tail || depth == base)) continue
                    pending.addLast(Invocation(target, depth, if (target == tail) base else depth))
                }
                if (op is MirInstruction.Call && op.returning) {
                    tailExit = true
                    break
                }
            }
            if (!tailExit && depth != base) return false
        }
        return true
    }

    private fun validControl(
        op: MirInstruction, balanced: Boolean, tail: Boolean, allowContextModifiers: Boolean, allowMacroArguments: Boolean,
    ): Boolean = when (op) {
        is MirInstruction.Execute -> op.clauses.all { clause ->
            when (clause) {
                is ExecuteClause.As -> allowContextModifiers || clause.target == "@s" || isUuid(clause.target)
                is ExecuteClause.OpaqueClause -> allowContextModifiers && (
                    clause.tokens.firstOrNull() in contextModifiers || allowMacroArguments &&
                        clause.tokens.firstOrNull() in conditionKeywords &&
                        (clause.tokens.getOrNull(1) in frameIndependentConditions || clause.tokens.getOrNull(1) == "function"))
                else -> true
            }
        } && validControl(op.body, balanced, tail, allowContextModifiers, allowMacroArguments)
        is MirInstruction.Call -> (op.withClause == null || allowMacroArguments) && (!op.returning || balanced || tail)
        is MirInstruction.Tellraw -> !op.returning || balanced
        is MirInstruction.Return, is MirInstruction.ReturnRun ->
            balanced && (op !is MirInstruction.ReturnRun ||
                validControl(op.body, balanced, tail, allowContextModifiers, allowMacroArguments))
        is MirInstruction.Frame -> false // An execute or return may skip the matching push or pop.
        is MirInstruction.Opaque -> op.macroBody?.let {
            validControl(it, balanced, false, allowContextModifiers, allowMacroArguments)
        } ?: true
        else -> true
    }

    private fun returningTarget(op: MirInstruction): String? = when (op) {
        is MirInstruction.Execute -> if (op.clauses.all {
            it is ExecuteClause.IfScoreMatches || it is ExecuteClause.IfScoreCompare || it is ExecuteClause.IfData ||
                it is ExecuteClause.IfEntity || it is ExecuteClause.IfPredicate
        }) returningTarget(op.body) else null
        is MirInstruction.Call -> op.target.takeIf { op.returning && op.macroTargets == null && !it.startsWith('#') }
        else -> null
    }

    private inner class Collector(private val counts: Counts?) {
        private val scoreReads = mutableSetOf<MirLocation.Score>()
        private val scoreWrites = mutableSetOf<MirLocation.Score>()
        private val nbtReads = mutableSetOf<MirLocation>()
        private val nbtValueReads = mutableSetOf<MirLocation>()
        private val nbtWrites = mutableSetOf<MirLocation>()
        private val wholeFrameEscapes = mutableSetOf<MirLocation>()
        private val wildcardObjectives = mutableSetOf<String>()
        private val calledTargets = mutableSetOf<String>()
        private val dynamicPrefixes = mutableSetOf<String>()
        private var unknown = false
        private var changesEntityAvailability = false
        private var shiftsFrames = false

        fun result() = MirEffects(scoreReads, scoreWrites, nbtReads, nbtValueReads, nbtWrites, wholeFrameEscapes,
            wildcardObjectives, calledTargets, dynamicPrefixes, unknown, changesEntityAvailability, shiftsFrames)

        private fun score(location: MirLocation.Score, read: Boolean, write: Boolean = false, record: Boolean = true) {
            if (read) scoreReads += location
            if (write) scoreWrites += location
            val dynamicObjective = "$(" in location.objective
            val dynamicHolder = "$(" in location.player
            if (location.isSelectorOrWildcard || dynamicObjective || dynamicHolder) {
                val objective = if (dynamicObjective) "*" else location.objective
                wildcardObjectives += objective
                counts?.broadScores?.merge(objective, 1, Int::plus)
            }
            if (record) counts?.objectives?.merge(location.objective, 1, Int::plus)
            if (dynamicHolder || dynamicObjective) unknown = true
            else if (record) counts?.score(location.player)
        }

        private fun nbt(location: MirLocation, read: Boolean, write: Boolean = false, record: Boolean = true,
                        presenceOnly: Boolean = false) {
            val address = location.address() ?: error("Expected an NBT location")
            val slot = if (address.target == systemStorage) address.path.asFrameSlot() else null
            val canonical = when {
                location is MirLocation.FrameSlot -> location
                slot != null -> MirLocation.FrameSlot(slot.first, slot.second)
                else -> address
            }
            if (read) nbtReads += canonical
            if (read && !presenceOnly) nbtValueReads += canonical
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
            if (id != null && ':' in raw) counts.function(id)
            else for (match in embeddedFunctionCommand.findAll(raw)) {
                resourceId(match.groupValues[1])?.let(counts::function)
            }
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
            if (!MirJsonInspectors.isInspectableProvider(node, allowExecutor = true)) unknown = true
        }

        fun inspect(op: MirInstruction, observesResult: Boolean = false) {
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
                    // An observed SET reports failure when the replacement leaves the target unchanged.
                    nbt(op.target, read = op.mode != DataModifyMode.SET || observesResult, write = true)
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
                    inspect(op.body, observesResult || op.clauses.any { it is ExecuteClause.StoreScore || it is ExecuteClause.StoreNbt })
                }
                is MirInstruction.Call -> {
                    val targets = op.macroTargets
                    if (targets == null) call(op.target) else targets.forEach(::call)
                    op.withClause?.let { args ->
                        val source = MirCodec.callSource(args)
                        if (source != null) nbt(source, read = true)
                        else if (args.startsWith('{')) literal(args) else unknown = true
                    }
                }
                is MirInstruction.ReturnRun -> inspect(op.body, observesResult = true)
                is MirInstruction.Tellraw -> {
                    val node = MirJsonInspectors.parse(op.payload)
                    references(MirJsonInspectors.references(node), record = true)
                    if (!MirJsonInspectors.isInspectableText(node)) unknown = true
                }
                is MirInstruction.Frame -> {
                    shiftsFrames = true
                    nbtWrites += if (op.enter) MirLocation.Nbt(systemStorage, frameRoot)
                        else MirLocation.FrameSlot(0, NbtPath(segments = emptyList()))
                    if (op.enter) {
                        if (!op.initialCompound.startsWith('{')) unknown = true
                        literal(op.initialCompound)
                    }
                }
                is MirInstruction.Opaque -> opaque(op, observesResult)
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
                is ExecuteClause.IfData -> nbt(MirLocation.Nbt(clause.target, clause.path), read = true,
                    presenceOnly = clause.path.rootFilter == null && clause.path.segments.none { it is NbtSegment.Filter })
                is ExecuteClause.IfPredicate -> {
                    val inline = clause.parsed != null
                    val node = clause.parsed ?: predicates[resourceId(clause.raw)]
                    references(MirJsonInspectors.references(node), record = inline)
                    if (!MirJsonInspectors.isInspectablePredicate(node, allowExecutor = true)) unknown = true
                }
                is ExecuteClause.StoreScore -> score(clause.score, read = false, write = true)
                is ExecuteClause.StoreNbt -> nbt(clause.location, read = false, write = true)
                is ExecuteClause.OpaqueClause -> {
                    val leader = clause.tokens.firstOrNull()
                    if (leader == "summon") changesEntityAvailability = true
                    val condition = clause.tokens.getOrNull(1)
                    val test = leader == "if" || leader == "unless"
                    if (!(leader in contextModifiers || test && condition in frameIndependentConditions) ||
                        clause.tokens.any { "$(" in it }) unknown = true
                    if (test && condition == "function") clause.tokens.getOrNull(2)?.let(::call)
                }
                is ExecuteClause.As, is ExecuteClause.IfEntity -> Unit
            }
        }

        private fun opaque(op: MirInstruction.Opaque, observesResult: Boolean) {
            if (op.isMacro) {
                val body = op.macroBody
                if (body is MirInstruction.Opaque && MirCodec.tokenize(body.text).firstOrNull() == "say") return
                val tokens = MirCodec.tokenize(op.text)
                // An owned macro can supply the field path, while the entity and copied source stay fixed.
                if (tokens.take(4) == listOf("\$data", "modify", "entity", "@s") &&
                    tokens.getOrNull(4)?.matches(macroField) == true && tokens.size == 10 &&
                    tokens.subList(5, 8) == listOf("set", "from", "storage") && tokens.drop(8).none { "$(" in it }) {
                    val source = NbtPathParser.parse(tokens[9])
                    if (source != null && top.mcfpp.api.resources.PackResources.validId(tokens[8])) {
                        nbt(MirLocation.Nbt(MirLocation.NbtTarget.Storage(StorageId.normalize(tokens[8])), source), read = true)
                        nbt(MirLocation.Nbt(MirLocation.NbtTarget.Entity("@s"), NbtPath(segments = emptyList())),
                            read = observesResult, write = true)
                        return
                    }
                }
                if (body != null && (body !is MirInstruction.Opaque || !body.isMacro)) inspect(body, observesResult)
                unknown = true
                return
            }
            val tokens = MirCodec.tokenize(op.text)
            val first = tokens.firstOrNull()?.removePrefix("minecraft:")
            if (first in entityAvailabilityCommands) changesEntityAvailability = true
            // These commands are frame independent but can change values read through entity NBT.
            val entityWrite = when {
                first == "tag" && tokens.getOrNull(2) in tagMutations -> tokens.getOrNull(1)
                first in experienceCommands && tokens.getOrNull(1) in experienceMutations -> tokens.getOrNull(2)
                first == "ride" -> tokens.getOrNull(1)
                else -> null
            }
            if (entityWrite != null) nbt(
                MirLocation.Nbt(MirLocation.NbtTarget.Entity(entityWrite), NbtPath(segments = emptyList())),
                read = false, write = true,
            )
            if (first == null || first in frameIndependentCommands) return
            if (first == "data" && tokens.size == 5 && tokens[1] == "merge" && tokens[2] == "entity" &&
                "$(" !in tokens[3] && tokens[4].startsWith('{')) {
                val target = MirLocation.Nbt(MirLocation.NbtTarget.Entity(tokens[3]), NbtPath(segments = emptyList()))
                nbt(target, read = true, write = true)
                literal(tokens[4])
                return
            }
            if (first == "scoreboard") {
                val group = tokens.getOrNull(1)
                val action = tokens.getOrNull(2)
                if (group == "objectives" && action in setOf("add", "remove", "modify", "setdisplay")) {
                    val objective = tokens.getOrNull(if (action == "setdisplay") 4 else 3)
                    if (objective != null) counts?.objectives?.merge(objective, 1, Int::plus)
                    if (action == "add" && tokens.getOrNull(4) == "dummy") return
                }
                if (group == "players") {
                    val offset = if (action == "display") 4 else 3
                    val holder = tokens.getOrNull(offset)
                    val objective = tokens.getOrNull(offset + 1)
                    if (action == "reset" && tokens.size == 5 && holder != null && objective != null) {
                        score(MirLocation.Score(holder, objective), read = observesResult, write = true)
                        return
                    }
                    if (holder != null && objective != null) score(MirLocation.Score(holder, objective), read = true)
                    if (action == "list" || holder != null && (holder == "*" || action == "reset" && objective == null)) {
                        counts?.broadScores?.merge(objective ?: "*", 1, Int::plus)
                        wildcardObjectives += objective ?: "*"
                    }
                }
            }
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
        val contextModifiers = setOf("align", "anchored", "at", "in", "on", "summon", "positioned", "rotated", "facing")
        val conditionKeywords = setOf("if", "unless")
        val embeddedFunctionCommand = Regex("""\bfunction\s+(#?[a-z0-9_.:/-]+)""")
        val macroField = Regex("\\$\\([a-zA-Z0-9_]+\\)")
        val frameIndependentCommands = setOf("say", "summon", "tp", "teleport", "xp", "experience", "kill", "tag", "ride")
        val entityAvailabilityCommands = setOf("summon", "kill", "tp", "teleport", "ride")
        val experienceCommands = setOf("xp", "experience")
        val experienceMutations = setOf("add", "set")
        val tagMutations = setOf("add", "remove")
        val frameIndependentConditions = setOf("biome", "block", "blocks", "dimension", "loaded", "items")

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
