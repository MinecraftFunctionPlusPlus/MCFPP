package top.mcfpp.optimization

import top.mcfpp.analysis.*
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.TypeCompositions

internal object StorageLiveness {
    fun atCalls(ir: TypedIR): Map<Pair<Int, Int>, Set<Place>> =
        liveAfter(ir) { it is Instruction.Call || it.isContextBoundary() }

    fun afterArithmetic(ir: TypedIR): Map<Pair<Int, Int>, Set<Place>> = liveAfter(ir) { it is Instruction.Binary }

    fun atEntry(ir: TypedIR): Map<Int, Set<Place>> = analyze(ir) { false }.first

    /** A constant still belongs to its source scope even when the backend needs no NBT slot. */
    fun unobservedFloatConstants(ir: TypedIR): Set<SymbolId> {
        val instructions = ir.blocks.flatMap { it.instructions }
        val constants = instructions.filterIsInstance<Instruction.Write>().filter { write ->
            val symbol = write.declaration
            symbol != null && !symbol.mutable && !symbol.forceRuntime &&
                symbol.id !in ir.parameters && symbol.id !in ir.externalRoots &&
                write.location == Location(Place(symbol.id)) &&
                TypeCompositions.runtimeBase(symbol.declaredType) == MCFPPBaseType.Float.typeId &&
                write.value is ValueRef.Constant
        }.groupBy { it.place.root }.mapNotNull { (root, writes) -> writes.singleOrNull()?.let { root to it } }.toMap()
        if (constants.isEmpty() || instructions.any {
                it is Instruction.RawCommand || it is Instruction.Call || it is Instruction.ReferenceWrite ||
                    it is Instruction.ReferenceRead || it is Instruction.ScoreValue || it is ScoreUpdate || it.isContextBoundary()
            }) return emptySet()

        val unused = constants.keys.toMutableSet()
        val observe = object : IRTransform() {
            override fun symbol(value: SymbolId): SymbolId = value.also { unused.remove(it) }
        }
        for (instruction in instructions) {
            if (instruction is Instruction.Declare) continue
            if (instruction is Instruction.Write && constants[instruction.place.root] === instruction) continue
            observe.instruction(instruction)
        }
        for (block in ir.blocks) observe.terminator(block.terminator)
        return unused
    }

    private fun liveAfter(ir: TypedIR, record: (Instruction) -> Boolean): Map<Pair<Int, Int>, Set<Place>> =
        analyze(ir, record).second

    private fun analyze(ir: TypedIR, record: (Instruction) -> Boolean):
        Pair<Map<Int, Set<Place>>, Map<Pair<Int, Int>, Set<Place>>> {
        val entries = ir.blocks.associate { it.id to emptySet<Place>() }.toMutableMap()
        val points = mutableMapOf<Pair<Int, Int>, Set<Place>>()
        do {
            var changed = false
            for (block in ir.blocks.asReversed()) {
                val live = block.terminator.successors().flatMap { entries[it].orEmpty() }.toMutableSet()
                val observe = object : IRTransform() {
                    override fun place(value: Place) = value.also { live.add(it) }
                }
                observe.terminator(block.terminator)
                if (block.terminator is Terminator.ScoreBranch) live.addAll(ir.declarations.keys.map(::Place))
                for ((index, instruction) in block.instructions.withIndex().reversed()) {
                    if (record(instruction)) points[block.id to index] = live.toSet()
                    when (instruction) {
                        is SourceMark -> instruction.site?.variables?.forEach { live.add(Place(it.id)) }
                        is Instruction.Declare -> live.removeAll { it.root == instruction.symbol.id }
                        is Instruction.Write -> {
                            if (instruction.place.path.isEmpty()) live.removeAll { it.root == instruction.place.root }
                            observe.ref(instruction.value)
                            if (instruction.location != Location(instruction.place) || instruction.place.path.isNotEmpty())
                                observe.location(instruction.location)
                        }
                        is Instruction.RawCommand -> if (instruction.effect == Effect.Unknown)
                            live.addAll(ir.declarations.keys.map(::Place)) else observe.instruction(instruction)
                        is Instruction.ReferenceWrite, is Instruction.ReferenceRead, is ScoreUpdate, is Instruction.ScoreValue,
                        is ContextRegion, is BorrowedContextCall ->
                            live.addAll(ir.declarations.keys.map(::Place))
                        is Instruction.Call -> if (instruction.effect == Effect.Unknown)
                            live.addAll(ir.declarations.keys.map(::Place)) else observe.instruction(instruction)
                        else -> observe.instruction(instruction)
                    }
                }
                if (entries[block.id] != live) { entries[block.id] = live; changed = true }
            }
        } while (changed)
        return entries to points
    }
}
