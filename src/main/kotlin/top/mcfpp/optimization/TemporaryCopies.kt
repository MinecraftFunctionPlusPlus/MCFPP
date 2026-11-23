package top.mcfpp.optimization

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import com.alibaba.fastjson2.JSONReader
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.command.FloatProviders
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.optimization.mir.LinkedMirProgram
import top.mcfpp.optimization.TemporaryNbtCopies.framePath
import top.mcfpp.optimization.TemporaryNbtCopies.replaceRead
import top.mcfpp.optimization.TemporaryNbtCopies.sharedSlots
import top.mcfpp.optimization.TemporaryNbtCopies.singleStoragePath
import top.mcfpp.optimization.TemporaryNbtCopies.listInsertions

/** Remove local transport slots when all consumers can read the same source. */
internal object TemporaryCopies {
    private val temporary = Regex("\\.temp_[0-9]+")
    private val temporaryFramePath = Regex("stack_frame\\[[0-9]+](\\.temp_[0-9]+)")
    private val floatCompute = listOf("set", "compute", "default", "float")
    private val entityUuid = Regex("[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}")
    private val returnSlot = MinecraftLocation.FrameSlot(0, ".return")
    private const val quoted = """"(?:[^"\\]|\\.)*""""
    private val intScoreConversion = Regex(
        """\{type:"minecraft:from_int",input:\{type:"minecraft:score",target:\{type:"minecraft:fixed",name:$quoted\},score:$quoted\}\}""")

    fun deadLoads(functions: Map<String, List<MinecraftInstruction>>, macros: Collection<String>) =
        TemporaryNbtCopies.deadLoads(functions, macros)

    fun run(input: List<MinecraftInstruction>, externallyObserved: Set<String> = emptySet(),
            storageIndependentCalls: Set<String>? = null) = TemporaryNbtCopies.run(input, externallyObserved, storageIndependentCalls)

    private fun tokens(command: MinecraftInstruction) = MinecraftLowering.tokens(command.render())

    /** Helper functions and macros may observe a caller's frame without explicit arguments. */
    fun module(
        functions: Map<String, List<MinecraftInstruction>>,
        macros: Collection<String>,
        scalarReturns: Map<String, MinecraftLocation.Score> = emptyMap(),
        nativeProviders: Boolean = false,
        staticFloatFrames: Map<String, MinecraftLocation.Nbt> = emptyMap(),
        lowering: LinkedMirProgram.Lowering = LinkedMirProgram.Lowering(),
    ): Map<String, List<MinecraftInstruction>> {
        // Redundant score reads must not keep an otherwise single-use NBT copy alive.
        val live = deadLoads(functions.mapValues { (_, body) -> MinecraftCleanup.run(body) }, macros)
        val shared = sharedSlots(live, macros)
        val forwarded = live.mapValues { TemporaryNbtCopies.inlineTextConversions(run(it.value, shared), shared) }
        val storage = storageWrites(forwarded, macros, scalarReturns, nativeProviders)
        val written = if (nativeProviders) {
            val borrowed = forwardStaticFloatReturns(storage, macros, staticFloatFrames)
            sinkEntityComputations(borrowed, macros, lowering)
        } else storage
        val copies = scoreCopies(forwardFrameReturns(written, macros), macros, scalarReturns)
        return deadLoads(copies.mapValues { (_, body) -> storeScoreConditions(body) }, macros)
    }

    private val scoreTemporary = Regex("temp_[0-9]+")
    private val temporaryHolder = Regex("""[\p{L}\p{N}_.$:/+-]*temp_[0-9]+""")

    private fun mentions(
        functions: Map<String, List<MinecraftInstruction>>,
        macros: Collection<String>,
        pattern: Regex,
        group: Int = 0,
    ): Map<String, Int> = buildMap {
        fun count(text: String) {
            for (match in pattern.findAll(text)) {
                val name = match.groupValues[group]
                put(name, getOrDefault(name, 0) + 1)
            }
        }
        functions.values.forEach { body -> body.forEach { count(it.render()) } }
        macros.forEach(::count)
    }

    private data class ScoreSave(val slot: MinecraftLocation.FrameSlot, val type: String, val score: MinecraftLocation.Score)

    private fun scoreSave(instruction: MinecraftInstruction?, pathPattern: Regex = temporary): ScoreSave? {
        val save = instruction as? MinecraftInstruction.Execute ?: return null
        val clauses = save.clauses
        if (clauses.size != 7 || clauses.take(4) != listOf("store", "result", "storage", "mcfpp:system") || clauses.last() != "1") return null
        val frame = framePath.matchEntire(clauses[4]) ?: return null
        val path = frame.groupValues[2]
        if (!pathPattern.matches(path)) return null
        val frameIndex = frame.groupValues[1].toIntOrNull() ?: return null
        val get = tokens(save.body)
        if (get.size != 5 || get.take(3) != listOf("scoreboard", "players", "get") ||
            get[3] == "*" || get[3].startsWith('@')) return null
        return ScoreSave(MinecraftLocation.FrameSlot(frameIndex, path), clauses[5], MinecraftLocation.Score(get[3], get[4]))
    }

    private fun definesScore(instruction: MinecraftInstruction?, score: MinecraftLocation.Score): Boolean {
        if (instruction is MinecraftInstruction.ScoreSet) return instruction.target == score && instruction.value.toIntOrNull() != null
        if (instruction !is MinecraftInstruction.Opaque) return false
        val parts = tokens(instruction)
        return parts.size == 6 && parts.take(2) == listOf("scoreboard", "players") &&
            parts[2] in setOf("add", "remove") && parts[3] == score.player && parts[4] == score.objective &&
            parts[5].toIntOrNull()?.let { it >= 0 } == true
    }

    private fun copiesFrom(command: MinecraftInstruction.Data, source: MinecraftLocation.FrameSlot, operation: String = "set"): Boolean =
        command.operation == "modify" &&
            (command.target is MinecraftLocation.FrameSlot || (command.target as? MinecraftLocation.Nbt)?.kind == "storage") &&
            command.suffix == listOf(operation, "from") + MinecraftLowering.tokens(source.render())

    private fun fixedStorage(target: MinecraftLocation): Boolean = when (target) {
        is MinecraftLocation.FrameSlot -> target.path.startsWith('.') && singleStoragePath.matches(target.path.drop(1))
        is MinecraftLocation.Nbt -> target.kind == "storage" && target.target != "mcfpp:system" && singleStoragePath.matches(target.path)
        else -> false
    }

    private fun scalarReturn(producer: MinecraftInstruction?, returns: Map<String, MinecraftLocation.Score>): MinecraftLocation.Score? {
        val call = producer as? MinecraftInstruction.Call ?: return null
        return if (!call.returning && call.arguments.isEmpty()) returns[call.target] else null
    }

    private fun storeScore(target: MinecraftLocation, type: String, score: MinecraftLocation.Score) =
        MinecraftInstruction.Execute(listOf("store", "result") + MinecraftLowering.tokens(target.render()) + listOf(type, "1"),
            MinecraftInstruction.Opaque("scoreboard players get ${score.render()}"))

    private fun forwardReturnSave(
        save: ScoreSave,
        previous: MinecraftInstruction?,
        producer: MinecraftInstruction?,
        returns: Map<String, MinecraftLocation.Score>,
        holderUses: Map<String, Int>,
    ): MinecraftInstruction? {
        val copy = previous as? MinecraftInstruction.ScoreOperation ?: return null
        if (copy.operation != "=" || copy.target != save.score || copy.source != scalarReturn(producer, returns)) return null
        val name = save.slot.path.removePrefix(".")
        if ((save.score.player != name && !save.score.player.endsWith("_$name")) || holderUses[save.score.player] != 2) return null
        return storeScore(save.slot, save.type, copy.source)
    }

    private fun writeSavedScore(save: ScoreSave, next: MinecraftInstruction.Data, computeLists: Boolean): MinecraftInstruction? {
        if (!fixedStorage(next.target)) return null
        if (copiesFrom(next, save.slot)) return storeScore(next.target, save.type, save.score)
        val operation = next.suffix.firstOrNull() ?: return null
        if (!computeLists || save.type != "int" || operation !in listInsertions || !copiesFrom(next, save.slot, operation))
            return null
        val provider = FloatProviders.scoreProvider(save.score.player, save.score.objective)
        return next.copy(suffix = listOf(operation, "compute", "default", "integer", provider))
    }

    private fun roundTrip(
        load: MinecraftInstruction.Execute,
        save: ScoreSave?,
        producer: MinecraftInstruction?,
        pathUses: Map<String, Int>,
    ): MinecraftInstruction.ScoreOperation? {
        if (save == null || save.type != "int" || save.slot.frame != 0 || pathUses[save.slot.path] != 2 ||
            !definesScore(producer, save.score) || !scoreTemporary.matches(save.score.player)) return null
        val read = load.body as? MinecraftInstruction.Data ?: return null
        if (read.operation != "get" || read.target != save.slot || read.suffix !in listOf(emptyList(), listOf("1"))) return null
        val clauses = load.clauses
        if (clauses.size != 5 || clauses.take(3) != listOf("store", "result", "score") ||
            !scoreTemporary.matches(clauses[3])) return null
        return MinecraftInstruction.ScoreOperation(MinecraftLocation.Score(clauses[3], clauses[4]), "=", save.score)
    }

    private fun directBooleanSave(
        copy: MinecraftInstruction.Data,
        save: ScoreSave?,
        initializer: MinecraftInstruction?,
        materialization: MinecraftInstruction?,
        pathUses: Map<String, Int>,
        scoreUses: Map<String, Int>,
    ): MinecraftInstruction? {
        if (save == null || save.type != "byte" || save.slot.frame != 0 || pathUses[save.slot.path] != 2 ||
            !scoreTemporary.matches(save.score.player) || !copiesFrom(copy, save.slot)) return null
        // The score and its serialized slot can share the same generated name.
        val expected = if (save.slot.path == ".${save.score.player}") 5 else 3
        if (scoreUses[save.score.player] != expected) return null
        val conditions = materializedCondition(save.score, initializer, materialization) ?: return null
        if (conditions[1] != "score") return null
        return MinecraftInstruction.Opaque("execute store success ${copy.target.render()} byte 1 ${conditions.joinToString(" ")}")
    }

    /** Send fresh NBT values directly to the following copy's final location. */
    private fun storageWrites(
        functions: Map<String, List<MinecraftInstruction>>,
        macros: Collection<String>,
        scalarReturns: Map<String, MinecraftLocation.Score>,
        nativeProviders: Boolean,
    ): Map<String, List<MinecraftInstruction>> {
        val uses = mentions(functions, macros, temporaryFramePath, group = 1)
        val scores = mentions(functions, macros, scoreTemporary)
        val holders = if (scalarReturns.isEmpty()) emptyMap() else mentions(functions, macros, temporaryHolder)
        return functions.mapValues { (_, body) ->
            buildList {
                for (command in body) {
                    val previousInstruction = lastOrNull()
                    val producer = getOrNull(lastIndex - 1)
                    val forwarded = if (scalarReturns.isEmpty()) null else scoreSave(command)?.let {
                        forwardReturnSave(it, previousInstruction, producer, scalarReturns, holders)
                    }
                    if (forwarded != null) {
                        removeAt(lastIndex)
                        add(forwarded)
                        continue
                    }
                    val save = scoreSave(previousInstruction)
                    val boolean = if (command is MinecraftInstruction.Data)
                        directBooleanSave(command, save, getOrNull(lastIndex - 2), producer, uses, scores)
                    else null
                    if (boolean != null) {
                        repeat(3) { removeAt(lastIndex) }
                        add(boolean)
                        continue
                    }
                    val direct = if (command is MinecraftInstruction.Data && save != null && uses[save.slot.path] == 2)
                        writeSavedScore(save, command, nativeProviders && save.score == scalarReturn(producer, scalarReturns))
                    else null
                    if (direct != null) {
                        removeAt(lastIndex)
                        add(direct)
                        continue
                    }
                    val score = if (command is MinecraftInstruction.Execute)
                        roundTrip(command, save, producer, uses) else null
                    val previous = previousInstruction as? MinecraftInstruction.Data
                    val slot = previous?.target as? MinecraftLocation.FrameSlot
                    val default = if (slot != null && uses[slot.path] == 3 && temporary.matches(slot.path) &&
                        command is MinecraftInstruction.Data && command.target == returnSlot && copiesFrom(command, slot))
                        defaultReturn(producer as? MinecraftInstruction.Data, previous, slot) else null
                    if (default != null) {
                        repeat(2) { removeAt(lastIndex) }
                        addAll(default)
                        continue
                    }
                    val replacement = score ?: if (slot != null && uses[slot.path] == 2 && previous.operation == "modify") {
                        forwardStorageWrite(previous, slot, command, nativeProviders)
                    } else null
                    if (replacement != null) removeAt(lastIndex)
                    add(replacement ?: command)
                }
            }
        }
    }

    private fun defaultReturn(
        initial: MinecraftInstruction.Data?, copy: MinecraftInstruction.Data, slot: MinecraftLocation.FrameSlot,
    ): List<MinecraftInstruction>? {
        if (initial?.target != slot || slot.frame != 0 || initial.operation != "modify" ||
            initial.suffix.size != 3 || initial.suffix.take(2) != listOf("set", "value") || copy.operation != "modify" ||
            copy.suffix.size != 5 || copy.suffix.take(3) != listOf("set", "from", "storage")) return null
        val path = copy.suffix.last()
        if (!singleStoragePath.matches(path)) return null
        if (copy.suffix[3] == "mcfpp:system") {
            val source = framePath.matchEntire(path) ?: return null
            val field = source.groupValues[2].takeIf { it.startsWith('.') }?.drop(1)?.takeWhile { it != '.' && it != '[' }
            // Initializing the return slot must leave the source address and value intact.
            if (field.isNullOrEmpty() || field == "return" || field.startsWith('"')) return null
        }
        return listOf(initial.copy(target = returnSlot), copy.copy(target = returnSlot))
    }

    private fun forwardStaticFloatReturns(
        functions: Map<String, List<MinecraftInstruction>>,
        macros: Collection<String>,
        frames: Map<String, MinecraftLocation.Nbt>,
    ): Map<String, List<MinecraftInstruction>> {
        val proven = frames.filter { (entry, frame) -> writesStaticFloat(entry, frame, functions) }
        if (proven.isEmpty()) return functions
        val uses = mentions(functions, macros, temporaryFramePath, group = 1)
        return functions.mapValues { (_, body) -> buildList {
            for (command in body) {
                val call = getOrNull(lastIndex - 1) as? MinecraftInstruction.Call
                val frame = call?.takeIf { !it.returning && it.arguments.isEmpty() }?.let { proven[it.target] }
                val snapshot = lastOrNull() as? MinecraftInstruction.Data
                val slot = snapshot?.target as? MinecraftLocation.FrameSlot
                if (frame != null && slot?.frame == 0 && uses[slot.path] == 2 && snapshot.operation == "modify" &&
                    snapshot.suffix == listOf("set", "from", frame.kind, frame.target, "${frame.path}.return") &&
                    command is MinecraftInstruction.Data && command.operation == "modify" &&
                    command.suffix.size == 5 && command.suffix.take(4) == floatCompute) {
                    val input = FloatProviders.storageProvider("mcfpp:system", "stack_frame[0]${slot.path}")
                    val expression = command.suffix.last()
                    if (input in expression && hasStaticFrameSetup(this, frame)) {
                        val result = FloatProviders.storageProvider(frame.target, "${frame.path}.return")
                        removeAt(lastIndex)
                        add(command.copy(suffix = floatCompute + expression.replaceFirst(input, result)))
                        continue
                    }
                }
                add(command)
            }
        } }
    }

    private fun hasStaticFrameSetup(caller: List<MinecraftInstruction>, frame: MinecraftLocation.Nbt): Boolean {
        for (index in caller.lastIndex - 2 downTo 0) {
            val command = caller[index]
            if (command is MinecraftInstruction.Comment) continue
            if (command == MinecraftInstruction.Data("modify", frame, listOf("set", "value", "{}"))) return true
            if (!setsStaticFrameMember(command, frame)) return false
        }
        return false
    }

    private fun setsStaticFrameMember(command: MinecraftInstruction, frame: MinecraftLocation.Nbt): Boolean {
        val data = command as? MinecraftInstruction.Data ?: return false
        val target = data.target as? MinecraftLocation.Nbt ?: return false
        val prefix = "${frame.path}."
        return data.operation == "modify" && data.suffix.firstOrNull() == "set" &&
            target.kind == frame.kind && target.target == frame.target && target.path.startsWith(prefix) &&
            singleStoragePath.matches(target.path.removePrefix(prefix))
    }

    /** Every terminating branch must publish a float, including when its provider falls back to zero. */
    private fun writesStaticFloat(
        entry: String, frame: MinecraftLocation.Nbt, functions: Map<String, List<MinecraftInstruction>>,
    ): Boolean {
        val resultSlot = frame.copy(path = "${frame.path}.return")
        val visited = mutableMapOf<String, Boolean>()
        fun writes(id: String): Boolean {
            visited[id]?.let { return it }
            visited[id] = false // Reject cycles and calls outside the generated body graph.
            val code = functions[id]?.filterNot { it is MinecraftInstruction.Comment } ?: return false
            val exit = code.lastOrNull() ?: return false
            if (!code.dropLast(1).all { command ->
                    if (setsStaticFrameMember(command, frame)) true
                    else if (command is MinecraftInstruction.Execute && staticFloatBranch(command.clauses)) {
                        val jump = command.body as? MinecraftInstruction.Call
                        jump != null && jump.returning && jump.arguments.isEmpty() && writes(jump.target)
                    } else false
                }) return false
            val published = when (exit) {
                is MinecraftInstruction.Call -> exit.returning && exit.arguments.isEmpty() && writes(exit.target)
                is MinecraftInstruction.Opaque -> {
                    val terminal = tokens(exit)
                    val write = code.getOrNull(code.lastIndex - 1) as? MinecraftInstruction.Data
                    terminal.size == 2 && terminal[0] == "return" && terminal[1].toIntOrNull() != null &&
                        write?.target == resultSlot && (write.suffix.size == 5 && write.suffix.take(4) == floatCompute ||
                        write.suffix.size == 3 && write.suffix.take(2) == listOf("set", "value") &&
                        write.suffix[2].takeIf { it.endsWith('f', ignoreCase = true) }
                            ?.dropLast(1)?.toFloatOrNull()?.isFinite() == true)
                }
                else -> false
            }
            visited[id] = published
            return published
        }
        return writes(entry)
    }

    private fun staticFloatBranch(clauses: List<String>): Boolean =
        clauses.firstOrNull() in setOf("if", "unless") && when (clauses.getOrNull(1)) {
            "predicate" -> clauses.size == 3
            "score" -> clauses.size == 6 && clauses[4] == "matches" ||
                clauses.size == 7 && clauses[4] in setOf("=", "<", "<=", ">", ">=")
            "data" -> clauses.size == 5 && clauses[2] in setOf("storage", "entity")
            else -> false
        }

    private fun forwardFrameReturns(
        functions: Map<String, List<MinecraftInstruction>>,
        macros: Collection<String>,
    ): Map<String, List<MinecraftInstruction>> {
        val producers = functions.filterValues(::writesFrameReturn).keys
        if (producers.isEmpty()) return functions
        val uses = mentions(functions, macros, temporaryFramePath, group = 1)
        return functions.mapValues { (_, body) ->
            buildList {
                for (command in body) {
                    val call = getOrNull(lastIndex - 2) as? MinecraftInstruction.Call
                    val copy = getOrNull(lastIndex - 1) as? MinecraftInstruction.Data
                    val slot = copy?.target as? MinecraftLocation.FrameSlot
                    if (lastOrNull() == MinecraftInstruction.Frame(false) && call != null && !call.returning &&
                        call.arguments.isEmpty() && call.target in producers && copy != null && slot?.frame == 1 &&
                        temporary.matches(slot.path) && uses[slot.path] == 2 && copiesFrom(copy, returnSlot)) {
                        val consumer = beforePop(command, slot.copy(frame = 0))
                        if (consumer != null) {
                            removeAt(lastIndex)
                            removeAt(lastIndex)
                            add(consumer)
                            add(MinecraftInstruction.Frame(false))
                            continue
                        }
                    }
                    add(command)
                }
            }
        }
    }

    private fun beforePop(command: MinecraftInstruction, temporary: MinecraftLocation.FrameSlot): MinecraftInstruction? {
        val from = MinecraftLowering.tokens(temporary.render())
        val to = MinecraftLowering.tokens(returnSlot.render())
        return when (command) {
            is MinecraftInstruction.Data -> {
                if (!fixedStorage(command.target)) return null
                val target = command.target as? MinecraftLocation.FrameSlot
                if (target != null && target.frame != 0) return null
                val rewritten = replaceRead(command, from, to) as? MinecraftInstruction.Data ?: return null
                if (rewritten.operation != "modify") return null
                if (target != null) rewritten.copy(target = target.copy(frame = 1)) else rewritten
            }
            is MinecraftInstruction.Execute -> {
                if (!command.loadsStorageScore()) return null
                replaceRead(command, from, to)
            }
            else -> null
        }
    }

    private val returnPath = Regex("\\.return")

    /** Every command before the final return write leaves the active frame and control flow intact. */
    private fun writesFrameReturn(instructions: List<MinecraftInstruction>): Boolean {
        val body = instructions.filterNot { it is MinecraftInstruction.Comment }
        val exit = body.lastOrNull() as? MinecraftInstruction.Opaque ?: return false
        val terminal = tokens(exit)
        if (terminal.size != 2 || terminal.first() != "return" || terminal.last().toIntOrNull() == null) return false
        val write = body.getOrNull(body.lastIndex - 1) ?: return false
        val writesResult = when (write) {
            is MinecraftInstruction.Data -> write.target == returnSlot && write.operation == "modify" &&
                write.suffix.size == 3 && write.suffix.take(2) == listOf("set", "value")
            is MinecraftInstruction.Execute -> scoreSave(write, returnPath)?.slot == returnSlot
            is MinecraftInstruction.Opaque -> {
                val parts = tokens(write)
                val condition = parts.drop(8)
                parts.take(8) == listOf("execute", "store", "success", "storage", "mcfpp:system", "stack_frame[0].return", "byte", "1") &&
                    condition.firstOrNull() in setOf("if", "unless") && condition.getOrNull(1) == "score" &&
                    (condition.size == 6 && condition[4] == "matches" ||
                        condition.size == 7 && condition[4] in setOf("=", "<", "<=", ">", ">="))
            }
            else -> false
        }
        return writesResult && body.dropLast(2).all { command ->
            when (command) {
                is MinecraftInstruction.ScoreSet, is MinecraftInstruction.ScoreOperation -> true
                is MinecraftInstruction.Execute -> command.loadsStorageScore() || scoreSave(command)?.slot?.frame == 0
                else -> false
            }
        }
    }

    private fun forwardStorageWrite(
        previous: MinecraftInstruction.Data,
        slot: MinecraftLocation.FrameSlot,
        next: MinecraftInstruction,
        nativeProviders: Boolean,
    ): MinecraftInstruction? {
        val literal = previous.suffix.take(2) == listOf("set", "value")
        val computed = previous.suffix.take(3) == listOf("set", "compute", "default")
        if (!literal && !computed) return null
        if (next is MinecraftInstruction.Data && copiesFrom(next, slot)) {
            return previous.copy(target = next.target)
        }
        if (literal && previous.suffix.size == 3 && next is MinecraftInstruction.Data) {
            val operation = next.suffix.firstOrNull()
            if (operation != null && (operation == "merge" || operation in listInsertions) && copiesFrom(next, slot, operation))
                return next.copy(suffix = listOf(operation, "value", previous.suffix.last()))
        }
        // A fixed score converts to a finite float, including the provider's zero fallback.
        if (next is MinecraftInstruction.Data &&
            previous.suffix.size == 5 && previous.suffix.take(4) == floatCompute &&
            next.operation == "modify" && next.suffix.size == 5 && next.suffix.take(4) == floatCompute) {
            val producer = previous.suffix.last()
            val input = FloatProviders.storageProvider("mcfpp:system", "stack_frame[${slot.frame}]${slot.path}")
            val expression = next.suffix.last()
            if (input in expression && (intScoreConversion.matches(producer) ||
                    nativeProviders && positiveFloatScale(expression, input) && contextFreeProvider(parseProvider(producer))))
                return next.copy(suffix = floatCompute + expression.replaceFirst(input, producer))
        }
        if (!literal || next !is MinecraftInstruction.Execute || next.clauses.size != 5 ||
            next.clauses.take(3) != listOf("store", "result", "score")) return null
        val get = next.body as? MinecraftInstruction.Data ?: return null
        if (get.operation != "get" || get.target != slot || get.suffix !in listOf(emptyList(), listOf("1"))) return null
        if (previous.suffix.size != 3) return null
        val number = previous.suffix.last().toIntOrNull() ?: return null
        val holder = next.clauses[3]
        if (holder == "*" || holder.startsWith('@')) return null
        return MinecraftInstruction.ScoreSet(MinecraftLocation.Score(holder, next.clauses[4]), number.toString())
    }

    /** Move a single-use float calculation into its entity write while preserving the initialization. */
    private fun sinkEntityComputations(
        functions: Map<String, List<MinecraftInstruction>>, macros: Collection<String>, lowering: LinkedMirProgram.Lowering,
    ): Map<String, List<MinecraftInstruction>> {
        val uses = mentions(functions, macros, temporaryFramePath, group = 1)
        val bodies = functions.mapValues { (_, body) -> lowering.legacy.raiseAll(body) } + macros.mapIndexed { index, text ->
            "mcfpp:dynamic/$index" to lowering.macro(text).body
        }
        val references = LinkedMirProgram.fromBodies(bodies).analysis
        val helpers = mutableMapOf<String, List<MinecraftInstruction>>()
        val callers = functions.mapValues { (_, body) -> buildList {
            for (instruction in body) {
                val producer = lastOrNull() as? MinecraftInstruction.Data
                val slot = producer?.target as? MinecraftLocation.FrameSlot
                val execute = instruction as? MinecraftInstruction.Execute
                val call = execute?.body as? MinecraftInstruction.Call
                val executor = execute?.clauses?.getOrNull(1)
                if (slot != null && slot.frame == 0 && uses[slot.path] == 2 && producer.operation == "modify" &&
                    producer.suffix.size == 5 && producer.suffix.take(4) == floatCompute &&
                    executor != null && (executor == "@s" || entityUuid.matches(executor)) &&
                    execute.clauses == listOf("as", executor) && call != null && !call.returning &&
                    call.arguments.isEmpty() && references.exactlyCalls(call.target, 1)) {
                    val helper = functions[call.target]
                    val code = helper?.filterNot { it is MinecraftInstruction.Comment }
                    val copy = code?.lastOrNull() as? MinecraftInstruction.Data
                    val target = copy?.target as? MinecraftLocation.Nbt
                    val guard = code?.firstOrNull() as? MinecraftInstruction.Execute
                    val merge = guard?.body as? MinecraftInstruction.Data
                    val mergeTarget = merge?.target as? MinecraftLocation.Nbt
                    val initializesEntity = guard?.clauses?.let { it.size == 5 &&
                        it.take(4) == listOf("unless", "data", "entity", "@s") } == true &&
                        merge?.operation == "merge" && mergeTarget?.kind == "entity" && mergeTarget.target == "@s"
                    if (target?.kind == "entity" && target.target == "@s" && copy.operation == "modify" &&
                        copy.suffix == listOf("set", "from") + MinecraftLowering.tokens(slot.render()) &&
                        (code.size == 1 || code.size == 2 && initializesEntity) &&
                        contextFreeProvider(parseProvider(producer.suffix.last()))) {
                        removeAt(lastIndex)
                        helpers[call.target] = helper.map { if (it === copy) copy.copy(suffix = producer.suffix) else it }
                    }
                }
                add(instruction)
            }
        } }
        return callers + helpers
    }

    private fun parseProvider(text: String): Any? =
        runCatching { JSON.parse(text, JSONReader.Feature.AllowUnQuotedFieldNames) }.getOrNull()

    /** A failed intermediate becomes +0. Scaling by a positive finite float also leaves that zero +0. */
    private fun positiveFloatScale(expression: String, input: String): Boolean {
        val product = parseProvider(expression) as? JSONObject ?: return false
        if (product.getString("type") != "minecraft:mul") return false
        val operands = product["inputs"] as? List<*> ?: return false
        if (operands.size != 2 || parseProvider(input) !in operands) return false
        val scale = (operands.singleOrNull { it is Number } as? Number)?.toFloat() ?: return false
        return scale.isFinite() && scale > 0f
    }

    private fun contextFreeProvider(node: Any?): Boolean = when (node) {
        is Number -> true
        is JSONObject -> when (node.getString("type")) {
            "minecraft:storage" -> node["storage"] is String && node["path"] is String &&
                (!node.containsKey("fallback") || contextFreeProvider(node["fallback"]))
            "minecraft:score" -> (node["target"] as? JSONObject)?.getString("type") == "minecraft:fixed" &&
                (!node.containsKey("fallback") || contextFreeProvider(node["fallback"]))
            "minecraft:add", "minecraft:mul" -> when (val inputs = node["inputs"]) {
                is List<*> -> inputs.all(::contextFreeProvider)
                else -> contextFreeProvider(inputs)
            }
            "minecraft:sub", "minecraft:div", "minecraft:mod" ->
                contextFreeProvider(node["left"]) && contextFreeProvider(node["right"])
            "minecraft:from_int", "minecraft:from_float", "minecraft:negate" -> contextFreeProvider(node["input"])
            else -> false
        }
        else -> false
    }

    /** Forward single-use scores to the following assignment or branch. */
    private fun scoreCopies(
        functions: Map<String, List<MinecraftInstruction>>,
        macros: Collection<String>,
        scalarReturns: Map<String, MinecraftLocation.Score>,
    ): Map<String, List<MinecraftInstruction>> {
        val mentions = mentions(functions, macros, scoreTemporary)
        return functions.mapValues { (_, body) ->
            buildList {
                for (command in body) {
                    val provider = if (command is MinecraftInstruction.Data)
                        forwardProvider(command, lastOrNull(), getOrNull(lastIndex - 1), mentions) else null
                    if (provider != null) {
                        removeAt(lastIndex)
                        add(provider)
                        continue
                    }
                    val returnCondition = if (command is MinecraftInstruction.Execute)
                        directReturnCondition(command, lastOrNull(), scalarReturn(getOrNull(lastIndex - 1), scalarReturns), mentions)
                    else null
                    if (returnCondition != null) {
                        removeAt(lastIndex)
                        add(returnCondition)
                        continue
                    }
                    val branch = if (command is MinecraftInstruction.Execute)
                        directCondition(command, getOrNull(lastIndex - 1), lastOrNull(), mentions) else null
                    if (branch != null) {
                        removeAt(lastIndex)
                        removeAt(lastIndex)
                        add(branch)
                        continue
                    }
                    val copy = command as? MinecraftInstruction.ScoreOperation
                    val replacement = if (copy != null && copy.operation == "=" && mentions[copy.source.player] == 2 &&
                        copy.target.player != "*" && !copy.target.player.startsWith('@')) {
                        when (val previous = lastOrNull()) {
                            is MinecraftInstruction.ScoreSet -> previous.takeIf { it.target == copy.source }?.copy(target = copy.target)
                            is MinecraftInstruction.Execute -> previous.takeIf {
                                it.clauses == listOf("store", "result", "score", copy.source.player, copy.source.objective) &&
                                    (it.body as? MinecraftInstruction.Data)?.operation == "get"
                            }?.copy(clauses = listOf("store", "result", "score", copy.target.player, copy.target.objective))
                            else -> null
                        }
                    } else null
                    if (replacement != null) removeAt(lastIndex)
                    add(replacement ?: command)
                }
            }
        }
    }

    private fun directReturnCondition(
        branch: MinecraftInstruction.Execute,
        assignment: MinecraftInstruction?,
        returned: MinecraftLocation.Score?,
        mentions: Map<String, Int>,
    ): MinecraftInstruction.Execute? {
        val copy = assignment as? MinecraftInstruction.ScoreOperation ?: return null
        if (copy.operation != "=" || copy.source != returned || copy.target.objective != "mcfpp_boolean" ||
            !temporaryHolder.matches(copy.target.player)) return null
        val temporary = scoreTemporary.findAll(copy.target.player).last().value
        if (mentions[temporary] != 2 ||
            branch.clauses != listOf("if", "score", copy.target.player, copy.target.objective, "matches", "1")) return null
        return branch.copy(clauses = listOf("if", "score", copy.source.player, copy.source.objective, "matches", "1"))
    }

    private fun forwardProvider(
        command: MinecraftInstruction.Data,
        assignment: MinecraftInstruction?,
        producer: MinecraftInstruction?,
        mentions: Map<String, Int>,
    ): MinecraftInstruction.Data? {
        if (command.operation != "modify" || command.suffix.size != 5 ||
            command.suffix.take(4) != floatCompute) return null
        val copy = assignment as? MinecraftInstruction.ScoreOperation ?: return null
        if (copy.operation != "=" || mentions[copy.target.player] != 2 || !scoreTemporary.matches(copy.source.player) ||
            !definesScore(producer, copy.source)) return null
        val expression = command.suffix.last()
        val from = FloatProviders.scoreProvider(copy.target.player, copy.target.objective)
        if (from !in expression) return null
        val to = FloatProviders.scoreProvider(copy.source.player, copy.source.objective)
        return command.copy(suffix = command.suffix.dropLast(1) + expression.replaceFirst(from, to))
    }

    private fun directCondition(
        branch: MinecraftInstruction.Execute,
        initializer: MinecraftInstruction?,
        materialization: MinecraftInstruction?,
        mentions: Map<String, Int>,
    ): MinecraftInstruction.Execute? {
        val reset = initializer as? MinecraftInstruction.ScoreSet ?: return null
        if (reset.value != "0" || mentions[reset.target.player] != 3 ||
            branch.clauses != listOf("if", "score", reset.target.player, reset.target.objective, "matches", "1")) return null
        val clauses = materializedCondition(reset.target, reset, materialization) ?: return null
        return branch.copy(clauses = clauses)
    }

    /** Keep the condition itself available until branch and NBT forwarding have finished. */
    private fun storeScoreConditions(body: List<MinecraftInstruction>): List<MinecraftInstruction> = buildList {
        for (instruction in body) {
            val reset = lastOrNull() as? MinecraftInstruction.ScoreSet
            val destination = reset?.target
            val condition = if (destination?.objective == "mcfpp_boolean") materializedCondition(destination, reset, instruction) else null
            if (destination != null && condition != null && condition[1] == "score") {
                val target = listOf(destination.player, destination.objective)
                val left = condition.subList(2, 4)
                val right = condition.drop(5).takeIf { condition[4] != "matches" }
                fun fixed(holder: String) = holder != "*" && !holder.startsWith('@')
                // The reset cannot be skipped when the comparison would read the value it sets.
                if (fixed(destination.player) && fixed(left[0]) && (right == null || fixed(right[0])) && left != target && right != target) {
                    removeAt(lastIndex)
                    add(MinecraftInstruction.Opaque("execute store success score ${destination.render()} ${condition.joinToString(" ")}"))
                    continue
                }
            }
            add(instruction)
        }
    }

    private fun materializedCondition(
        score: MinecraftLocation.Score,
        initializer: MinecraftInstruction?,
        materialization: MinecraftInstruction?,
    ): List<String>? {
        if (initializer != MinecraftInstruction.ScoreSet(score, "0")) return null
        val guarded = materialization as? MinecraftInstruction.Execute ?: return null
        if (guarded.body != MinecraftInstruction.ScoreSet(score, "1") || guarded.clauses.firstOrNull() !in setOf("if", "unless")) return null
        val clauses = guarded.clauses
        val simpleTest = when (clauses.getOrNull(1)) {
            "score" -> if (clauses.getOrNull(4) == "matches") clauses.size == 6
                else clauses.size == 7 && clauses[4] in setOf("=", "<", "<=", ">", ">=")
            "data" -> clauses.size == 5 && clauses[2] in setOf("storage", "entity")
            "predicate", "entity" -> clauses.size == 3
            else -> false
        }
        if (!simpleTest) return null
        return clauses
    }

}
