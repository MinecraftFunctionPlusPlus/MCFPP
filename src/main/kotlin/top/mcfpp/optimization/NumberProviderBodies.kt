package top.mcfpp.optimization

import java.util.IdentityHashMap
import top.mcfpp.Project
import top.mcfpp.analysis.*
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.type.TypeId

/** A module caches provider expressions only for callable bodies reached by fusion. */
internal class NumberProviderBodies {
    data class Template(val inputs: List<TypeId>, val result: TypeId, val expressions: List<ProviderNode>) {
        fun bind(arguments: List<ProviderNode>): List<ProviderNode> = expressions.map { bind(it, arguments::get) }
    }

    private val enabled = Project.config.resourceOverrides.none { it.endsWith(".mcfunction") }
    private val templates = hashMapOf<SymbolId, Template?>()
    private val expanding = hashSetOf<SymbolId>()

    fun resolve(declaration: SymbolId, context: PassContext): Template? {
        if (!enabled || !context.config.enabled(PassIds.INLINE, 2)) return null
        if (declaration in templates) return templates[declaration]
        if (expanding.size >= ProviderNode.MAX_DEPTH || !expanding.add(declaration)) return null
        return try {
            build(declaration, context).also { templates[declaration] = it }
        } finally {
            expanding.remove(declaration)
        }
    }

    private fun build(declaration: SymbolId, context: PassContext): Template? {
        val body = context.module[declaration] ?: return null
        val target = context.resolveTarget(declaration) ?: return null
        if (target is NativeFunction || body.externalRoots.isNotEmpty() ||
            target.contextParams.isNotEmpty() || target.normalParams.size != body.parameters.size) return null
        val initial = FlowFacts()
        for ((index, id) in body.parameters.withIndex()) {
            val parameter = body.declarations[id] ?: return null
            if (parameter.declaredType != target.normalParams[index].type.typeId) return null
            initial.write(Place(id), ValueFacts(TypeKnowledge.Exact(parameter.declaredType), ValueKnowledge.Unknown))
        }
        val local = PassContext(context.config, initial, context.module,
            resolveTarget = context.resolveTarget, callSummary = context.callSummary)
        return NumberProviderConditionals(body, local, this).template()?.takeIf { it.result == target.returnType.typeId }
    }

    companion object {
        fun bind(expression: ProviderNode, input: (Int) -> ProviderNode): ProviderNode {
            val bound = IdentityHashMap<ProviderNode, ProviderNode>()
            fun visit(node: ProviderNode): ProviderNode = bound.getOrPut(node) {
                when (node) {
                    is ProviderNode.Input -> input(node.index)
                    is ProviderNode.Literal -> node
                    is ProviderNode.Operation -> node.copy(operands = node.operands.map(::visit))
                }
            }
            return visit(expression)
        }
    }
}
