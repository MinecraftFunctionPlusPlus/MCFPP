package top.mcfpp.optimization

import top.mcfpp.analysis.ProviderNode
import top.mcfpp.analysis.SymbolId
import top.mcfpp.type.MCFPPVectorType
import top.mcfpp.type.TypeId
import java.util.IdentityHashMap

internal sealed interface ProviderDecision {
    data class Leaf(val components: List<ProviderNode>, val type: TypeId) : ProviderDecision
    data class Branch(val test: ProviderNode, val yes: ProviderDecision, val no: ProviderDecision) : ProviderDecision
}

internal data class PendingProviderCall(
    val declaration: SymbolId,
    val template: NumberProviderBodies.Template,
    val arguments: List<List<ProviderNode>>,
    val placeholders: List<ProviderNode.Input>,
)

/** Factors shared callee invocations across mutually exclusive provider branches before inline expansion. */
internal object NumberProviderCallFactoring {
    fun encode(decision: ProviderDecision, component: Int = 0): ProviderNode = when (decision) {
        is ProviderDecision.Leaf -> decision.components[component]
        is ProviderDecision.Branch -> {
            val cases = arrayListOf<Pair<ProviderNode, ProviderNode>>()
            var current: ProviderDecision = decision
            while (current is ProviderDecision.Branch) {
                cases += current.test to encode(current.yes, component)
                current = current.no
            }
            val fallback = encode(current, component)
            if (cases.size == 1) ProviderNode.Conditional(cases[0].first, cases[0].second, fallback)
            else ProviderNode.Dispatcher(cases, fallback)
        }
    }

    fun expandCalls(node: ProviderNode, pendingCalls: Map<Int, Pair<PendingProviderCall, Int>>): ProviderNode {
        if (pendingCalls.isEmpty()) return node
        return NumberProviderBodies.bind(node) { index ->
            if (index >= 0) ProviderNode.Input(index)
            else {
                val (call, component) = pendingCalls.getValue(index)
                val boundArgs = call.arguments.flatten().map { expandCalls(it, pendingCalls) }
                expandCalls(call.template.bind(boundArgs)[component], pendingCalls)
            }
        }
    }

    fun factorAndExpand(
        decision: ProviderDecision,
        pendingCalls: Map<Int, Pair<PendingProviderCall, Int>>,
        vectorOf: (TypeId) -> MCFPPVectorType?,
        fits: (ProviderNode) -> Boolean,
        emitMaterialized: (ProviderNode, TypeId) -> ProviderNode.Input,
        reject: () -> Nothing,
    ): ProviderDecision {
        if (pendingCalls.isEmpty()) return decision
        if (decision is ProviderDecision.Leaf) {
            return decision.copy(components = decision.components.map { expandCalls(it, pendingCalls) })
        }
        val cases = arrayListOf<Pair<ProviderNode, ProviderDecision>>()
        var tail: ProviderDecision = decision
        while (tail is ProviderDecision.Branch) {
            cases += tail.test to tail.yes
            tail = tail.no
        }
        var currentArms = cases.map { it.second } + tail
        while (true) {
            val common = currentArms.map { commonCallDeclarations(it, pendingCalls) }.reduce(Set<SymbolId>::intersect)
            val decl = common.firstOrNull() ?: break
            val chosen = IdentityHashMap<ProviderDecision.Leaf, PendingProviderCall>()
            var sample: PendingProviderCall? = null
            fun bindLeaves(d: ProviderDecision) {
                when (d) {
                    is ProviderDecision.Leaf -> firstCallForDeclaration(d.components, decl, pendingCalls)?.let {
                        chosen[d] = it
                        if (sample == null) sample = it
                    }
                    is ProviderDecision.Branch -> { bindLeaves(d.yes); bindLeaves(d.no) }
                }
            }
            currentArms.forEach(::bindLeaves)
            val callSample = sample ?: break
            val scalarInputTypes = callSample.template.inputs.flatMap { inputType ->
                val shape = vectorOf(inputType)
                List(shape?.dimension ?: 1) { shape?.componentType?.typeId ?: inputType }
            }
            val argInputs = scalarInputTypes.indices.map { slot ->
                fun mapArg(d: ProviderDecision): ProviderDecision = when (d) {
                    is ProviderDecision.Leaf -> {
                        val node = chosen.getValue(d).arguments.flatten()[slot]
                        ProviderDecision.Leaf(listOf(node), scalarInputTypes[slot])
                    }
                    is ProviderDecision.Branch -> ProviderDecision.Branch(d.test, mapArg(d.yes), mapArg(d.no))
                }
                val mappedArms = currentArms.map(::mapArg)
                val leafNodes = arrayListOf<ProviderNode>()
                fun collectLeafNodes(d: ProviderDecision) {
                    when (d) {
                        is ProviderDecision.Leaf -> leafNodes += d.components.single()
                        is ProviderDecision.Branch -> { collectLeafNodes(d.yes); collectLeafNodes(d.no) }
                    }
                }
                mappedArms.forEach(::collectLeafNodes)
                val argNode = if (leafNodes.distinct().size == 1) expandCalls(leafNodes.first(), pendingCalls)
                else {
                    val argTree = factorAndExpand(
                        rebuildBranchChain(cases.map { it.first }, mappedArms),
                        pendingCalls, vectorOf, fits, emitMaterialized, reject,
                    )
                    encode(argTree)
                }
                if (!fits(argNode)) reject()
                if (argNode is ProviderNode.Input || argNode is ProviderNode.Literal) argNode
                else emitMaterialized(argNode, scalarInputTypes[slot])
            }
            val resElementType = vectorOf(callSample.template.result)?.componentType?.typeId ?: callSample.template.result
            val resultSlots = callSample.template.bind(argInputs).map { boundExpr ->
                if (!fits(boundExpr)) reject()
                emitMaterialized(boundExpr, resElementType)
            }
            fun replaceChosen(d: ProviderDecision): ProviderDecision = when (d) {
                is ProviderDecision.Leaf -> {
                    val call = chosen.getValue(d)
                    val map = call.placeholders.withIndex().associate { (c, p) -> p.index to resultSlots[c] }
                    val rewritten = d.components.map { component ->
                        NumberProviderBodies.bind(component) { idx -> map[idx] ?: ProviderNode.Input(idx) }
                    }
                    d.copy(components = rewritten)
                }
                is ProviderDecision.Branch -> ProviderDecision.Branch(d.test, replaceChosen(d.yes), replaceChosen(d.no))
            }
            currentArms = currentArms.map(::replaceChosen)
        }
        val finalizedArms = currentArms.map {
            factorAndExpand(it, pendingCalls, vectorOf, fits, emitMaterialized, reject)
        }
        return rebuildBranchChain(cases.map { it.first }, finalizedArms)
    }

    private fun rebuildBranchChain(conditions: List<ProviderNode>, arms: List<ProviderDecision>): ProviderDecision {
        var current = arms.last()
        for (index in conditions.indices.reversed()) {
            current = ProviderDecision.Branch(conditions[index], arms[index], current)
        }
        return current
    }

    private fun commonCallDeclarations(
        decision: ProviderDecision,
        pendingCalls: Map<Int, Pair<PendingProviderCall, Int>>,
    ): Set<SymbolId> = when (decision) {
        is ProviderDecision.Leaf -> buildSet {
            fun visit(node: ProviderNode) {
                if (node is ProviderNode.Input && node.index < 0) {
                    add(pendingCalls.getValue(node.index).first.declaration)
                } else node.children.forEach(::visit)
            }
            decision.components.forEach(::visit)
        }
        is ProviderDecision.Branch ->
            commonCallDeclarations(decision.yes, pendingCalls).intersect(commonCallDeclarations(decision.no, pendingCalls))
    }

    private fun firstCallForDeclaration(
        components: List<ProviderNode>,
        declaration: SymbolId,
        pendingCalls: Map<Int, Pair<PendingProviderCall, Int>>,
    ): PendingProviderCall? {
        var found: PendingProviderCall? = null
        fun visit(node: ProviderNode) {
            if (found != null) return
            if (node is ProviderNode.Input && node.index < 0) {
                val candidate = pendingCalls.getValue(node.index).first
                if (candidate.declaration == declaration) found = candidate
            } else node.children.forEach(::visit)
        }
        components.forEach(::visit)
        return found
    }
}
