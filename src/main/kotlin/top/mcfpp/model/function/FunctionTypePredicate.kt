package top.mcfpp.model.function

import top.mcfpp.Project.withCompilationContext
import top.mcfpp.analysis.TypeUsage
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.TypeCompositions
import top.mcfpp.type.TypeRelations
import top.mcfpp.type.UnresolvedType
import top.mcfpp.util.LogProcessor

internal data class FunctionTypePredicate(val parameter: Int, val target: MCFPPType) {
    fun diagnostic(parameterType: MCFPPType, deferShape: Boolean = false): String? {
        TypeUsage.ordinaryDiagnostic(target)?.let { return it }
        if (target is UnresolvedType || parameterType is UnresolvedType) return null
        if (!target.isValueType) return "Type predicate target '$target' must be a value type"
        if (deferShape && (TypeCompositions.hasUncompletedNominal(target) ||
                TypeCompositions.hasUncompletedNominal(parameterType))) return null
        if (parameterType == MCFPPBaseType.Any || TypeRelations.isSubtype(target, parameterType)) return null
        return "Type predicate target '$target' must be a subtype of parameter type '$parameterType'"
    }
}

internal fun Function.bindReturnType(result: mcfppParser.FunctionReturnTypeContext?, predicate: mcfppParser.TypePredicateContext?) {
    if (predicate == null) {
        returnType = result?.type()?.let(::parseDeclaredReturnType) ?: MCFPPPrivateType.Void
        return
    }
    returnType = MCFPPBaseType.Bool
    withCompilationContext(predicate) {
        val name = predicate.Identifier().canonicalName
        val index = normalParams.indexOfFirst { it.identifier == name && !it.isReadOnly }
        if (index < 0) {
            LogProcessor.error("Type predicate subject '$name' must name an ordinary parameter")
            return@withCompilationContext
        }
        typePredicate = FunctionTypePredicate(index, parseDeclaredType(predicate.type()))
        validateTypePredicate(deferShape = true)
    }
}

internal fun Function.validateTypePredicate(deferShape: Boolean = false) {
    val predicate = typePredicate ?: return
    val checked = if (deferShape) predicate else predicate.copy(target = TypeCompositions.normalizeResolved(predicate.target))
    val diagnostic = checked.diagnostic(normalParams[checked.parameter].type, deferShape)
    typePredicate = checked.takeIf { diagnostic == null }
    diagnostic?.let(LogProcessor::error)
}
