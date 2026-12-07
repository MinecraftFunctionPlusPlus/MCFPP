package top.mcfpp.optimization

import top.mcfpp.analysis.*
import top.mcfpp.type.TypeId

internal class ListFusionRewrite(private val ir: TypedIR, private val match: ListFusionMatch) {
    private val blocks = ir.blocks.associateBy { it.id }
    private val consumer = match.consumer
    private var nextBlock = ir.blocks.maxOf { it.id } + 1
    private var nextResult = ir.blocks.flatMap { it.instructions }.mapNotNull { it.resultId() }.maxOrNull()
        ?.plus(1) ?: 0
    private val runtime = ir.runtimeValues.toMutableSet()
    private val declarations = ir.declarations.toMutableMap()
    private val generated = arrayListOf<BasicBlock>()

    fun run(): TypedIR? {
        match.eliminated.forEach(declarations::remove)
        val corridor = match.corridor.toSet()
        val rewritten = buildList {
            for (b in ir.blocks) {
                when {
                    b.id == consumer.head || b.id in consumer.body -> Unit
                    b.id == match.corridor.first() ->
                        add(b.copy(instructions = emptyList(), terminator = Terminator.Jump(consumer.branch.whenAbsent)))
                    b.id in corridor -> Unit
                    b.id in match.producer.body -> add(rewriteBody(b) ?: return null)
                    else -> add(b.copy(instructions = b.instructions.filterIndexed { index, instruction ->
                        ListFusionSite(b.id, index) !in match.remove &&
                            (instruction !is Instruction.Declare || instruction.symbol.id !in match.eliminated)
                    } + if (b.id == match.producer.preheader) match.hoist else emptyList()))
                }
            }
        } + generated
        val results = rewritten.flatMap { it.instructions }.mapNotNull { it.resultId() }.toSet()
        return ir.copy(blocks = rewritten, declarations = declarations, runtimeValues = runtime.intersect(results))
    }

    private fun rewriteBody(original: BasicBlock): BasicBlock? {
        val appends = match.appends.filter { it.block == original.id }.map { it.index }.sorted()
        if (appends.isEmpty()) return original
        val linear = consumer.body.size == 1
        val prefix = arrayListOf<Instruction>()
        var id = original.id
        var start = 0
        var remainder = original.instructions
        var exit = original.terminator
        var first: BasicBlock? = null
        for (offset in appends) {
            prefix.addAll(remainder.subList(start, offset))
            val append = remainder[offset] as Instruction.ListMember
            start = offset + 1
            if (linear) {
                prefix.addAll(cloneStep(append.argument!!, prefix, id, id).single().instructions)
                continue
            }
            // TypedIR results are local to a block. A branched step splits this producer
            // block, so save values still needed in its continuation without re-evaluating them.
            val continuation = nextBlock++
            val spill = bridge(prefix, remainder.subList(start, remainder.size), exit) ?: return null
            val step = cloneStep(append.argument!!, prefix, id, continuation)
            val head = BasicBlock(id, prefix + step.first().instructions, step.first().terminator)
            if (first == null) first = head else generated.add(head)
            generated.addAll(step.drop(1))
            remainder = remainder.take(start) + spill.instructions
            exit = spill.terminator
            prefix.clear()
            prefix.addAll(spill.reloads)
            id = continuation
        }
        prefix.addAll(remainder.drop(start))
        val tail = BasicBlock(id, prefix, exit)
        if (first == null) return tail
        generated.add(tail)
        return first
    }

    private fun cloneStep(argument: ValueRef, prefix: MutableList<Instruction>, entry: Int, continuation: Int): List<BasicBlock> {
        val start = consumer.branch.whenPresent
        val ids = (listOf(start) + (consumer.body - start)).associateWith { if (it == start) entry else nextBlock++ }
        val elementIds = match.elementReads.mapTo(hashSetOf()) { site ->
            (blocks.getValue(site.block).instructions[site.index] as Instruction.Read).result
        }
        val body = ids.keys.map(blocks::getValue)
        val indexed = body.any { b -> b.instructions.any { i ->
            i.references().any { it in elementIds && it !in valueReferences(i) }
        } }
        val direct = match.elementReads.all { it.block == start } && !indexed &&
            (argument is ValueRef.Result || argument is ValueRef.Constant)
        val element = if (direct) null else temporary(consumer.branch.type, prefix, argument)
        val results = body.flatMap { it.instructions }.mapNotNull { it.resultId() }.associateWith(::freshResult)
        val rewrite = object : IRTransform() {
            override fun result(value: Int) = results[value] ?: value
            override fun block(value: Int) = if (value == consumer.head) continuation else ids.getValue(value)
            override fun ref(value: ValueRef): ValueRef =
                if (direct && value is ValueRef.Result && value.instruction in elementIds) argument
                else super.ref(value)
        }
        return body.map { b ->
            val instructions = b.instructions.mapIndexedNotNull { index, i ->
                val site = ListFusionSite(b.id, index)
                if (site in consumer.pops) return@mapIndexedNotNull null
                if (site in match.elementReads) {
                    if (direct) return@mapIndexedNotNull null
                    val read = i as Instruction.Read
                    return@mapIndexedNotNull read.copy(result = results.getValue(read.result),
                        location = Location(element!!))
                }
                val instruction = if (i is Instruction.ListMember && i.argumentPlace == consumer.branch.source)
                    i.copy(action = i.action.rewrite(operand = { it.copy(origin = element) })) else i
                rewrite.instruction(instruction)
            }
            BasicBlock(ids.getValue(b.id), instructions, rewrite.terminator(b.terminator))
        }
    }

    private data class Bridge(val instructions: List<Instruction>, val terminator: Terminator, val reloads: List<Instruction>)

    private fun bridge(prefix: MutableList<Instruction>, tail: List<Instruction>, exit: Terminator): Bridge? {
        val prefixResults = prefix.mapNotNull { it.resultId() }.toSet()
        val needed = (tail.flatMap { it.references() } + exit.fusionReferences()).filterTo(linkedSetOf()) { it in prefixResults }
        val values = buildMap {
            tail.forEach { putAll(valueReferences(it)) }
            putAll(valueReferences(exit))
        }.filterKeys { it in needed }
        // Captured index and key handles have their own backend storage.
        if (needed != values.keys || prefix.any {
                (it is Instruction.CaptureIndex || it is Instruction.CaptureKey) && it.resultId() in needed
            }) return null
        val reloads = arrayListOf<Instruction>()
        val replacements = values.mapValues { (result, value) ->
            val place = temporary(value.type, prefix, value)
            val read = freshResult(result)
            reloads.add(Instruction.Read(read, Location(place), value.type))
            read
        }
        val rewrite = object : IRTransform() {
            override fun ref(value: ValueRef): ValueRef {
                val replacement = (value as? ValueRef.Result)?.let { replacements[it.instruction] }
                return if (value is ValueRef.Result && replacement != null) value.copy(instruction = replacement)
                else super.ref(value)
            }
        }
        return Bridge(tail.map(rewrite::instruction), rewrite.terminator(exit), reloads)
    }

    private fun valueReferences(value: Any): Map<Int, ValueRef.Result> = buildMap {
        val visit = object : IRTransform() {
            override fun ref(value: ValueRef): ValueRef {
                if (value is ValueRef.Result) put(value.instruction, value)
                return super.ref(value)
            }
        }
        when (value) {
            is Instruction -> visit.instruction(value)
            is Terminator -> visit.terminator(value)
        }
    }

    private fun freshResult(previous: Int): Int = nextResult++.also { if (previous in runtime) runtime.add(it) }

    private fun temporary(type: TypeId, into: MutableList<Instruction>, value: ValueRef): Place {
        val id = SymbolId.fresh()
        val symbol = Symbol(id, "\$list_fusion_${id.value}", type, mutable = true, compilerTemporary = true)
        declarations[id] = symbol
        val place = Place(id)
        into.add(Instruction.Declare(symbol))
        into.add(Instruction.Write(Location(place), value))
        return place
    }
}
