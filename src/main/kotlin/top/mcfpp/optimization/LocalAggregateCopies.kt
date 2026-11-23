package top.mcfpp.optimization

import top.mcfpp.Project
import top.mcfpp.analysis.*

/**
 * Collapses single-assignment local aggregate copies and direct-constructs into destinations
 * so inlined collection pipelines do not chain redundant NBT copies.
 */
internal class LocalAggregateCopies(private val observable: Set<SymbolId>) : FunctionPass {
    override val id = PassIds.COPIES

    override fun run(ir: TypedIR, context: PassContext): TypedIR {
        if (Project.config.debugInfo) return ir
        if (ir.blocks.any { block -> block.instructions.any(::isOpaque) }) return ir
        var current = foldConstructDestinations(ir)
        current = forwardSingleWrites(current)
        return current
    }

    private fun isOpaque(instruction: Instruction): Boolean = when (instruction) {
        is Instruction.RawCommand -> instruction.effect == Effect.Unknown
        is Instruction.ReferenceWrite, is Instruction.ReferenceRead, is ContextRegion, is BorrowedContextCall -> true
        is Instruction.Call -> instruction.effect == Effect.Unknown
        else -> false
    }

    private fun isProtected(ir: TypedIR, symbol: SymbolId): Boolean =
        symbol in observable || symbol in ir.parameters || symbol in ir.externalRoots ||
            ir.declarations[symbol]?.forceRuntime == true

    private fun foldConstructDestinations(ir: TypedIR): TypedIR {
        val resultUses = hashMapOf<Int, Int>()
        val symbolMentions = hashMapOf<SymbolId, Int>()
        val countSymbols = object : IRTransform() {
            override fun symbol(value: SymbolId): SymbolId = value.also {
                symbolMentions[value] = symbolMentions.getOrDefault(value, 0) + 1
            }
        }
        for (block in ir.blocks) {
            for (instruction in block.instructions) {
                instruction.references().forEach { resultUses[it] = resultUses.getOrDefault(it, 0) + 1 }
                if (instruction !is Instruction.Declare) countSymbols.instruction(instruction)
            }
            when (val exit = block.terminator) {
                is Terminator.Return -> exit.value?.resultReferences()?.forEach { resultUses[it] = resultUses.getOrDefault(it, 0) + 1 }
                is Terminator.Branch -> exit.condition.resultReferences().forEach { resultUses[it] = resultUses.getOrDefault(it, 0) + 1 }
                else -> Unit
            }
            countSymbols.terminator(block.terminator)
        }
        var changed = false
        val blocks = ir.blocks.map { block ->
            val list = block.instructions.toMutableList()
            var index = 0
            while (index < list.size) {
                val construct = list[index] as? Instruction.Construct
                if (construct == null || construct.place.path.isNotEmpty() || isProtected(ir, construct.place.root) ||
                    resultUses[construct.result] != 1 || symbolMentions[construct.place.root] != 1) {
                    index++; continue
                }
                var next = index + 1
                while (next < list.size && (list[next] is SourceMark || list[next] is Instruction.Declare)) next++
                val write = list.getOrNull(next) as? Instruction.Write
                val value = write?.value as? ValueRef.Result
                if (write != null && value?.instruction == construct.result && !write.removesField &&
                    write.place.path.isEmpty() && write.location == Location(write.place) &&
                    write.place.root != construct.place.root &&
                    ir.declarations[write.place.root]?.declaredType == construct.type &&
                    construct.parts.values.none { it is ValueRef.Read && it.place.root == write.place.root }) {
                    list[index] = construct.copy(place = write.place)
                    list.removeAt(next)
                    changed = true
                }
                index++
            }
            block.copy(instructions = list)
        }
        return if (changed) ir.copy(blocks = blocks) else ir
    }

    private fun forwardSingleWrites(ir: TypedIR): TypedIR {
        var current = ir
        while (true) {
            val next = forwardOneRound(current)
            if (next === current) return current
            current = next
        }
    }

    private fun forwardOneRound(ir: TypedIR): TypedIR {
        val blocksById = ir.blocks.associateBy { it.id }
        val writes = hashMapOf<SymbolId, MutableList<Triple<Int, Int, Instruction.Write>>>()
        val mutations = hashMapOf<SymbolId, MutableList<Pair<Int, Int>>>()
        val unforwardable = hashSetOf<SymbolId>()

        for (block in ir.blocks) {
            for ((index, instruction) in block.instructions.withIndex()) {
                when (instruction) {
                    is Instruction.Write -> {
                        val root = instruction.place.root
                        mutations.getOrPut(root) { mutableListOf() }.add(block.id to index)
                        if (instruction.place.path.isEmpty() && instruction.location == Location(instruction.place) &&
                            !instruction.removesField) {
                            writes.getOrPut(root) { mutableListOf() }.add(Triple(block.id, index, instruction))
                        } else unforwardable.add(root)
                    }
                    is Instruction.Construct -> {
                        mutations.getOrPut(instruction.place.root) { mutableListOf() }.add(block.id to index)
                        unforwardable.add(instruction.place.root)
                    }
                    is Instruction.ListMember -> {
                        if (!instruction.operation.query) {
                            mutations.getOrPut(instruction.receiver.place.root) { mutableListOf() }.add(block.id to index)
                            unforwardable.add(instruction.receiver.place.root)
                        }
                    }
                    is Instruction.MapMember -> {
                        if (!instruction.operation.query) {
                            mutations.getOrPut(instruction.receiver.place.root) { mutableListOf() }.add(block.id to index)
                            unforwardable.add(instruction.receiver.place.root)
                        }
                    }
                    is Instruction.DictionaryMember -> {
                        if (instruction.operation != DictionaryOperation.CONTAINS_KEY) {
                            mutations.getOrPut(instruction.receiver.place.root) { mutableListOf() }.add(block.id to index)
                            unforwardable.add(instruction.receiver.place.root)
                        }
                    }
                    is Instruction.View -> unforwardable.add(instruction.value.place.root)
                    is Instruction.Elvis -> unforwardable.add(instruction.source.root)
                    is Instruction.MapProjection -> unforwardable.add(instruction.receiver.place.root)
                    is Instruction.CaptureIndex -> unforwardable.add(instruction.container.place.root)
                    is Instruction.Call -> {
                        instruction.receiverDestination?.root?.let {
                            mutations.getOrPut(it) { mutableListOf() }.add(block.id to index)
                            unforwardable.add(it)
                        }
                        instruction.resultPlace?.root?.let {
                            mutations.getOrPut(it) { mutableListOf() }.add(block.id to index)
                            unforwardable.add(it)
                        }
                        val effect = instruction.effect
                        if (effect is Effect.Writes) effect.places.forEach {
                            mutations.getOrPut(it.root) { mutableListOf() }.add(block.id to index)
                            unforwardable.add(it.root)
                        }
                    }
                    else -> Unit
                }
            }
            (block.terminator as? Terminator.ScoreBranch)?.let { return ir }
        }

        fun reachableAfter(startId: Int): Set<Int> {
            val visited = hashSetOf<Int>()
            val queue = ArrayDeque(blocksById.getValue(startId).terminator.successors())
            while (queue.isNotEmpty()) {
                val id = queue.removeFirst()
                if (visited.add(id)) queue.addAll(blocksById.getValue(id).terminator.successors())
            }
            return visited
        }

        for ((dst, dstWrites) in writes) {
            if (isProtected(ir, dst) || dst in unforwardable || dstWrites.size != 1) continue
            val (blockId, writeIdx, write) = dstWrites.single()
            if (mutations[dst]?.size != 1) continue
            val resultRef = write.value as? ValueRef.Result ?: continue
            val block = blocksById.getValue(blockId)
            val readIdx = block.instructions.indexOfFirst {
                it is Instruction.Read && it.result == resultRef.instruction &&
                    it.place.path.isEmpty() && it.location == Location(it.place)
            }
            if (readIdx < 0 || readIdx >= writeIdx) continue
            val read = block.instructions[readIdx] as Instruction.Read
            val src = read.place.root
            if (src == dst || ir.declarations[src]?.declaredType != ir.declarations[dst]?.declaredType) continue
            val srcMutations = mutations[src].orEmpty()
            if (srcMutations.any { (mBlock, mIdx) -> mBlock == blockId && mIdx > readIdx }) continue
            val reachable = reachableAfter(blockId)
            if (srcMutations.any { (mBlock, _) -> mBlock in reachable }) continue

            val rewrite = object : IRTransform() {
                override fun symbol(value: SymbolId): SymbolId = if (value == dst) src else value
                override fun declaration(value: Symbol): Symbol = if (value.id == dst) ir.declarations[src] ?: value else value
            }
            val updated = ir.blocks.map { candidate ->
                val instructions = candidate.instructions.mapIndexedNotNull { idx, instruction ->
                    when {
                        candidate.id == blockId && idx == writeIdx -> null
                        instruction is Instruction.Declare && instruction.symbol.id == dst -> instruction
                        else -> rewrite.instruction(instruction)
                    }
                }
                candidate.copy(instructions = instructions, terminator = rewrite.terminator(candidate.terminator))
            }
            return ir.copy(blocks = updated)
        }
        return ir
    }
}
