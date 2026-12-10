package top.mcfpp.optimization.mir

import top.mcfpp.analysis.Presence

/** Forward a single-use return transport into its destination before popping the callee frame. */
internal object MirFrameReturnCopies {
    private val result = frameMember(0, "return")
    private val stack = NbtPath(segments = listOf(NbtSegment.Field("stack_frame")))

    private data class Transfer(
        val call: Int, val copy: Int, val use: Int,
        val callee: String, val temporary: MirLocation.FrameSlot, val replacement: MirInstruction,
    )

    fun forwardProvenReturns(
        functions: Map<String, List<MirStatement>>, macros: Map<String, String>,
        existingAnalysis: MirAnalysis? = null,
    ): Map<String, List<MirStatement>> {
        val producers = functions.filterValues(MirCopyPropagationStorage::writesFrameReturn).keys
        if (producers.isEmpty()) return functions
        val analysis = existingAnalysis ?: MirAnalysis(functions, macros)
        var changed = false
        val rewritten = functions.mapValues { (_, body) ->
            val matches = transfers(body, analysis).filter { it.callee in producers }
            if (matches.isEmpty()) body else {
                changed = true
                rewrite(body, matches)
            }
        }
        return if (changed) rewritten else functions
    }

    fun run(program: LinkedMirProgram, writable: Set<String>, privateHelpers: Set<String>, framed: Set<String>) {
        val analysis = program.analysis
        val candidates = writable.intersect(program.ids).mapNotNull { id ->
            val matches = transfers(program.bodies.getValue(id), analysis)
            if (matches.isEmpty()) null else id to matches
        }.toMap()
        val entries = MirStorageFacts.forEntries(program, privateHelpers, framed, candidates.keys.toList(), followFramed = true)
        val producers = mutableMapOf<String, Boolean>()
        for ((id, matches) in candidates) {
            val body = program.bodies.getValue(id)
            val facts = entries.getValue(id)
            var index = 0
            val safe = matches.filter { transfer ->
                while (index < transfer.call) facts.advance(body[index++])
                producers.getOrPut(transfer.callee) {
                    program.bodies[transfer.callee]?.let(MirCopyPropagationStorage::writesFrameReturn) == true
                } || facts.presence(transfer.temporary) == Presence.Absent &&
                    facts.hasCompoundParent(transfer.temporary) &&
                    analysis.checkFrameIsolation(transfer.callee, unusedMember = transfer.temporary.tail.firstField(),
                        checkFrameDepth = false, allowContextModifiers = true, allowKnownMacroArguments = true,
                        requireBalancedFrames = true)
            }
                if (safe.isNotEmpty()) program.replace(id, rewrite(body, safe))
        }
    }

    private fun transfers(body: List<MirStatement>, analysis: MirAnalysis): List<Transfer> = buildList {
        if (body.none { it.op == MirInstruction.Frame(false) }) return@buildList
        val code = body.indices.filter { body[it].isExecutable() }
        for (index in 3 until code.size) {
            val (call, copy, pop, use) = code.subList(index - 3, index + 1)
            if (body[pop].op != MirInstruction.Frame(false)) continue
            val snapshot = body[copy].op as? MirInstruction.DataModify ?: continue
            val temporary = snapshot.target.frameSlot()?.takeIf { it.frame == 1 } ?: continue
            val name = temporary.tail.fixedFieldChain()?.singleOrNull() ?: continue
            if (snapshot.mode != DataModifyMode.SET || !name.isTemporaryHolder() ||
                analysis.exactFrameFieldCounts[name] != 2 ||
                (snapshot.source as? DataSource.From)?.location?.frameSlot() != result) continue
            val invoke = (body[call].op as? MirInstruction.Call)?.takeIf(MirReferenceCalls::plainCall) ?: continue
            val replacement = beforePop(body[use].op, temporary.copy(frame = 0)) ?: continue
            add(Transfer(call, copy, use, StorageId.normalize(invoke.target), temporary, replacement))
        }
    }

    private fun rewrite(body: List<MirStatement>, transfers: List<Transfer>): List<MirStatement> {
        if (transfers.isEmpty()) return body
        val commands = body.toMutableList()
        for (transfer in transfers.asReversed()) {
            val use = body[transfer.use]
            commands[transfer.copy] = use.copy(op = transfer.replacement).withMetadataFrom(body[transfer.copy])
            commands.removeAt(transfer.use)
        }
        return commands
    }

    private fun beforePop(op: MirInstruction, temporary: MirLocation.FrameSlot): MirInstruction? {
        return when (op) {
            is MirInstruction.DataModify -> {
                val source = op.source as? DataSource.From ?: return null
                if (source.location.frameSlot() != temporary) return null
                val address = op.target.nbtAddress() ?: return null
                if (!MirStorageDefinitions.fixedStorage(op.target)) return null
                val slot = op.target.frameSlot()
                if (address.target == MirLocation.NbtTarget.Storage(SYSTEM_STORAGE) && address.path.overlaps(stack) &&
                    (slot == null || slot.frame < 0 || slot.tail.segments.isEmpty())) return null
                val target = slot?.copy(frame = slot.frame + 1) ?: op.target
                op.copy(target = target, source = DataSource.From(result))
            }
            is MirInstruction.Execute -> {
                val store = op.clauses.singleOrNull() as? ExecuteClause.StoreScore ?: return null
                val get = op.body as? MirInstruction.DataGet ?: return null
                if (store.kind != StoreKind.RESULT || !MirStorageDefinitions.fixedScore(store.score) ||
                    get.target.frameSlot() != temporary) return null
                op.copy(body = get.copy(target = result))
            }
            else -> null
        }
    }
}
