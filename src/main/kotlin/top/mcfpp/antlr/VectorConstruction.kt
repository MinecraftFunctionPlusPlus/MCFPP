package top.mcfpp.antlr

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.vectorArguments
import top.mcfpp.backend.NumericConversions
import top.mcfpp.command.FloatProviders
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPVectorType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPTypeDataTemplateType
import top.mcfpp.antlr.mcfppParser.ExpressionContext
import top.mcfpp.util.LogProcessor

internal fun evaluateVectorConstructor(call: mcfppParser.FunctionCallContext, live: Collection<Var<*>>): Var<*> {
    fun error(message: String): Var<*> {
        LogProcessor.error(message)
        return UnknownVar("vector")
    }
    if (!FloatProviders.enabled) return error("Vector constructors require Minecraft 26.3 or later")
    val vector = MCFPPVectorType.fromSpelling(call.namespaceID().text) ?: return error("Vector dimension must be a positive int")
    val arguments = vectorArguments(call) ?: return error("Vector constructors require positional arguments")
    return evaluateVectorElements(vector, arguments, live)
}

internal fun vectorRepresentation(type: MCFPPType?): MCFPPVectorType? = when (type) {
    is MCFPPVectorType -> type
    is MCFPPTypeDataTemplateType -> type.typeAs as? MCFPPVectorType
    else -> null
}

internal fun evaluateVectorElements(vector: MCFPPVectorType, arguments: List<ExpressionContext>,
                                    live: Collection<Var<*>>): Var<*> {
    fun error(message: String): Var<*> {
        LogProcessor.error(message)
        return UnknownVar("vector")
    }
    if (!FloatProviders.enabled) return error("Vector literals require Minecraft 26.3 or later")
    if (arguments.size != vector.dimension) return error("${vector.typeName} requires ${vector.dimension} components")
    val visitor = MCFPPExprVisitor()
    visitor.processVarCache.addAll(live)
    val elements = arrayListOf<Var<*>>()
    for (argument in arguments) {
        val value = StorageAccess.primitiveView(visitor.visitExpression(argument))
        if (value.isError) return value
        val component = when {
            value.type == vector.componentType -> value
            vector.floating && value.type == MCFPPBaseType.Int -> NumericConversions.convert(value, MCFPPBaseType.Float)
            else -> return error("Vector component must be '${vector.componentType.typeName}'")
        }
        val captured = StorageAccess.capture(component)
        elements.add(captured)
        visitor.processVarCache.add(captured)
    }
    return StorageAccess.listLiteral(vector, elements)
}
