package top.mcfpp.optimization.mir

internal data class MirSite(val owner: String, val index: Int)
internal data class StaticFrameObservers(val readers: Map<String, Set<MirSite>>, val hasBroadRead: Boolean)

/** Reaching writes for a fixed NBT address within a command body. */
internal class MirStorageDefinitions(private val body: List<MirStatement>, private val analysis: MirAnalysis) {
    private fun op(index: Int) = body[index].op

    fun canCross(
        index: Int, stable: Collection<MirLocation.Nbt>, unobserved: MirLocation.Nbt? = null,
        stableScores: Set<MirLocation.Score> = emptySet(),
    ): Boolean {
        val op = op(index)
        if (op.returns()) return false
        fun preserves(effect: MirEffects, reads: Set<MirLocation>): Boolean = !effect.shiftsFrames &&
            (unobserved == null || reads.none { overlaps(it, unobserved) }) &&
            effect.nbtWrites.none { write -> stable.any { overlaps(write, it) } } &&
            stableScores.none { score -> "*" in effect.wildcardScoreObjectives || score.objective in effect.wildcardScoreObjectives ||
                effect.scoreWrites.any { it.objective == score.objective && (it.player == score.player || it.isSelectorOrWildcard) }
            }
        val direct = analysis.effects(op)
        if (direct.calledTargets.isEmpty()) {
            return !direct.unknown && direct.dynamicCallPrefixes.isEmpty() && preserves(direct, analysis.storageReads(op))
        }
        return analysis.allEffectsMatch(op) { preserves(it, it.nbtReads) }
    }

    fun resetBefore(index: Int, address: MirLocation.Nbt): Int? =
        (index - 1 downTo 0).firstOrNull { resets(it, address) }

    fun freshBefore(index: Int, address: MirLocation.Nbt): Int? {
        for (previous in index - 1 downTo 0) {
            if (resets(previous, address)) return previous
            if (!canCross(previous, listOf(address))) return null
        }
        return null
    }

    fun definitionBefore(index: Int, address: MirLocation.Nbt): Int? {
        for (previous in index - 1 downTo 0) {
            val write = op(previous) as? MirInstruction.DataModify
            if (write?.target?.nbtAddress() == address && write.mode == DataModifyMode.SET) return previous
            if (!canCross(previous, listOf(address))) return null
        }
        return null
    }

    fun resets(index: Int, address: MirLocation.Nbt): Boolean {
        val write = op(index) as? MirInstruction.DataModify ?: return false
        val target = write.target.nbtAddress() ?: return false
        // A literal replacement kills old children even if the command reports an unchanged value.
        return write.mode == DataModifyMode.SET && write.source is DataSource.Value &&
            target.target == address.target && fixed(target.path) && target.path.isPrefixOf(address.path)
    }

    companion object {
        fun overlaps(left: MirLocation, right: MirLocation): Boolean {
            val address = right.nbtAddress() ?: return false
            return overlaps(left, address)
        }

        fun overlaps(location: MirLocation, address: MirLocation.Nbt): Boolean {
            val other = location.nbtAddress() ?: return false
            if (other.target != address.target) {
                val left = other.target as? MirLocation.NbtTarget.Storage
                val right = address.target as? MirLocation.NbtTarget.Storage
                val alias = when {
                    left != null && right != null -> {
                        if ("$(" in left.storage || "$(" in right.storage) return true
                        StorageId.normalize(left.storage) == StorageId.normalize(right.storage)
                    }
                    other.target is MirLocation.NbtTarget.Entity && address.target is MirLocation.NbtTarget.Entity -> return true
                    other.target is MirLocation.NbtTarget.Block && address.target is MirLocation.NbtTarget.Block -> return true
                    else -> false
                }
                if (!alias) return false
            }
            if (other.path.rootFilter != null || address.path.rootFilter != null) return true
            // Negative indices can name the same element as a forward index.
            if (other.path.segments.any { it is NbtSegment.Index && it.index < 0 } ||
                address.path.segments.any { it is NbtSegment.Index && it.index < 0 }) return true
            return other.path.overlaps(address.path)
        }

        fun fixed(path: NbtPath): Boolean = path.rootFilter == null && path.segments.all {
            it is NbtSegment.Field && "$(" !in it.name || it is NbtSegment.Index && it.index >= 0
        }

        fun fixedStorage(location: MirLocation): Boolean {
            val nbt = location.nbtAddress() ?: return false
            val target = nbt.target as? MirLocation.NbtTarget.Storage ?: return false
            return "$(" !in target.storage && fixed(nbt.path)
        }

        fun fixedScore(score: MirLocation.Score): Boolean =
            !score.isSelectorOrWildcard && "$(" !in score.player && "$(" !in score.objective

        val STATIC_FRAME_STORAGE = MirLocation.NbtTarget.Storage("mcfpp:frames")

        fun staticFrameObservers(
            analysis: MirAnalysis,
            bodies: Map<String, List<MirStatement>>,
            frames: Set<String>,
            ignoredOwnerFrames: Map<String, String> = emptyMap(),
            onlyReturnPath: Boolean = false,
        ): StaticFrameObservers {
            val readers = mutableMapOf<String, MutableSet<MirSite>>()
            var hasBroadRead = analysis.resourceEffects.any { effect ->
                effect.nbtReads.any { it.nbtAddress()?.target == STATIC_FRAME_STORAGE }
            }
            for ((owner, effects) in analysis.instructionEffects) {
                val body = bodies.getValue(owner)
                for ((index, effect) in effects.withIndex()) {
                    val op = body[index].op
                    if (effect.unknown && mayAccessStorageOpaque(op, STATIC_FRAME_STORAGE.storage)) hasBroadRead = true
                    for (read in analysis.storageReads(op)) {
                        val address = read.nbtAddress()?.takeIf { it.target == STATIC_FRAME_STORAGE } ?: continue
                        val frame = address.path.firstField()
                        if (frame == null) hasBroadRead = true
                        else if (frame != ignoredOwnerFrames[owner] && frame in frames &&
                            (!onlyReturnPath || address.path.overlaps(
                                NbtPath(segments = listOf(NbtSegment.Field(frame), NbtSegment.Field("return")))
                            ))
                        ) {
                            readers.getOrPut(frame) { linkedSetOf() }.add(MirSite(owner, index))
                        }
                    }
                }
            }
            return StaticFrameObservers(readers, hasBroadRead)
        }

        private fun hasDynamicStorage(location: MirLocation): Boolean =
            (location.nbtAddress()?.target as? MirLocation.NbtTarget.Storage)?.let { "$(" in it.storage } == true

        private fun mayAccessStorageOpaque(op: MirInstruction, storage: String): Boolean = when (op) {
            is MirInstruction.Opaque -> {
                MirCodec.tokenize(op.text).any { storage in it } ||
                    op.macroBody?.let { mayAccessStorageOpaque(it, storage) } == true
            }
            is MirInstruction.Execute -> op.clauses.any { clause ->
                when (clause) {
                    is ExecuteClause.OpaqueClause -> clause.tokens.any { storage in it }
                    is ExecuteClause.IfData -> (clause.target as? MirLocation.NbtTarget.Storage)?.let { "$(" in it.storage } == true
                    is ExecuteClause.IfPredicate -> storage in clause.raw
                    else -> false
                }
            } || mayAccessStorageOpaque(op.body, storage)
            is MirInstruction.ReturnRun -> mayAccessStorageOpaque(op.body, storage)
            is MirInstruction.Call -> op.withClause?.let { storage in it || "$(" in it } == true
            is MirInstruction.DataGet -> hasDynamicStorage(op.target)
            is MirInstruction.DataRemove -> hasDynamicStorage(op.target)
            is MirInstruction.DataModify -> hasDynamicStorage(op.target) || when (val source = op.source) {
                is DataSource.From -> hasDynamicStorage(source.location)
                is DataSource.StringSlice -> hasDynamicStorage(source.location)
                is DataSource.Value -> storage in source.snbt
                is DataSource.Compute -> storage in source.expr
            }
            is MirInstruction.Compute -> storage in op.value.expr
            is MirInstruction.Tellraw -> storage in op.payload
            is MirInstruction.Frame -> storage in op.initialCompound
            else -> false
        }
    }
}

internal fun MirInstruction.returns(): Boolean = when (this) {
    is MirInstruction.Call -> returning
    is MirInstruction.Tellraw -> returning
    is MirInstruction.Execute -> body.returns()
    is MirInstruction.Return, is MirInstruction.ReturnRun -> true
    is MirInstruction.Opaque -> MirCodec.tokenize(text).firstOrNull() in setOf("return", "minecraft:return")
    else -> false
}

internal fun MirInstruction.Execute.loadsStorageScore(): Boolean {
    val store = clauses.singleOrNull() as? ExecuteClause.StoreScore ?: return false
    val get = body as? MirInstruction.DataGet ?: return false
    val address = get.target.nbtAddress() ?: return false
    val target = address.target as? MirLocation.NbtTarget.Storage ?: return false
    return store.kind == StoreKind.RESULT && MirStorageDefinitions.fixedScore(store.score) && "$(" !in target.storage
}
