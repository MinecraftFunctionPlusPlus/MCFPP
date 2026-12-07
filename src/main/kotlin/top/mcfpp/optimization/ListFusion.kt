package top.mcfpp.optimization

import top.mcfpp.Project
import top.mcfpp.analysis.*
import top.mcfpp.type.*

/** Streams an unobserved list into its one draining traversal. The input snapshot stays intact. */
internal class ListFusion(private val observable: Set<SymbolId>) : FunctionPass {
    override val id = PassIds.LIST_FUSION

    override fun run(ir: TypedIR, context: PassContext): TypedIR {
        if (Project.config.debugInfo || !context.config.enabled(id, 2) ||
            ir.blocks.count { it.terminator is Terminator.PresenceBranch } < 2) return ir
        val candidates = Candidates(ir, observable)
        for (block in ir.blocks) {
            val fusion = candidates.match(block) ?: continue
            return ListFusionRewrite(ir, fusion).run() ?: continue
        }
        return ir
    }
}

internal data class ListFusionSite(val block: Int, val index: Int)

internal data class DrainingLoop(
    val head: Int,
    val branch: Terminator.PresenceBranch,
    val preheader: Int,
    val body: Set<Int>,
    val pops: Set<ListFusionSite>,
)

internal data class ListFusionMatch(
    val producer: DrainingLoop,
    val consumer: DrainingLoop,
    val corridor: List<Int>,
    val appends: Set<ListFusionSite>,
    val elementReads: Set<ListFusionSite>,
    val hoist: List<Instruction>,
    val remove: Set<ListFusionSite>,
    val eliminated: Set<SymbolId>,
)

private class Candidates(private val ir: TypedIR, observable: Set<SymbolId>) {
    private val blocks = ir.blocks.associateBy { it.id }
    private val predecessors = blocks.keys.associateWith { linkedSetOf<Int>() }.apply {
        ir.blocks.forEach { b -> b.terminator.successors().forEach { getValue(it).add(b.id) } }
    }
    private val protected = observable + ir.parameters + ir.externalRoots +
        ir.declarations.values.filter { it.forceRuntime }.map { it.id }
    private val instructions = buildMap {
        for (b in ir.blocks) b.instructions.forEachIndexed { index, i -> put(ListFusionSite(b.id, index), i) }
    }
    private val declarationBlocks = instructions.entries.filter { it.value is Instruction.Declare }
        .groupBy({ (it.value as Instruction.Declare).symbol.id }, { it.key.block })
    private val mentions = hashMapOf<SymbolId, MutableSet<ListFusionSite>>()
    private val resultUses = hashMapOf<Int, MutableSet<ListFusionSite>>()

    init {
        for ((site, instruction) in instructions) {
            mentionedSymbols(instruction).forEach { mentions.getOrPut(it, ::linkedSetOf).add(site) }
            instruction.references().forEach { resultUses.getOrPut(it, ::linkedSetOf).add(site) }
        }
        for (b in ir.blocks) {
            val site = ListFusionSite(b.id, b.instructions.size)
            mentionedSymbols(b.terminator).forEach { mentions.getOrPut(it, ::linkedSetOf).add(site) }
            b.terminator.fusionReferences().forEach { resultUses.getOrPut(it, ::linkedSetOf).add(site) }
        }
    }

    private fun loop(header: BasicBlock): DrainingLoop? {
        val branch = header.terminator as? Terminator.PresenceBranch ?: return null
        if (branch.source.path.singleOrNull() != PathSegment.Index(0) ||
            header.instructions.any { it !is SourceMark }) return null
        val snap = Place(branch.source.root)
        val body = linkedSetOf<Int>()
        val pops = linkedSetOf<ListFusionSite>()
        val pending = ArrayDeque(listOf(branch.whenPresent))
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (id == header.id || id == branch.whenAbsent || id == ir.entry) return null
            if (!body.add(id)) continue
            val b = blocks.getValue(id)
            val next = b.terminator.successors()
            if (b.terminator is Terminator.ScoreBranch || next.isEmpty()) return null
            if (header.id in next) {
                if (b.terminator != Terminator.Jump(header.id)) return null
                val tail = b.instructions.indexOfLast { it !is SourceMark }
                val pop = b.instructions.getOrNull(tail) as? Instruction.ListMember ?: return null
                if (pop.operation != ListOperation.REMOVE_AT || pop.receiver != Location(snap) ||
                    pop.knownIndex != 0 || pop.argument != null || pop.argumentPlace != null ||
                    pop.result != null || pop.resultPlace != null || pop.index == null ||
                    snap.root in mentionedSymbols(pop.index) ||
                    pop.declaration?.id?.let { it != snap.root } == true) return null
                pops.add(ListFusionSite(id, tail))
            } else pending.addAll(next)
        }
        if (pops.isEmpty() || header.id == ir.entry || body.any { id ->
            predecessors.getValue(id).any { it !in body && (id != branch.whenPresent || it != header.id) }
        }) return null
        // Ignoring the drain backedges, each iteration must reach a pop without cycling.
        val inbound = body.associateWith { id -> predecessors.getValue(id).count { it in body } }.toMutableMap()
        inbound.filterValues { it == 0 }.keys.forEach(pending::addLast)
        var visited = 0
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            visited++
            for (successor in blocks.getValue(id).terminator.successors().distinct()) {
                if (successor !in body) continue
                if (inbound.computeIfPresent(successor) { _, count -> count - 1 } == 0) pending.add(successor)
            }
        }
        if (visited != body.size) return null
        val preheader = (predecessors.getValue(header.id) - body).singleOrNull() ?: return null
        if (blocks.getValue(preheader).terminator != Terminator.Jump(header.id)) return null
        return DrainingLoop(header.id, branch, preheader, body, pops)
    }

    fun match(header: BasicBlock): ListFusionMatch? {
        val p = loop(header) ?: return null
        val corridor = arrayListOf<Int>()
        var previous = p.head
        var next = p.branch.whenAbsent
        while (predecessors.getValue(next) == setOf(previous) && next !in p.body &&
            next != ir.entry && next !in corridor && next != p.head) {
            val jump = blocks.getValue(next).terminator as? Terminator.Jump ?: break
            corridor.add(next)
            previous = next
            next = jump.block
        }
        val c = loop(blocks.getValue(next)) ?: return null
        if (c.preheader != previous || corridor.isEmpty() || c.head == p.head ||
            c.body.any { it in p.body || it == p.head || it in corridor } ||
            c.branch.whenAbsent in corridor || c.branch.whenAbsent == p.head || c.branch.whenAbsent in p.body) return null

        val appendGroups = sites(p.body).mapNotNull { (site, instruction) ->
            val append = instruction as? Instruction.ListMember ?: return@mapNotNull null
            if (append.operation != ListOperation.APPEND || append.receiver != Location(Place(append.receiver.place.root)) ||
                append.result != null || append.resultPlace != null || append.index != null ||
                append.argument?.type != c.branch.type || append.argumentPlace?.root == append.receiver.place.root ||
                append.receiver.place.root in mentionedSymbols(append.argument) ||
                append.declaration?.id?.let { it != append.receiver.place.root } == true) null
            else append.receiver.place.root to site
        }.groupBy({ it.first }, { it.second })
        for ((output, appends) in appendGroups) {
            if (output in protected || output == p.branch.source.root || output == c.branch.source.root) continue
            val match = matchOutput(p, c, corridor, output, appends.toSet())
            if (match != null) return match
        }
        return null
    }

    private fun matchOutput(
        p: DrainingLoop, c: DrainingLoop, corridor: List<Int>, output: SymbolId, appends: Set<ListFusionSite>,
    ): ListFusionMatch? {
        val snapshot = c.branch.source.root
        val listType = ir.declarations[output]?.declaredType ?: return null
        val descriptor = ir.boundTypes[listType]
        if (snapshot in protected || (descriptor !is MCFPPListType && descriptor !is MCFPPImmutableListType) ||
            (descriptor as MCFPPTypeWithGeneric).generic.singleOrNull()?.typeId != c.branch.type ||
            !hasStableElementTag(ir.boundTypes[c.branch.type])) return null
        val prelude = linkedSetOf(p.preheader)
        while (true) {
            val first = prelude.last()
            if (first == ir.entry) break
            val previous = predecessors.getValue(first).singleOrNull() ?: break
            if (blocks.getValue(previous).terminator != Terminator.Jump(first) || !prelude.add(previous)) break
        }
        val preludeUses = mentions[output].orEmpty().filter { it.block in prelude }
        val initialization = preludeUses.singleOrNull()
            ?: preludeUses.singleOrNull { instructions[it] is Instruction.Write } ?: return null
        val removed = linkedSetOf(initialization)
        val eliminated = linkedSetOf(output)
        if (!emptyInitializer(initialization, listType, removed, eliminated) ||
            !removed.containsAll(preludeUses)) return null
        if (eliminated.any { root -> declarationBlocks[root].orEmpty().any { it !in prelude } }) return null

        val corridorSites = sites(corridor).toMap()
        val order = corridorSites.keys.withIndex().associate { (index, site) -> site to index }
        var from = output
        var fromWrite = initialization
        while (from != snapshot) {
            val remaining = mentions[from].orEmpty() - appends - removed
            val readSite = remaining.singleOrNull()?.takeIf { it in corridorSites } ?: return null
            val read = instructions[readSite] as? Instruction.Read ?: return null
            if (read.place != Place(from) || read.location != Location(read.place) ||
                read.requiresPresence || read.type != listType) return null
            val writeSite = resultUses[read.result]?.singleOrNull()?.takeIf { it in corridorSites } ?: return null
            val write = instructions[writeSite] as? Instruction.Write ?: return null
            val nextRoot = write.place.root
            if (!plainRootWrite(write, nextRoot) || write.value != ValueRef.Result(listType, read.result) ||
                nextRoot in protected || !eliminated.add(nextRoot) ||
                ir.declarations[nextRoot]?.declaredType != listType ||
                declarationBlocks[nextRoot].orEmpty().any { it !in corridor && it !in prelude } ||
                order.getValue(writeSite) <= order.getValue(readSite) ||
                (order[fromWrite]?.let { it >= order.getValue(readSite) } == true)) return null
            removed.add(readSite)
            removed.add(writeSite)
            from = nextRoot
            fromWrite = writeSite
        }

        val elementReads = linkedSetOf<ListFusionSite>()
        val consumerHead = ListFusionSite(c.head, blocks.getValue(c.head).instructions.size)
        for (site in mentions[snapshot].orEmpty() - fromWrite - consumerHead - c.pops) {
            if (site.block !in c.body) return null
            val instruction = instructions[site]
            if (instruction is Instruction.Read && instruction.place == c.branch.source &&
                instruction.location == Location(instruction.place) && !instruction.requiresPresence &&
                instruction.type == c.branch.type && resultUses[instruction.result].orEmpty().all { it.block == site.block }) {
                elementReads.add(site)
            } else if (instruction !is Instruction.ListMember || instruction.argumentPlace != c.branch.source ||
                snapshot in mentionedSymbols(instruction.copy(action = instruction.action.rewrite(operand = { it.copy(origin = null) })))) return null
        }

        val producer = footprint(p)
        val consumer = footprint(c)
        if (producer.opaque || consumer.opaque || producer.writes.overlap(consumer.accesses) ||
            consumer.writes.overlap(producer.accesses) || producer.runtime && consumer.runtime) return null
        // Runtime calls may observe explicit bindings, and a call that fails to return must
        // not move across effects in the other traversal.
        if (producer.runtime && consumer.writes.any { it.root in protected } ||
            consumer.runtime && producer.writes.any { it.root in protected } ||
            producer.calls && consumer.observable(protected) || consumer.calls && producer.observable(protected)) return null

        val hoist = corridorSites.filterKeys { it !in removed }.values.filterNot {
            it is Instruction.Declare && it.symbol.id in eliminated
        }
        val setupLocals = hoist.filterIsInstance<Instruction.Declare>().mapTo(hashSetOf()) { it.symbol.id }
        val setup = ListFusionFootprint()
        for (instruction in hoist) {
            if (!isSetup(instruction, setupLocals)) return null
            setup.add(instruction)
        }
        if (setup.writes.overlap(producer.accesses) || producer.writes.overlap(setup.accesses)) return null
        return ListFusionMatch(p, c, corridor, appends, elementReads, hoist, removed, eliminated)
    }

    private fun emptyInitializer(
        site: ListFusionSite, type: TypeId, removed: MutableSet<ListFusionSite>, eliminated: MutableSet<SymbolId>,
    ): Boolean = when (val init = instructions[site]) {
        is Instruction.Construct -> emptyConstruct(init, type) && resultUses[init.result].isNullOrEmpty()
        is Instruction.Write -> plainRootWrite(init, init.place.root) && when (val value = init.value) {
            is ValueRef.Constant -> value.type == type && when (val payload = (value.value as? CompilerValue.Typed)?.payload ?: value.value) {
                is CompilerValue.Sequence -> payload.elements.isEmpty()
                is CompilerValue.Nbt -> payload.snbt == "[]"
                else -> false
            }
            is ValueRef.Result -> {
                val block = blocks.getValue(site.block)
                val offset = block.instructions.indexOfFirst { it.resultId() == value.instruction }
                val origin = ListFusionSite(site.block, offset)
                val construct = instructions[origin] as? Instruction.Construct
                val root = construct?.place?.root
                offset in 0 until site.index && construct != null && emptyConstruct(construct, type) &&
                    value.type == type && root != null && root !in protected &&
                    resultUses[value.instruction] == setOf(site) &&
                    (root == init.place.root || mentions[root] == setOf(origin) && eliminated.add(root)) &&
                    removed.add(origin)
            }
            else -> false
        }
        else -> false
    }

    private fun emptyConstruct(i: Instruction.Construct, type: TypeId) =
        i.place.path.isEmpty() && i.sequence && i.parts.isEmpty() && i.type == type

    private fun plainRootWrite(i: Instruction.Write, root: SymbolId) =
        i.location == Location(Place(root)) &&
            i.mode != WriteMode.OPTIONAL_FIELD && (i.declaration == null || i.declaration.id == root)

    private fun isSetup(i: Instruction, locals: Set<SymbolId>): Boolean = when (i) {
        is SourceMark -> true
        is Instruction.Declare -> i.symbol.id !in protected
        is Instruction.Write -> i.place.root in locals && plainRootWrite(i, i.place.root)
        is Instruction.Construct -> i.place.path.isEmpty() && i.place.root in locals
        is Instruction.Read -> i.location == Location(i.place) && !i.requiresPresence
        is Instruction.Binary -> i.operation !in setOf("/", "%")
        is Instruction.Promote -> true
        else -> false
    }

    private fun footprint(loop: DrainingLoop) = ListFusionFootprint().apply {
        sites(loop.body).forEach { (_, instruction) -> add(instruction) }
        for (id in loop.body + loop.head) accesses.addAll(mentionedPlaces(blocks.getValue(id).terminator))
    }

    private fun sites(ids: Iterable<Int>) = ids.asSequence().flatMap { id ->
        blocks.getValue(id).instructions.asSequence().mapIndexed { index, i -> ListFusionSite(id, index) to i }
    }

    // These element types preserve their value on an NBT round trip and use a fixed tag kind.
    private fun hasStableElementTag(type: MCFPPType?) = when (type) {
        MCFPPBaseType.Int, MCFPPBaseType.Bool, MCFPPBaseType.String, MCFPPBaseType.Float,
        MCFPPNBTType.Byte, MCFPPNBTType.Short, MCFPPNBTType.Long, MCFPPNBTType.Double,
        MCFPPNBTType.ByteArray, MCFPPNBTType.IntArray, MCFPPNBTType.LongArray -> true
        is MCFPPListType, is MCFPPImmutableListType, is MCFPPDataTemplateType, is MCFPPDictType, is MCFPPMapType -> true
        else -> false
    }
}
