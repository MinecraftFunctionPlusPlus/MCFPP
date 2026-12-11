package top.mcfpp.analysis

import top.mcfpp.antlr.positionalArguments
import top.mcfpp.antlr.mixedArguments

import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.command.FloatProviders
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPTypeDataTemplateType
import top.mcfpp.type.MCFPPVectorType
import top.mcfpp.type.TypeCompositions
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

internal data class VectorConstructorSpec(
    val vector: MCFPPVectorType,
    val arguments: List<Parser.ExpressionContext>,
)

internal fun vectorRepresentation(type: MCFPPType?): MCFPPVectorType? = when (type) {
    is MCFPPVectorType -> type
    is MCFPPTypeDataTemplateType -> type.typeAs as? MCFPPVectorType
    else -> null
}

internal fun vectorArguments(call: Parser.FunctionCallContext): List<Parser.ExpressionContext>? {
    val arguments = call.arguments()
    val values = arguments.normalArgs()
    if (arguments.readOnlyArgs() != null || values.mixedArguments() != null) return null
    return values.positionalArguments().orEmpty()
}

internal fun validateVectorConstructor(call: Parser.FunctionCallContext): Pair<VectorConstructorSpec?, String?> {
    if (!FloatProviders.enabled) return null to "Vector constructors require Minecraft 26.3 or later"
    val vector = MCFPPVectorType.fromSpelling(call.namespaceID().text)
        ?: return null to "Vector dimension must be a positive int"
    val arguments = vectorArguments(call) ?: return null to "Vector constructors require positional arguments"
    if (arguments.size != vector.dimension) return null to "${vector.typeName} requires ${vector.dimension} components"
    return VectorConstructorSpec(vector, arguments) to null
}

internal fun validateVectorIndex(vector: MCFPPVectorType, isInt: Boolean, constantIndex: CompilerValue?): String? {
    val offset = (constantIndex?.unwrapTyped() as? CompilerValue.Integral)?.value
    val modern = FloatProviders.enabled
    val first = if (modern) -vector.dimension.toLong() else 0L
    return if (!isInt || offset == null && !modern ||
        offset != null && offset !in first until vector.dimension.toLong()) {
        "Vector index requires an int within its declared dimension"
    } else null
}

internal fun DeclarationBinding.bindVectorCall(call: Parser.FunctionCallContext, receiver: Bound?): Bound? {
    if (receiver != null || call.namespaceID().VecType() == null) return null
    val (spec, error) = validateVectorConstructor(call)
    if (error != null) throw Failure(error)
    val (vector, arguments) = requireNotNull(spec)
    val component = vector.componentType
    val bound = arguments.map { bind(it, component) }
    val snapshots = bound.map { argument ->
        val type = TypeCompositions.runtimeBase(argument.type)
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
    val (spec, error) = validateVectorConstructor(call)
    if (error != null) invalid(error)
    val (vector, arguments) = requireNotNull(spec)
    return constructVector(call, vector, vector, arguments)
}

internal fun PrimitiveLowering.vectorLiteral(
    node: Parser.NbtValueContext,
    expected: MCFPPType,
    vector: MCFPPVectorType,
): ValueRef {
    if (!FloatProviders.enabled) invalid("Vector literals require Minecraft 26.3 or later")
    val expressions = node.nbtList().expression()
    if (expressions.size != vector.dimension) invalid("${expected.typeName} requires ${vector.dimension} components")
    return constructVector(node, expected, vector, expressions)
}

private fun PrimitiveLowering.constructVector(
    site: ParserRuleContext,
    resultType: MCFPPType,
    vector: MCFPPVectorType,
    arguments: List<Parser.ExpressionContext>,
): ValueRef {
    val component = register(vector.componentType)
    val parts = linkedMapOf<PathSegment, ValueRef>()
    for ((index, argument) in arguments.withIndex()) {
        val value = runtimeOperand(boundValue(contextualExpression(argument, component)))
        val converted = promote(value, component.typeId)
        if (!(exploratory && converted.type == PrimitiveTypes.any) && converted.type != component.typeId) {
            invalid("Vector component must be '${component.typeName}'")
        }
        parts[PathSegment.Index(index)] = converted
    }
    return construct(site, parts, sequence = true, valueType = resultType)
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
    if (type != PrimitiveTypes.bool) {
        val identifier = "\$vector_$result"
        val symbol = Symbol(
            declarationIds.getOrPut(Int.MIN_VALUE / 4 - result, SymbolId::fresh),
            identifier, type, mutable = false, forceRuntime = true, compilerTemporary = true
        )
        symbols[identifier] = symbol
        sourceTypes[result] = type
        Place(symbol.id).also { origins[result] = it; locations[result] = Location(it) }
    }
    return ValueRef.Result(type, result)
}
