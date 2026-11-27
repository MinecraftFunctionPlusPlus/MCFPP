package top.mcfpp.analysis

import top.mcfpp.type.TypeId

/** Basic blocks and explicit reads/writes, with no dependency on Var implementation classes. */
data class TypedIR(val entry: Int, val blocks: List<BasicBlock>, val runtimeValues: Set<Int> = emptySet(),
                   val parameters: List<SymbolId> = emptyList(), val externalRoots: Set<SymbolId> = emptySet(),
                   val declarations: Map<SymbolId, Symbol> = emptyMap(),
                   val boundTypes: Map<TypeId, top.mcfpp.type.MCFPPType> = emptyMap(),
                   /** Binary results evaluated by their native float consumer. */
                   val fusedFloatResults: Set<Int> = emptySet(),
                   /** Float reads whose consumers can use the original storage location. */
                   val borrowedFloatReads: Set<Int> = emptySet())
data class BasicBlock(val id: Int, val instructions: List<Instruction>, val terminator: Terminator)

internal data class SourceMark(val site: top.mcfpp.debug.PrimitiveDebugSite?, val text: String? = null) : Instruction

sealed interface Instruction {
    data class Declare(val symbol: Symbol) : Instruction
    data class Read(val result: Int, val place: Place, val type: TypeId, val location: Location = Location(place),
                    val requiresPresence: Boolean = false) : Instruction
    data class StaticRead(val result: Int, val storage: StorageLayout.Nbt, val type: TypeId, val place: Place) : Instruction
    data class StaticWrite(val storage: StorageLayout.Nbt, val type: TypeId, val value: ValueRef) : Instruction
    data class Write(val place: Place, val value: ValueRef, val containerType: TypeId? = null, val location: Location = Location(place),
                     val declaration: Symbol? = null, val rebindsDeclaration: Boolean = true,
                     val optionalField: Boolean = false) : Instruction {
        val removesField: Boolean get() = optionalField && (value as? ValueRef.Constant)?.value == CompilerValue.NullValue
    }
    data class CaptureIndex(val result: Int, val value: ValueRef, val container: Location) : Instruction
    data class CaptureKey(val result: Int, val value: ValueRef) : Instruction
    data class MapMember(val operation: MapOperation, val receiver: Location, val type: TypeId,
                         val key: ValueRef? = null, val argument: ValueRef? = null,
                         val result: Int? = null, val resultPlace: Place? = null, val declaration: Symbol? = null) : Instruction
    data class MapProjection(val result: Int, val place: Place, val receiver: Location,
                             val type: TypeId, val dictionary: Boolean) : Instruction
    data class ListMember(val operation: ListOperation, val receiver: Location, val type: TypeId,
                          val argument: ValueRef? = null, val argumentPlace: Place? = null,
                          val index: ValueRef? = null, val knownIndex: Int? = null,
                          val result: Int? = null, val resultPlace: Place? = null, val declaration: Symbol? = null) : Instruction
    data class DictionaryMember(val operation: DictionaryOperation, val receiver: Location, val type: TypeId,
                                val argument: ValueRef? = null, val key: String? = null,
                                val result: Int? = null, val resultPlace: Place? = null, val declaration: Symbol? = null) : Instruction {
        val effect: Effect get() = when (operation) {
            DictionaryOperation.CONTAINS_KEY -> Effect.Pure
            DictionaryOperation.REMOVE -> {
                val target = key?.let(receiver.place::field) ?: receiver.place
                Effect.Writes(setOf(target), setOf(target))
            }
            else -> Effect.Writes(setOf(receiver.place), setOf(receiver.place))
        }
    }
    data class Binary(val result: Int, val operation: String, val left: ValueRef, val right: ValueRef, val type: TypeId) : Instruction
    data class Promote(val result: Int, val value: ValueRef, val type: TypeId) : Instruction
    data class Convert(val result: Int, val value: ValueRef, val type: TypeId, val place: Place? = null) : Instruction
    data class EnumProjection(val result: Int, val value: ValueRef, val field: EnumField, val place: Place) : Instruction
    data class TextStyleRead(val result: Int, val value: ValueRef, val style: TextStyle, val place: Place) : Instruction
    data class Elvis(val result: Int, val source: Place, val alternative: ValueRef.Constant, val place: Place) : Instruction {
        internal fun select(value: CompilerValue?): CompilerValue = when (value) {
            null, CompilerValue.NullValue -> alternative.value
            is CompilerValue.Typed -> if (value.payload == CompilerValue.NullValue) alternative.value else value
            else -> value
        }
    }
    data class View(val result: Int, val value: ValueRef.TypedView) : Instruction
    data class Construct(val result: Int, val place: Place, val type: TypeId, val parts: Map<PathSegment, ValueRef>, val sequence: Boolean) : Instruction
    data class ReferenceWrite(val reference: ValueRef, val value: ValueRef) : Instruction
    data class ReferenceRead(val result: Int, val reference: ValueRef, val callback: SymbolId,
                             val captures: List<ValueRef> = emptyList()) : Instruction
    data class Call(val result: Int?, val declaration: SymbolId, val arguments: List<ValueRef>, val effect: Effect,
                    val returnType: TypeId? = null, val provisional: Boolean = false,
                    val resultPlace: Place? = null, val receiver: ValueRef? = null,
                    val receiverDestination: Place? = null,
                    val nativeReadonly: List<ValueRef.Constant> = emptyList(),
                    val scoreReferenceFactory: Boolean = false,
                    val nbtStorageReferenceFactory: Boolean = false,
                    /** Native parameter index to a capability in the current body's backend bindings. */
                    val borrowedArguments: Map<Int, Int> = emptyMap()) : Instruction
    /** Literal text between consecutive source-language arguments. */
    data class RawCommand(val text: List<String>, val arguments: List<ValueRef>,
                          val borrowedArguments: Map<Int, Int> = emptyMap()) : Instruction {
        constructor(command: String) : this(listOf(command), emptyList())

        val literal: String? get() = text.singleOrNull()
        val effect: Effect
            get() = literal?.let(EffectAnalysis::rawCommandEffect)
                ?: if (EffectAnalysis.fixedExternalScoreArgument(text, arguments)) Effect.ReadsRuntime else Effect.Unknown
    }
}
sealed interface Terminator {
    data class Jump(val block: Int) : Terminator
    data class Branch(val condition: ValueRef, val whenTrue: Int, val whenFalse: Int) : Terminator
    data class PresenceBranch(val source: Place, val type: TypeId, val whenPresent: Int, val whenAbsent: Int) : Terminator
    data class ScoreBranch(val score: StorageLayout.Scoreboard, val range: String, val negated: Boolean,
                           val whenTrue: Int, val whenFalse: Int) : Terminator {
        internal val clause: String
            get() = "${if (negated) "unless" else "if"} score ${score.player} ${score.objective} matches $range"

        internal companion object {
            fun validRange(range: String): Boolean {
                val bounds = range.split("..", limit = 2)
                return bounds.any { it.isNotEmpty() } &&
                    bounds.all { it.toIntOrNull() != null || bounds.size == 2 && it.isEmpty() }
            }
        }
    }
    data class Return(val value: ValueRef?, val commandStatus: Int? = null) : Terminator
    object Unreachable : Terminator
}
sealed interface Effect {
    object Pure : Effect
    object ReadsRuntime : Effect
    /** Contents writes invalidate the same physical place without rebinding its declaration. */
    data class Writes(val places: Set<Place>, val contents: Set<Place> = emptySet()) : Effect
    object Unknown : Effect
}

/** Conservative forward fixed point, including backedges and unreachable predecessor filtering. */
object FlowAnalysis {
    fun allowsWrite(symbol: Symbol, place: Place, before: FlowFacts, contents: Boolean = false): Boolean =
        !symbol.readonly && (symbol.mutable || symbol.isLiteral ||
            !contents && place.path.isEmpty() && before.read(place)?.state == ValueState.UNINITIALIZED)

    fun canWrite(symbol: Symbol, place: Place, before: FlowFacts, contents: Boolean = false): Boolean {
        if (!allowsWrite(symbol, place, before, contents)) {
            top.mcfpp.util.LogProcessor.error("Cannot reassign const variable '${symbol.name}'")
            return false
        }
        return true
    }
    data class Snapshot(val place: Place, val facts: FlowFacts)
    data class Result(val entries: Map<Int, FlowFacts>, val exits: Map<Int, FlowFacts>, val values: Map<Pair<Int, Int>, ValueFacts>,
                      val lengths: Map<Pair<Int, Int>, Int>, val beforeWrites: Map<Pair<Int, Int>, FlowFacts>,
                      val returns: Map<Int, Snapshot>)

    fun analyze(ir: TypedIR, initial: FlowFacts = FlowFacts(), evaluator: (String, CompilerValue, CompilerValue) -> CompilerValue? = { _, _, _ -> null }, canFoldBranch: (ValueRef) -> Boolean = { it !is ValueRef.Result || it.instruction !in ir.runtimeValues },
                callSummary: (Instruction.Call, List<Snapshot>) -> ReturnTypeAnalysis.Summary = { call, _ -> ReturnTypeAnalysis.unknown(call) },
                foldIntrinsics: Boolean = true, declarations: Map<SymbolId, Symbol> = emptyMap(),
                boundTypes: Map<TypeId, top.mcfpp.type.MCFPPType> = ir.boundTypes): Result {
        require(ir.blocks.map { it.id }.distinct().size == ir.blocks.size)
        val blocks = ir.blocks.associateBy { it.id }
        require(ir.entry in blocks)
        val entries = mutableMapOf(ir.entry to initial.fork())
        val exits = mutableMapOf<Int, FlowFacts>()
        val resultFacts = mutableMapOf<Pair<Int, Int>, ValueFacts>()
        val resultLengths = mutableMapOf<Pair<Int, Int>, Int>()
        val beforeWrites = mutableMapOf<Pair<Int, Int>, FlowFacts>()
        val returns = mutableMapOf<Int, Snapshot>()
        val pending = ArrayDeque<Int>().apply { add(ir.entry) }
        val symbols = ir.declarations + declarations + ir.blocks.flatMap { it.instructions }.filterIsInstance<Instruction.Declare>()
            .associate { it.symbol.id to it.symbol }
        val declarationsByPlace = symbols.values.associateBy { Place(it.id) }
        val immutableDeclarations = declarationsByPlace.filterValues { it.readonly || !it.mutable }
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            val block = blocks.getValue(id)
            val state = entries.getValue(id).fork()
            val values = mutableMapOf<Int, ValueFacts>()
            val origins = mutableMapOf<Int, Place>()
            val snapshots = mutableMapOf<Int, Snapshot>()
            fun barrier() {
                val protected = immutableDeclarations.filter { (place, declaration) ->
                    ConstantBinding.protected(declaration, place, state)
                }.keys
                state.barrier(protected)
            }
            fun writable(place: Place, access: Symbol?, contents: Boolean, accessContents: Boolean = contents): Boolean =
                (access == null || allowsWrite(access, place, state, accessContents)) &&
                    (symbols[place.root]?.let { allowsWrite(it, place, state, contents || place.path.isNotEmpty()) } != false)
            fun origin(ref: ValueRef): Place? = when (ref) {
                is ValueRef.Read -> ref.place
                is ValueRef.Result -> origins[ref.instruction]
                is ValueRef.TypedView -> ref.place
                else -> null
            }
            fun capture(place: Place) = Snapshot(Place(place.root), FlowFacts().apply { copyFrom(state, place, Place(place.root)) })
            fun snapshot(ref: ValueRef): Snapshot? = when (ref) {
                is ValueRef.Result -> snapshots[ref.instruction]
                is ValueRef.Read -> capture(ref.place)
                is ValueRef.TypedView -> snapshot(ref.source)
                else -> null
            }
            fun value(ref: ValueRef): ValueFacts = when (ref) {
                is ValueRef.Constant -> ValueFacts(TypeKnowledge.Exact(ref.type), ValueKnowledge.Constant(ref.value))
                is ValueRef.Read -> state.read(ref.place) ?: ValueFacts(TypeKnowledge.Exact(ref.type), ValueKnowledge.Unknown, ValueState.UNINITIALIZED)
                is ValueRef.Result -> values[ref.instruction] ?: ValueFacts(TypeKnowledge.Exact(ref.type), ValueKnowledge.Unknown, ValueState.UNINITIALIZED)
                is ValueRef.TypedView -> value(ref.source)
            }
            fun evidence(ref: ValueRef): Snapshot {
                // A scalar literal has no storage identity. This root exists only inside its isolated snapshot.
                val source = snapshot(ref) ?: Snapshot(Place(SymbolId(0)), FlowFacts())
                val facts = source.facts.withoutValues()
                facts.refine(source.place, value(ref).copy(value = ValueKnowledge.Unknown))
                return Snapshot(source.place, facts)
            }
            for ((position, instruction) in block.instructions.withIndex()) when (instruction) {
                is SourceMark -> Unit
                is Instruction.Declare -> {
                    val place = Place(instruction.symbol.id)
                    state.forgetDescendants(place)
                    state.refine(place, ValueFacts(TypeKnowledge.Exact(instruction.symbol.declaredType),
                        ValueKnowledge.Unknown, ValueState.UNINITIALIZED))
                }
                is Instruction.Read -> {
                    if (instruction.location.keys.isNotEmpty()) beforeWrites[id to position] = state.fork()
                    val resolved = MapFacts.resolve(state, instruction.location)
                    val existing = state.readAccess(resolved, declarationsByPlace, boundTypes)
                    val read = existing ?: ValueFacts(
                        if (instruction.type in setOf(top.mcfpp.type.MCFPPBaseType.Any.typeId, top.mcfpp.type.MCFPPBaseType.Object.typeId)) TypeKnowledge.Unknown else TypeKnowledge.Exact(instruction.type),
                        ValueKnowledge.Unknown, state.read(Place(instruction.place.root))?.state ?: ValueState.UNINITIALIZED)
                    val present = !instruction.requiresPresence || state.read(resolved)?.presence == Presence.Present
                    values[instruction.result] = if (read.state == ValueState.INITIALIZED && present) {
                        if (symbols[instruction.place.root]?.forceRuntime == true && read.reference != null)
                            read.copy(reference = read.reference.invalidated())
                        else read
                    }
                        else read.copy(value = ValueKnowledge.Unknown, state = ValueState.ERROR, readableLayout = null)
                    origins[instruction.result] = resolved
                    snapshots[instruction.result] = capture(resolved)
                    state.length(resolved)?.let { resultLengths[id to instruction.result] = it }
                        ?: resultLengths.remove(id to instruction.result)
                }
                is Instruction.Write -> {
                    beforeWrites[id to position] = state.fork()
                    val resolved = MapFacts.resolve(state, instruction.location)
                    if (!writable(resolved, instruction.declaration, resolved.path.isNotEmpty(), !instruction.rebindsDeclaration)) continue
                    val source = origin(instruction.value)
                    val frozen = snapshot(instruction.value) ?: source?.let { capture(it) }
                    val incoming = value(instruction.value)
                    if (incoming.state != ValueState.INITIALIZED) continue
                    state.forgetDescendants(resolved)
                    val stored = when {
                        instruction.removesField -> incoming.copy(value = ValueKnowledge.Unknown, presence = Presence.Absent)
                        instruction.optionalField -> incoming.copy(presence = Presence.Present)
                        else -> incoming
                    }
                    state.write(resolved, stored)
                    if (source != null) state.copyFrom(frozen!!.facts, frozen.place, resolved, includeRoot = false)
                }
                is Instruction.CaptureIndex -> values[instruction.result] = value(instruction.value)
                is Instruction.CaptureKey -> values[instruction.result] = value(instruction.value)
                is Instruction.MapProjection -> {
                    beforeWrites[id to position] = state.fork()
                    values[instruction.result] = MapFacts.project(state, instruction)
                    origins[instruction.result] = instruction.place
                    snapshots[instruction.result] = capture(instruction.place)
                    state.length(instruction.place)?.let { resultLengths[id to instruction.result] = it }
                        ?: resultLengths.remove(id to instruction.result)
                }
                is Instruction.MapMember -> {
                    beforeWrites[id to position] = state.fork()
                    if (!instruction.operation.query && !writable(MapFacts.resolve(state, instruction.receiver), instruction.declaration, true)) continue
                    val key = instruction.key?.let { (value(it).value as? ValueKnowledge.Constant)?.value }?.let(MapFacts::text)
                    val receiver = MapFacts.resolve(state, instruction.receiver)
                    if (instruction.operation.query) {
                        val entries = receiver.field("entries")
                        val size = state.length(entries)
                        val known = when (instruction.operation) {
                            MapOperation.SIZE -> size?.let { CompilerValue.Integral(it.toLong()) }
                            MapOperation.IS_EMPTY -> size?.let { CompilerValue.Bool(it == 0) }
                            else -> key?.let { name -> MapFacts.keys(state, entries)?.let { CompilerValue.Bool(name in it) } }
                        }?.takeIf { foldIntrinsics }
                        val type = if (instruction.operation == MapOperation.SIZE) top.mcfpp.type.MCFPPBaseType.Int.typeId else top.mcfpp.type.MCFPPBaseType.Bool.typeId
                        val fact = ValueFacts(TypeKnowledge.Exact(type), known?.let(ValueKnowledge::Constant) ?: ValueKnowledge.Unknown)
                        values[instruction.result!!] = fact
                        instruction.resultPlace?.let { state.write(it, fact); origins[instruction.result] = it }
                    } else {
                        val source = instruction.argument?.let(::snapshot)
                        MapFacts.edit(state, instruction, key, instruction.argument?.let(::value), source?.facts, source?.place)
                    }
                }
                is Instruction.ListMember -> {
                    beforeWrites[id to position] = state.fork()
                    if (!instruction.operation.query && !writable(MapFacts.resolve(state, instruction.receiver), instruction.declaration, true)) continue
                    val source = instruction.argument?.let(::snapshot)
                    val argument = instruction.argument?.let(::value)
                    if (instruction.operation == ListOperation.SIZE) {
                        val type = top.mcfpp.type.MCFPPBaseType.Int.typeId
                        val known = state.length(instruction.receiver.place)?.takeIf { foldIntrinsics }
                            ?.let { ValueKnowledge.Constant(CompilerValue.Integral(it.toLong())) }
                        val fact = ValueFacts(TypeKnowledge.Exact(type), known ?: ValueKnowledge.Unknown)
                        values[instruction.result!!] = fact
                        instruction.resultPlace?.let { state.write(it, fact); origins[instruction.result] = it }
                    } else if (instruction.operation.search) {
                        val found = ListFacts.find(state, instruction, argument!!)
                        if (instruction.operation == ListOperation.REMOVE) {
                            if (found != -1) ListFacts.edit(state, instruction.copy(operation = ListOperation.REMOVE_AT,
                                argument = null, argumentPlace = null, knownIndex = found), null, null, null)
                        } else {
                            val contains = instruction.operation == ListOperation.CONTAINS
                            val type = if (contains) top.mcfpp.type.MCFPPBaseType.Bool.typeId else top.mcfpp.type.MCFPPBaseType.Int.typeId
                            val known = found?.takeIf { foldIntrinsics }?.let {
                                if (contains) CompilerValue.Bool(it >= 0) else CompilerValue.Integral(it.toLong())
                            }
                            val fact = ValueFacts(TypeKnowledge.Exact(type), known?.let(ValueKnowledge::Constant) ?: ValueKnowledge.Unknown)
                            values[instruction.result!!] = fact
                            instruction.resultPlace?.let { state.write(it, fact); origins[instruction.result] = it }
                        }
                    } else ListFacts.edit(state, instruction, source?.facts, source?.place, argument)
                }
                is Instruction.DictionaryMember -> {
                    beforeWrites[id to position] = state.fork()
                    if (instruction.operation != DictionaryOperation.CONTAINS_KEY &&
                        !writable(MapFacts.resolve(state, instruction.receiver), instruction.declaration, true)) continue
                    val place = instruction.receiver.place
                    when (instruction.operation) {
                        DictionaryOperation.CLEAR -> {
                            state.forgetDescendants(place)
                            state.write(place, ValueFacts(TypeKnowledge.Exact(instruction.type),
                                ValueKnowledge.Constant(CompilerValue.Typed(instruction.type, CompilerValue.Record(emptyMap())))))
                        }
                        DictionaryOperation.REMOVE -> {
                            val target = instruction.key?.let(place::field) ?: place
                            state.forgetDescendants(target)
                            state.write(target, ValueFacts(TypeKnowledge.Unknown, ValueKnowledge.Unknown, ValueState.UNINITIALIZED))
                        }
                        DictionaryOperation.MERGE -> {
                            val source = snapshot(instruction.argument!!)
                            if (source != null) DictionaryFacts.merge(state, place, source.facts, source.place)
                            else {
                                state.forgetDescendants(place)
                                state.write(place, ValueFacts(TypeKnowledge.Exact(instruction.type), ValueKnowledge.Unknown))
                            }
                        }
                        DictionaryOperation.CONTAINS_KEY -> {
                            val fact = ValueFacts(TypeKnowledge.Exact(top.mcfpp.type.MCFPPBaseType.Bool.typeId), ValueKnowledge.Unknown)
                            values[instruction.result!!] = fact
                            instruction.resultPlace?.let { state.write(it, fact); origins[instruction.result] = it }
                        }
                    }
                }
                is Instruction.Construct -> {
                    val parts = instruction.parts.mapValues { value(it.value) }
                    val capturedParts = instruction.parts.mapValues { snapshot(it.value) }
                    val constants = parts.mapValues { (segment, fact) ->
                        val constant = (fact.value as? ValueKnowledge.Constant)?.value
                        constant?.let { if (it is CompilerValue.Typed) it else CompilerValue.Typed(
                            (fact.type as? TypeKnowledge.Exact)?.type ?: instruction.parts.getValue(segment).type, it) }
                    }
                    val constant = if (constants.values.any { it == null }) null else if (instruction.sequence)
                        CompilerValue.Sequence(constants.values.map { it!! }) else CompilerValue.Record(constants.mapKeys { (it.key as PathSegment.Field).name }.mapValues { it.value!! })
                    val fact = ValueFacts(TypeKnowledge.Exact(instruction.type), constant?.let { ValueKnowledge.Constant(CompilerValue.Typed(instruction.type, it)) }
                        ?: ValueKnowledge.Partial(parts.mapValues { it.value.value }.filterValues { it != ValueKnowledge.Unknown }))
                    state.forgetDescendants(instruction.place)
                    state.write(instruction.place, fact)
                    for ((segment, part) in parts) {
                        val child = Place(instruction.place.root, instruction.place.path + segment)
                        val payload = constants[segment]?.payload
                        val stored = if (segment is PathSegment.Field && part.state == ValueState.INITIALIZED &&
                            payload != CompilerValue.NullValue) part.copy(presence = Presence.Present) else part
                        state.write(child, stored)
                        val source = origin(instruction.parts.getValue(segment))
                        if (source != null) capturedParts.getValue(segment)!!.let { state.copyFrom(it.facts, it.place, child, includeRoot = false) }
                    }
                    // Seeding children must not invalidate the newly built complete root snapshot.
                    state.refine(instruction.place, fact)
                    if (instruction.sequence) state.setLength(instruction.place, instruction.parts.size)
                    values[instruction.result] = fact
                    origins[instruction.result] = instruction.place
                    snapshots[instruction.result] = capture(instruction.place)
                }
                is Instruction.Call -> {
                    val summary = callSummary(instruction, instruction.arguments.map(::evidence))
                    if (!summary.canReturn) {
                        state.reachable = false
                        break
                    }
                    val returned = summary.type
                    val reference = if ((instruction.scoreReferenceFactory || instruction.nbtStorageReferenceFactory) && foldIntrinsics &&
                        instruction.arguments.none { it is ValueRef.Result && it.instruction in ir.runtimeValues }) {
                        fun text(argument: ValueRef): String? {
                            var payload = (value(argument).value as? ValueKnowledge.Constant)?.value
                            while (payload is CompilerValue.Typed) payload = payload.payload
                            return (payload as? CompilerValue.Text)?.value
                        }
                        val first = text(instruction.arguments[0])
                        val second = text(instruction.arguments[1])
                        if (first != null && second != null) {
                            if (instruction.scoreReferenceFactory)
                                top.mcfpp.core.lang.ref.ReferenceValues.scoreAddressEvidence(first, second)
                            else top.mcfpp.core.lang.ref.ReferenceValues.storageAddressEvidence(first, second)
                        } else null
                    } else null
                    val resultFact = ValueFacts(returned, ValueKnowledge.Unknown, reference = reference)
                    when (val effect = instruction.effect) {
                        is Effect.Writes -> effect.places.forEach { place ->
                            state.invalidate(place)
                            state.forgetDescendants(place)
                            state.write(place, (state.read(place) ?: ValueFacts(TypeKnowledge.Unknown, ValueKnowledge.Unknown))
                                .copy(type = TypeKnowledge.Unknown, value = ValueKnowledge.Unknown,
                                    readableLayout = null))
                        }
                        Effect.Unknown -> barrier()
                        else -> Unit
                    }
                    instruction.resultPlace?.let {
                        state.forgetDescendants(it)
                        state.write(it, resultFact)
                        summary.returned?.let { source -> state.copyFrom(source.facts, source.place, it, includeRoot = false) }
                    }
                    instruction.resultPlace?.let { place -> instruction.result?.let {
                        origins[it] = place
                        snapshots[it] = capture(place)
                    } }
                    instruction.result?.let { result ->
                        values[result] = resultFact
                        instruction.resultPlace?.let(state::length)?.let { resultLengths[id to result] = it }
                            ?: resultLengths.remove(id to result)
                    }
                }
                is Instruction.ReferenceWrite -> {
                    val descriptor = value(instruction.reference).reference?.staticDescriptor
                    if (top.mcfpp.core.lang.ref.ReferenceValues.mayAliasCompilerState(descriptor)) barrier()
                }
                is EntityAddress -> values[instruction.result] =
                    ValueFacts(TypeKnowledge.Exact(instruction.type.typeId), ValueKnowledge.Unknown)
                is ContextRegion, is BorrowedContextCall -> barrier()
                is Instruction.ReferenceRead -> {
                    barrier()
                    values[instruction.result] = ValueFacts(TypeKnowledge.Exact(PrimitiveTypes.bool), ValueKnowledge.Unknown)
                }
                is Instruction.RawCommand -> if (instruction.effect == Effect.Unknown) barrier()
                is Instruction.View -> {
                    values[instruction.result] = value(instruction.value)
                    origins[instruction.result] = instruction.value.place
                    snapshot(instruction.value)?.let { snapshots[instruction.result] = it }
                }
                is Instruction.Binary -> {
                    val leftFact = value(instruction.left)
                    val rightFact = value(instruction.right)
                    // Only any exposes actual-type knowledge. Object and concrete signatures
                    // retain their static operators even when the payload type is known.
                    fun operandType(ref: ValueRef, fact: ValueFacts): TypeId? =
                        if (ref.type == top.mcfpp.type.MCFPPBaseType.Any.typeId) (fact.type as? TypeKnowledge.Exact)?.type else ref.type
                    val leftType = operandType(instruction.left, leftFact)
                    val rightType = operandType(instruction.right, rightFact)
                    val type = if (leftType != null && rightType != null)
                        top.mcfpp.type.TypeRelations.resolveOperator(instruction.operation, leftType, rightType) else null
                    val left = (leftFact.value as? ValueKnowledge.Constant)?.value
                    val right = (rightFact.value as? ValueKnowledge.Constant)?.value
                    val folded = if (instruction.result !in ir.runtimeValues && left != null && right != null)
                        evaluator(instruction.operation, left, right) else null
                    values[instruction.result] = ValueFacts(type?.let { TypeKnowledge.Exact(it) } ?: TypeKnowledge.Unknown,
                        if (type != null && folded != null) ValueKnowledge.Constant(folded) else ValueKnowledge.Unknown)
                }
                is Instruction.Promote -> {
                    val source = (value(instruction.value).value as? ValueKnowledge.Constant)?.value
                    val constant = source?.takeIf { foldIntrinsics }
                        ?.let { NumericConversion.fold(instruction.value.type, instruction.type, it) }
                    values[instruction.result] = ValueFacts(TypeKnowledge.Exact(instruction.type),
                        constant?.let(ValueKnowledge::Constant) ?: ValueKnowledge.Unknown)
                }
                is NumberProvider -> values[instruction.result] =
                    ValueFacts(TypeKnowledge.Exact(instruction.type), ValueKnowledge.Unknown)
                is Instruction.Convert -> {
                    val source = value(instruction.value)
                    val constant = (source.value as? ValueKnowledge.Constant)?.value?.takeIf { foldIntrinsics }?.let {
                        NumericConversion.fold(instruction.value.type, instruction.type, it)
                    }
                    val fact = ValueFacts(TypeKnowledge.Exact(instruction.type), constant?.let(ValueKnowledge::Constant) ?: ValueKnowledge.Unknown)
                    values[instruction.result] = fact
                    instruction.place?.let { place ->
                        state.forgetDescendants(place)
                        state.write(place, fact)
                        if (instruction.type == instruction.value.type || instruction.type == top.mcfpp.type.MCFPPNBTType.NBT.typeId)
                            snapshot(instruction.value)?.let { state.copyFrom(it.facts, it.place, place, includeRoot = false) }
                        origins[instruction.result] = place
                        snapshots[instruction.result] = capture(place)
                    }
                }
                is Instruction.StaticRead -> {
                    val fact = ValueFacts(TypeKnowledge.Exact(instruction.type), ValueKnowledge.Unknown)
                    values[instruction.result] = fact
                    state.write(instruction.place, fact)
                    origins[instruction.result] = instruction.place
                    snapshots[instruction.result] = capture(instruction.place)
                }
                is Instruction.StaticWrite -> Unit
                is Instruction.EnumProjection -> {
                    val input = (value(instruction.value).value as? ValueKnowledge.Constant)?.value
                    val descriptor = boundTypes[instruction.value.type] as? top.mcfpp.type.MCFPPEnumType
                    val constant = if (foldIntrinsics && input != null && descriptor != null)
                        instruction.field.constant(descriptor, input) else null
                    val fact = ValueFacts(TypeKnowledge.Exact(instruction.field.type),
                        constant?.let(ValueKnowledge::Constant) ?: ValueKnowledge.Unknown)
                    values[instruction.result] = fact
                    state.write(instruction.place, fact)
                    origins[instruction.result] = instruction.place
                    snapshots[instruction.result] = capture(instruction.place)
                }
                is Instruction.TextStyleRead -> {
                    val input = (value(instruction.value).value as? ValueKnowledge.Constant)?.value
                    val constant = if (foldIntrinsics && input != null) instruction.style.constant(input) else null
                    val fact = ValueFacts(TypeKnowledge.Exact(instruction.style.type.typeId),
                        constant?.let(ValueKnowledge::Constant) ?: ValueKnowledge.Unknown)
                    values[instruction.result] = fact
                    state.write(instruction.place, fact)
                    origins[instruction.result] = instruction.place
                    snapshots[instruction.result] = capture(instruction.place)
                }
                is Instruction.Elvis -> {
                    val field = state.read(instruction.source)
                    val known = (field?.value as? ValueKnowledge.Constant)?.value
                    val snapshot = (state.read(Place(instruction.source.root))?.value as? ValueKnowledge.Constant)?.value
                    val record = ((snapshot as? CompilerValue.Typed)?.payload ?: snapshot) as? CompilerValue.Record
                    val name = (instruction.source.path.single() as PathSegment.Field).name
                    val constant = if (!foldIntrinsics) null else when {
                        field?.presence == Presence.Absent -> instruction.select(null)
                        known != null -> instruction.select(known)
                        record != null -> instruction.select(record.fields[name])
                        else -> null
                    }
                    val fact = ValueFacts(TypeKnowledge.Exact(instruction.alternative.type),
                        constant?.let(ValueKnowledge::Constant) ?: ValueKnowledge.Unknown)
                    values[instruction.result] = fact
                    state.write(instruction.place, fact)
                    origins[instruction.result] = instruction.place
                    snapshots[instruction.result] = capture(instruction.place)
                }
            }
            values.forEach { (result, fact) -> resultFacts[id to result] = fact }
            if (!state.reachable) {
                exits[id] = state
                returns.remove(id)
                continue
            }
            (block.terminator as? Terminator.Return)?.value?.let { returns[id] = evidence(it) }
            if (exits[id] == state) continue
            exits[id] = state
            val successors = when (val terminator = block.terminator) {
                is Terminator.Jump -> listOf(terminator.block to state)
                is Terminator.ScoreBranch -> listOf(terminator.whenTrue to state, terminator.whenFalse to state)
                is Terminator.Branch -> when (if (canFoldBranch(terminator.condition)) (value(terminator.condition).value as? ValueKnowledge.Constant)?.value else null) {
                    CompilerValue.Bool(true) -> listOf(terminator.whenTrue to state)
                    CompilerValue.Bool(false) -> listOf(terminator.whenFalse to state)
                    else -> listOf(terminator.whenTrue to state, terminator.whenFalse to state)
                }
                is Terminator.PresenceBranch -> {
                    val field = state.read(terminator.source)
                    val root = state.read(Place(terminator.source.root))
                    val snapshot = (root?.value as? ValueKnowledge.Constant)?.value
                    val record = ((snapshot as? CompilerValue.Typed)?.payload ?: snapshot) as? CompilerValue.Record
                    val name = (terminator.source.path.single() as? PathSegment.Field)?.name
                    val constant = (field?.value as? ValueKnowledge.Constant)?.value ?: name?.let { record?.fields?.get(it) }
                    val known = when {
                        !foldIntrinsics || symbols[terminator.source.root]?.forceRuntime == true -> Presence.Unknown
                        field?.presence == Presence.Absent -> Presence.Absent
                        constant == CompilerValue.NullValue || (constant as? CompilerValue.Typed)?.payload == CompilerValue.NullValue -> Presence.Absent
                        field?.presence == Presence.Present || constant != null -> Presence.Present
                        record != null && name != null -> Presence.Absent
                        else -> Presence.Unknown
                    }
                    buildList {
                        if (known != Presence.Absent) add(terminator.whenPresent to state.fork().apply {
                            refine(terminator.source, ValueFacts(TypeKnowledge.Exact(terminator.type),
                                constant?.takeIf { known == Presence.Present }?.let(ValueKnowledge::Constant)
                                    ?: ValueKnowledge.Unknown, presence = Presence.Present))
                        })
                        if (known != Presence.Present) add(terminator.whenAbsent to state.fork().apply {
                            refine(terminator.source, ValueFacts(TypeKnowledge.Exact(terminator.type),
                                ValueKnowledge.Unknown, presence = Presence.Absent))
                        })
                    }
                }
                else -> emptyList()
            }
            for ((successor, evidence) in successors) {
                require(successor in blocks) { "Missing basic block $successor" }
                val joined = entries[successor]?.join(evidence) ?: evidence.fork()
                if (entries[successor] != joined) {
                    entries[successor] = joined
                    pending.add(successor)
                }
            }
        }
        return Result(entries, exits, resultFacts, resultLengths, beforeWrites, returns)
    }
}
