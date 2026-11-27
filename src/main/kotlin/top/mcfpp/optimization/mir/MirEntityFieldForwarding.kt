package top.mcfpp.optimization.mir

import top.mcfpp.optimization.mir.ExecuteClause.*
import top.mcfpp.optimization.mir.MirInstruction.*
import top.mcfpp.optimization.mir.MirLocation.Nbt
import top.mcfpp.optimization.mir.MirLocation.NbtTarget.Entity
import top.mcfpp.optimization.mir.MirLocation.NbtTarget.Storage
import top.mcfpp.optimization.mir.MirLocation.Score

internal object MirEntityFieldForwarding {
    private val uuid = Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
    private val self = Entity("@s")
    private val thrower = NbtPath(segments = listOf(NbtSegment.Field("Thrower")))
    private val frames = NbtPath(segments = listOf(NbtSegment.Field("stack_frame")))
    private val origin = OpaqueClause(listOf("on", "origin"))
    private val fieldPrefix = listOf("data", "mcfpp")

    private data class Binding(val entity: Nbt, val storage: Nbt)
    private data class EntityIntFieldPostcondition(val path: NbtPath, val score: Score)
    private data class OriginCall(
        val index: Int,
        val carrier: Entity,
        val fields: MutableMap<NbtPath, EntityIntFieldPostcondition>,
    )
    private data class Load(val path: NbtPath, val store: ExecuteClause) {
        fun forward(source: Score): MirInstruction = when (store) {
            is StoreScore -> ScoreOp(store.score, "=", source)
            else -> Execute(listOf(store), ScoreGet(source))
        }
    }

    fun run(program: LinkedMirProgram, writable: Set<String>, entityMethods: Set<String>): Set<String> {
        val analysis = program.analysis
        val changed = linkedSetOf<String>()
        for (id in writable) {
            val body = program.bodies[id] ?: continue
            val bindings = eliminateThrowerStores(body, analysis)
            val forwarded = forwardLocalLoads(bindings, analysis, id in entityMethods)
            if (body.size != forwarded.size || body.indices.any { body[it] !== forwarded[it] }) {
                program.replace(id, forwarded)
                changed += id
            }
        }
        val summaries = program.bodies.mapValues { (id, body) -> summarize(id, body, analysis) }
            .filterValues { it.isNotEmpty() }
        if (summaries.isEmpty()) return changed
        for (id in writable) {
            val body = program.bodies[id] ?: continue
            val forwarded = forwardOriginLoads(body, analysis, summaries) ?: continue
            program.replace(id, forwarded)
            changed += id
        }
        return changed
    }

    private fun eliminateThrowerStores(body: List<MirStatement>, analysis: MirAnalysis): List<MirStatement> = buildList {
        val bindings = mutableMapOf<Entity, Binding>()
        for (statement in body) {
            val op = statement.op
            val binding = throwerBinding(op)
            val carrier = binding?.entity?.target as? Entity
            if (carrier != null && bindings[carrier] == binding) continue
            if (op.endsBlock() || op is Frame) bindings.clear()
            else bindings.values.removeAll { available ->
                !analysis.allEffectsMatch(op) { effect ->
                    !effect.changesEntityAvailability &&
                        (!effect.shiftsFrames || available.storage.target != Storage(SYSTEM_STORAGE) ||
                            !available.storage.path.overlaps(frames)) &&
                        effect.nbtWrites.none { write ->
                            write.hitsStorage(available.storage) || write.hitsThrower(available.entity)
                        }
                }
            }
            if (carrier != null) bindings[carrier] = binding
            add(statement)
        }
    }

    private fun throwerBinding(op: MirInstruction): Binding? {
        if (op !is DataModify || op.mode != DataModifyMode.SET) return null
        val target = op.target.nbtAddress() ?: return null
        val carrier = (target.target as? Entity)?.fixedCarrier() ?: return null
        if (target.path != thrower) return null
        val source = (op.source as? DataSource.From)?.location?.fixedStorage() ?: return null
        return Binding(Nbt(carrier, thrower), source)
    }

    private fun forwardLocalLoads(
        body: List<MirStatement>, analysis: MirAnalysis, hasEntityReceiver: Boolean,
    ): List<MirStatement> = buildList {
        val defined = hashSetOf<Score>()
        val fields = mutableMapOf<NbtPath, Score>()
        for (statement in body) {
            val op = statement.op
            val load = entityLoad(op)
            val source = load?.let { fields[it.path] }
            val rewritten = if (source != null) load.forward(source) else op
            val effect = analysis.effects(rewritten)
            if (effect.isBarrier() || op.endsBlock() || effect.calledTargets.isNotEmpty()) {
                fields.clear()
                defined.clear()
            } else {
                val definition = rewritten.definesScore(defined)
                val store = if (hasEntityReceiver) entityStore(op) else null
                if (op.changesContext()) fields.clear()
                else fields.entries.removeAll { (path, score) ->
                    effect.writes(score) || effect.writesEntityPath(path)
                }
                defined.removeAll { effect.writes(it) }
                if (definition != null) defined += definition
                if (store != null && store.score in defined) fields[store.path] = store.score
                // An identical fixed-path read has the same command result even if the field is absent.
                val target = (load?.store as? StoreScore)?.score
                if (load != null && target == definition && target != null) fields[load.path] = target
            }
            add(if (rewritten == op) statement else statement.copy(op = rewritten))
        }
    }

    private fun summarize(id: String, body: List<MirStatement>, analysis: MirAnalysis): Map<NbtPath, EntityIntFieldPostcondition> {
        val fields = mutableMapOf<NbtPath, EntityIntFieldPostcondition>()
        val defined = hashSetOf<Score>()
        val readBeforeDefinition = hashSetOf<Score>()
        for ((index, statement) in body.withIndex()) {
            val op = statement.op
            val effect = analysis.instructionEffects.getValue(id)[index]
            if (effect.isBarrier() || effect.shiftsFrames || effect.calledTargets.isNotEmpty() ||
                op.endsBlock() || op.changesContext() || effect.nbtWrites.any {
                    val address = it.nbtAddress()
                    address?.target != self || !address.path.isManagedField()
                }) return emptyMap()
            fields.values.removeAll { effect.writes(it.score) || effect.writesEntityPath(it.path) }
            effect.scoreReads.filterTo(readBeforeDefinition) { it !in defined }
            val definition = op.definesScore(defined)
            if (definition != null) defined += definition
            val store = entityStore(op) ?: continue
            val score = store.score
            if (score in defined && score !in readBeforeDefinition) fields[store.path] = store
        }
        return fields.filterValues { (_, score) ->
            // Resetting a skipped call's scratch score must be invisible outside the callee.
            score.player.isTemporaryHolder() && !analysis.hasBroadScoreAccess(score.objective) &&
                analysis.exactScoreHolderCounts[score.player] == analysis.scoreHolderCount(id, score.player) &&
                analysis.resourceEffects.none { it.reads(score) }
        }
    }

    private fun forwardOriginLoads(
        body: List<MirStatement>,
        analysis: MirAnalysis,
        summaries: Map<String, Map<NbtPath, EntityIntFieldPostcondition>>,
    ): List<MirStatement>? {
        var pending: OriginCall? = null
        val defaults = mutableMapOf<Nbt, Int>()
        val zeroScores = hashSetOf<Score>()
        val initializers = mutableMapOf<Int, MutableSet<Score>>()
        val output = body.toMutableList<MirStatement?>()
        for ((index, statement) in body.withIndex()) {
            val op = statement.op
            val effect = analysis.effects(op)
            val selection = originBody(op)
            val call = pending
            if (selection != null && call?.carrier == selection.first) {
                val load = entityLoad(selection.second)
                val field = load?.let { call.fields[it.path] }
                if (load != null && field != null) {
                    val default = when (val store = load.store) {
                        is StoreNbt -> defaults[store.location.fixedStorage()]
                        // A store inside the origin context is skipped when the origin is missing.
                        is StoreScore -> index.takeIf { store.score in zeroScores }
                        else -> null
                    }
                    if (default != null) {
                        initializers.getOrPut(call.index) { linkedSetOf() }.add(field.score)
                        output[index] = statement.copy(op = load.forward(field.score)).let {
                            if (default == index) it else it.withMetadataFrom(body[default])
                        }
                        if (default != index) output[default] = null
                        call.fields.remove(load.path)
                    }
                }
            }

            if (op.endsBlock()) {
                pending = null
                defaults.clear()
                zeroScores.clear()
                continue
            }
            if (call != null) {
                call.fields.values.removeAll { (path, score) ->
                    !analysis.allEffectsMatch(op) { e ->
                        !e.changesEntityAvailability && !e.shiftsFrames && !e.writes(score) && !e.reads(score) &&
                            !e.writesEntityPath(path)
                    }
                }
                defaults.keys.removeAll { dst ->
                    !analysis.allEffectsMatch(op) { e ->
                        !e.shiftsFrames && (e.nbtReads + e.nbtWrites).none { it.hitsStorage(dst) }
                    }
                }
                (op as? DataModify)?.takeIf { it.mode == DataModifyMode.SET && it.source == DataSource.Value("0") }
                    ?.target?.fixedStorage()?.let { defaults[it] = index }
            }
            if (effect.isBarrier()) zeroScores.clear()
            else zeroScores.removeAll { score -> !analysis.allEffectsMatch(op) { !it.writes(score) } }
            if (op is ScoreSet && op.value == 0 && op.target.isFixed()) zeroScores += op.target

            val target = selection?.second as? Call
            val summary = target?.takeIf { it.withClause == null && !it.returning }
                ?.let { summaries[StorageId.normalize(it.target)] }
            if (summary != null) {
                pending = OriginCall(index, selection.first, summary.toMutableMap())
                defaults.clear()
            } else if (call?.fields?.isEmpty() == true) {
                pending = null
                defaults.clear()
            }
        }
        if (initializers.isEmpty()) return null
        return buildList {
            for ((index, statement) in output.withIndex()) {
                for (score in initializers[index].orEmpty()) add(body[index].copy(op = ScoreSet(score, 0)))
                if (statement != null) add(statement)
            }
        }
    }

    private fun originBody(op: MirInstruction): Pair<Entity, MirInstruction>? {
        if (op !is Execute) return null
        val carrier = (op.clauses.firstOrNull() as? As)?.let { Entity(it.target).fixedCarrier() } ?: return null
        if (op.clauses.getOrNull(1) != origin) return null
        val rest = op.clauses.drop(2)
        return carrier to if (rest.isEmpty()) op.body else Execute(rest, op.body)
    }

    private fun entityStore(op: MirInstruction): EntityIntFieldPostcondition? {
        if (op !is Execute) return null
        val store = op.clauses.singleOrNull() as? StoreNbt ?: return null
        val target = store.location.nbtAddress() ?: return null
        val score = (op.body as? ScoreGet)?.target ?: return null
        // Template fields preserve the int tag. Native NBT fields may coerce or reject the write.
        if (!store.isIntResult() || target.target != self || !target.path.isManagedField() ||
            !score.isFixed()) return null
        return EntityIntFieldPostcondition(target.path, score)
    }

    private fun entityLoad(op: MirInstruction): Load? {
        if (op !is Execute) return null
        val read = op.body as? DataGet ?: return null
        val source = read.target.nbtAddress() ?: return null
        if (read.scale != "1" || source.target != self || !source.path.isFixed()) return null
        val store = op.clauses.singleOrNull()
        return when {
            store is StoreNbt && store.isIntResult() && store.location.fixedStorage() != null -> Load(source.path, store)
            store is StoreScore && store.kind == StoreKind.RESULT && store.score.isFixed() -> Load(source.path, store)
            else -> null
        }
    }

    private fun MirInstruction.definesScore(defined: Set<Score>): Score? = when (this) {
        is ScoreSet -> target
        is ScoreAdd -> target
        is ScoreOp -> target.takeIf { op == "=" && source in defined }
        is Execute -> (clauses.singleOrNull() as? StoreScore)?.score?.takeIf {
            body is DataGet || body is ScoreGet
        }
        else -> null
    }?.takeIf { it.isFixed() }

    private fun MirInstruction.endsBlock(): Boolean = when (this) {
        is Return, is ReturnRun -> true
        is Call -> returning
        is Tellraw -> returning
        is Execute -> body.endsBlock()
        else -> false
    }

    private fun MirInstruction.changesContext(): Boolean = this is Execute && (clauses.any {
        it is As || it is OpaqueClause && it.tokens.firstOrNull() !in setOf("if", "unless")
    } || body.changesContext())

    private fun MirEffects.isBarrier() = unknown || dynamicCallPrefixes.isNotEmpty() || changesEntityAvailability
    private fun MirEffects.writes(score: Score) = score in scoreWrites || score.isBroadIn(this)
    private fun MirEffects.reads(score: Score) = score in scoreReads || score.isBroadIn(this)
    private fun Score.isBroadIn(effect: MirEffects) =
        objective in effect.wildcardScoreObjectives || "*" in effect.wildcardScoreObjectives

    private fun MirEffects.writesEntityPath(path: NbtPath) = nbtWrites.any {
        val address = it.nbtAddress()
        // Native NBT writes may also change entity availability or its origin relation.
        address?.target is Entity && (!address.path.isManagedField() || address.path.mayOverlap(path))
    }

    private fun MirLocation.hitsThrower(target: Nbt): Boolean {
        val address = nbtAddress() ?: return false
        val entity = address.target as? Entity ?: return false
        val fixed = entity.fixedCarrier()
        return (fixed == null || fixed == target.target) &&
            (address.path.mayOverlap(target.path) || !address.path.isManagedField() && address.path != thrower)
    }

    private fun MirLocation.hitsStorage(target: Nbt): Boolean {
        val address = nbtAddress() ?: return false
        val storage = address.target as? Storage ?: return false
        return Storage(StorageId.normalize(storage.storage)) == target.target && address.path.mayOverlap(target.path)
    }

    // An element removal can shift later indexes. Filters can also depend on sibling values.
    private fun NbtPath.mayOverlap(fixed: NbtPath) = rootFilter != null || segments.any { it is NbtSegment.Filter } ||
        overlaps(fixed) || (segments.any { it is NbtSegment.Index } && copy(segments = segments.map {
            if (it is NbtSegment.Index) NbtSegment.AllElements else it
        }).overlaps(fixed))

    private fun MirLocation.fixedStorage(): Nbt? {
        val address = nbtAddress() ?: return null
        val storage = address.target as? Storage ?: return null
        if ("$(" in storage.storage || !address.path.isFixed()) return null
        return address.copy(target = Storage(StorageId.normalize(storage.storage)))
    }

    private fun NbtPath.isFixed() = rootFilter == null && segments.isNotEmpty() &&
        segments.all { it is NbtSegment.Field || it is NbtSegment.Index }
    private fun NbtPath.isManagedField() = fixedFieldChain()?.let { it.size == 4 && it.take(2) == fieldPrefix } == true
    private fun Entity.fixedCarrier() = target.takeIf(uuid::matches)?.let { Entity(it.lowercase()) }
    private fun Score.isFixed() = !isSelectorOrWildcard && "$(" !in player && "$(" !in objective
    private fun StoreNbt.isIntResult() = kind == StoreKind.RESULT && valueType == "int" && scale == "1"
}
