package top.mcfpp.optimization

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import top.mcfpp.analysis.Presence
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.optimization.mir.MirFramePlanning

/** Inline straight-line frame calls and materialize their values at the destination. */
internal object FrameValues {
    private val field = Regex("""\.(?:([A-Za-z0-9_+-]+)|("(?:[^"\\]|\\.)*"))""")
    private val frame = Regex("""stack_frame\[([0-9]+)](\..+)""")
    private val temporary = Regex("temp_[0-9]+")
    private val scoreWord = Regex("""[\w.+-]+""")
    private val literal = listOf("set", "value")
    private val copy = listOf("set", "from", "storage", "mcfpp:system")
    private val pop = MinecraftInstruction.Frame(false)

    private data class Slot(val frame: Int, val fields: List<String>) {
        val location get() = MinecraftLocation.FrameSlot(frame, fields.joinToString("", transform = { ".${StorageAccess.quotedKey(it)}" }))
        fun overlaps(other: Slot): Boolean = frame == other.frame &&
            (fields == other.fields.take(fields.size) || other.fields == fields.take(other.fields.size))
    }

    private sealed interface Value {
        data object Absent : Value
        data class Literal(val tag: Tag<*>) : Value
        data class Read(val source: Slot) : Value
        data class WithDefault(val read: Read, val fallback: Literal) : Value
        data class Record(val fields: Map<String, Value>) : Value
    }

    private sealed interface Step {
        data class Write(val target: Slot, val value: Value) : Step
        data class LoadScore(val instruction: MinecraftInstruction.Execute, val input: Slot) : Step
        data class UpdateScore(val instruction: MinecraftInstruction) : Step
    }
    private data class ScoreStore(val instruction: MinecraftInstruction.Execute, val target: Slot, val score: MinecraftLocation.Score) {
        fun at(destination: Slot): MinecraftInstruction.Execute = instruction.copy(
            clauses = instruction.clauses.take(2) + MinecraftLowering.tokens(destination.location.render()) + instruction.clauses.takeLast(2))
    }
    private data class Callee(val steps: List<Step>, val scoreResult: ScoreStore?, val codeSize: Int, val cost: Double)
    private data class Rewrite(val end: Int, val commands: List<MinecraftInstruction>)
    private val returned = Slot(0, listOf("return"))

    fun run(program: MutableMap<String, List<MinecraftInstruction>>, writable: Set<String>, config: OptimizationConfig,
            isolated: (String, String?) -> Boolean) {
        val cost = MinecraftCostEstimator(config.costs)
        val callees = if (config.enabled(PassIds.INLINE, 2) && config.enabled(PassIds.FRAMES)) {
            program.filterKeys { it in writable }.mapNotNull { (id, body) -> summarize(body, cost)?.let { id to it } }.toMap()
        } else emptyMap()
        val control = config.enabled(PassIds.CONTROL)
        if (callees.isNotEmpty()) {
            val input = program.toMap()
            for (id in writable) program[id] = inline(input.getValue(id), callees, cost,
                if (control) StoragePresence(input, id) else null)
        }
        if (config.enabled(PassIds.COPIES)) for (id in writable) sinkValues(program, id, isolated)
        if (control) {
            val input = program.toMap()
            for (id in writable) program[id] = StoragePresence(input, id).simplify(input.getValue(id))
            if (config.enabled(PassIds.COPIES)) for (id in writable) forwardStoredScores(program, id, isolated)
        }
    }

    private fun summarize(body: List<MinecraftInstruction>, cost: MinecraftCostEstimator): Callee? {
        val commands = body.filterNot { it is MinecraftInstruction.Comment }
        val exit = (commands.lastOrNull() as? MinecraftInstruction.Opaque)?.text ?: return null
        if (!exit.startsWith("return ") || exit.removePrefix("return ").toIntOrNull() == null) return null
        val scoreResult = scoreStore(commands.getOrNull(commands.lastIndex - 1))
        if (scoreResult != null && scoreResult.target != returned) return null
        val steps = commands.dropLast(if (scoreResult == null) 1 else 2).map { step(it) ?: return null }
        if (scoreResult == null && (steps.lastOrNull() as? Step.Write)?.target != returned) return null
        return Callee(steps, scoreResult, commands.sumOf { it.render().length }, cost.cost(commands))
    }

    // Only storage operations confined to the fresh frame and score commands with fixed addresses can move.
    private fun step(command: MinecraftInstruction): Step? = when (command) {
        is MinecraftInstruction.Data -> write(command)?.takeIf {
            it.target.frame == 0 && ((it.value as? Value.Read)?.source?.frame ?: 0) == 0
        }
        is MinecraftInstruction.Execute -> {
            val load = command.body as? MinecraftInstruction.Data
            val target = load?.target as? MinecraftLocation.FrameSlot
            if (load != null && target?.frame == 0 && command.loadsStorageScore() && fixedScore(command.clauses[3], command.clauses[4]) &&
                load.suffix in listOf(emptyList(), listOf("1"))) {
                slot(target.frame, target.path)?.let { Step.LoadScore(command, it) }
            } else null
        }
        is MinecraftInstruction.ScoreSet -> command.takeIf { fixedScore(it.target.player, it.target.objective) &&
            it.value.toIntOrNull() != null }?.let { Step.UpdateScore(it) }
        is MinecraftInstruction.ScoreOperation -> command.takeIf { fixedScore(it.target.player, it.target.objective) &&
            fixedScore(it.source.player, it.source.objective) }?.let { Step.UpdateScore(it) }
        else -> null
    }

    private fun inline(body: List<MinecraftInstruction>, callees: Map<String, Callee>,
                       cost: MinecraftCostEstimator, presence: StoragePresence?): List<MinecraftInstruction> {
        return buildList {
            var index = 0
            while (index < body.size) {
                val replacement = inlineCall(body, index, callees, cost, presence)
                val commands = replacement?.commands ?: listOf(body[index])
                addAll(commands)
                if (presence != null) commands.forEach(presence::advance)
                index = replacement?.end ?: index + 1
            }
        }
    }

    private fun inlineCall(body: List<MinecraftInstruction>, start: Int, callees: Map<String, Callee>,
                           cost: MinecraftCostEstimator, presence: StoragePresence?): Rewrite? {
        val seed = MirFramePlanning.pushedLiteral(body[start]) ?: return null
        var state = parse(seed) as? Value.Record ?: return null
        var index = start + 1
        while (true) {
            val input = write(body.getOrNull(index)) ?: break
            if (input.target.frame != 0 || input.target.fields.size != 1) break
            val read = input.value as? Value.Read
            val value = if (read == null) input.value else {
                if (read.source.frame == 0) return null
                Value.Read(read.source.copy(frame = read.source.frame - 1))
            }
            state = assign(state, input.target.fields, value) ?: return null
            index++
        }
        val call = body.getOrNull(index) as? MinecraftInstruction.Call ?: return null
        if (call.returning || call.arguments.isNotEmpty()) return null
        val callee = callees[call.target] ?: return null
        val capture = write(body.getOrNull(index + 1)) ?: return null
        if (capture.target.frame != 1 || capture.value != Value.Read(returned) || body.getOrNull(index + 2) != pop) return null
        // Frame reads resolve to the arguments they copied. Runtime score operations keep their original order.
        val replacement = mutableListOf<MinecraftInstruction>()
        for (step in callee.steps) when (step) {
            is Step.Write -> {
                val read = step.value as? Value.Read
                val value = if (read == null) step.value else resolve(state, read.source.fields) ?: return null
                state = assign(state, step.target.fields, value) ?: return null
            }
            is Step.LoadScore -> {
                val source = resolve(state, step.input.fields) as? Value.Read ?: return null
                val load = step.instruction.body as MinecraftInstruction.Data
                replacement.add(step.instruction.copy(body = load.copy(target = source.source.location)))
            }
            is Step.UpdateScore -> replacement.add(step.instruction)
        }
        val end = index + 3
        val original = body.subList(start, end)
        val destination = capture.target.copy(frame = 0)
        if (callee.scoreResult != null) replacement.add(callee.scoreResult.at(destination))
        else {
            val budget = original.sumOf { it.render().length } + callee.codeSize
            val result = materialize(destination, state.fields["return"] ?: Value.Absent, budget, presence) ?: return null
            replacement.addAll(result)
        }
        return Rewrite(end, replacement).takeIf { cost.cost(replacement) < cost.cost(original) + callee.cost }
    }

    private fun sinkValues(program: MutableMap<String, List<MinecraftInstruction>>, id: String,
                           isolated: (String, String?) -> Boolean) {
        // Resolve a record's consumer first so its fields are final destinations for earlier producers.
        var index = program.getValue(id).lastIndex
        while (index >= 0) {
            val body = program.getValue(id)
            val command = body[index]
            val score = scoreStore(command)?.takeIf { temporary(it.target) }
            val record = if (command is MinecraftInstruction.Data && (command.target as? MinecraftLocation.FrameSlot)?.path
                    ?.let { temporary.matches(it.removePrefix(".")) } == true) write(command)?.takeIf {
                temporary(it.target) && it.value is Value.Record
            } else null
            val member = (score?.target ?: record?.target)?.fields?.singleOrNull()
            val replacement = when {
                score != null -> sinkScore(body, index, score)
                record != null -> sinkRecord(body, index, record)
                else -> null
            }
            if (replacement == null || member == null) {
                index--
                continue
            }
            program[id] = body.take(index) + replacement.commands + body.drop(replacement.end)
            if (!isolated(id, member)) {
                program[id] = body
                index--
            }
        }
    }

    private fun temporary(slot: Slot): Boolean = slot.frame == 0 && slot.fields.singleOrNull()?.let(temporary::matches) == true

    /** Transfer a score to its consumer after branch simplification selects the storage read. */
    private tailrec fun forwardStoredScores(program: MutableMap<String, List<MinecraftInstruction>>, id: String,
                           isolated: (String, String?) -> Boolean) {
        val input = program.getValue(id)
        val presence = StoragePresence(program, id)
        var index = 0
        while (index < input.size) {
            val command = input[index]
            val store = scoreStore(command)
            if (store != null && store.target.frame == 0 && store.instruction.clauses[5] == "int" &&
                presence.hasCompoundParent(store.target.location) && hasScore(input, index, store.score)) {
                var loadIndex = index + 1
                val copy = write(input.getOrNull(loadIndex))?.takeIf {
                    it.value == Value.Read(store.target) && temporary(it.target) && !it.target.overlaps(store.target) &&
                        presence.hasCompoundParent(it.target.location)
                }
                if (copy != null) loadIndex++
                val load = input.getOrNull(loadIndex) as? MinecraftInstruction.Execute
                if (load != null && load.loadsStorageScore()) {
                    val read = load.body as MinecraftInstruction.Data
                    val target = MinecraftLocation.Score(load.clauses[3], load.clauses[4])
                    if (read.target == (copy?.target ?: store.target).location &&
                        read.suffix in listOf(emptyList(), listOf("1")) && fixedScore(target.player, target.objective)) {
                        forwardScore(program, id, input, index, loadIndex, store, copy, target, isolated)
                        // Revisit the rewritten body so later candidates see its actual commands and indices.
                        return forwardStoredScores(program, id, isolated)
                    }
                }
            }
            presence.advance(command)
            index++
        }
    }

    private fun hasScore(body: List<MinecraftInstruction>, before: Int, score: MinecraftLocation.Score): Boolean {
        for (index in before - 1 downTo 0) when (val command = body[index]) {
            is MinecraftInstruction.ScoreSet -> if (command.target == score) return true
            is MinecraftInstruction.ScoreOperation, is MinecraftInstruction.Comment -> Unit
            is MinecraftInstruction.Data -> if (command.suffix.take(2) != literal) return false
            is MinecraftInstruction.Execute -> {
                if (!command.loadsStorageScore()) return false
                if (command.clauses.drop(3) == listOf(score.player, score.objective)) return true
            }
            else -> return false
        }
        return false
    }

    private fun forwardScore(program: MutableMap<String, List<MinecraftInstruction>>, id: String,
                             body: List<MinecraftInstruction>, storeIndex: Int, loadIndex: Int,
                             store: ScoreStore, copy: Step.Write?, target: MinecraftLocation.Score,
                             isolated: (String, String?) -> Boolean) {
        val commands = body.toMutableList()
        val display = forwardDisplay(body.getOrNull(loadIndex + 1), target, store.score)
        if (display != null && scoreUsedOnlyHere(program, target) && isolated(id, null)) {
            commands[loadIndex + 1] = display
            commands.removeAt(loadIndex)
        } else commands[loadIndex] = MinecraftInstruction.ScoreOperation(target, "=", store.score)
        fun discard(start: Int, end: Int, member: String) {
            val removed = commands.subList(start, end).toList()
            commands.subList(start, end).clear()
            if (!isolated(id, member)) commands.addAll(start, removed)
        }
        program[id] = commands
        if (copy != null) discard(storeIndex + 1, storeIndex + 2, copy.target.fields.single())
        val seed = write(body.getOrNull(storeIndex - 1))
        val member = store.target.fields.first()
        val start = if (seed?.value is Value.Record && seed.target == Slot(0, listOf(member))) storeIndex - 1 else storeIndex
        discard(start, storeIndex + 1, member)
    }

    private fun forwardDisplay(command: MinecraftInstruction?, from: MinecraftLocation.Score,
                               to: MinecraftLocation.Score): MinecraftInstruction? {
        val text = (command as? MinecraftInstruction.Opaque)?.text ?: return null
        val parts = MinecraftLowering.tokens(text)
        if (parts.size != 3 || parts[0] != "tellraw") return null
        val component = runCatching { JSON.parseObject(parts[2]) }.getOrNull() ?: return null
        val score = component["score"] as? JSONObject ?: return null
        if (component.keys != setOf("type", "score") || component["type"] != "score" || score.keys != setOf("name", "objective") ||
            score["name"] != from.player || score["objective"] != from.objective) return null
        score["name"] = to.player
        score["objective"] = to.objective
        return MinecraftInstruction.Opaque("tellraw ${parts[1]} ${JSON.toJSONString(component)}")
    }

    private fun scoreUsedOnlyHere(program: Map<String, List<MinecraftInstruction>>, score: MinecraftLocation.Score): Boolean {
        if (!temporary.matches(score.player)) return false
        var uses = 0
        for (body in program.values) for (command in body) {
            val text = command.render()
            if ("scoreboard players list" in text || "scoreboard" in text && '*' in text) return false
            uses += scoreWord.findAll(text).count { it.value == score.player }
            if (uses > 2) return false
        }
        return uses == 2
    }

    private fun sinkScore(body: List<MinecraftInstruction>, start: Int, score: ScoreStore): Rewrite? {
        val next = write(body.getOrNull(start + 1)) ?: return null
        val seed = next.takeIf { it.value !is Value.Read && !it.target.overlaps(score.target) }
        val end = start + if (seed == null) 2 else 3
        val consumer = if (seed == null) next else write(body.getOrNull(end - 1)) ?: return null
        if (consumer.value != Value.Read(score.target) || consumer.target.overlaps(score.target) ||
            seed != null && !seed.target.overlaps(consumer.target)) return null
        val prefix = if (seed == null) emptyList() else listOf(body[start + 1])
        return Rewrite(end, prefix + score.at(consumer.target))
    }

    private fun sinkRecord(body: List<MinecraftInstruction>, start: Int, seed: Step.Write): Rewrite? {
        var state = seed.value as Value.Record
        var index = start + 1
        while (true) {
            val part = write(body.getOrNull(index)) ?: return null
            if (!part.target.overlaps(seed.target) || part.target == seed.target) break
            val read = part.value as? Value.Read
            if (read != null && read.source.overlaps(seed.target)) return null
            state = assign(state, part.target.fields.drop(1), part.value) ?: return null
            index++
        }
        val consumer = write(body[index]) ?: return null
        if (consumer.value != Value.Read(seed.target) || consumer.target.overlaps(seed.target)) return null
        val original = body.subList(start, index + 1)
        val replacement = materialize(consumer.target, state, original.sumOf { it.render().length }) ?: return null
        return Rewrite(index + 1, replacement).takeIf { replacement.size < original.size }
    }

    private fun slot(depth: Int, path: String): Slot? {
        val keys = mutableListOf<String>()
        var position = 0
        while (position < path.length) {
            val match = field.matchAt(path, position) ?: return null
            keys.add(match.groups[1]?.value ?: (parse(match.groupValues[2]) as? Value.Literal)
                ?.tag?.let { (it as? StringTag)?.value } ?: return null)
            position = match.range.last + 1
        }
        return Slot(depth, keys).takeIf { keys.isNotEmpty() }
    }

    private fun write(instruction: MinecraftInstruction?): Step.Write? {
        val data = instruction as? MinecraftInstruction.Data ?: return null
        val location = data.target as? MinecraftLocation.FrameSlot ?: return null
        if (data.operation != "modify") return null
        val target = slot(location.frame, location.path) ?: return null
        val value = when {
            data.suffix.size == 3 && data.suffix.take(2) == literal -> parse(data.suffix[2])
            data.suffix.size == 5 && data.suffix.take(4) == copy -> {
                frameSlot(data.suffix[4])?.let { Value.Read(it) }
            }
            else -> null
        } ?: return null
        return Step.Write(target, value)
    }

    private fun frameSlot(path: String): Slot? {
        val match = frame.matchEntire(path) ?: return null
        val depth = match.groupValues[1].toIntOrNull() ?: return null
        return slot(depth, match.groupValues[2])
    }

    private fun fixedScore(player: String, objective: String): Boolean =
        player != "*" && !player.startsWith('@') && "$(" !in player && "$(" !in objective

    private fun scoreStore(command: MinecraftInstruction?): ScoreStore? {
        val store = command as? MinecraftInstruction.Execute ?: return null
        val clauses = store.clauses
        if (clauses.size != 7 || clauses.take(4) != listOf("store", "result", "storage", "mcfpp:system") ||
            clauses[5] !in setOf("byte", "short", "int", "long", "float", "double") || clauses.last() != "1") return null
        val body = store.body as? MinecraftInstruction.Opaque ?: return null
        val get = MinecraftLowering.tokens(body.text)
        if (get.size != 5 || get.take(3) != listOf("scoreboard", "players", "get") || !fixedScore(get[3], get[4])) return null
        return frameSlot(clauses[4])?.let { ScoreStore(store, it, MinecraftLocation.Score(get[3], get[4])) }
    }

    private fun parse(text: String): Value? = if ("$(" in text) null else runCatching { value(NbtEncoding.parse(text)) }.getOrNull()

    private fun value(tag: Tag<*>): Value = if (tag is CompoundTag) Value.Record(tag.value.mapValues { value(it.value) })
        else Value.Literal(tag)

    private fun assign(record: Value.Record, path: List<String>, value: Value): Value.Record? {
        if (value == Value.Absent) return record
        val key = path.first()
        val old = record.fields[key]
        val updated = if (path.size == 1) {
            // A failed set-from retains the previous tag.
            if (old != null && value is Value.Read) Value.WithDefault(value, old as? Value.Literal ?: return null) else value
        } else assign(old as? Value.Record ?: return null, path.drop(1), value) ?: return null
        return Value.Record(record.fields + (key to updated))
    }

    private fun resolve(value: Value, path: List<String>): Value? {
        if (path.isEmpty()) return value
        return when (value) {
            is Value.Record -> resolve(value.fields[path.first()] ?: Value.Absent, path.drop(1))
            is Value.Read -> Value.Read(value.source.copy(fields = value.source.fields + path))
            Value.Absent, is Value.Literal -> Value.Absent
            is Value.WithDefault -> null
        }
    }

    private fun materialize(target: Slot, value: Value, budget: Int, presence: StoragePresence? = null): List<MinecraftInstruction>? {
        var remaining = budget
        val copies = mutableListOf<MinecraftInstruction>()
        var valid = true
        fun copyFrom(destination: Slot, read: Value.Read) {
            if (read.source.overlaps(target)) valid = false
            val source = read.source.location
            copies.add(MinecraftInstruction.Data("modify", destination.location, copy + "stack_frame[${source.frame}]${source.path}"))
        }
        fun seed(destination: Slot, value: Value): Tag<*>? {
            if (!valid || --remaining < 0) { valid = false; return null }
            return when (value) {
                Value.Absent -> null
                is Value.Literal -> value.tag
                is Value.Record -> CompoundTag().apply {
                    for ((field, child) in value.fields) {
                        seed(destination.copy(fields = destination.fields + field), child)?.let { put(field, it) }
                    }
                }
                is Value.Read -> {
                    copyFrom(destination, value)
                    null
                }
                is Value.WithDefault -> {
                    val known = presence?.presence(value.read.source.location) ?: Presence.Unknown
                    if (known != Presence.Absent) copyFrom(destination, value.read)
                    if (known == Presence.Present) null else value.fallback.tag
                }
            }
        }
        val initial = seed(target, value)
        if (!valid) return null
        if (initial == null) return copies
        val text = NbtEncoding.snbt(initial)
        if (text.length > budget) return null
        return listOf(MinecraftInstruction.Data("modify", target.location, literal + text)) + copies
    }
}
