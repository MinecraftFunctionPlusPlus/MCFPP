package top.mcfpp.optimization

import java.util.IdentityHashMap
import top.mcfpp.analysis.*
import top.mcfpp.analysis.PrimitiveTypes.bool
import top.mcfpp.analysis.PrimitiveTypes.float
import top.mcfpp.analysis.PrimitiveTypes.int
import top.mcfpp.command.MathProvider
import top.mcfpp.mni.MathData
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.optimization.IntegerProviderArithmetic.intRange
import top.mcfpp.type.TypeId
import top.mcfpp.type.MCFPPVectorType

/** Symbolically execute a bounded region, keeping local snapshots separate on each path. */
internal class NumberProviderConditionals(
    private val ir: TypedIR,
    private val context: PassContext,
    private val bodies: NumberProviderBodies,
) {
    private val reuse = NumberProviderReuse(context.config.costs)
    private val addedDeclarations = linkedMapOf<SymbolId, Symbol>()
    private val blocks = ir.blocks.associateBy { it.id }
    private val predecessors by lazy {
        buildMap<Int, MutableSet<Int>> {
            for (block in ir.blocks) for (successor in block.terminator.successors())
                getOrPut(successor, ::linkedSetOf).add(block.id)
        }
    }
    private val resultUsers by lazy {
        buildMap<Int, MutableSet<Int>> {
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
    }
    private val liveAtEntry by lazy { StorageLiveness.atEntry(ir) }
    private val flow by lazy { context.flow(ir) }
    private var nextResult = (ir.blocks.maxOfOrNull { block ->
        block.instructions.maxOfOrNull { it.resultId() ?: -1 } ?: -1
    } ?: -1) + 1

    fun run(sharedReturnsOnly: Boolean = false): TypedIR {
        val claimed = hashSetOf<Int>()
        val replacements = mutableMapOf<Int, BasicBlock>()
        for (block in ir.blocks) {
            if (block.id in claimed) continue
            val exit = block.terminator
            val straightLine = exit is Terminator.Return && !sharedReturnsOnly && ir.blocks.size == 1 &&
                block.instructions.any { it is Instruction.Call && providerCall(it) }
            val joins = when {
                straightLine -> sequenceOf(null)
                exit is Terminator.Branch && sharedReturnsOnly -> sequenceOf(null)
                // Every possible join lies on this path. The symbolic walk proves all other paths reach it.
                exit is Terminator.Branch -> possibleJoins(block.id, exit.whenFalse)
                else -> continue
            }
            for (join in joins) {
                val attempt = Region(block, join, fromStart = straightLine)
                val replacement = try { attempt.build(claimed, sharedReturnsOnly) } catch (_: UnsupportedRegion) { null }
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
        val rewritten = ir.copy(blocks = ir.blocks.filter { it.id in reachable }.map { replacements[it.id] ?: it },
            declarations = ir.declarations + addedDeclarations)
        return rewritten.copy(runtimeValues = RuntimeValues.analyze(rewritten))
    }

    private fun possibleJoins(root: Int, falseBranch: Int): Sequence<Int?> {
        val seen = hashSetOf(root)
        val candidates = generateSequence(falseBranch) { id ->
            when (val terminator = blocks.getValue(id).terminator) {
                is Terminator.Jump -> terminator.block
                is Terminator.Branch -> terminator.whenFalse
                else -> null
            }
        }.takeWhile(seen::add).filter { predecessors[it].orEmpty().size > 1 }
        return candidates + sequenceOf(null)
    }

    private class UnsupportedRegion : RuntimeException(null, null, false, false)
    private fun reject(): Nothing = throw UnsupportedRegion()

    fun template(): NumberProviderBodies.Template? = try {
        val arguments = ir.parameters.map { id ->
            ir.declarations[id]?.declaredType?.takeIf(::numericValue) ?: reject()
        }
        val state = State()
        var slot = 0
        ir.parameters.zip(arguments).forEach { (id, type) ->
            state.locals[Place(id)] = Expression(List(vector(type)?.dimension ?: 1) { ProviderNode.Input(slot++) }, type)
        }
        Region(blocks.getValue(ir.entry), null, wholeBody = true).template(arguments, state)
    } catch (_: UnsupportedRegion) {
        null
    }

    private fun providerCall(call: Instruction.Call): Boolean =
        !call.provisional && (call.effect == Effect.Pure || call.effect == Effect.ReadsRuntime) &&
            call.result != null && numericValue(call.returnType) && call.receiver == null &&
            call.nativeReadonly.isEmpty() && call.borrowedArguments.isEmpty() && call.arguments.all { numericValue(it.type) }

    private fun mathProvider(call: Instruction.Call): MathProvider? {
        if (!providerCall(call) || call.effect != Effect.ReadsRuntime) return null
        val target = context.resolveTarget(call.declaration) as? NativeFunction ?: return null
        val method = target.javaMethod
        if (method.declaringClass != MathData::class.java) return null
        return MathProvider.find(method.name)?.takeIf { math ->
            math.result == call.returnType && math.result == target.returnType.typeId &&
                math.inputs == call.arguments.map { it.type } && math.inputs == target.normalParams.map { it.type.typeId }
        }
    }

    private fun knownArgument(argument: ValueRef, block: Int): CompilerValue? = when (argument) {
        is ValueRef.Constant -> argument.value
        is ValueRef.Result -> if (argument.instruction in ir.runtimeValues) null
            else (flow.values[block to argument.instruction]?.value as? ValueKnowledge.Constant)?.value
        else -> null
    }

    private data class Expression(val components: List<ProviderNode>, val type: TypeId, val range: LongRange? = null) {
        constructor(node: ProviderNode, type: TypeId, range: LongRange? = null) : this(listOf(node), type, range)
        val node get() = components.single()
    }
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

    private fun vector(type: TypeId) = (ir.boundTypes[type] as? MCFPPVectorType)?.takeIf { it.floating }
    private fun valueType(type: TypeId) = type in scalarTypes || vector(type) != null
    private fun numericValue(type: TypeId) = type in numericTypes || vector(type) != null

    private inner class Region(private val root: BasicBlock, private val join: Int?,
                               private val wholeBody: Boolean = false, fromStart: Boolean = wholeBody) {
        val visited = linkedSetOf<Int>()
        private val inputs = linkedMapOf<ValueRef, Int>()
        private val calls = IdentityHashMap<ProviderNode, NumberProviderReuse.Call>()
        private val start = if (fromStart) 0 else root.instructions.indexOfLast {
            it !is SourceMark && it !is Instruction.Read && it !is Instruction.Binary &&
                it !is Instruction.Promote && it !is Instruction.Convert &&
                (it !is Instruction.Call || mathProvider(it) == null)
        } + 1
        private val prefix = root.instructions.take(start)
        private val prefixResults = prefix.mapNotNull { it.resultId() }.toHashSet()
        private val liveOut = join?.let { liveAtEntry.getValue(it) }.orEmpty()
        private var leafType: TypeId? = null
        private var write: Instruction.Write? = null

        fun template(arguments: List<TypeId>, state: State): NumberProviderBodies.Template {
            val tree = walk(root.id, state, 0)
            val type = leafType ?: reject()
            val expressions = List(vector(type)?.dimension ?: 1) { encode(tree, it) }
            if (expressions.any { !reuse.fits(it) }) reject()
            return NumberProviderBodies.Template(arguments, type, expressions)
        }

        fun build(claimed: Set<Int>, sharedReturnsOnly: Boolean): BasicBlock {
            val tree = walk(root.id, State(), 0)
            if (visited.any { it in claimed } || join in claimed ||
                visited.any { it != root.id && !visited.containsAll(predecessors[it].orEmpty()) }) reject()
            for (id in visited) {
                val removed = blocks.getValue(id).instructions.drop(if (id == root.id) start else 0)
                if (removed.any { instruction ->
                        resultUsers[instruction.resultId()].orEmpty().any { it !in visited }
                    }) reject()
            }
            val type = leafType ?: reject()
            val width = vector(type)?.dimension
            val expressions = List(width ?: 1) { encode(tree, it) }
            val scalarPlan = if (width == null) sharedPlan(tree, expressions.single(), type) else null
            val plan = scalarPlan?.let { NumberProviderReuse.Outputs(listOf(it.result), it.stored) }
                ?: reuse.shareOutputs(expressions, inputs.size)
            if (sharedReturnsOnly && scalarPlan == null || plan.results.any { !reuse.fits(it) }) reject()
            val instructions = prefix.toMutableList()
            val byIndex = inputs.keys.toMutableList()
            for (stage in plan.stored) byIndex += emitProvider(stage, float, byIndex, instructions, materialize = true)
            val operands = plan.results.map { emitProvider(it, if (width == null) type else float, byIndex, instructions, false) }
            val value = if (width == null) operands.single() else {
                val result = nextResult++
                val symbol = Symbol(SymbolId.fresh(), "\$provider_vector_$result", type, mutable = true, compilerTemporary = true)
                addedDeclarations[symbol.id] = symbol
                instructions += Instruction.Declare(symbol)
                val parts = operands.withIndex().associate<_, PathSegment, ValueRef> { (index, operand) ->
                    PathSegment.Index(index) to operand
                }
                instructions += Instruction.Construct(result, Place(symbol.id), type, parts, sequence = true)
                ValueRef.Result(type, result)
            }
            return if (join == null) root.copy(instructions = instructions, terminator = Terminator.Return(value))
            else root.copy(instructions = instructions + requireNotNull(write).copy(value = value),
                terminator = Terminator.Jump(join))
        }

        private fun sharedPlan(tree: Decision, expression: ProviderNode, type: TypeId): NumberProviderReuse.Plan? {
            if (type != float || calls.isEmpty() || !context.config.enabled(PassIds.COMMON, 2)) return null
            val branch = tree as? Decision.Branch ?: return null
            val yes = (branch.yes as? Decision.Leaf)?.value?.node ?: return null
            val no = (branch.no as? Decision.Leaf)?.value?.node ?: return null
            return reuse.shareCalls(expression, branch.test, yes, no, calls, inputs.size)
        }

        private fun emitProvider(
            expression: ProviderNode, type: TypeId, byIndex: List<ValueRef>,
            instructions: MutableList<Instruction>, materialize: Boolean,
        ): ValueRef.Result {
            val operands = arrayListOf<ValueRef>()
            val indices = hashMapOf<Int, Int>()
            fun bindInput(index: Int): ProviderNode.Input = ProviderNode.Input(indices.getOrPut(index) {
                val operand = byIndex[index]
                val value = if (operand is ValueRef.Read) {
                    val id = nextResult++
                    instructions += Instruction.Read(id, Location(operand.place), operand.type)
                    ValueRef.Result(operand.type, id)
                } else operand
                operands.size.also { operands += value }
            })
            val bound = NumberProviderBodies.bind(expression, ::bindInput)
            val result = nextResult++
            instructions += NumberProvider(result, type, bound, operands, materialize)
            return ValueRef.Result(type, result)
        }

        private fun walk(startId: Int, state: State, depth: Int): Decision {
            if (depth > ProviderNode.MAX_DEPTH) reject()
            var id = startId
            while (id != join) {
                // A reconvergence belongs at the join, where the outgoing storage state is checked.
                if (!visited.add(id)) reject()
                val block = blocks.getValue(id)
                for (index in (if (id == root.id) start else 0)..block.instructions.lastIndex)
                    evaluate(block.instructions[index], state, id)
                when (val exit = block.terminator) {
                    is Terminator.Jump -> id = exit.block
                    is Terminator.Branch -> {
                        val test = resolve(exit.condition, state).takeIf { it.type == bool }?.node ?: reject()
                        if (!reuse.fits(test)) reject()
                        val yes = state.fork().apply { narrow(test, true, this) }
                        narrow(test, false, state)
                        return Decision.Branch(test, walk(exit.whenTrue, yes, depth + 1), walk(exit.whenFalse, state, depth + 1))
                    }
                    is Terminator.Return -> {
                        if (join != null || exit.commandStatus != null) reject()
                        return leaf(resolve(exit.value ?: reject(), state), null)
                    }
                    else -> reject()
                }
            }
            val written = state.writes.values.filter { candidate -> liveOut.any { it.overlaps(candidate.place) } }
                .singleOrNull() ?: reject()
            return leaf(state.locals[written.place] ?: reject(), written)
        }

        private fun leaf(value: Expression, destination: Instruction.Write?): Decision {
            if (value.type !in numericTypes && vector(value.type) == null ||
                leafType?.let { it != value.type } == true) reject()
            if (write != null && write!!.copy(value = destination?.value ?: reject()) != destination) reject()
            leafType = value.type
            write = destination
            return Decision.Leaf(value)
        }

        private fun encode(decision: Decision, component: Int = 0): ProviderNode = when (decision) {
            is Decision.Leaf -> decision.value.components[component]
            is Decision.Branch -> {
                val cases = arrayListOf<ProviderNode>()
                var current: Decision = decision
                while (current is Decision.Branch) {
                    cases += current.test
                    cases += encode(current.yes, component)
                    current = current.no
                }
                cases += encode(current, component)
                operation(if (cases.size == 3) "conditional" else "number_dispatcher", cases)
            }
        }

        // Compiler-owned values keep their storage inside an execution context.
        private fun privateRoot(place: Place): Boolean = place.path.isEmpty() && place.root !in ir.externalRoots &&
            ir.declarations[place.root]?.let { valueType(it.declaredType) && (!it.forceRuntime || it.compilerTemporary) } == true

        private fun read(place: Place, type: TypeId, state: State): Expression {
            val root = Place(place.root)
            val rootType = ir.declarations[root.root]?.declaredType ?: reject()
            val shape = vector(rootType)
            val index = (place.path.singleOrNull() as? PathSegment.Index)?.index
            if (place.path.isNotEmpty()) {
                if (type != float || shape == null || index == null || index !in 0 until shape.dimension) reject()
                if (root in state.locals) return Expression((state.locals[root] ?: reject()).components[index], float)
            } else {
                if (rootType != type || !valueType(type)) reject()
                if (root in state.locals) return state.locals[root] ?: reject()
                if (shape != null) return Expression(List(shape.dimension) { read(root.index(it), float, state).node }, type)
            }
            if (wholeBody) reject()
            return input(ValueRef.Read(type, place))
        }

        private fun evaluate(instruction: Instruction, state: State, block: Int) {
            when (instruction) {
                is SourceMark -> Unit
                is Instruction.Declare -> {
                    val place = Place(instruction.symbol.id)
                    if (!privateRoot(place)) reject()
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
                        instruction.mode == WriteMode.OPTIONAL_FIELD || instruction.mode != WriteMode.REBIND ||
                        ir.declarations[instruction.place.root]?.declaredType != instruction.value.type) reject()
                    state.locals[instruction.place] = resolve(instruction.value, state)
                    state.writes[instruction.place] = instruction
                }
                is Instruction.Binary -> state.results[instruction.result] = binary(instruction, state)
                is Instruction.Construct -> {
                    val shape = vector(instruction.type) ?: reject()
                    if (!instruction.sequence || !privateRoot(instruction.place) || instruction.parts.size != shape.dimension) reject()
                    val value = Expression(List(shape.dimension) { index ->
                        val part = instruction.parts[PathSegment.Index(index)] ?: reject()
                        resolve(part, state).takeIf { it.type == float }?.node ?: reject()
                    }, instruction.type)
                    state.locals[instruction.place] = value
                    state.results[instruction.result] = value
                    state.writes[instruction.place] = Instruction.Write(Location(instruction.place),
                        ValueRef.Result(instruction.type, instruction.result), declaration = ir.declarations[instruction.place.root])
                }
                is VectorOperation -> state.results[instruction.result] = vectorOperation(instruction, state)
                is Instruction.Call -> call(instruction, state, block)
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

        private fun vectorOperation(instruction: VectorOperation, state: State): Expression {
            val shape = instruction.vector.takeIf { it.floating } ?: reject()
            val operands = instruction.operands.map { resolve(it, state) }
            if (instruction.operator == "length") return Expression(operation("length", operands.single().components), float)
            if (instruction.operator !in vectorArithmetic || vector(instruction.type)?.dimension != shape.dimension) reject()
            val name = if (instruction.operator == "negation") "negate" else instruction.operator
            return Expression(List(shape.dimension) { index ->
                operation(name, operands.map { value ->
                    when {
                        value.type == float -> value.node
                        value.type == int -> operation("from_int", listOf(value.node))
                        vector(value.type)?.dimension == shape.dimension -> value.components[index]
                        else -> reject()
                    }
                })
            }, instruction.type)
        }

        private fun call(instruction: Instruction.Call, state: State, block: Int) {
            if (!providerCall(instruction)) reject()
            val arguments = instruction.arguments.map { resolve(it, state) }
            val math = mathProvider(instruction)
            val result = if (math != null) nativeCall(instruction, math, state, block, arguments)
            else sourceCall(instruction, arguments)
            instruction.resultPlace?.let { place ->
                if (!privateRoot(place) || ir.declarations[place.root]?.compilerTemporary != true ||
                    liveOut.any { it.overlaps(place) }) reject()
                state.locals[place] = result
            }
            state.results[requireNotNull(instruction.result)] = result
        }

        private fun nativeCall(instruction: Instruction.Call, provider: MathProvider, state: State, block: Int,
                               arguments: List<Expression>): Expression {
            fun known(index: Int): CompilerValue? {
                val snapshot = knownArgument(instruction.arguments[index], block)
                return (snapshot as? CompilerValue.Typed)?.payload ?: snapshot
            }
            // Invalid constant arguments still reach the native declaration's diagnostic.
            if (provider.argumentError({ (known(it) as? CompilerValue.FloatBits)?.let { value -> Float.fromBits(value.bits) } },
                    { (known(it) as? CompilerValue.Integral)?.value?.toInt() }) != null) reject()
            val bounds = if (provider.result == int) IntegerProviderArithmetic.callBounds(
                provider, arguments.map { range(it, state) }, arguments.map { excluded(it, state) }) ?: reject() else null
            val node = provider.inlineExpression(arguments.map { it.node })
            return Expression(node, provider.result, bounds)
        }

        private fun sourceCall(instruction: Instruction.Call, arguments: List<Expression>): Expression {
            val body = bodies.resolve(instruction.declaration, context) ?: reject()
            if (body.inputs != arguments.map { it.type } || body.result != instruction.returnType) reject()
            val nodes = arguments.flatMap { it.components }
            val expressions = body.bind(nodes)
            val sole = expressions.singleOrNull()
            if (!wholeBody && sole is ProviderNode.Operation) calls[sole] = NumberProviderReuse.Call(body, nodes)
            return Expression(expressions, body.result)
        }

        private fun input(value: ValueRef): Expression {
            val node = ProviderNode.Input(inputs.getOrPut(value) { inputs.size })
            return Expression(if (value.type == bool) check(int, "==", node, literal(1)) else node, value.type)
        }

        private fun resolve(value: ValueRef, state: State): Expression = when (value) {
            is ValueRef.Read -> read(value.place, value.type, state)
            is ValueRef.Result -> state.results[value.instruction] ?: if (value.instruction in prefixResults &&
                value.type in scalarTypes) input(value) else reject()
            is ValueRef.Constant -> constant(value.value, value.type)
            else -> reject()
        }

        private fun constant(value: CompilerValue, type: TypeId): Expression = when (val constant = value) {
                is CompilerValue.Integral -> Expression(literal(constant.value), type, constant.value..constant.value)
                is CompilerValue.FloatBits -> Expression(ProviderNode.Literal(
                    Float.fromBits(constant.bits).takeIf(Float::isFinite)?.toString() ?: reject()), type)
                is CompilerValue.Bool -> Expression(check(int, "==", literal(if (constant.value) 1 else 0), literal(1)), bool)
                is CompilerValue.Typed -> constant(constant.payload, type)
                is CompilerValue.Sequence -> {
                    val shape = vector(type) ?: reject()
                    if (constant.elements.size != shape.dimension) reject()
                    Expression(constant.elements.map { constant(it, float).node }, type)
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
            val bounds = IntegerProviderArithmetic.bounds(op, range(left, state), range(right, state), excluded(right, state))
                ?: reject()
            return Expression(operation(IntegerProviderArithmetic.nativeName(op), listOf(a, b)), type, bounds)
        }

        private fun range(value: Expression, state: State) =
            (value.node as? ProviderNode.Input)?.let { state.bounds[it.index] } ?: value.range ?: intRange

        private fun excluded(value: Expression, state: State) =
            (value.node as? ProviderNode.Input)?.let { state.excluded[it.index] }.orEmpty()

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
    private fun operation(name: String, args: List<ProviderNode>) = ProviderNode.Operation(name, args)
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
        val arithmetic = IntegerProviderArithmetic.operations
        val vectorArithmetic = setOf("+", "-", "*", "/", "negation")
        val comparisons = setOf("<", "<=", ">", ">=", "==", "!=")
    }
}
