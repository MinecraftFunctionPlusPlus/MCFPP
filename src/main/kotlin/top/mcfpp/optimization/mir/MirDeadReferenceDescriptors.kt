package top.mcfpp.optimization.mir

import top.mcfpp.command.CommandTag

internal object MirDeadReferenceDescriptors {
    fun run(program: LinkedMirProgram) {
        val candidates = program.bodies.mapNotNull { (owner, body) ->
            val writes = body.mapIndexedNotNull { index, statement ->
                if (CommandTag.REFERENCE_DESCRIPTOR_ASSIGNMENT !in statement.tags) return@mapIndexedNotNull null
                val write = statement.op as? MirInstruction.DataModify ?: return@mapIndexedNotNull null
                val slot = write.target.frameSlot() ?: return@mapIndexedNotNull null
                val member = slot.tail.fixedFieldChain()?.singleOrNull() ?: return@mapIndexedNotNull null
                if (slot.frame == 0 && write.mode == DataModifyMode.SET && write.source is DataSource.Value)
                    index to member else null
            }.toMap()
            if (writes.isEmpty()) null else owner to writes
        }.toMap()
        if (candidates.isEmpty()) return

        val analysis = program.analysis
        val observed = mutableSetOf<String>()
        val frame = NbtPath(segments = listOf(NbtSegment.Field("stack_frame")))
        fun observe(location: MirLocation): Boolean {
            val address = location.nbtAddress() ?: return true
            if (address.target != MirLocation.NbtTarget.Storage(SYSTEM_STORAGE) || !frame.overlaps(address.path)) return true
            val member = address.frameSlot()?.tail?.firstField() ?: return false
            observed += member
            return true
        }

        for (effect in analysis.resourceEffects) if (effect.unknown || !effect.nbtReads.all(::observe)) return
        val unknown = mutableSetOf<String>()
        for ((id, effects) in analysis.instructionEffects) {
            val body = program.bodies.getValue(id)
            for ((index, effect) in effects.withIndex()) {
                val op = body[index].op
                if (effect.unknown || effect.dynamicCallPrefixes.isNotEmpty() || effect.calledTargets.any { it !in program.ids })
                    unknown += id
                val guard = (op as? MirInstruction.Execute)?.clauses?.filterIsInstance<ExecuteClause.IfData>().orEmpty()
                val presenceChecks = guard.filter {
                    it.target == MirLocation.NbtTarget.Storage(SYSTEM_STORAGE) &&
                        (it.path == frame || it.path.asFrameSlot()?.second?.segments?.isEmpty() == true)
                }.map { MirLocation.Nbt(it.target, it.path).frameSlot() ?: MirLocation.Nbt(it.target, it.path) }.toSet()
                // An existence test does not read the fields of the container. Keep a genuine
                // read of that container if the action also reads it.
                val reads = if (presenceChecks.isEmpty()) effect.nbtReads else
                    effect.nbtReads - presenceChecks + analysis.effects((op as MirInstruction.Execute).body).nbtReads
                if (!reads.all(::observe)) return
                val initializesStack = op is MirInstruction.DataModify && op.target == MirLocation.Nbt(
                    MirLocation.NbtTarget.Storage(SYSTEM_STORAGE), frame) &&
                    op.mode == DataModifyMode.SET && op.source == DataSource.Value("[]")
                val writes = if (initializesStack || op is MirInstruction.Frame || index in candidates[id].orEmpty())
                    emptySet() else effect.nbtWrites
                // The initializer can also appear under the stack presence guard.
                val conditionalInit = (op as? MirInstruction.Execute)?.body as? MirInstruction.DataModify
                val isStackSetup = conditionalInit != null && conditionalInit.target == MirLocation.Nbt(MirLocation.NbtTarget.Storage(SYSTEM_STORAGE), frame) &&
                    conditionalInit.mode == DataModifyMode.SET && conditionalInit.source == DataSource.Value("[]")
                if (!isStackSetup && !writes.all(::observe)) return
            }
        }

        val blocked = analysis.callersOf(unknown)
        for ((owner, writes) in candidates) {
            if (owner in blocked) continue
            program.replace(owner, program.bodies.getValue(owner).filterIndexed { index, _ ->
                val member = writes[index]
                member == null || member in observed
            })
        }
    }
}
