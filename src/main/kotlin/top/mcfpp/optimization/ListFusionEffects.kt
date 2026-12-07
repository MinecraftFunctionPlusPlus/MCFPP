package top.mcfpp.optimization

import top.mcfpp.analysis.*

internal fun opaqueToListFusion(i: Instruction): Boolean = when (i) {
    is Instruction.ReferenceRead, is Instruction.ReferenceWrite, is NbtCopy, is Instruction.ScoreValue, is ScoreUpdate, is ContextRegion,
    is BorrowedContextCall, is Instruction.StaticWrite -> true
    is EntityAddress -> i.target is EntityOperand.Borrow
    is NbtAddress -> i.borrow != null
    is Instruction.Call -> i.provisional || i.effect == Effect.Unknown || i.borrowedArguments.isNotEmpty()
    is Instruction.RawCommand -> i.effect == Effect.Unknown || i.borrowedArguments.isNotEmpty()
    else -> false
}

internal fun mentionedSymbols(value: Any?): Set<SymbolId> = buildSet {
    val visitor = object : IRTransform() {
        override fun symbol(value: SymbolId): SymbolId = value.also { add(it) }
    }
    when (value) {
        is Instruction.Declare, is SourceMark, null -> Unit
        is Instruction -> visitor.instruction(value)
        is Terminator -> visitor.terminator(value)
        is ValueRef -> visitor.ref(value)
    }
}

internal fun mentionedPlaces(value: Any): Set<Place> = buildSet {
    val visitor = object : IRTransform() {
        override fun place(value: Place): Place = value.also { add(it) }
    }
    when (value) {
        is Instruction -> visitor.instruction(value)
        is Terminator -> visitor.terminator(value)
    }
}

internal fun Terminator.fusionReferences(): Set<Int> = when (this) {
    is Terminator.Branch -> condition.resultReferences()
    is Terminator.Return -> value?.resultReferences().orEmpty()
    else -> emptySet()
}

internal fun Set<Place>.overlap(other: Set<Place>): Boolean {
    // A negative offset is relative to the current list length and can alias a positive one.
    fun normalize(place: Place): Place {
        if (place.path.none { it is PathSegment.Index && it.index < 0 }) return place
        return Place(place.root, place.path.map { if (it is PathSegment.Index && it.index < 0) PathSegment.UnknownIndex else it })
    }
    val ranges = other.map(::normalize).groupBy { it.root }
    return any { place -> ranges[place.root].orEmpty().any(normalize(place)::overlaps) }
}

/** Include address operands, result places and captures in addition to explicit loads and stores. */
internal class ListFusionFootprint {
    val accesses = linkedSetOf<Place>()
    val writes = linkedSetOf<Place>()
    var opaque = false
        private set
    var runtime = false
        private set
    var calls = false
        private set

    fun observable(protected: Set<SymbolId>) = runtime || writes.any { it.root in protected }

    fun add(i: Instruction) {
        opaque = opaque || opaqueToListFusion(i)
        accesses.addAll(mentionedPlaces(i))
        fun write(place: Place?) {
            if (place != null) {
                writes.add(place)
                accesses.add(place)
            }
        }
        when (i) {
            is Instruction.Declare -> write(Place(i.symbol.id))
            is Instruction.Write -> write(i.place)
            is Instruction.Construct -> write(i.place)
            is Instruction.Convert -> write(i.place)
            is Instruction.EnumProjection -> write(i.place)
            is Instruction.StaticRead -> { runtime = true; write(i.place) }
            is Instruction.TextStyleRead -> write(i.place)
            is Instruction.Elvis -> write(i.place)
            is Instruction.MapProjection -> write(i.place)
            is Instruction.ListMember -> {
                if (!i.operation.query) write(i.receiver.place)
                write(i.resultPlace)
            }
            is Instruction.MapMember -> {
                if (!i.operation.query) write(i.receiver.place)
                write(i.resultPlace)
            }
            is Instruction.DictionaryMember -> {
                if (i.operation != DictionaryOperation.CONTAINS_KEY) write(i.receiver.place)
                write(i.resultPlace)
            }
            is Instruction.Call -> {
                calls = true
                runtime = runtime || i.effect != Effect.Pure
                write(i.resultPlace)
                write(i.receiverDestination)
                val effect = i.effect as? Effect.Writes
                effect?.places?.forEach(::write)
                effect?.contents?.forEach(::write)
            }
            is Instruction.RawCommand, is EntityAddress, is NbtAddress, is NbtCopy -> runtime = true
            else -> Unit
        }
    }
}
