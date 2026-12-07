package top.mcfpp.optimization.mir

import com.alibaba.fastjson2.JSON

/** Remove dead score reads and compact redundant commands at the emitted command boundary. */
internal object MirDeadStoreAndLoad {
    fun removeDeadLoads(
        functions: Map<String, List<MirStatement>>,
        macros: Collection<String> = emptyList(),
    ): Map<String, List<MirStatement>> {
        val parsedMacros = macros.mapIndexed { index, text -> "mcfpp:dynamic/$index" to text }.toMap()
        val analysis = MirAnalysis(functions, parsedMacros)
        return functions.mapValues { (_, body) -> removeDeadLoads(body, analysis) }
    }

    fun run(program: LinkedMirProgram, ids: Set<String> = program.ids) {
        if (ids.isEmpty()) return
        val bodies = program.bodies.toMap()
        val analysis = program.analysis
        for (id in ids) {
            val body = bodies[id] ?: continue
            val live = removeDeadLoads(body, analysis)
            val compact = compact(live)
            if (!sameCommands(body, compact)) program.replace(id, compact)
        }
    }

    fun removeDeadLoads(body: List<MirStatement>, analysis: MirAnalysis): List<MirStatement> {
        val loads = body.map(::unobservedLoad)
        val storageWrites = loads.mapNotNull { load ->
            load?.first?.player?.takeIf { load.second is MirLocation.NbtTarget.Storage }
        }.groupingBy { it }.eachCount()
        return body.filterIndexed { index, _ ->
            val (score, target) = loads[index] ?: return@filterIndexed true
            val total = analysis.exactScoreHolderCounts[score.player]
            when (target) {
                is MirLocation.NbtTarget.Storage -> total != storageWrites[score.player]
                is MirLocation.NbtTarget.Entity -> total != 1 || analysis.hasBroadScoreAccess(score.objective)
                is MirLocation.NbtTarget.Block -> true
            }
        }
    }

    private fun unobservedLoad(statement: MirStatement): Pair<MirLocation.Score, MirLocation.NbtTarget>? {
        if (statement.tags.isNotEmpty()) return null
        val execute = statement.op as? MirInstruction.Execute ?: return null
        val store = execute.clauses.singleOrNull() as? ExecuteClause.StoreScore ?: return null
        val read = execute.body as? MirInstruction.DataGet ?: return null
        if (store.kind != StoreKind.RESULT || !store.score.player.isTemporaryHolder()) return null
        return store.score to (read.target.nbtAddress()?.target ?: return null)
    }

    fun compact(input: List<MirStatement>): List<MirStatement> = buildList {
        for (original in input) {
            val statement = compactText(original)
            val op = statement.op
            val scoreCopy = op as? MirInstruction.ScoreOp
            val dataCopy = op as? MirInstruction.DataModify
            val selfCopy = scoreCopy?.let { it.op == "=" && it.source == it.target } == true ||
                dataCopy?.let { it.mode == DataModifyMode.SET &&
                    (it.source as? DataSource.From)?.location?.nbtAddress() == it.target.nbtAddress() } == true
            if (selfCopy && statement.tags.isEmpty()) continue
            val previousIndex = previousExecutable()
            val previousWrite = getOrNull(previousIndex)?.op as? MirInstruction.DataModify
            val slot = dataCopy?.target?.frameSlot()
            if (slot?.tail?.fixedFieldChain()?.singleOrNull()?.isTemporaryHolder() == true &&
                dataCopy.mode == DataModifyMode.SET && previousWrite?.target?.frameSlot() == slot &&
                previousWrite.mode == DataModifyMode.SET && previousWrite.source is DataSource.Value &&
                overwritesLiteral(dataCopy.source, slot.address())) {
                add(mergeMetadata(statement, removeAt(previousIndex)))
                continue
            }
            if (isRedundantStorageScoreLoad(op, lastOrNull()?.op)) {
                val old = removeAt(lastIndex)
                add(mergeMetadata(statement, old))
                continue
            }
            if (op is MirInstruction.ScoreSet && lastOrNull()?.op is MirInstruction.ScoreSet &&
                (last().op as MirInstruction.ScoreSet).target == op.target) {
                val old = removeAt(lastIndex)
                add(mergeMetadata(statement, old))
                continue
            }
            add(statement)
        }
    }

    private fun overwritesLiteral(source: DataSource, target: MirLocation.Nbt): Boolean {
        if (source is DataSource.Value) return true
        if (source !is DataSource.Compute || source.valueType != "float") return false
        val provider = MirJsonInspectors.parse(source.expr)
        if (!MirJsonInspectors.isContextFreeProvider(provider) || !MirFloatProviderDomain.unrestricted(provider)) return false
        return MirJsonInspectors.references(provider).storage.none { it.target == target.target && it.path.overlaps(target.path) }
    }

    private fun compactText(statement: MirStatement): MirStatement {
        val op = when (val instruction = statement.op) {
            is MirInstruction.Execute -> {
                val nested = compactText(MirStatement(instruction.body)).op
                if (nested == instruction.body) instruction else instruction.copy(body = nested)
            }
            is MirInstruction.ReturnRun -> {
                val nested = compactText(MirStatement(instruction.body)).op
                if (nested == instruction.body) instruction else instruction.copy(body = nested)
            }
            is MirInstruction.Tellraw -> {
                val plain = MirJsonInspectors.compactPlainText(instruction.payload)
                if (plain == null || plain == instruction.payload) instruction
                else instruction.copy(payload = JSON.toJSONString(plain))
            }
            is MirInstruction.Opaque -> compactTitle(instruction)
            else -> instruction
        }
        return if (op == statement.op) statement else statement.copy(op = op)
    }

    private fun compactTitle(instruction: MirInstruction.Opaque): MirInstruction {
        if (instruction.isMacro) return instruction
        val tokens = MirCodec.tokenize(instruction.text)
        if (tokens.firstOrNull() != "title" || tokens.size < 4) return instruction
        val plain = MirJsonInspectors.compactPlainText(tokens.drop(3).joinToString(" ")) ?: return instruction
        val text = (tokens.take(3) + JSON.toJSONString(plain)).joinToString(" ")
        return instruction.copy(text = text)
    }

    private fun mergeMetadata(replacement: MirStatement, removed: MirStatement) = replacement.withMetadataFrom(removed)

    private fun isRedundantStorageScoreLoad(current: MirInstruction, previous: MirInstruction?): Boolean {
        val now = current as? MirInstruction.Execute ?: return false
        val before = previous as? MirInstruction.Execute ?: return false
        return now == before && now.loadsStorageScore()
    }

    private fun MirInstruction.Execute.loadsStorageScore(): Boolean {
        val store = clauses.singleOrNull() as? ExecuteClause.StoreScore ?: return false
        val data = body as? MirInstruction.DataGet ?: return false
        if (store.kind != StoreKind.RESULT || store.score.isSelectorOrWildcard) return false
        return data.target.nbtAddress()?.target is MirLocation.NbtTarget.Storage
    }

    private fun sameCommands(left: List<MirStatement>, right: List<MirStatement>) =
        left.size == right.size && left.indices.all { left[it].op == right[it].op && left[it].tags == right[it].tags && left[it].comment === right[it].comment }
}
