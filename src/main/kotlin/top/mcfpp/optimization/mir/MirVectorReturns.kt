package top.mcfpp.optimization.mir

import top.mcfpp.backend.NbtEncoding
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.FloatTag

/** Convert a terminal NBT vector choice into a conditional provider for each result component. */
internal object MirVectorReturns {
    private val returned = frameMember(0, "return")
    private data class Arm(val seed: List<Float>, val components: Map<Int, Any>, val discarded: Set<MirLocation.FrameSlot>)

    fun run(program: LinkedMirProgram, candidates: Set<String>, privateHelpers: Set<String>, returns: MirUnusedReturns) {
        for (id in candidates.intersect(program.ids)) {
            if (!returns.ignoresAllResults(id)) continue
            val body = program.bodies.getValue(id)
            val code = body.withIndex().filter { it.value.isExecutable() }
            val guard = code.indexOfLast { returningBranch(it.value.op) != null }
            if (guard < 0) continue
            val (test, target) = returningBranch(code[guard].value.op) ?: continue
            val condition = test.parsed ?: continue
            if (target !in privateHelpers || !program.analysis.exactlyCalls(target, 1) ||
                !MirJsonInspectors.isInspectablePredicate(condition, allowExecutor = false)) continue
            val alternative = program.bodies.getValue(target).filter(MirStatement::isExecutable)
            val fallthrough = code.drop(guard + 1).map { it.value }
            val yes = arm(alternative) ?: continue
            val no = arm(fallthrough) ?: continue
            if (yes.seed.size != no.seed.size || yes.seed.isEmpty()) continue

            val scratch = yes.discarded + no.discarded
            val changed = scratch.map { it.address() } + returned.address()
            if ((listOf(condition) + yes.components.values + no.components.values).any { expression ->
                    MirJsonInspectors.references(expression).storage.any { read ->
                        changed.any { MirStorageDefinitions.overlaps(read, it) }
                    }
                }) continue
            val predicate = if (test.negated) mapOf("type" to "minecraft:inverted", "term" to condition) else condition
            val replacement = merge(yes, no, predicate, code[guard].value, alternative + fallthrough) ?: continue
            val first = code[guard].index
            val last = code.last().index
            val rewritten = body.take(first) + replacement + body.drop(last + 1)
            val removed = (code.drop(guard).map { it.value } + alternative).map { it.op }
            val analysis = program.analysis
            if (scratch.all { slot ->
                    val field = requireNotNull(slot.tail.firstField())
                    analysis.hasOnlyFrameReferences(field, removed) &&
                        analysis.checkFrameIsolation(id, unusedMember = field, checkFrameDepth = false,
                            replacements = mapOf(id to rewritten), allowKnownMacroArguments = true)
                }) program.replace(id, rewritten)
        }
    }

    private fun returningBranch(op: MirInstruction): Pair<ExecuteClause.IfPredicate, String>? {
        val execute = op as? MirInstruction.Execute ?: return null
        val test = execute.clauses.singleOrNull() as? ExecuteClause.IfPredicate ?: return null
        val call = execute.body as? MirInstruction.Call ?: return null
        if (!call.returning || !MirReferenceCalls.plainCall(call.copy(returning = false))) return null
        return test to StorageId.normalize(call.target)
    }

    private fun arm(body: List<MirStatement>): Arm? {
        val commands = body.map { it.op }.let { if (it.lastOrNull() is MirInstruction.Return) it.dropLast(1) else it }
        val last = commands.lastOrNull() as? MirInstruction.DataModify ?: return null
        val copied = (last.source as? DataSource.From)?.location?.frameSlot()?.takeIf {
            last.target.frameSlot() == returned && last.mode == DataModifyMode.SET && privateSlot(it)
        }
        val output = copied ?: returned
        val aliases = linkedMapOf<MirLocation.FrameSlot, MirLocation.FrameSlot>()
        val components = linkedMapOf<Int, Any>()
        var seed: List<Float>? = null
        for (command in if (copied == null) commands else commands.dropLast(1)) {
            val write = command as? MirInstruction.DataModify ?: return null
            val slot = write.target.frameSlot() ?: return null
            if (write.mode != DataModifyMode.SET || slot.frame != 0) return null
            if (slot == output) {
                if (seed != null) return null
                seed = floatList(write.source) ?: return null
                continue
            }
            val index = componentIndex(slot, output)
            if (index != null) {
                if (index !in (seed ?: return null).indices || index in components) return null
                val value = write.source as? DataSource.Compute ?: return null
                if (value.valueType != "float") return null
                val expression = MirJsonInspectors.parse(value.expr) ?: return null
                if (!MirJsonInspectors.isContextFreeProvider(expression)) return null
                components[index] = expression
                continue
            }
            val source = (write.source as? DataSource.From)?.location?.frameSlot() ?: return null
            if (seed != null || !privateSlot(slot) || source.frame != 0 || source == returned ||
                !MirStorageDefinitions.fixed(source.tail) || slot in aliases) return null
            aliases[slot] = source
        }
        val discarded = aliases.keys + listOfNotNull(copied)
        if (aliases.values.any { source -> (discarded + returned).any { source.tail.overlaps(it.tail) } }) return null
        val rebound = components.mapValues { (_, expression) ->
            aliases.entries.fold(expression) { value, (from, to) ->
                MirJsonInspectors.rebaseProviderStorage(value, from.address(), to.address()) ?: return null
            }
        }
        return Arm(seed ?: return null, rebound, discarded)
    }

    private fun merge(yes: Arm, no: Arm, predicate: Any, origin: MirStatement, arms: List<MirStatement>): List<MirStatement>? {
        val seed = ListTag()
        val result = arrayListOf<MirStatement>()
        for (index in yes.seed.indices) {
            val a = yes.components[index]
            val b = no.components[index]
            if (a != null && b != null && yes.seed[index].toBits() != no.seed[index].toBits()) return null
            seed.add(FloatTag(if (a != null || b == null) yes.seed[index] else no.seed[index]))
            val left = a ?: yes.seed[index]
            val right = b ?: no.seed[index]
            if (left is Float && right is Float && left.toBits() == right.toBits()) continue
            val expression = if (left == right) left else mapOf("type" to "minecraft:conditional", "condition" to predicate,
                "on_true" to left, "on_false" to right)
            result += MirStatement(MirInstruction.DataModify(indexed(returned, index), DataModifyMode.SET,
                source = DataSource.Compute("float", MirJsonInspectors.renderProvider(expression))))
        }
        val initialize = origin.copy(op = MirInstruction.DataModify(returned, DataModifyMode.SET,
            source = DataSource.Value(Tag.toSNBT(seed)))).withMetadataFrom(*arms.toTypedArray())
        return listOf(initialize) + result
    }

    private fun floatList(source: DataSource): List<Float>? {
        val literal = source as? DataSource.Value ?: return null
        val values = runCatching { NbtEncoding.parse(literal.snbt) as? ListTag }.getOrNull() ?: return null
        return values.map { (it as? FloatTag)?.value?.takeIf(Float::isFinite) ?: return null }
    }

    private fun privateSlot(slot: MirLocation.FrameSlot): Boolean =
        slot.frame == 0 && slot.tail.fixedFieldChain()?.singleOrNull()?.isTemporaryHolder() == true

    private fun componentIndex(slot: MirLocation.FrameSlot, output: MirLocation.FrameSlot): Int? =
        (slot.tail.segments.lastOrNull() as? NbtSegment.Index)?.index?.takeIf { indexed(output, it) == slot }

    private fun indexed(slot: MirLocation.FrameSlot, index: Int) =
        slot.copy(tail = slot.tail.copy(segments = slot.tail.segments + NbtSegment.Index(index)))
}
