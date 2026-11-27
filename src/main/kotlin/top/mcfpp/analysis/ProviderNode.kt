package top.mcfpp.analysis

/** Operands are indexed into NumberProvider.inputs so ordinary IR visitors see every read. */
internal sealed class ProviderNode(children: List<ProviderNode> = emptyList()) {
    val size: Int = 1 + children.sumOf { it.size }
    val depth: Int = 1 + (children.maxOfOrNull { it.depth } ?: 0)
    val bounded: Boolean get() = size <= 96 && depth <= 24

    data class Literal(val text: String) : ProviderNode()
    data class Input(val index: Int) : ProviderNode()
    data class Operation(val name: String, val operands: List<ProviderNode>) : ProviderNode(operands)
}

internal data class NumberProvider(
    val result: Int,
    val type: top.mcfpp.type.TypeId,
    val expression: ProviderNode,
    val inputs: List<ValueRef>,
) : Instruction
