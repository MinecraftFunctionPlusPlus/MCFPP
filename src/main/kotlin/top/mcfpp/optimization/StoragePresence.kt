package top.mcfpp.optimization

import top.mcfpp.analysis.Presence
import top.mcfpp.analysis.Presence.*
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.primitive.StringTag

private const val system = "mcfpp:system"

/** Must facts for fixed NBT members, independent of the contents of scalar tags. */
internal class StoragePresence(private val program: Map<String, List<MinecraftInstruction>>, entry: String) {
    private data class Root(val storage: String, val frame: Int? = null)
    private data class Address(val root: Root, val keys: List<String>)

    private data class Shape(
        val presence: Presence,
        val compound: Boolean? = null,
        val complete: Boolean = false,
        val fields: Map<String, Shape> = emptyMap(),
    ) {
        private val missingByDefault get() = complete || presence == Absent || compound == false
        fun member(key: String): Shape = fields[key] ?: if (missingByDefault) missing else unknown

        fun read(keys: List<String>): Shape = keys.fold(this) { parent, key -> parent.member(key) }

        fun update(keys: List<String>, index: Int, transform: (Shape) -> Shape): Shape {
            if (index == keys.size) return transform(this)
            val key = keys[index]
            return withMember(key, member(key).update(keys, index + 1, transform))
        }

        fun write(keys: List<String>, index: Int, value: Shape): Shape {
            if (index == keys.size) return value
            if (compound == false) return this
            val key = keys[index]
            val parent = when {
                compound == true -> this
                presence == Absent -> emptyRecord
                else -> copy(presence = Present, compound = true)
            }
            val written = parent.withMember(key, parent.member(key).write(keys, index + 1, value))
            // A path through an unknown tag can fail if an intermediate tag is not a compound.
            return if (compound == null && presence != Absent) join(written) else written
        }

        private fun withMember(key: String, value: Shape): Shape = copy(fields = fields + (key to value))

        fun join(other: Shape): Shape {
            if (this == other) return this
            val common = (fields.keys + other.fields.keys).associateWith { member(it).join(other.member(it)) }
            return Shape(if (presence == other.presence) presence else Unknown,
                compound.takeIf { it == other.compound }, missingByDefault && other.missingByDefault, common)
        }
    }

    private data class Facts(
        val roots: Map<Root, Shape> = emptyMap(),
        val predicates: Map<MinecraftLocation.Score, Boolean> = emptyMap(),
        val frameListUsable: Boolean = true,
    ) {
        private fun root(key: Root): Shape = roots[key] ?: if (key.frame == null) openRecord else unknown
        fun read(address: Address): Shape = root(address.root).read(address.keys)
        fun update(address: Address, transform: (Shape) -> Shape): Facts =
            copy(roots = roots + (address.root to root(address.root).update(address.keys, 0, transform)))

        fun write(address: Address, value: Shape): Facts {
            val current = root(address.root)
            if (address.root.frame != null && current.presence == Absent) return this
            return copy(roots = roots + (address.root to current.write(address.keys, 0, value)))
        }

        fun shift(delta: Int, top: Shape? = null): Facts {
            if (!frameListUsable) return copy(roots = roots.filterKeys { it.frame == null })
            val shifted = roots.mapNotNull { (key, value) ->
                val frame = key.frame ?: return@mapNotNull key to value
                if (frame + delta < 0 || frame == Int.MAX_VALUE) null else key.copy(frame = frame + delta) to value
            }.toMap()
            return copy(roots = if (top == null) shifted else shifted + (Root(system, 0) to top))
        }

        fun forget(storage: String): Facts = copy(roots = roots.filterKeys { it.storage != storage },
            frameListUsable = frameListUsable && storage != system)

        fun score(target: MinecraftLocation.Score, value: Boolean? = null): Facts = copy(predicates = when {
            "$(" in target.render() -> emptyMap()
            target.player == "*" || target.player.startsWith('@') -> predicates.filterKeys { it.objective != target.objective }
            value == null -> predicates - target
            else -> predicates + (target to value)
        })

        fun join(other: Facts): Facts = if (this == other) this else Facts(
            (roots.keys + other.roots.keys).associateWith { root(it).join(other.root(it)) },
            predicates.filter { (score, value) -> other.predicates[score] == value },
            frameListUsable && other.frameListUsable,
        )
    }

    private data class Flow(val next: Facts?, val returned: Facts? = null)
    private data class Condition(val size: Int, val value: Boolean?, val address: Address? = null, val positive: Boolean = true) {
        fun refine(facts: Facts, selected: Boolean): Facts = address?.let {
            facts.update(it) { old -> if (positive == selected) old.copy(presence = Present) else missing }
        } ?: facts
    }

    private val active = hashSetOf(entry)
    private var remaining = 0
    private var flow = Flow(Facts())

    fun presence(location: MinecraftLocation): Presence = address(location)?.let { flow.next?.read(it)?.presence } ?: Unknown

    fun hasCompoundParent(location: MinecraftLocation): Boolean {
        val target = address(location) ?: return false
        return target.keys.isNotEmpty() && flow.next?.read(target.copy(keys = target.keys.dropLast(1)))?.compound == true
    }

    fun advance(instruction: MinecraftInstruction) {
        val facts = flow.next ?: return
        remaining = 128 // Bound interpretation through recursive and shared command helpers.
        flow = transfer(instruction, facts)
    }

    /** Simplify presence predicates and the literal-default idiom without evaluating runtime numbers. */
    fun simplify(body: List<MinecraftInstruction>): List<MinecraftInstruction> = buildList {
        var index = 0
        while (index < body.size) {
            val command = body[index++]
            val next = body.getOrNull(index)
            val facts = flow.next
            val predicate = (next as? MinecraftInstruction.Execute)?.takeIf {
                command is MinecraftInstruction.ScoreSet && command.value == "0" &&
                    it.body == command.copy(value = "1") && it.clauses.size == 5 && it.clauses[1] == "data"
            }?.let { facts?.let { state -> condition(it.clauses, state)?.value } }
            if (predicate != null) {
                val reset = command as MinecraftInstruction.ScoreSet
                add(reset.copy(value = if (predicate) "1" else "0"))
                flow = Flow(facts!!.score(reset.target, predicate))
                index++
                continue
            }
            val default = command as? MinecraftInstruction.Data
            val copy = next as? MinecraftInstruction.Data
            val source = copy?.let(::copySource)
            if (default?.operation == "modify" && default.suffix.take(2) == setValue && default.target == copy?.target &&
                source != null && address(default.target)?.let { !overlaps(it, source) } == true) {
                when (facts?.read(source)?.presence) {
                    Present -> continue
                    Absent -> index++
                    else -> Unit
                }
            }
            simplify(command, facts)?.let { add(it) }
            advance(command)
        }
    }

    private fun simplify(instruction: MinecraftInstruction, facts: Facts?): MinecraftInstruction? {
        if (facts == null || "$(" in instruction.render()) return instruction
        if (instruction is MinecraftInstruction.Execute) {
            val test = condition(instruction.clauses, facts) ?: return instruction
            if (test.value == false) return null
            if (test.value == true) {
                val rest = instruction.clauses.drop(test.size)
                return if (rest.isEmpty()) instruction.body else instruction.copy(clauses = rest)
            }
        }
        if (instruction is MinecraftInstruction.Opaque) {
            val words = MinecraftLowering.tokens(instruction.text)
            val stored = storedPredicate(words, facts)
            if (stored != null && stored.second != null)
                return MinecraftInstruction.ScoreSet(stored.first, if (stored.second == true) "1" else "0")
        }
        return instruction
    }

    private fun transfer(instruction: MinecraftInstruction, facts: Facts): Flow {
        when (instruction) {
            is MinecraftInstruction.Comment -> return Flow(facts)
            is MinecraftInstruction.Frame -> return Flow(facts.shift(if (instruction.enter) 1 else -1,
                if (instruction.enter) emptyRecord else null))
            else -> Unit
        }
        if ("$(" in instruction.render()) return Flow(unknownEffects)
        return when (instruction) {
            is MinecraftInstruction.Data -> Flow(data(instruction, facts))
            is MinecraftInstruction.ScoreSet -> Flow(facts.score(instruction.target))
            is MinecraftInstruction.ScoreOperation -> Flow(facts.score(instruction.target).let {
                when (instruction.operation) {
                    "><" -> it.score(instruction.source)
                    "=" -> it.score(instruction.target, facts.predicates[instruction.source])
                    else -> it
                }
            })
            is MinecraftInstruction.Call -> {
                val after = call(instruction, facts)
                Flow(after, if (instruction.returning) after else null)
            }
            is MinecraftInstruction.Execute -> execute(instruction, facts)
            is MinecraftInstruction.Opaque -> opaque(instruction.text, facts)
            is MinecraftInstruction.Comment, is MinecraftInstruction.Frame -> Flow(facts)
        }
    }

    private fun data(command: MinecraftInstruction.Data, facts: Facts): Facts {
        if (command.operation == "get") return facts
        top.mcfpp.optimization.mir.MirFramePlanning.pushedLiteral(command)?.let { return facts.shift(1, shape(NbtEncoding.parse(it))) }
        val target = address(command.target) ?: return when (val location = command.target) {
            is MinecraftLocation.FrameSlot -> facts.forget(system)
            is MinecraftLocation.Nbt -> if (location.kind == "storage") facts.forget(storageId(location.target)) else facts
            else -> unknownEffects
        }
        // Replacing a list element or the frame array can redirect every frame-relative address.
        if (target.root.storage == system && (target.root.frame == null && target.keys.firstOrNull() == "stack_frame" ||
                target.root.frame != null && target.keys.isEmpty())) return facts.forget(system)
        if (command.operation == "remove") return facts.update(target) { missing }
        val suffix = command.suffix
        if (suffix.size == 3 && suffix.take(2) == setValue)
            parse(suffix.last())?.let { return facts.write(target, shape(it)) }
        if (suffix.take(2) == setFrom) {
            val value = copySource(command)?.let(facts::read) ?: unknown
            if (value.presence == Absent) return facts
            val written = facts.write(target, value.copy(presence = Present))
            // A missing source leaves the old destination and its descendants untouched.
            return if (value.presence == Present) written else facts.join(written)
        }
        return facts.forget(target.root.storage)
    }

    private fun execute(command: MinecraftInstruction.Execute, facts: Facts): Flow {
        val clauses = command.clauses
        val test = condition(clauses, facts)
        if (test != null) {
            if (test.value == false) return Flow(facts)
            val tail = clauses.drop(test.size)
            val selected = transfer(if (tail.isEmpty()) command.body else command.copy(clauses = tail), test.refine(facts, true))
            return if (test.value == true) selected else Flow(join(selected.next, test.refine(facts, false)), selected.returned)
        }
        if (clauses.size == 5 && clauses[0] == "store" && clauses[2] == "score") {
            val inner = transfer(command.body, facts)
            val target = MinecraftLocation.Score(clauses[3], clauses[4])
            return Flow(inner.next?.score(target), inner.returned?.score(target))
        }
        if (clauses.size == 7 && clauses[0] == "store" && clauses[2] == "storage" &&
            clauses[1] in setOf("result", "success") && clauses[5] in numericTags && clauses[6].toDoubleOrNull() != null &&
            (scoreGet(command.body) || (command.body as? MinecraftInstruction.Data)?.operation == "get")) {
            val target = address(clauses.subList(2, 5))
            if (target != null && target.keys.isNotEmpty())
                return Flow(facts.write(target, scalar))
            return Flow(facts.forget(storageId(clauses[3])))
        }
        // A fork or an opaque clause may execute arbitrary writes, including through aliases.
        return Flow(unknownEffects, if (returns(command.body)) unknownEffects else null)
    }

    private fun call(command: MinecraftInstruction.Call, facts: Facts): Facts {
        val body = program[command.target] ?: return unknownEffects
        if (command.arguments.isNotEmpty() || active.size >= 16 || !active.add(command.target)) return unknownEffects
        try {
            var next: Facts? = facts
            var returned: Facts? = null
            for (instruction in body) {
                val current = next ?: break
                if (--remaining < 0) return unknownEffects
                val step = transfer(instruction, current)
                returned = join(returned, step.returned)
                next = step.next
            }
            return join(next, returned) ?: unknownEffects
        } finally {
            active.remove(command.target)
        }
    }

    private fun opaque(text: String, facts: Facts): Flow {
        val words = MinecraftLowering.tokens(text)
        storedPredicate(words, facts)?.let { return Flow(facts.score(it.first, it.second)) }
        return when (words.firstOrNull()) {
            "return" -> {
                if (words.getOrNull(1) != "run") return Flow(null, facts)
                val result = transfer(MinecraftLowering.lower(words.drop(2).joinToString(" ")), facts)
                val after = join(result.next, result.returned)
                Flow(after, after)
            }
            "say", "tellraw", "title" -> Flow(facts)
            "scoreboard" -> Flow(when {
                words.take(3) == listOf("scoreboard", "players", "get") -> facts
                words.size >= 5 && words[1] == "players" && words[2] in setOf("add", "remove", "reset", "enable") ->
                    facts.score(MinecraftLocation.Score(words[3], words[4]))
                else -> facts.copy(predicates = emptyMap())
            })
            else -> Flow(unknownEffects)
        }
    }

    private fun condition(words: List<String>, facts: Facts): Condition? {
        val positive = when (words.firstOrNull()) {
            "if" -> true
            "unless" -> false
            else -> return null
        }
        if (words.size >= 5 && words[1] == "data") {
            if (words[2] !in setOf("storage", "entity", "block")) return null
            // A filtered path can still be a read-only condition, even when its presence is unknown.
            if (words[2] == "block") return if (words.size >= 7) Condition(7, null) else null
            val target = address(words.subList(2, 5)) ?: return Condition(5, null)
            val value = when (facts.read(target).presence) {
                Present -> positive
                Absent -> !positive
                Unknown -> null
            }
            return Condition(5, value, target, positive)
        }
        if (words.size >= 6 && words[1] == "score" && words[4] == "matches" && words[5] in setOf("0", "1")) {
            val known = facts.predicates[MinecraftLocation.Score(words[2], words[3])]
            return Condition(6, known?.let { ((words[5] == "1") == it) == positive })
        }
        if (words.size >= 7 && words[1] == "score" && words[4] in setOf("=", "<", "<=", ">", ">="))
            return Condition(7, null)
        if (words.size >= 6 && words[1] == "score" && words[4] == "matches") return Condition(6, null)
        return null
    }

    private fun storedPredicate(words: List<String>, facts: Facts): Pair<MinecraftLocation.Score, Boolean?>? {
        if (words.size != 11 || words.take(4) != listOf("execute", "store", "success", "score")) return null
        val test = condition(words.drop(6), facts) ?: return null
        return MinecraftLocation.Score(words[4], words[5]) to test.value
    }

    companion object {
        private val setValue = listOf("set", "value")
        private val setFrom = listOf("set", "from")
        private val frame = Regex("stack_frame\\[(\\d+)](.*)")
        private val member = Regex("""(?:[A-Za-z0-9_+:-]+|"(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*')""")
        private val numericTags = setOf("byte", "short", "int", "long", "float", "double")
        private val unknown = Shape(Unknown)
        private val missing = Shape(Absent)
        private val scalar = Shape(Present, compound = false)
        private val openRecord = Shape(Present, compound = true)
        private val emptyRecord = openRecord.copy(complete = true)
        private val unknownEffects = Facts(frameListUsable = false)

        private fun parse(text: String): Tag<*>? = runCatching { NbtEncoding.parse(text) }.getOrNull()
        private fun shape(tag: Tag<*>): Shape = if (tag is CompoundTag) emptyRecord.copy(fields = tag.value.mapValues { shape(it.value) }) else scalar
        private fun join(left: Facts?, right: Facts?): Facts? = if (left == null) right else if (right == null) left else left.join(right)
        private fun overlaps(a: Address, b: Address): Boolean = a.root == b.root &&
            (a.keys == b.keys.take(a.keys.size) || b.keys == a.keys.take(b.keys.size))

        private fun returns(command: MinecraftInstruction): Boolean = when (command) {
            is MinecraftInstruction.Execute -> returns(command.body)
            is MinecraftInstruction.Call -> command.returning
            is MinecraftInstruction.Opaque -> command.text.startsWith("return ")
            else -> false
        }

        private fun scoreGet(command: MinecraftInstruction): Boolean = (command as? MinecraftInstruction.Opaque)?.let {
            val words = MinecraftLowering.tokens(it.text)
            words.size == 5 && words.take(3) == listOf("scoreboard", "players", "get") && words[3] != "*" && !words[3].startsWith('@')
        } == true

        private fun copySource(copy: MinecraftInstruction.Data): Address? =
            if (copy.operation == "modify" && copy.suffix.take(2) == setFrom) address(copy.suffix.drop(2)) else null

        private fun address(location: MinecraftLocation): Address? = address(MinecraftLowering.tokens(location.render()))

        private fun address(words: List<String>): Address? {
            if (words.size != 3 || words[0] != "storage" || words.any { "$(" in it }) return null
            val storage = storageId(words[1])
            val path = words[2]
            val match = if (storage == system) frame.matchEntire(path) else null
            val index = match?.let { it.groupValues[1].toIntOrNull() ?: return null }
            val suffix = match?.groupValues?.get(2) ?: path
            if (index != null && suffix.isNotEmpty() && !suffix.startsWith('.')) return null
            val keys = mutableListOf<String>()
            var offset = if (index == null || suffix.isEmpty()) 0 else 1
            while (offset < suffix.length) {
                val key = member.matchAt(suffix, offset) ?: return null
                keys.add(if (key.value.first() in "\"'") (parse(key.value) as? StringTag)?.value ?: return null else key.value)
                offset = key.range.last + 1
                if (offset < suffix.length && (suffix[offset++] != '.' || offset == suffix.length)) return null
            }
            if (storage == system && index == null && keys.firstOrNull() == "stack_frame") return null
            return Address(Root(storage, index), keys)
        }

        private fun storageId(name: String): String = if (':' in name) name else "minecraft:$name"
    }
}
