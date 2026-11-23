package top.mcfpp.optimization.mir

/** Remove an unobserved payload while keeping the native command that produced it. */
internal object MirDeadCommandResults {
    fun run(
        input: List<MirStatement>,
        registered: Set<String>,
        analysis: MirAnalysis,
        independent: Set<String>,
    ): List<MirStatement> {
        val slots = registered.mapNotNullTo(hashSetOf()) { MirCodec.callSource("with $it")?.nbtAddress() }
        if (slots.isEmpty()) return input
        val roots = slots.toMutableSet()
        val copies = input.mapNotNull { statement ->
            val write = statement.op as? MirInstruction.DataModify ?: return@mapNotNull null
            val source = (write.source as? DataSource.From)?.location?.nbtAddress() ?: return@mapNotNull null
            val slot = write.target.frameSlot() ?: return@mapNotNull null
            if (write.mode != DataModifyMode.SET || slot.tail.fixedFieldChain()?.singleOrNull()?.isTemporaryHolder() != true)
                return@mapNotNull null
            slot.address() to source
        }
        do {
            val changed = roots.addAll(copies.filter { (_, source) -> source in roots }.map { it.first })
        } while (changed)

        fun storedResult(op: MirInstruction): MirLocation.Nbt? {
            if (op !is MirInstruction.Execute || op.clauses.size != 2) return null
            val result = op.clauses[0] as? ExecuteClause.StoreNbt ?: return null
            val success = op.clauses[1] as? ExecuteClause.StoreNbt ?: return null
            if (result.kind != StoreKind.RESULT || result.valueType != "int" || result.scale != "1" ||
                success.kind != StoreKind.SUCCESS || success.valueType != "byte" || success.scale != "1") return null
            val address = result.location.nbtAddress() ?: return null
            val root = address.copy(path = address.path.copy(segments = address.path.segments.dropLast(1)))
            return root.takeIf { root in slots &&
                address.path.segments.lastOrNull() == NbtSegment.Field("result") &&
                success.location.nbtAddress() == root.copy(path = root.path.copy(segments = root.path.segments + NbtSegment.Field("success"))) }
        }

        val live = hashSetOf<MirLocation.Nbt>()
        for (statement in input) {
            val op = statement.op
            val native = storedResult(op)
            val write = op as? MirInstruction.DataModify
            val target = write?.target?.nbtAddress()
            val source = (write?.source as? DataSource.From)?.location?.nbtAddress()
            val transport = write?.mode == DataModifyMode.SET && target in roots && source in roots
            if (native == null && (transport || op is MirInstruction.Frame ||
                    op is MirInstruction.DataModify && target in slots && op.mode == DataModifyMode.SET && op.source is DataSource.Value))
                continue
            val effect = analysis.effects(if (native != null) (op as MirInstruction.Execute).body else op)
            // Native result producers may be opaque (for example summon). Their direct
            // operands still count, and unknown callees can observe the caller's frame.
            if (effect.calledTargets.any { it !in independent } || effect.dynamicCallPrefixes.isNotEmpty() ||
                effect.unknown && native == null) live += roots
            val observed = (effect.nbtReads + effect.nbtWrites).mapNotNull(MirLocation::nbtAddress)
            roots.filterTo(live) { root -> observed.any { it.target == root.target && it.path.overlaps(root.path) } }
        }
        do {
            val changed = live.addAll(copies.filter { (target, source) -> target in live && source in roots }.map { it.second })
        } while (changed)

        val dead = roots - live
        return input.mapNotNull { statement ->
            val op = statement.op
            when {
                storedResult(op) in dead -> statement.copy(op = (op as MirInstruction.Execute).body)
                op is MirInstruction.DataModify && op.target.nbtAddress() in dead -> null
                else -> statement
            }
        }
    }
}
