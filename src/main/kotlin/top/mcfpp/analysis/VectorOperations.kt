package top.mcfpp.analysis

import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.command.FloatProviders
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPVectorType
import top.mcfpp.type.TypeId
import top.mcfpp.type.TypeRelations
import top.mcfpp.analysis.DeclarationBinding.Bound
import top.mcfpp.analysis.DeclarationBinding.Failure

internal data class VectorOperation(
    val result: Int,
    val type: TypeId,
    val vector: MCFPPVectorType,
    val operator: String,
    val operands: List<ValueRef>,
) : Instruction

internal fun vectorArguments(call: Parser.FunctionCallContext): List<Parser.ExpressionContext>? {
    val arguments = call.arguments()
    val values = arguments.normalArgs()
    if (arguments.readOnlyArgs() != null || values.callArgumentList() != null) return null
    return values.expressionList()?.expression().orEmpty()
}

internal fun DeclarationBinding.bindVectorCall(call: Parser.FunctionCallContext, receiver: Bound?): Bound? {
    if (receiver?.type is MCFPPVectorType && call.namespaceID().text == "length") {
        if (!FloatProviders.enabled) throw Failure("Vector operations require Minecraft 26.3 or later")
        if (vectorArguments(call)?.isNotEmpty() != false) throw Failure("Vector length() takes no arguments")
        return Bound(MCFPPBaseType.Float, dependencies = receiver.dependencies)
    }
    if (receiver != null || call.namespaceID().VecType() == null) return null
    if (!FloatProviders.enabled) throw Failure("Vector constructors require Minecraft 26.3 or later")
    val vector = MCFPPVectorType.fromSpelling(call.namespaceID().text) ?: throw Failure("Vector dimension must be a positive int")
    val arguments = vectorArguments(call) ?: throw Failure("Vector constructors require positional arguments")
    if (arguments.size != vector.dimension) throw Failure("${vector.typeName} requires ${vector.dimension} components")
    val component = vector.componentType
    val bound = arguments.map { bind(it, component) }
    val snapshots = bound.map { argument ->
        val type = top.mcfpp.type.TypeCompositions.runtimeBase(argument.type)
        val value = (argument.constant as? CompilerValue.Typed)?.payload ?: argument.constant
        if (type == component) value
        else if (vector.floating && type == MCFPPBaseType.Int) {
            (value as? CompilerValue.Integral)?.let { CompilerValue.FloatBits(it.value.toFloat().toRawBits()) }
        } else throw Failure("Vector component must be '${component.typeName}'")
    }
    val constant = snapshots.takeIf { it.all { value -> value != null } }?.let {
        CompilerValue.Typed(vector.typeId, CompilerValue.Sequence(it.filterNotNull().map { value ->
            CompilerValue.Typed(component.typeId, value)
        }))
    }
    return Bound(vector, constant, bound.flatMapTo(linkedSetOf()) { it.dependencies },
        descriptors = mapOf(vector.typeId to vector))
}

internal fun PrimitiveLowering.vectorConstructor(call: Parser.FunctionCallContext): ValueRef {
    if (!FloatProviders.enabled) invalid("Vector constructors require Minecraft 26.3 or later")
    val vector = MCFPPVectorType.fromSpelling(call.namespaceID().text)
        ?: invalid("Vector dimension must be a positive int")
    val arguments = vectorArguments(call) ?: invalid("Vector constructors require positional arguments")
    if (arguments.size != vector.dimension) invalid("${vector.typeName} requires ${vector.dimension} components")
    val component = register(vector.componentType)
    val parts = linkedMapOf<PathSegment, ValueRef>()
    for ((index, argument) in arguments.withIndex()) {
        val value = runtimeOperand(boundValue(contextualExpression(argument, component)))
        val converted = promote(value, component.typeId)
        if (converted.type != component.typeId) invalid("Vector component must be '${component.typeName}'")
        parts[PathSegment.Index(index)] = converted
    }
    return construct(call, parts, sequence = true, valueType = vector)
}

internal fun PrimitiveLowering.vectorOperation(operator: String, operands: List<ValueRef>): ValueRef {
    if (!FloatProviders.enabled) invalid("Vector operations require Minecraft 26.3 or later")
    val values = operands.map(::runtimeOperand)
    val vector = values.firstNotNullOf { types[it.type] as? MCFPPVectorType }
    val type = when (operator) {
        "negation" -> vector.typeId
        "length" -> register(MCFPPBaseType.Float).typeId
        else -> TypeRelations.resolveOperator(operator, values[0].type, values[1].type)
            ?: invalid("Unsupported vector operation '$operator' for ${values.joinToString { types.getValue(it.type).typeName }}")
    }
    val result = nextResult++
    instructions += VectorOperation(result, type, vector, operator, values)
    runtimeResults.add(result)
    return ValueRef.Result(type, result)
}
