package top.mcfpp.optimization

import top.mcfpp.analysis.*

/** One traversal shared by rewrites and hygienic inlining, including captured addresses. */
internal open class IRTransform {
    open fun symbol(value: SymbolId): SymbolId = value
    open fun result(value: Int): Int = value
    open fun block(value: Int): Int = value
    open fun declaration(value: Symbol): Symbol = value.copy(id = symbol(value.id))
    open fun place(value: Place) = Place(symbol(value.root), value.path)
    fun location(value: Location): Location = Location(place(value.place), value.indices.mapValues { result(it.value) },
        value.keys.mapValues { ref(it.value) }, value.frameOffset, value.captured.mapValues { ref(it.value) },
        value.predicates, value.capturedLocations.mapValues { location(it.value) })
    open fun ref(value: ValueRef): ValueRef = when (value) {
        is ValueRef.Constant -> value
        is ValueRef.Read -> value.copy(place = place(value.place))
        is ValueRef.Result -> value.copy(instruction = result(value.instruction))
        is ValueRef.TypedView -> value.copy(source = ref(value.source), location = location(value.location))
    }
    fun effect(value: Effect): Effect = if (value is Effect.Writes)
        Effect.Writes(value.places.map(::place).toSet(), value.contents.map(::place).toSet()) else value
    fun instruction(i: Instruction): Instruction = when (i) {
        is SourceMark -> i.copy(site = i.site?.let { site ->
            site.copy(variables = site.variables.map { it.copy(id = symbol(it.id)) })
        })
        is Instruction.Declare -> i.copy(symbol = declaration(i.symbol))
        is Instruction.Read -> i.copy(result = result(i.result), location = location(i.location))
        is Instruction.Write -> i.copy(value = ref(i.value), location = location(i.location), declaration = i.declaration?.let(::declaration))
        is Instruction.Binary -> i.copy(result = result(i.result), left = ref(i.left), right = ref(i.right))
        is Instruction.Promote -> i.copy(result = result(i.result), value = ref(i.value))
        is NumberProvider -> i.copy(result = result(i.result), inputs = i.inputs.map(::ref))
        is VectorOperation -> i.copy(result = result(i.result), operands = i.operands.map(::ref))
        is Instruction.Convert -> i.copy(result = result(i.result), value = ref(i.value), place = i.place?.let(::place))
        is Instruction.EnumProjection -> i.copy(result = result(i.result), value = ref(i.value), place = place(i.place))
        is Instruction.StaticRead -> i.copy(result = result(i.result), place = place(i.place))
        is Instruction.StaticWrite -> i.copy(value = ref(i.value))
        is Instruction.TextStyleRead -> i.copy(result = result(i.result), value = ref(i.value), place = place(i.place))
        is Instruction.Elvis -> i.copy(result = result(i.result), source = place(i.source), place = place(i.place))
        is Instruction.View -> i.copy(result = result(i.result), value = ref(i.value) as ValueRef.TypedView)
        is Instruction.Construct -> i.copy(result = result(i.result), place = place(i.place), parts = i.parts.mapValues { ref(it.value) })
        is Instruction.ReferenceWrite -> i.copy(reference = ref(i.reference), value = ref(i.value))
        is Instruction.ReferenceRead -> i.copy(result = result(i.result), reference = ref(i.reference), captures = i.captures.map(::ref))
        is Instruction.ScoreValue -> i.copy(result = result(i.result), reference = ref(i.reference))
        is ScoreUpdate -> i.copy(reference = ref(i.reference), value = ref(i.value))
        is EntityAddress -> i.copy(result = result(i.result), objective = i.objective?.let(::ref))
        is NbtAddress -> i.copy(result = result(i.result), inputs = i.inputs.map(::ref))
        is NbtCopy -> i.copy(destination = ref(i.destination), source = ref(i.source))
        is ContextRegion, is BorrowedContextCall -> i
        is Instruction.Call -> i.copy(output = when (val output = i.output) {
            is CallOutput.Discarded -> output
            is CallOutput.Value -> output.copy(id = result(output.id), place = output.place?.let(::place))
        }, arguments = i.arguments.map(::ref),
            effect = effect(i.effect), dispatch = when (val dispatch = i.dispatch) {
                is CallDispatch.Instance -> dispatch.copy(receiver = ref(dispatch.receiver), destination = dispatch.destination?.let(::place))
                else -> dispatch
            })
        is Instruction.CaptureIndex -> i.copy(result = result(i.result), value = ref(i.value), container = location(i.container))
        is Instruction.CaptureKey -> i.copy(result = result(i.result), value = ref(i.value))
        is Instruction.MapProjection -> i.copy(result = result(i.result), place = place(i.place), receiver = location(i.receiver))
        is Instruction.MapMember -> i.copy(receiver = location(i.receiver), action = i.action.rewrite(::ref, ::collectionOutput),
            declaration = i.declaration?.let(::declaration))
        is Instruction.ListMember -> i.copy(receiver = location(i.receiver), action = i.action.rewrite(
            operand = { it.copy(value = ref(it.value), origin = it.origin?.let(::place)) },
            index = { it.copy(value = ref(it.value)) }, output = ::collectionOutput), declaration = i.declaration?.let(::declaration))
        is Instruction.DictionaryMember -> i.copy(receiver = location(i.receiver), action = i.action.rewrite(::ref, ::collectionOutput),
            declaration = i.declaration?.let(::declaration))
        is Instruction.RawCommand -> i.copy(arguments = i.arguments.map(::ref))
    }
    private fun collectionOutput(output: CollectionOutput) = output.copy(result = result(output.result), place = place(output.place))
    fun terminator(t: Terminator): Terminator = when (t) {
        is Terminator.Jump -> t.copy(block = block(t.block))
        is Terminator.Branch -> t.copy(condition = ref(t.condition), whenTrue = block(t.whenTrue), whenFalse = block(t.whenFalse))
        is Terminator.PresenceBranch -> t.copy(source = place(t.source), whenPresent = block(t.whenPresent), whenAbsent = block(t.whenAbsent))
        is Terminator.ScoreBranch -> t.copy(whenTrue = block(t.whenTrue), whenFalse = block(t.whenFalse))
        is Terminator.Return -> t.copy(value = t.value?.let(::ref))
        Terminator.Unreachable -> t
    }
}

/** Non-materialized providers must feed the immediately following storage write or return. */
internal fun BasicBlock.directWriteOrReturnResults(): Map<Int, ValueRef.Result> = buildMap {
    var previous: Int? = null
    for (instruction in instructions) {
        if (instruction is SourceMark) continue
        val value = (instruction as? Instruction.Write)?.value as? ValueRef.Result
        if (value != null && value.instruction == previous) put(value.instruction, value)
        previous = instruction.resultId()
    }
    val returned = (terminator as? Terminator.Return)?.value as? ValueRef.Result
    if (returned != null && returned.instruction == previous) put(returned.instruction, returned)
}

internal fun Instruction.resultId(): Int? = when (this) {
    is Instruction.Read -> result
    is Instruction.Binary -> result
    is Instruction.Promote -> result
    is NumberProvider -> result
    is VectorOperation -> result
    is Instruction.Convert -> result
    is Instruction.EnumProjection -> result
    is Instruction.StaticRead -> result
    is Instruction.TextStyleRead -> result
    is Instruction.Elvis -> result
    is Instruction.View -> result
    is Instruction.Construct -> result
    is Instruction.Call -> result
    is Instruction.ReferenceRead -> result
    is Instruction.ScoreValue -> result
    is EntityAddress -> result
    is NbtAddress -> result
    is Instruction.CaptureIndex -> result
    is Instruction.CaptureKey -> result
    is Instruction.MapProjection -> result
    is Instruction.MapMember -> result
    is Instruction.ListMember -> result
    is Instruction.DictionaryMember -> result
    else -> null
}

internal fun Instruction.references(): Set<Int> {
    val ids = linkedSetOf<Int>()
    object : IRTransform() {
        override fun ref(value: ValueRef): ValueRef {
            if (value is ValueRef.Result) ids.add(value.instruction)
            return super.ref(value)
        }
        override fun result(value: Int) = value // Destination IDs are not uses.
    }.instruction(this)
    // Captured index IDs are encoded directly in Location rather than ValueRef.
    fun capture(location: Location) { ids.addAll(location.indices.values); location.capturedLocations.values.forEach(::capture) }
    when (this) {
        is Instruction.Read -> capture(location)
        is Instruction.Write -> capture(location)
        is Instruction.CaptureIndex -> capture(container)
        is Instruction.MapProjection -> capture(receiver)
        is Instruction.MapMember -> capture(receiver)
        is Instruction.ListMember -> capture(receiver)
        is Instruction.DictionaryMember -> capture(receiver)
        else -> Unit
    }
    return ids
}

internal fun Terminator.successors(): List<Int> = when (this) {
    is Terminator.Jump -> listOf(block)
    is Terminator.Branch -> listOf(whenTrue, whenFalse)
    is Terminator.PresenceBranch -> listOf(whenPresent, whenAbsent)
    is Terminator.ScoreBranch -> listOf(whenTrue, whenFalse)
    else -> emptyList()
}

internal fun ValueRef.resultReferences(): Set<Int> = when (this) {
    is ValueRef.Result -> setOf(instruction)
    is ValueRef.TypedView -> source.resultReferences() + location.indices.values +
        (location.keys.values + location.captured.values).flatMap { it.resultReferences() }
    else -> emptySet()
}
