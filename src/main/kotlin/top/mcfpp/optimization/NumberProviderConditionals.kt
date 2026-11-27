package top.mcfpp.optimization

import top.mcfpp.analysis.*
import top.mcfpp.analysis.PrimitiveTypes.bool
import top.mcfpp.analysis.PrimitiveTypes.float
import top.mcfpp.analysis.PrimitiveTypes.int
import top.mcfpp.type.TypeId

/** Symbolically execute a bounded region, keeping local snapshots separate on each path. */
internal class NumberProviderConditionals(private val ir: TypedIR) {
    private val blocks = ir.blocks.associateBy { it.id }
    private val predecessors = buildMap<Int, MutableSet<Int>> {
        for (block in ir.blocks) for (successor in block.terminator.successors())
            getOrPut(successor, ::linkedSetOf).add(block.id)
    }
    private val resultUsers = buildMap<Int, MutableSet<Int>> {
        for (block in ir.blocks) {
            val exit = when (val terminator = block.terminator) {
                is Terminator.Return -> terminator.value
                is Terminator.Branch -> terminator.condition
                else -> null
            }
            for (id in block.instructions.flatMap { it.references() } + exit?.resultReferences().orEmpty())
                getOrPut(id, ::linkedSetOf).add(block.id)
        }
    }
    private val liveAtEntry by lazy { StorageLiveness.atEntry(ir) }
    private var nextResult = (ir.blocks.maxOfOrNull { block ->
        block.instructions.maxOfOrNull { it.resultId() ?: -1 } ?: -1
    } ?: -1) + 1

    fun run(): TypedIR {
        val claimed = hashSetOf<Int>()
        val replacements = mutableMapOf<Int, BasicBlock>()
        for (block in ir.blocks) {
            val exit = block.terminator as? Terminator.Branch ?: continue
            if (block.id in claimed) continue
            // Every possible join lies on this path. The symbolic walk proves all other paths reach it.
            val joins = generateSequence(exit.whenFalse) { id ->
                when (val terminator = blocks.getValue(id).terminator) {
                    is Terminator.Jump -> terminator.block
                    is Terminator.Branch -> terminator.whenFalse
                    else -> null
                }
            }.take(96).distinct().takeWhile { it != block.id }
                .filter { predecessors[it].orEmpty().size > 1 }
            for (join in joins.map { it as Int? } + sequenceOf(null)) {
                val attempt = Region(block, join)
                val replacement = try { attempt.build(claimed) } catch (_: UnsupportedRegion) { null }
                if (replacement != null) {
                    replacements[block.id] = replacement
                    claimed.addAll(attempt.visited)
                    break
                }
            }
        }
        if (replacements.isEmpty()) return ir
        val reachable = hashSetOf<Int>()
        val pending = ArrayDeque(listOf(ir.entry))
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (reachable.add(id)) pending.addAll((replacements[id] ?: blocks.getValue(id)).terminator.successors())
        }
        val rewritten = ir.copy(blocks = ir.blocks.filter { it.id in reachable }.map { replacements[it.id] ?: it })
        return rewritten.copy(runtimeValues = RuntimeValues.analyze(rewritten))
    }

    private class UnsupportedRegion : RuntimeException(null, null, false, false)
    private fun reject(): Nothing = throw UnsupportedRegion()

    private data class Expression(val node: ProviderNode, val type: TypeId, val range: LongRange? = null)
    private data class State(
        val results: MutableMap<Int, Expression> = hashMapOf(),
        val locals: MutableMap<Place, Expression?> = linkedMapOf(),
        val writes: MutableMap<Place, Instruction.Write> = linkedMapOf(),
        val bounds: MutableMap<Int, LongRange> = hashMapOf(),
        val excluded: MutableMap<Int, Set<Long>> = hashMapOf(),
    ) {
        fun fork() = State(HashMap(results), LinkedHashMap(locals), LinkedHashMap(writes), HashMap(bounds), HashMap(excluded))
    }
    private sealed interface Decision {
        data class Leaf(val value: Expression) : Decision
        data class Branch(val test: ProviderNode, val yes: Decision, val no: Decision) : Decision
    }

    private inner class Region(private val root: BasicBlock, private val join: Int?) {
        val visited = linkedSetOf<Int>()
        private val active = hashSetOf<Int>()
        private val inputs = linkedMapOf<ValueRef, Int>()
        private var visits = 0
        private val start = root.instructions.indexOfLast {
            it !is SourceMark && it !is Instruction.Read && it !is Instruction.Binary &&
                it !is Instruction.Promote && it !is Instruction.Convert
        } + 1
        private val prefix = root.instructions.take(start)
        private val prefixResults = prefix.mapNotNull { it.resultId() }.toHashSet()
        private val liveOut = join?.let { liveAtEntry.getValue(it) }.orEmpty()
        private var leafType: TypeId? = null
        private var write: Instruction.Write? = null

        fun build(claimed: Set<Int>): BasicBlock {
            val tree = walk(root.id, State(), 0)
            if (visited.any { it in claimed } || join in claimed ||
                visited.any { it != root.id && !visited.containsAll(predecessors[it].orEmpty()) }) reject()
            for (id in visited) {
                val removed = blocks.getValue(id).instructions.drop(if (id == root.id) start else 0)
                if (removed.any { instruction ->
                        resultUsers[instruction.resultId()].orEmpty().any { it !in visited }
                    }) reject()
            }
            val expression = encode(tree)
            val readInstructions = arrayListOf<Instruction.Read>()
            val operands = arrayListOf<ValueRef>()
            val byIndex = inputs.keys.toList()
            val indices = hashMapOf<Int, Int>()
            fun bind(node: ProviderNode): ProviderNode = when (node) {
                is ProviderNode.Input -> ProviderNode.Input(indices.getOrPut(node.index) {
                    val value = byIndex[node.index]
                    operands.size.also {
                        operands += if (value is ValueRef.Read) {
                            val id = nextResult++
                            readInstructions += Instruction.Read(id, value.place, value.type)
                            ValueRef.Result(value.type, id)
                        } else value
                    }
                })
                is ProviderNode.Operation -> node.copy(operands = node.operands.map(::bind))
                is ProviderNode.Literal -> node
            }
            val type = leafType ?: reject()
            val provider = NumberProvider(nextResult++, type, bind(expression), operands)
            val value = ValueRef.Result(type, provider.result)
            val instructions = prefix + readInstructions + provider
            return if (join == null) root.copy(instructions = instructions, terminator = Terminator.Return(value))
            else root.copy(instructions = instructions + requireNotNull(write).copy(value = value),
                terminator = Terminator.Jump(join))
        }

        private fun walk(id: Int, state: State, depth: Int): Decision {
            if (depth > 24 || ++visits > 96) reject()
            if (id == join) {
                val written = state.writes.values.filter { candidate -> liveOut.any { it.overlaps(candidate.place) } }
                    .singleOrNull() ?: reject()
                return leaf(state.locals[written.place] ?: reject(), written)
            }
            if (!active.add(id)) reject()
            visited.add(id)
            val block = blocks.getValue(id)
            for (index in (if (id == root.id) start else 0)..block.instructions.lastIndex)
                evaluate(block.instructions[index], state)
            val next = when (val exit = block.terminator) {
                is Terminator.Jump -> walk(exit.block, state, depth)
                is Terminator.Branch -> {
                    val test = resolve(exit.condition, state).takeIf { it.type == bool }?.node ?: reject()
                    val yes = state.fork().apply { narrow(test, true, this) }
                    narrow(test, false, state)
                    Decision.Branch(test, walk(exit.whenTrue, yes, depth + 1), walk(exit.whenFalse, state, depth + 1))
                }
                is Terminator.Return -> {
                    if (join != null || exit.commandStatus != null) reject()
                    leaf(resolve(exit.value ?: reject(), state), null)
                }
                else -> reject()
            }
            active.remove(id)
            return next
        }

        private fun leaf(value: Expression, destination: Instruction.Write?): Decision {
            if (value.type != int && value.type != float || leafType?.let { it != value.type } == true) reject()
            if (write != null && write!!.copy(value = destination?.value ?: reject()) != destination) reject()
            leafType = value.type
            write = destination
            return Decision.Leaf(value)
        }

        private fun encode(decision: Decision): ProviderNode = when (decision) {
            is Decision.Leaf -> decision.value.node
            is Decision.Branch -> {
                val cases = arrayListOf<ProviderNode>()
                var current: Decision = decision
                while (current is Decision.Branch) {
                    cases += current.test
                    cases += encode(current.yes)
                    current = current.no
                }
                cases += encode(current)
                operation(if (cases.size == 3) "conditional" else "number_dispatcher", cases)
            }
        }

        private fun privateRoot(place: Place): Boolean = place.path.isEmpty() && place.root !in ir.externalRoots &&
            ir.declarations[place.root]?.let { !it.forceRuntime && it.contextScope == null } == true

        private fun read(place: Place, type: TypeId, state: State): Expression {
            if (place.path.isNotEmpty() || type !in scalarTypes || ir.declarations[place.root]?.declaredType != type) reject()
            if (place in state.locals) return state.locals[place] ?: reject()
            return input(ValueRef.Read(type, place))
        }

        private fun evaluate(instruction: Instruction, state: State) {
            when (instruction) {
                is SourceMark -> Unit
                is Instruction.Declare -> {
                    val place = Place(instruction.symbol.id)
                    if (!privateRoot(place) || instruction.symbol.declaredType !in scalarTypes) reject()
                    // A declaration inside the region cannot escape into the join.
                    if (liveOut.any { it.overlaps(place) }) reject()
                    state.locals[place] = null
                }
                is Instruction.Read -> {
                    if (instruction.location != Location(instruction.place) || instruction.requiresPresence) reject()
                    state.results[instruction.result] = read(instruction.place, instruction.type, state)
                }
                is Instruction.Write -> {
                    if (!privateRoot(instruction.place) || instruction.location != Location(instruction.place) ||
                        instruction.optionalField || !instruction.rebindsDeclaration ||
                        ir.declarations[instruction.place.root]?.declaredType != instruction.value.type) reject()
                    state.locals[instruction.place] = resolve(instruction.value, state)
                    state.writes[instruction.place] = instruction
                }
                is Instruction.Binary -> state.results[instruction.result] = binary(instruction, state)
                is Instruction.Promote -> {
                    if (instruction.type != float || instruction.value.type != int) reject()
                    state.results[instruction.result] = conversion("from_int", float, instruction.value, state)
                }
                is Instruction.Convert -> {
                    val name = when {
                        instruction.value.type == int && instruction.type == float -> "from_int"
                        instruction.value.type == float && instruction.type == int -> "from_float"
                        else -> reject()
                    }
                    val result = conversion(name, instruction.type, instruction.value, state)
                    instruction.place?.let { place ->
                        if (!privateRoot(place) || ir.declarations[place.root]?.compilerTemporary != true ||
                            liveOut.any { it.overlaps(place) }) reject()
                        state.locals[place] = result
                    }
                    state.results[instruction.result] = result
                }
                else -> reject()
            }
        }

        private fun input(value: ValueRef): Expression {
            val node = ProviderNode.Input(inputs.getOrPut(value) { inputs.size })
            return Expression(if (value.type == bool) check(int, "==", node, literal(1)) else node, value.type)
        }

        private fun resolve(value: ValueRef, state: State): Expression = when (value) {
            is ValueRef.Read -> read(value.place, value.type, state)
            is ValueRef.Result -> state.results[value.instruction] ?: if (value.instruction in prefixResults &&
                value.type in scalarTypes) input(value) else reject()
            is ValueRef.Constant -> when (val constant = value.value) {
                is CompilerValue.Integral -> Expression(literal(constant.value), value.type, constant.value..constant.value)
                is CompilerValue.FloatBits -> Expression(ProviderNode.Literal(
                    Float.fromBits(constant.bits).takeIf(Float::isFinite)?.toString() ?: reject()), value.type)
                is CompilerValue.Bool -> Expression(check(int, "==", literal(if (constant.value) 1 else 0), literal(1)), bool)
                else -> reject()
            }
            else -> reject()
        }

        private fun conversion(name: String, type: TypeId, value: ValueRef, state: State) =
            Expression(operation(name, listOf(resolve(value, state).node)), type)

        private fun binary(instruction: Instruction.Binary, state: State): Expression {
            val left = resolve(instruction.left, state)
            val right = resolve(instruction.right, state)
            val a = left.node
            val b = right.node
            val op = instruction.operation
            val type = instruction.type
            if (left.type != right.type) reject()
            if (left.type == bool) {
                val constant = (instruction.right as? ValueRef.Constant)?.value as? CompilerValue.Bool
                val predicate = when (op) {
                    "&&" -> operation("all_of", listOf(a, b))
                    "||" -> operation("any_of", listOf(a, b))
                    "==", "!=" -> if (constant == null) reject() else if (constant.value == (op == "==")) a else invert(a)
                    else -> reject()
                }
                return Expression(predicate, bool)
            }
            if (left.type !in numericTypes) reject()
            if (op in comparisons) return Expression(check(left.type, op, a, b), bool)
            if (op !in arithmetic || type != left.type) reject()
            if (type == float) return Expression(operation(op, listOf(a, b)), type)
            // Native integers reject overflow. Prove bounds before replacing wrapping scoreboard arithmetic.
            val x = range(left, state)
            val y = range(right, state)
            val bounds = when (op) {
                "+" -> x.first + y.first..x.last + y.last
                "-" -> x.first - y.last..x.last - y.first
                "*" -> listOf(x.first * y.first, x.first * y.last, x.last * y.first, x.last * y.last)
                    .let { it.min()..it.max() }
                "/", "%" -> {
                    if (possible(right, y, 0, state) || op == "/" &&
                        possible(left, x, Int.MIN_VALUE.toLong(), state) && possible(right, y, -1, state)) reject()
                    intRange
                }
                else -> reject()
            }
            if (bounds.first !in intRange || bounds.last !in intRange) {
                if (op != "-" || x != 0L..0L) reject()
                return Expression(operation("conditional", listOf(check(int, "==", b, literal(Int.MIN_VALUE)),
                    literal(Int.MIN_VALUE), operation("-", listOf(a, b)))), int)
            }
            val native = when (op) { "/" -> "floor_div"; "%" -> "floor_mod"; else -> op }
            return Expression(operation(native, listOf(a, b)), type, bounds)
        }

        private fun range(value: Expression, state: State) =
            (value.node as? ProviderNode.Input)?.let { state.bounds[it.index] } ?: value.range ?: intRange

        private fun possible(value: Expression, range: LongRange, number: Long, state: State) =
            number in range && number !in (value.node as? ProviderNode.Input)?.let { state.excluded[it.index] }.orEmpty()

        private fun narrow(node: ProviderNode, truth: Boolean, state: State) {
            val operation = node as? ProviderNode.Operation ?: return
            when (operation.name) {
                "inverted" -> narrow(operation.operands.single(), !truth, state)
                "all_of", "any_of" -> if (truth == (operation.name == "all_of"))
                    operation.operands.forEach { narrow(it, truth, state) }
                "int:==", "int:<=", "int:>=" -> {
                    val input = operation.operands[0] as? ProviderNode.Input ?: return
                    val bound = (operation.operands[1] as? ProviderNode.Literal)?.text?.toLongOrNull() ?: return
                    val current = state.bounds[input.index] ?: intRange
                    val interval = when (operation.name) {
                        "int:<=" -> if (truth) current.first..minOf(current.last, bound)
                            else maxOf(current.first, bound + 1)..current.last
                        "int:>=" -> if (truth) maxOf(current.first, bound)..current.last
                            else current.first..minOf(current.last, bound - 1)
                        else -> when {
                            truth -> maxOf(current.first, bound)..minOf(current.last, bound)
                            bound == current.first -> bound + 1..current.last
                            bound == current.last -> current.first..bound - 1
                            else -> {
                                state.excluded[input.index] = state.excluded[input.index].orEmpty() + bound
                                return
                            }
                        }
                    }
                    if (!interval.isEmpty()) state.bounds[input.index] = interval
                }
            }
        }
    }

    private fun literal(number: Number) = ProviderNode.Literal(number.toString())
    private fun operation(name: String, args: List<ProviderNode>) =
        ProviderNode.Operation(name, args).takeIf { it.bounded } ?: reject()
    private fun invert(test: ProviderNode) = operation("inverted", listOf(test))
    private fun check(type: TypeId, relation: String, left: ProviderNode, right: ProviderNode): ProviderNode {
        val inclusive = when (relation) { "<" -> ">="; ">" -> "<="; "!=" -> "=="; else -> relation }
        val kind = if (type == int) "int" else "float"
        val args = if (inclusive == "==") listOf(left, right, right) else listOf(left, right)
        val node = operation("$kind:$inclusive", args)
        return if (relation != inclusive) invert(node) else node
    }

    private companion object {
        val scalarTypes = setOf(int, float, bool)
        val numericTypes = setOf(int, float)
        val arithmetic = setOf("+", "-", "*", "/", "%")
        val comparisons = setOf("<", "<=", ">", ">=", "==", "!=")
        val intRange = Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
    }
}
