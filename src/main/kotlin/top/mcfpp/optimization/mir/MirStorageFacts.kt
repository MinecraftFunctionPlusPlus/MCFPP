package top.mcfpp.optimization.mir

import top.mcfpp.analysis.Presence
import top.mcfpp.analysis.Presence.Absent
import top.mcfpp.analysis.Presence.Present
import top.mcfpp.analysis.Presence.Unknown
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.IntTag
import top.mcfpp.optimization.IntegerProviderArithmetic
import top.mcfpp.optimization.IntegerProviderArithmetic.intRange

/** Forward must-facts for NBT shape and boolean scoreboard predicates. */
internal class MirStorageFacts(
    private val program: Map<String, List<MirStatement>>,
    entry: String,
    hasFrame: Boolean = false,
    private val trackIntegerBounds: Boolean = false,
) {
    private data class Root(val target: MirLocation.NbtTarget, val frame: Int? = null)

    private data class Shape(
        val presence: Presence,
        val compound: Boolean? = null,
        val complete: Boolean = false,
        val fields: Map<String, Shape> = emptyMap(),
        val int: Boolean = false,
        val elements: List<Shape>? = null,
        val intBounds: LongRange? = null,
    ) {
        private val missingByDefault get() = complete || presence == Absent || compound == false
        fun member(name: String) = fields[name] ?: if (missingByDefault) missing else unknown

        fun read(path: NbtPath): Shape = if (path.rootFilter != null) unknown else path.segments.fold(this) { parent, segment ->
            when (segment) {
                is NbtSegment.Field -> parent.member(segment.name)
                is NbtSegment.Index -> if (segment.index < 0) unknown
                    else parent.elements?.let { it.getOrNull(segment.index) ?: missing } ?: unknown
                else -> unknown
            }
        }

        private fun updateElement(index: Int, transform: (Shape) -> Shape?): Shape {
            val list = elements ?: return unknown
            if (index < 0) return copy(elements = null)
            val before = list.getOrNull(index) ?: return this
            val after = transform(before)
            val updated = list.toMutableList().apply {
                if (after == null) removeAt(index) else this[index] = after
            }
            return copy(elements = updated)
        }

        fun update(path: NbtPath, transform: (Shape) -> Shape): Shape {
            if (path.rootFilter != null) return unknown
            fun write(shape: Shape, index: Int): Shape {
                val segment = path.segments.getOrNull(index) ?: return transform(shape)
                if (segment is NbtSegment.Index) return shape.updateElement(segment.index) { before ->
                    val after = write(before, index + 1)
                    // On homogeneous lists a type-changing replacement may be rejected.
                    if (index < path.segments.lastIndex || before.int && after.int ||
                        before.compound == true && after.compound == true) after else before.join(after)
                }
                val key = (segment as? NbtSegment.Field)?.name ?: return unknown
                if (shape.compound == false) return shape
                val parent = when {
                    shape.compound == true -> shape
                    shape.presence == Absent -> emptyRecord
                    else -> shape.copy(presence = Present, compound = true)
                }
                val result = parent.copy(fields = parent.fields + (key to write(parent.member(key), index + 1)))
                return if (shape.compound == null && shape.presence != Absent) shape.join(result) else result
            }
            return write(this, 0)
        }

        fun write(path: NbtPath, value: Shape): Shape = update(path) { value }

        fun markAbsent(path: NbtPath): Shape {
            if (path.rootFilter != null) return unknown
            fun remove(shape: Shape, index: Int): Shape {
                val segment = path.segments.getOrNull(index) ?: return missing
                if (segment is NbtSegment.Index) return shape.updateElement(segment.index) {
                    if (index == path.segments.lastIndex) null else remove(it, index + 1)
                }
                val key = (segment as? NbtSegment.Field)?.name ?: return unknown
                if (shape.presence == Absent || shape.compound == false) return shape
                return shape.copy(fields = shape.fields + (key to remove(shape.member(key), index + 1)))
            }
            return remove(this, 0)
        }

        fun refine(path: NbtPath, value: Shape): Shape {
            val fields = path.fixedFieldChain() ?: return this
            if (value.presence == Absent) return markAbsent(path)
            fun present(shape: Shape, index: Int): Shape {
                if (index == fields.size) return value
                if (shape.presence == Absent || shape.compound == false) return shape
                val parent = if (shape.compound == true) shape else shape.copy(presence = Present, compound = true)
                val key = fields[index]
                return parent.copy(fields = parent.fields + (key to present(parent.member(key), index + 1)))
            }
            return present(this, 0)
        }

        fun join(other: Shape): Shape {
            if (this == other) return this
            val common = (fields.keys + other.fields.keys).associateWith { member(it).join(other.member(it)) }
            val commonElements = if (elements != null && other.elements?.size == elements.size)
                elements.zip(other.elements, Shape::join) else null
            return Shape(if (presence == other.presence) presence else Unknown,
                compound.takeIf { it == other.compound }, missingByDefault && other.missingByDefault, common,
                int && other.int, commonElements, union(intBounds, other.intBounds))
        }
    }

    private data class Address(val root: Root, val path: NbtPath)

    private data class Facts(
        val roots: Map<Root, Shape> = emptyMap(),
        val predicates: Map<MirLocation.Score, Boolean> = emptyMap(),
        val frameListUsable: Boolean = true,
        val scoreBounds: Map<MirLocation.Score, LongRange> = emptyMap(),
    ) {
        private fun root(key: Root): Shape = roots[key] ?: if (key.frame == null) openRecord else unknown
        fun read(address: Address) = root(address.root).read(address.path)
        fun update(address: Address, transform: (Shape) -> Shape): Facts = copy(
            roots = roots + (address.root to root(address.root).update(address.path, transform)))

        fun refine(address: Address, value: Shape): Facts = copy(
            roots = roots + (address.root to root(address.root).refine(address.path, value)))

        fun remove(address: Address): Facts = copy(
            roots = roots + (address.root to root(address.root).markAbsent(address.path)))

        fun write(address: Address, value: Shape): Facts {
            val current = root(address.root)
            if (address.root.frame != null && current.presence == Absent) return this
            return copy(roots = roots + (address.root to current.write(address.path, value)))
        }

        fun shift(delta: Int, top: Shape? = null): Facts {
            if (!frameListUsable) return copy(roots = roots.filterKeys { it.frame == null })
            val shifted = roots.mapNotNull { (key, value) ->
                val frame = key.frame ?: return@mapNotNull key to value
                if (frame + delta < 0 || frame == Int.MAX_VALUE) null else key.copy(frame = frame + delta) to value
            }.toMap()
            return copy(roots = if (top == null) shifted else shifted + (Root(system, 0) to top))
        }

        fun forget(storage: MirLocation.NbtTarget): Facts = copy(
            roots = roots.filterKeys { it.target != storage },
            frameListUsable = frameListUsable && storage != system,
        )

        fun withoutEntityAndBlockFacts(): Facts = copy(
            roots = roots.filterKeys { it.target is MirLocation.NbtTarget.Storage },
        )

        fun score(target: MirLocation.Score, value: Boolean? = null, bounds: LongRange? = null): Facts {
            if (target.isSelectorOrWildcard || "$(" in target.render())
                return copy(predicates = emptyMap(), scoreBounds = emptyMap())
            return copy(predicates = if (value == null) predicates - target else predicates + (target to value),
                scoreBounds = if (bounds == null) scoreBounds - target else scoreBounds + (target to bounds))
        }

        fun join(other: Facts): Facts = if (this == other) this else Facts(
            (roots.keys + other.roots.keys).associateWith { root(it).join(other.root(it)) },
            predicates.filter { (score, value) -> other.predicates[score] == value },
            frameListUsable && other.frameListUsable,
            scoreBounds.mapNotNull { (score, range) -> union(range, other.scoreBounds[score])?.let { score to it } }.toMap(),
        )

        fun unknownEffects(): Facts = Facts(
            roots = roots.mapValues { (root, _) ->
                if (root.frame == null && root.target is MirLocation.NbtTarget.Storage) openRecord else unknown
            },
            frameListUsable = false,
        )
    }

    private data class Flow(val next: Facts?, val returned: Facts? = null)
    private data class Condition(val size: Int, val value: Boolean?, val address: Address? = null, val positive: Boolean = true) {
        fun refine(facts: Facts, selected: Boolean): Facts = address?.let { target ->
            facts.refine(target, if (positive == selected) facts.read(target).copy(presence = Present) else missing)
        } ?: facts
    }

    private val active = hashSetOf(entry)
    private var remaining = 0
    private var onCall: ((String, Facts) -> Unit)? = null
    private var flow = Flow(if (hasFrame) Facts(roots = mapOf(Root(system, 0) to openRecord)) else Facts())

    fun presence(location: MirLocation): Presence = address(location)?.let { flow.next?.read(it)?.presence } ?: Unknown

    fun isPresentInt(location: MirLocation): Boolean = intBounds(location) != null

    fun intBounds(location: MirLocation): LongRange? = flow.next?.let { intBounds(location, it) }

    fun scoreBounds(score: MirLocation.Score): LongRange? = flow.next?.scoreBounds?.get(score)

    fun isSingletonList(location: MirLocation.Nbt): Boolean =
        address(location)?.let { flow.next?.read(it)?.elements?.size } == 1

    private fun intBounds(location: MirLocation, facts: Facts): LongRange? {
        val shape = address(location)?.let(facts::read) ?: return null
        return if (shape.presence == Present && shape.int) shape.intBounds ?: intRange else null
    }

    fun hasCompoundParent(location: MirLocation): Boolean {
        val target = address(location) ?: return false
        val fields = target.path.fixedFieldChain() ?: return false
        if (fields.isEmpty()) return false
        return flow.next?.read(target.copy(path = NbtPath(segments = fields.dropLast(1).map(NbtSegment::Field))))?.compound == true
    }

    fun advance(statement: MirStatement) {
        val facts = flow.next ?: return
        remaining = 128
        flow = transfer(statement.op, facts)
    }

    /** Fold known presence tests, stored predicates, and literal-default reads. */
    fun simplify(body: List<MirStatement>): List<MirStatement> = buildList {
        var index = 0
        while (index < body.size) {
            val statement = body[index++]
            val next = body.getOrNull(index)
            val facts = flow.next
            val folded = (next?.op as? MirInstruction.Execute)?.takeIf { execute ->
                statement.op is MirInstruction.ScoreSet && statement.op.value == 0 &&
                    execute.body == statement.op.copy(value = 1) && execute.clauses.size == 1
            }?.let { execute -> facts?.let { condition(execute.clauses, it)?.value } }
            if (folded != null) {
                val reset = statement.op as MirInstruction.ScoreSet
                add(statement.copy(op = reset.copy(value = if (folded) 1 else 0)).withMetadataFrom(next!!))
                val value = if (folded) 1L else 0L
                flow = Flow(facts!!.score(reset.target, folded, (value..value).takeIf { trackIntegerBounds }))
                index++
                continue
            }
            val default = statement.op as? MirInstruction.DataModify
            val copy = next?.op as? MirInstruction.DataModify
            val source = (copy?.source as? DataSource.From)?.location?.let(::address)
            val target = default?.target?.let(::address)
            if (default?.mode == DataModifyMode.SET && default.source is DataSource.Value &&
                copy?.mode == DataModifyMode.SET && copy.source is DataSource.From && default.target == copy.target &&
                source != null && target != null && !overlaps(target, source)) {
                when (facts?.read(source)?.presence) {
                    Present -> {
                        add(withMetadata(next!!, statement))
                        advance(statement)
                        advance(next)
                        index++
                        continue
                    }
                    Absent -> {
                        val fallback = withMetadata(statement, next!!)
                        simplify(fallback, facts)?.let(::add)
                        advance(statement)
                        advance(next)
                        index++
                        continue
                    }
                    else -> Unit
                }
            }
            simplify(statement, facts)?.let(::add)
            advance(statement)
        }
    }

    private fun simplify(statement: MirStatement, facts: Facts?): MirStatement? {
        if (facts == null || statement.op is MirInstruction.Opaque && "$(" in statement.op.text) return statement
        val execute = statement.op as? MirInstruction.Execute ?: return statement
        val test = condition(execute.clauses, facts) ?: return statement
        if (test.value == false) return statement.takeIf { test.size > 1 || it.tags.isNotEmpty() }
        if (test.value == true) {
            val conditionIndex = test.size - 1
            if (execute.body == MirInstruction.ConditionResult && conditionIndex == execute.clauses.lastIndex)
                return statement
            val rest = execute.clauses.filterIndexed { index, _ -> index != conditionIndex }
            val replacement = if (rest.isEmpty()) execute.body else execute.copy(clauses = rest)
            return statement.copy(op = replacement)
        }
        return statement
    }

    private fun transfer(op: MirInstruction, facts: Facts): Flow {
        when (op) {
            is MirInstruction.Comment -> return Flow(facts)
            is MirInstruction.Frame -> return Flow(facts.shift(if (op.enter) 1 else -1,
                if (op.enter) parseShape(op.initialCompound) ?: unknown else null))
            is MirInstruction.Return -> return Flow(null, facts)
            else -> Unit
        }
        return when (op) {
            is MirInstruction.DataGet, is MirInstruction.ScoreGet, is MirInstruction.ConditionResult, is MirInstruction.Tellraw -> Flow(facts)
            is MirInstruction.ScoreSet -> Flow(facts.score(op.target,
                op.value.takeIf { it == 0 || it == 1 }?.let { it == 1 },
                if (trackIntegerBounds) exact(op.value) else null))
            is MirInstruction.ScoreAdd -> Flow(facts.score(op.target, bounds = facts.scoreBounds[op.target]?.let {
                IntegerProviderArithmetic.bounds(if (op.isRemove) "-" else "+", it, exact(op.delta))
            }))
            is MirInstruction.ScoreOp -> Flow(facts.score(op.target).let {
                when (op.op) {
                    "><" -> it.score(op.source)
                    "=" -> it.score(op.target, facts.predicates[op.source], facts.scoreBounds[op.source])
                    else -> {
                        val left = facts.scoreBounds[op.target]
                        val right = facts.scoreBounds[op.source]
                        if (left == null || right == null) it
                        else it.score(op.target, bounds = IntegerProviderArithmetic.bounds(op.op.removeSuffix("="), left, right))
                    }
                }
            })
            is MirInstruction.DataRemove -> address(op.target)?.let {
                Flow(if (isFrameRootMutation(it)) facts.forget(system) else facts.remove(it))
            }
                ?: Flow(facts.unknownEffects())
            is MirInstruction.DataModify -> Flow(data(op, facts))
            is MirInstruction.Execute -> execute(op, facts)
            is MirInstruction.Call -> {
                val after = call(op, facts)
                if (op.returning) Flow(null, after) else Flow(after)
            }
            is MirInstruction.ReturnRun -> {
                val result = transfer(op.body, facts)
                val after = join(result.next, result.returned)
                Flow(null, after)
            }
            is MirInstruction.Opaque -> opaque(op, facts)
            is MirInstruction.Compute -> Flow(facts.unknownEffects())
            is MirInstruction.Frame, is MirInstruction.Comment, is MirInstruction.Return -> Flow(facts)
        }
    }

    private fun data(command: MirInstruction.DataModify, facts: Facts): Facts {
        val target = address(command.target) ?: return facts.unknownEffects()
        if (isFrameRootMutation(target)) return facts.forget(system)
        if (command.mode == DataModifyMode.MERGE && facts.read(target).compound == true)
            return facts.write(target, openRecord)
        if (command.mode == DataModifyMode.SET) when (val source = command.source) {
            is DataSource.Value -> return parseShape(source.snbt)?.let { facts.write(target, it) } ?: facts.forget(target.root.target)
            is DataSource.From -> {
                // Different entity selectors and block coordinates can name the same source.
                val read = address(source.location)?.takeIf { it.root.target is MirLocation.NbtTarget.Storage }
                    ?.let(facts::read) ?: unknown
                if (read.presence == Absent) return facts
                val written = facts.write(target, read.copy(presence = Present))
                return if (read.presence == Present) written else facts.join(written)
            }
            else -> Unit
        }
        return facts.forget(target.root.target)
    }

    private fun execute(command: MirInstruction.Execute, facts: Facts): Flow {
        val test = condition(command.clauses, facts)
        if (test != null) {
            val conditionIndex = test.size - 1
            fun failed(): Facts = command.clauses.take(conditionIndex).fold(test.refine(facts, false)) { state, clause ->
                when (clause) {
                    is ExecuteClause.StoreScore -> state.score(clause.score, false, if (trackIntegerBounds) 0L..0L else null)
                    is ExecuteClause.StoreNbt -> address(clause.location)?.let { state.forget(it.root.target) }
                        ?: state.unknownEffects()
                    else -> state
                }
            }
            if (test.value == false) return Flow(failed())
            val remaining = command.clauses.filterIndexed { index, _ -> index != conditionIndex }
            val branch = if (remaining.isEmpty()) command.body else command.copy(clauses = remaining)
            val selected = transfer(branch, test.refine(facts, true))
            return if (test.value == true) selected
            else Flow(join(selected.next, failed()), selected.returned)
        }
        if (command.clauses.any { it !is ExecuteClause.StoreScore && it !is ExecuteClause.StoreNbt }) {
            val context = command.clauses.indexOfFirst { it !is ExecuteClause.StoreScore }
            if (command.clauses.getOrNull(context)?.selectsAtMostOneContext() == true) {
                val base = facts.withoutEntityAndBlockFacts()
                val stores = command.clauses.take(context)
                val rest = stores + command.clauses.drop(context + 1)
                val selected = transfer(if (rest.isEmpty()) command.body else command.copy(clauses = rest), base)
                val skipped = stores.fold(base) { state, store -> state.score((store as ExecuteClause.StoreScore).score) }
                return Flow(join(skipped, selected.next?.withoutEntityAndBlockFacts()),
                    selected.returned?.withoutEntityAndBlockFacts())
            }
            if (command.clauses.all { it is ExecuteClause.As || it is ExecuteClause.OpaqueClause && it.tokens == listOf("at", "@s") } &&
                command.body.isEntityOnlyCommand()) return Flow(facts.withoutEntityAndBlockFacts())
            // Context modifiers can skip or repeat the body and change the entity a location denotes.
            val unknown = facts.unknownEffects()
            return Flow(unknown, unknown.takeIf { command.body.returns() })
        }
        val inner = transfer(command.body, facts)
        var next = inner.next
        var returned = inner.returned
        for (clause in command.clauses) when (clause) {
            is ExecuteClause.StoreScore -> {
                val result = if (command.body == MirInstruction.ConditionResult) conditionValue(command.clauses, facts) else null
                val bounds = when {
                    !trackIntegerBounds -> null
                    clause.kind == StoreKind.SUCCESS -> if (result == null) 0L..1L else exact(if (result) 1 else 0)
                    command.body is MirInstruction.DataGet && command.body.scale in setOf(null, "1") ->
                        intBounds(command.body.target, facts)
                    else -> null
                }
                next = next?.score(clause.score, result, bounds)
                returned = returned?.score(clause.score, result, bounds)
            }
            is ExecuteClause.StoreNbt -> address(clause.location)?.let { target ->
                if (isFrameRootMutation(target)) {
                    next = next?.forget(system)
                    returned = returned?.forget(system)
                    continue
                }
                val sourcePresence = when (val body = command.body) {
                    is MirInstruction.DataGet -> address(body.target)?.let(facts::read)?.presence ?: Unknown
                    is MirInstruction.ScoreGet, is MirInstruction.ConditionResult -> Present
                    else -> Unknown
                }
                val bounds = (command.body as? MirInstruction.ScoreGet)?.takeIf {
                    clause.kind == StoreKind.RESULT && clause.scale == "1"
                }?.let { facts.scoreBounds[it.target] }
                val stored = if (clause.valueType == "int") intTag.copy(intBounds = bounds) else scalar
                if (sourcePresence == Absent && clause.kind == StoreKind.RESULT) Unit
                else {
                    val after = next?.write(target, stored)
                    next = if (sourcePresence == Unknown && clause.kind == StoreKind.RESULT) join(next, after) else after
                    val returnedAfter = returned?.write(target, stored)
                    returned = if (sourcePresence == Unknown && clause.kind == StoreKind.RESULT) join(returned, returnedAfter) else returnedAfter
                }
            } ?: run { next = next?.unknownEffects(); returned = returned?.unknownEffects() }
            else -> Unit
        }
        return Flow(next, returned)
    }

    private fun ExecuteClause.selectsAtMostOneContext(): Boolean = when (this) {
        is ExecuteClause.As -> target == "@s" || !target.startsWith('@') && "$(" !in target
        is ExecuteClause.OpaqueClause -> tokens == listOf("on", "origin") || tokens == listOf("at", "@s") ||
            tokens.firstOrNull() == "summon"
        else -> false
    }

    private fun conditionValue(clauses: List<ExecuteClause>, facts: Facts): Boolean? {
        val tests = clauses.filter { it is ExecuteClause.IfData || it is ExecuteClause.IfScoreMatches }
        if (tests.isEmpty() || clauses.any { it !in tests && it !is ExecuteClause.StoreNbt && it !is ExecuteClause.StoreScore }) return null
        val values = tests.map { condition(listOf(it), facts)?.value ?: return null }
        return values.all { it }
    }

    private fun call(command: MirInstruction.Call, facts: Facts): Facts {
        val target = StorageId.normalize(command.target)
        val body = program[target] ?: return facts.unknownEffects()
        if (command.withClause != null) return body.singleOrNull { it.isExecutable() }?.op
            ?.let { (it as? MirInstruction.Opaque)?.macroBody as? MirInstruction.DataModify }
            ?.takeIf { it.mode == DataModifyMode.SET && it.source is DataSource.Value }
            ?.target?.let(::address)?.let { facts.forget(it.root.target) } ?: facts.unknownEffects()
        if (active.size == 1) onCall?.invoke(target, facts)
        if (active.size >= 16 || !active.add(target)) return facts.unknownEffects()
        try {
            var next: Facts? = facts
            var returned: Facts? = null
            for (statement in body) {
                val current = next ?: break
                if (--remaining < 0) return facts.unknownEffects()
                val step = transfer(statement.op, current)
                returned = join(returned, step.returned)
                next = step.next
            }
            return join(next, returned) ?: facts.unknownEffects()
        } finally {
            active.remove(target)
        }
    }

    private fun opaque(op: MirInstruction.Opaque, facts: Facts): Flow {
        if (op.isMacro) return Flow(facts.unknownEffects())
        val tokens = MirCodec.tokenize(op.text)
        return when {
            tokens.take(2) == listOf("return", "run") -> {
                val inner = transfer(MirCodec.parse(tokens.drop(2).joinToString(" ")).op, facts)
                val after = join(inner.next, inner.returned)
                Flow(null, after)
            }
            tokens.firstOrNull() == "return" -> Flow(null, facts)
            tokens.firstOrNull() in setOf("say", "tellraw", "title") -> Flow(facts)
            op.isEntityOnlyCommand() -> Flow(facts.withoutEntityAndBlockFacts())
            tokens.take(3) == listOf("scoreboard", "players", "get") -> Flow(facts)
            tokens.size == 6 && tokens.take(2) == listOf("scoreboard", "players") &&
                tokens[2] in setOf("add", "remove") -> Flow(facts.score(MirLocation.Score(tokens[3], tokens[4])))
            else -> Flow(facts.unknownEffects())
        }
    }

    private fun MirInstruction.isEntityOnlyCommand(): Boolean {
        if (this !is MirInstruction.Opaque || isMacro) return false
        val tokens = MirCodec.tokenize(text)
        return tokens.firstOrNull() in setOf("tag", "kill") || tokens.take(3) == listOf("data", "merge", "entity")
    }

    private fun condition(clauses: List<ExecuteClause>, facts: Facts): Condition? {
        val index = clauses.indexOfFirst { it !is ExecuteClause.StoreScore && it !is ExecuteClause.StoreNbt }
        if (index < 0) return null
        val first = clauses[index]
        return when (first) {
            is ExecuteClause.IfData -> {
                val address = address(MirLocation.Nbt(first.target, first.path)) ?: return Condition(index + 1, null)
                val known = facts.read(address).presence
                Condition(index + 1, when (known) {
                    Present -> !first.negated
                    Absent -> first.negated
                    Unknown -> null
                }, address, !first.negated)
            }
            is ExecuteClause.IfScoreMatches -> if (first.range in setOf("0", "1")) {
                val value = facts.predicates[first.score]?.let { ((first.range == "1") == it) != first.negated }
                Condition(index + 1, value)
            } else Condition(index + 1, null)
            is ExecuteClause.IfScoreCompare, is ExecuteClause.IfPredicate, is ExecuteClause.IfEntity -> Condition(index + 1, null)
            else -> null
        }
    }

    private fun withMetadata(replacement: MirStatement, removed: MirStatement) = replacement.withMetadataFrom(removed)

    private fun address(location: MirLocation): Address? {
        val frame = location.frameSlot()
        if (frame != null) return Address(Root(system, frame.frame), frame.tail)
        val nbt = location.nbtAddress() ?: return null
        val target = when (val address = nbt.target) {
            is MirLocation.NbtTarget.Storage -> MirLocation.NbtTarget.Storage(StorageId.normalize(address.storage))
            else -> address
        }
        if (target is MirLocation.NbtTarget.Storage && "$(" in target.storage) return null
        return Address(Root(target), nbt.path)
    }

    private fun isFrameRootMutation(address: Address): Boolean = address.root.target == system &&
        address.root.frame == null && (address.path.firstField() == "stack_frame" || address.path.firstField() == null)

    private fun overlaps(left: Address, right: Address): Boolean = left.root == right.root &&
        (left.path.isPrefixOf(right.path) || right.path.isPrefixOf(left.path))

    private fun parseShape(text: String): Shape? = runCatching { shape(NbtEncoding.parse(text)) }.getOrNull()

    private fun shape(tag: Tag<*>): Shape = when (tag) {
        is CompoundTag -> Shape(Present, compound = true, complete = true, fields = tag.value.mapValues { shape(it.value) })
        is ListTag -> scalar.copy(elements = tag.map(::shape))
        is IntTag -> if (trackIntegerBounds) intTag.copy(intBounds = exact(tag.value)) else intTag
        else -> scalar
    }

    private fun join(left: Facts?, right: Facts?): Facts? = when {
        left == null -> right
        right == null -> left
        else -> left.join(right)
    }

    companion object {
        private val system = MirLocation.NbtTarget.Storage(SYSTEM_STORAGE)
        private val unknown = Shape(Unknown)
        private val missing = Shape(Absent)
        private val scalar = Shape(Present, compound = false)
        private val intTag = scalar.copy(int = true)
        private val openRecord = Shape(Present, compound = true)
        private val emptyRecord = openRecord.copy(complete = true)

        private fun exact(value: Int) = value.toLong().let { it..it }
        private fun union(a: LongRange?, b: LongRange?): LongRange? =
            if (a == null || b == null) null else minOf(a.first, b.first)..maxOf(a.last, b.last)

        /** Join storage facts only for private helpers with a complete set of modeled call sites. */
        fun displayEntries(
            program: LinkedMirProgram, privateHelpers: Set<String>, framed: Set<String>, displays: List<String>,
        ): Map<String, MirStorageFacts> {
            if (displays.isEmpty() || privateHelpers.isEmpty()) return emptyDisplayEntries(program, framed, displays)
            val analysis = program.analysis
            val callers = mutableMapOf<String, MutableList<String>>()
            for ((owner, body) in program.bodies) for (statement in body) {
                val target = modeledCall(statement.op) ?: continue
                if (target in privateHelpers && target !in framed) callers.getOrPut(target, ::mutableListOf).add(owner)
            }
            val eligible = callers.filter { (id, sites) -> analysis.exactlyCalls(id, sites.size) }
            val tracked = mutableSetOf<String>()
            val roots = mutableSetOf<String>()
            val pending = ArrayDeque(displays)
            while (pending.isNotEmpty()) {
                val id = pending.removeFirst()
                val incoming = eligible[id]
                if (incoming == null) roots += id
                else if (tracked.add(id)) pending.addAll(incoming)
            }

            val entries = mutableMapOf<String, Facts>()
            val changes = mutableMapOf<String, Int>()
            pending.addAll(roots)
            val queued = roots.toMutableSet()
            var converged = true
            while (pending.isNotEmpty()) {
                val id = pending.removeFirst()
                queued.remove(id)
                val entry = MirStorageFacts(program.bodies, id, id in framed)
                entries[id]?.let { entry.flow = Flow(it) }
                entry.onCall = update@{ target, facts ->
                    if (target !in tracked) return@update
                    val before = entries[target]
                    val after = before?.join(facts.withoutEntityAndBlockFacts()) ?: facts.withoutEntityAndBlockFacts()
                    if (after != before) {
                        // A recursive helper can build an arbitrarily deep record.
                        val count = changes.merge(target, 1, Int::plus)!!
                        if (count > 8) {
                            converged = false
                            return@update
                        }
                        entries[target] = after
                        if (queued.add(target)) pending.add(target)
                    }
                }
                program.bodies.getValue(id).forEach(entry::advance)
                if (!converged) return emptyDisplayEntries(program, framed, displays)
            }
            return emptyDisplayEntries(program, framed, displays).onEach { (id, tracker) ->
                entries[id]?.let { tracker.flow = Flow(it) }
            }
        }

        private fun emptyDisplayEntries(program: LinkedMirProgram, framed: Set<String>, displays: List<String>) =
            displays.associateWith { MirStorageFacts(program.bodies, it, it in framed) }

        private fun modeledCall(op: MirInstruction): String? = when (op) {
            is MirInstruction.Call -> op.target.takeIf { op.withClause == null && !it.startsWith('#') && "$(" !in it }
                ?.let(StorageId::normalize)
            is MirInstruction.ReturnRun -> modeledCall(op.body)
            is MirInstruction.Execute -> if (op.clauses.all {
                    it is ExecuteClause.IfData || it is ExecuteClause.IfScoreMatches || it is ExecuteClause.IfScoreCompare ||
                        it is ExecuteClause.IfEntity || it is ExecuteClause.IfPredicate
                }) modeledCall(op.body) else null
            else -> null
        }
    }
}
