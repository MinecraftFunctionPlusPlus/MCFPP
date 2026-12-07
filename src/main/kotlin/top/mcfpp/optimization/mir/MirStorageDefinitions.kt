package top.mcfpp.optimization.mir

/** Reaching writes for a fixed NBT address within a command body. */
internal class MirStorageDefinitions(private val body: List<MirStatement>, private val analysis: MirAnalysis) {
    private fun op(index: Int) = body[index].op

    fun canCross(
        index: Int, stable: Collection<MirLocation.Nbt>, unobserved: MirLocation.Nbt? = null,
        stableScores: Set<MirLocation.Score> = emptySet(),
    ): Boolean {
        val op = op(index)
        if (exits(op)) return false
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
        fun overlaps(location: MirLocation, address: MirLocation.Nbt): Boolean {
            val other = location.nbtAddress() ?: return false
            if (other.target != address.target) return (other.target as? MirLocation.NbtTarget.Storage)?.storage?.contains("$(") == true
            if (other.path.rootFilter != null || address.path.rootFilter != null) return true
            // Negative indices can name the same element as a forward index.
            if (other.path.segments.any { it is NbtSegment.Index && it.index < 0 } ||
                address.path.segments.any { it is NbtSegment.Index && it.index < 0 }) return true
            return other.path.overlaps(address.path)
        }

        fun fixed(path: NbtPath): Boolean = path.rootFilter == null && path.segments.all {
            it is NbtSegment.Field && "$(" !in it.name || it is NbtSegment.Index && it.index >= 0
        }

        private fun exits(op: MirInstruction): Boolean = when (op) {
            is MirInstruction.Return, is MirInstruction.ReturnRun -> true
            is MirInstruction.Call -> op.returning
            is MirInstruction.Tellraw -> op.returning
            is MirInstruction.Execute -> exits(op.body)
            else -> false
        }
    }
}
