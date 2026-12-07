package top.mcfpp.optimization.mir

import top.mcfpp.Project
import top.mcfpp.backend.ReferenceAccessHelpers
import top.mcfpp.model.function.Function
import java.nio.file.Files

/** Use a native condition at its branch when its boolean value has no other consumer. */
internal object MirBranchConditions {
    private data class FrameTransport(
        val result: MirLocation.Score,
        val slots: Set<MirLocation.FrameSlot>,
        val next: Int,
    )

    fun run(program: LinkedMirProgram, functions: List<Function>) {
        val entries = functions.mapNotNull { entry -> entry.contextRegion?.let { it.body to entry.namespaceID.toString() } }.toMap()
        val usage = program.analysis.temporaryStorageUsage()
        val broad = broadScoreObservers(program)
        for ((id, body) in program.bodies.toMap()) {
            val rewritten = fold(program, id, body, usage, entries[id], broad)
            if (rewritten != null) program.replace(id, rewritten)
        }
    }

    private fun fold(program: LinkedMirProgram, id: String, body: List<MirStatement>, usage: MirTemporaryStorageUsage,
                     entry: String?, broad: Set<String>): List<MirStatement>? {
        if (body.none { MirCopyPropagationScores.storedCondition(it.op) != null }) return null
        val analysis = program.analysis
        val executable = body.withIndex().filter { it.value.isExecutable() }
        val output = body.toMutableList<MirStatement?>()
        var changed = false
        for ((position, first) in executable.withIndex()) {
            val producer = output[first.index] ?: continue
            val (score, condition) = MirCopyPropagationScores.storedCondition(producer.op) ?: continue
            if (!isPrivateTemporary(score, analysis, broad)) continue
            val next = executable.getOrNull(position + 1) ?: continue
            if (replace(next, score, condition, output)) {
                output[next.index] = output[next.index]?.withMetadataFrom(producer)
                output[first.index] = null
                changed = true
                continue
            }
            val transport = throughStorage(executable, position + 1, score) ?: continue
            val branch = executable.getOrNull(transport.next) ?: continue
            if (!isPrivateTemporary(transport.result, analysis, broad)) continue
            val plumbing = executable.subList(position + 1, transport.next)
            val unproven = transport.slots.filterNot(usage::hasOnlyStoreAndLoad)
            if (unproven.isNotEmpty() && !ownedFrameSlots(program, entry, id, unproven, body, plumbing)) continue
            if (!replace(branch, transport.result, condition, output)) continue
            val removed = plumbing.map { it.value }.toTypedArray()
            output[branch.index] = output[branch.index]?.withMetadataFrom(producer, *removed)
            output[first.index] = null
            for (part in plumbing) output[part.index] = null
            changed = true
        }
        return if (changed) output.filterNotNull() else null
    }

    private fun throughStorage(commands: List<IndexedValue<MirStatement>>, start: Int,
                               score: MirLocation.Score): FrameTransport? {
        val save = commands[start].value.op as? MirInstruction.Execute ?: return null
        val store = save.clauses.singleOrNull() as? ExecuteClause.StoreNbt ?: return null
        var slot = temporaryFrameSlot(store.location) ?: return null
        if (save.body != MirInstruction.ScoreGet(score) || store.kind != StoreKind.RESULT ||
            store.valueType != "byte" || store.scale != "1") return null
        val slots = linkedSetOf(slot)
        var next = start + 1
        while (true) {
            val copy = commands.getOrNull(next)?.value?.op as? MirInstruction.DataModify ?: break
            val source = copy.source as? DataSource.From ?: return null
            val target = temporaryFrameSlot(copy.target) ?: return null
            if (copy.mode != DataModifyMode.SET || source.location.frameSlot() != slot || !slots.add(target)) return null
            slot = target
            next++
        }
        val load = commands.getOrNull(next)?.value?.op as? MirInstruction.Execute ?: return null
        val destination = load.clauses.singleOrNull() as? ExecuteClause.StoreScore ?: return null
        val get = load.body as? MirInstruction.DataGet ?: return null
        if (destination.kind != StoreKind.RESULT || destination.score == score || get.scale !in listOf(null, "1") ||
            get.target.frameSlot() != slot) return null
        return FrameTransport(destination.score, slots, next + 1)
    }

    private fun temporaryFrameSlot(location: MirLocation): MirLocation.FrameSlot? = location.frameSlot()?.takeIf {
        it.frame == 0 && it.tail.fixedFieldChain()?.singleOrNull()?.isTemporaryHolder() == true
    }

    private fun ownedFrameSlots(program: LinkedMirProgram, entry: String?, bodyId: String, slots: List<MirLocation.FrameSlot>,
                                body: List<MirStatement>, plumbing: List<IndexedValue<MirStatement>>): Boolean {
        // Unknown code elsewhere in the module cannot read a frame that is private to this call.
        val owner = entry ?: return false
        val analysis = program.analysis
        if (!analysis.exactlyCalls(bodyId, 1)) return false
        val members = slots.map {
            val member = it.tail.firstField() ?: return false
            if (analysis.exactFrameFieldCounts[member] != 2) return false
            member
        }
        val commands = program.bodies[owner]?.filter(MirStatement::isExecutable) ?: return false
        val call = commands.indexOfFirst { it.op == MirInstruction.Call(bodyId) }
        val frames = commands.withIndex().filter { it.value.op is MirInstruction.Frame }
        if (frames.size != 2 || !(frames[0].value.op as MirInstruction.Frame).enter ||
            (frames[1].value.op as MirInstruction.Frame).enter ||
            call <= frames[0].index || call >= frames[1].index) return false
        val indices = plumbing.mapTo(hashSetOf()) { it.index }
        val replacements = mapOf(bodyId to body.filterIndexed { index, _ -> index !in indices })
        return members.all { member -> analysis.checkFrameIsolation(owner, unusedMember = member, checkFrameDepth = false,
            replacements = replacements, allowContextModifiers = true) }
    }

    private fun isPrivateTemporary(score: MirLocation.Score, analysis: MirAnalysis, broad: Set<String>): Boolean =
        !score.isSelectorOrWildcard && score.player.isTemporaryHolder() && "$(" !in score.objective &&
            analysis.exactScoreHolderCounts[score.player] == 2 && "*" !in broad && score.objective !in broad

    private fun broadScoreObservers(program: LinkedMirProgram): Set<String> {
        val analysis = program.analysis
        val config = Project.config
        // Datapack inputs are linked later and can contain additional calls to generated resources.
        if (config.dataPath?.let { Files.isDirectory(it) } == true || config.includes.isNotEmpty() || config.packs.isNotEmpty())
            return (analysis.instructionEffects.values.asSequence().flatten() + analysis.resourceEffects.asSequence())
                .flatMap { it.wildcardScoreObjectives }.toSet()
        // A reference descriptor can contain a helper ID without ever calling it. Count a
        // generated helper's wildcard access only when an actual call can enter the helper.
        val helpers = ReferenceAccessHelpers.helperFunctionPaths().mapNotNullTo(hashSetOf(), LinkedMirProgram::functionId)
        Project.macroFunction.keys.mapTo(helpers) { top.mcfpp.command.macroResourceId(it) }
        val reachable = program.ids.filterTo(hashSetOf()) { it !in helpers || analysis.mayCallDynamically(it) }
        val pending = ArrayDeque(reachable)
        while (pending.isNotEmpty()) {
            for (effect in analysis.instructionEffects[pending.removeFirst()].orEmpty()) {
                for (target in effect.calledTargets) if (reachable.add(target)) pending.addLast(target)
            }
        }
        return (reachable.asSequence().flatMap { analysis.instructionEffects[it].orEmpty() } + analysis.resourceEffects.asSequence())
            .flatMap { it.wildcardScoreObjectives }.toSet()
    }

    private fun replace(indexed: IndexedValue<MirStatement>, score: MirLocation.Score, condition: List<ExecuteClause>,
                        output: MutableList<MirStatement?>): Boolean {
        val statement = output[indexed.index] ?: return false
        val branch = statement.op as? MirInstruction.Execute ?: return false
        val direct = MirCopyPropagationScores.replaceCondition(branch, score, condition) ?: return false
        output[indexed.index] = statement.copy(op = direct)
        return true
    }
}
