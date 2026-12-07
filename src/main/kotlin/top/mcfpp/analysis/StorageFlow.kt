package top.mcfpp.analysis

import top.mcfpp.core.lang.*
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.analysis.StorageBindings.declare
import top.mcfpp.analysis.StorageBindings.ensure
import top.mcfpp.analysis.StorageBindings.erasedTypes
import top.mcfpp.analysis.StorageConversions.adapter
import top.mcfpp.analysis.StoragePathEncoding.hasRuntimeRepresentation
import top.mcfpp.analysis.StoragePathEncoding.scoreTag
import top.mcfpp.analysis.StoragePathEncoding.scoreWriter
import top.mcfpp.analysis.StorageWrites.materialize
import top.mcfpp.antlr.BranchNarrowing

internal object StorageFlow {
    internal fun checkpoint(values: Iterable<Var<*>>, stores: Iterable<StoredData> = emptyList()): StorageCheckpoint =
        checkpointGraph(values.toList() + stores.toList())

    internal fun checkpointGraph(roots: Iterable<Any>, collector: StorageCheckpointCollector? = null): StorageCheckpoint =
        StorageSnapshots.capture(roots, collector)

    fun flowSnapshot(values: Iterable<Var<*>>): Map<StoredData, FlowFacts> =
        values.mapNotNull { value -> value.storageBinding?.also { binding ->
            value.symbol?.let { binding.data.declarations.putIfAbsent(binding.place, it) }
        }?.data }.distinct().associateWith { it.facts.fork() }

    fun restoreFlow(state: Map<StoredData, FlowFacts>) {
        for ((data, facts) in state) {
            data.facts.replaceWith(facts)
            data.versions.invalidate(data.root)
        }
    }

    fun joinFlow(branches: List<Map<StoredData, FlowFacts>>): Map<StoredData, FlowFacts> {
        val stores = branches.flatMap { it.keys }.toSet()
        return stores.associateWith { data ->
            branches.map { it[data] ?: FlowFacts() }.reduce(FlowFacts::join)
        }
    }

    fun exitFlow(state: Map<StoredData, FlowFacts>) = state.mapValues { (_, facts) -> facts.fork().apply { reachable = false } }

    fun widenLoop(entry: Map<StoredData, FlowFacts>): Map<StoredData, FlowFacts> = entry.mapValues { (data, facts) ->
        if (facts.read(data.root)?.state == ValueState.INITIALIZED && data.layout != StorageLayout.CompilerOnly) {
            val declaration = data.declarations[data.root]
            val type = declaration?.declaredType?.let(data.types::get)
            if (type != null && type.hasRuntimeRepresentation) ensure(adapter(type, declaration.name,
                StorageBinding(data, data.root, data.path))).data.materialize()
        }
        val widened = facts.fork()
        val protected = data.declarations.filter { (place, declaration) -> ConstantBinding.protected(declaration, place, facts) }.keys
        for ((place, fact) in facts.entries()) {
            if (data.layout != StorageLayout.CompilerOnly && protected.none { it.root == place.root && place.path.take(it.path.size) == it.path })
                widened.refine(place, fact.copy(value = ValueKnowledge.Unknown, presence = Presence.Unknown))
        }
        widened
    }

    fun finishLoop(entry: Map<StoredData, FlowFacts>, backEdges: List<Map<StoredData, FlowFacts>>,
                   breakExits: List<Map<StoredData, FlowFacts>>, maySkip: Boolean = true,
                   naturalExits: List<Map<StoredData, FlowFacts>>? = null): Map<StoredData, FlowFacts> {
        for ((data, incoming) in entry) {
            if (data.layout != StorageLayout.CompilerOnly) continue
            for ((place, fact) in incoming.entries()) {
                if (data.declarations[place]?.readonly == true) continue
                if (backEdges.any { edge -> edge[data]?.let { it.reachable && it.read(place) != fact } == true }) {
                    LogProcessor.error("Cannot represent a loop-carried change to compiler-only value '${data.declarations[place]?.name ?: place.root}'")
                }
            }
        }
        for ((data, incoming) in entry) for ((place, declaration) in data.declarations) {
            if (incoming.read(place) == null || declaration.mutable || declaration.readonly) continue
            if (incoming.read(place)?.state == ValueState.UNINITIALIZED && backEdges.any { edge ->
                edge[data]?.let { it.reachable && it.read(place)?.state != ValueState.UNINITIALIZED } == true
            }) LogProcessor.error("Constant '${declaration.name}' may be assigned more than once by this loop")
        }
        var header = entry
        do {
            val previous = header
            header = joinFlow(listOf(entry) + backEdges + listOf(previous))
        } while (header != previous)
        // An exit tested before the first iteration still describes later header visits.
        // Keep the condition's facts, but drop lengths that loop backedges can change.
        val natural = naturalExits?.map { exit -> exit.mapValues { (data, facts) ->
            header[data]?.let { joined -> facts.fork().apply { retainLengthsAgreedWith(joined) } } ?: facts
        } } ?: if (maySkip) listOf(header) else emptyList()
        val exits = breakExits + natural
        return if (exits.isEmpty()) exitFlow(header) else joinFlow(exits)
    }

    fun invalidateReads(values: Iterable<Var<*>>) {
        val stores = linkedSetOf<StoredData>()
        for (value in values) {
            value.storageReadVersion = null
            value.storageBinding?.data?.let(stores::add)
        }
        stores.forEach { data ->
            data.versions.invalidate(data.root)
            val score = data.layout as? StorageLayout.Scoreboard
            if (score != null) {
                val type = data.declarations[data.root]?.declaredType
                data.refreshWriter(scoreWriter(data.path, score.player, score.objective,
                    scoreTag(type)))
            }
        }
    }

    fun declareReturnSlot(value: Var<*>): StorageBinding {
        if (value.storageBinding == null) declare(value, Symbol(SymbolId.fresh(), value.identifier,
            value.type.typeId, mutable = true))
        return ensure(value)
    }

    fun finishReturns(value: Var<*>, exits: List<Map<StoredData, FlowFacts>>): Boolean {
        val binding = value.storageBinding ?: return false
        if (exits.isEmpty()) return false
        val merged = joinFlow(exits)
        val fact = merged[binding.data]?.read(binding.place) ?: return false
        if (fact.state != ValueState.INITIALIZED) return false
        restoreFlow(merged)
        return true
    }

    fun barrier(values: Collection<Var<*>>) {
        values.mapNotNull { it.storageBinding?.data }.distinct().forEach(StoredData::barrier)
    }

    internal fun barrierAfterScoreSet(values: Collection<Var<*>>, objective: String) {
        fun observes(data: StoredData, visited: MutableSet<StoredData>): Boolean = visited.add(data) &&
            (data.usesScoreObjective(objective) || data.retainedSources().any { observes(it, visited) })
        values.mapNotNull { it.storageBinding?.data }.distinct()
            .filter { observes(it, hashSetOf()) }.forEach(StoredData::barrier)
    }

    fun applyEffect(values: Collection<Var<*>>, effect: Effect) {
        when (effect) {
            Effect.Pure, Effect.ReadsRuntime -> return
            Effect.Unknown -> {
                if (BranchNarrowing.hasFacts) values.forEach { if (it.isStatic) BranchNarrowing.invalidate(it) }
                barrier(values)
            }
            is Effect.Writes -> for (data in values.mapNotNull { it.storageBinding?.data }.distinct()) {
                for (written in effect.places.filter { it.root == data.root.root }) {
                    val readonly = data.declarations.filter { (place, declaration) -> ConstantBinding.protected(declaration, place, data.facts) }.keys
                    val affected = if (data.layout == StorageLayout.CompilerOnly) data.facts.entries().map { it.key }.filter {
                        it.overlaps(written) && data.layoutAt(it) != StorageLayout.CompilerOnly
                    } else listOf(written)
                    for (place in affected) {
                        if (readonly.any { it.root == place.root && place.path.take(it.path.size) == it.path }) continue
                        BranchNarrowing.invalidate(place)
                        data.versions.invalidate(place)
                        for ((child, fact) in data.facts.entries()) {
                            if (!child.overlaps(place) || readonly.any { it.root == child.root && child.path.take(it.path.size) == it.path }) continue
                            data.facts.refine(child, fact.copy(type = TypeKnowledge.Unknown, value = ValueKnowledge.Unknown, readableLayout = null,
                                state = if (fact.state == ValueState.UNINITIALIZED) ValueState.MAYBE_INITIALIZED else fact.state))
                        }
                        data.facts.invalidate(place, readonly)
                    }
                }
            }
        }
    }

    internal fun applyDefiniteGlobalInitializations(values: Collection<Var<*>>, places: Set<Place>) {
        if (places.isEmpty()) return
        for (value in values) {
            if (!value.isStatic || value.isConst || !hasRuntimeRepresentation(value)) continue
            val binding = value.storageBinding ?: continue
            if (binding.place !in places || binding.data.layoutAt(binding.place) == StorageLayout.CompilerOnly) continue
            val declaration = binding.data.declarations[binding.place] ?: continue
            if (!declaration.mutable || declaration.readonly || binding.data.declarations.any { (place, symbol) ->
                    place.root == binding.place.root && binding.place.path.take(place.path.size) == place.path &&
                        ConstantBinding.protected(symbol, place, binding.data.facts)
                }) continue
            val fact = binding.data.facts.read(binding.place)?.takeIf { it.state != ValueState.ERROR } ?: continue
            val type = if (fact.type == TypeKnowledge.Unknown && declaration.declaredType !in erasedTypes.map { it.typeId })
                TypeKnowledge.Exact(declaration.declaredType) else fact.type
            binding.data.facts.refine(binding.place,
                fact.copy(type = type, value = ValueKnowledge.Unknown, state = ValueState.INITIALIZED))
        }
    }

    fun flush(values: Collection<Var<*>>) {
        values.filter { value -> value.storageBinding?.let { binding ->
            binding.data.facts.read(binding.place)?.state == ValueState.INITIALIZED &&
                binding.data.layoutAt(binding.place) != StorageLayout.CompilerOnly &&
                !(binding.data.layout == StorageLayout.Constant && (value.isConst || value.symbol?.mutable == false)) &&
                hasRuntimeRepresentation(value)
        } == true }
            .map { ensure(it).data }.distinct().forEach(StoredData::materialize)
    }

    fun visibleValues(scope: top.mcfpp.model.scope.IScope): List<Var<*>> {
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<top.mcfpp.model.scope.IScope, Boolean>())
        val values = mutableListOf<Var<*>>()
        fun collect(current: top.mcfpp.model.scope.IScope) {
            if (!visited.add(current)) return
            if (current is top.mcfpp.model.scope.IScopeWithVar) values.addAll(current.allVars)
            current.parent.filterNotNull().forEach(::collect)
        }
        collect(scope)
        return values
    }

    internal fun callGlobals(): List<Var<*>> {
        val namespaces = top.mcfpp.model.scope.GlobalScope.localNamespaces.values +
            top.mcfpp.model.scope.GlobalScope.libNamespaces.values + top.mcfpp.model.scope.GlobalScope.stdNamespaces.values
        return namespaces.flatMap { namespace -> namespace.scope.allVars.filter { it.isStatic } +
            namespace.scope.objects.filterIsInstance<top.mcfpp.model.compound.DataTemplate>()
                .flatMap { it.scope.allVars.filter { field -> field.isStatic && field.storageBinding != null } } }
    }

    internal fun invalidateMutableGlobals(values: List<Var<*>>) {
        for (data in values.mapNotNull { it.storageBinding?.data }.distinct()) {
            val protected = data.declarations.filter { (place, declaration) -> ConstantBinding.protected(declaration, place, data.facts) }.keys
            data.facts.invalidate(data.root, protected)
            data.versions.invalidate(data.root)
        }
    }
}
