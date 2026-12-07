package top.mcfpp.model.function

import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.core.lang.MCFPPTypeVar
import top.mcfpp.core.lang.Var
import top.mcfpp.model.Generic
import top.mcfpp.type.*

internal fun readonlyArgumentType(candidates: List<Function>, index: Int): MCFPPType? = candidates.mapNotNull { candidate ->
    val parameters = (candidate as? Generic<*>)?.readOnlyParams ?: (candidate as? NativeFunction)?.readOnlyParams.orEmpty()
    parameters.getOrNull(index)?.type
}.distinctBy { it.typeId }.singleOrNull()

/** Infer omitted type parameters from positional value arguments before specialization. */
internal fun inferReadonlyTypes(function: Function, missing: List<FunctionParam>,
                                normal: List<MCFPPType>, expectedResult: MCFPPType? = null,
                                inferFromArguments: Boolean = true,
                                supplied: Map<String, ClosedReadonlyBinding> = emptyMap()): Map<String, MCFPPType>? {
    val names = missing.filter { it.type == MCFPPConcreteType.Type }.mapTo(hashSetOf()) { it.identifier }
    if (names.isEmpty()) return emptyMap()
    val parameters = names.associateWith { function.scope.getType(it) ?: MCFPPGenericParamType(it, arrayListOf()) }
    val structuralBindings by lazy {
        supplied + parameters.mapValues { (_, symbol) ->
            val type = MCFPPConcreteType.Type
            ClosedReadonlyBinding(type, CompilerValue.Typed(type.typeId, CompilerValue.TypeValue(symbol.typeId)),
                mapOf(symbol.typeId to symbol))
        }
    }

    val syntax = object : TypeSyntaxContext() {
        override fun named(namespace: String?, identifier: String, site: mcfppParser.TypeBodyContext): MCFPPType? =
            if (namespace == null) parameters[identifier] else null

        override fun invalid(site: ParserRuleContext, message: String): MCFPPType? = null
    }
    val inferred = linkedMapOf<String, MCFPPType>()
    fun match(pattern: MCFPPType, actual: MCFPPType): Boolean {
        if (pattern is MCFPPGenericParamType && pattern.identifier in names) {
            val previous = inferred[pattern.identifier]
            when {
                previous == null || TypeRelations.isSubtype(previous, actual) -> inferred[pattern.identifier] = actual
                !TypeRelations.isSubtype(actual, previous) -> return false
            }
            return true
        }
        return matchTypeStructure(pattern, actual, ::match)
    }
    fun pattern(declared: MCFPPType): MCFPPType? {
        if (declared !is UnresolvedType) return declared
        return try {
            SpecializationPolicy.structuredType(function, declared, structuralBindings)
                ?: TypeSyntaxResolver.parseSyntax(declared.originalTypeString)?.let { TypeSyntaxResolver.resolve(it, syntax) }
        } catch (_: DeclarationBinding.Failure) { null }
        catch (_: TypeSyntaxFailure) { null }
    }
    if (inferFromArguments) for ((parameter, actual) in function.normalParams.zip(normal)) {
        val formal = pattern(parameter.type) ?: continue
        // Only the value argument itself widens. Nested generic arguments already describe a type.
        if (!match(formal, (actual as? MCFPPLiteralType)?.primitive ?: actual)) return null
    }
    val result = pattern(function.returnType)
    return if (result == null || expectedResult == null) inferred
    else inferResultTypeArguments(result, expectedResult, names, inferred)
}

/** Complete only the type parameters for which no earlier evidence exists. */
internal fun inferResultTypeArguments(result: MCFPPType, expectedResult: MCFPPType,
                                      parameters: Set<String>, bound: Map<String, MCFPPType> = emptyMap()): Map<String, MCFPPType>? {
    val remaining = parameters - bound.keys
    if (remaining.isEmpty()) return bound
    val inferred = LinkedHashMap(bound)
    fun matchResult(formal: MCFPPType, expected: MCFPPType): Boolean {
        if (expected == MCFPPBaseType.Any || expected == MCFPPBaseType.Object || expected == MCFPPPrivateType.Void ||
            expected is MCFPPGenericParamType || expected is UnresolvedType) return true
        if (formal is MCFPPGenericParamType && formal.identifier in remaining) {
            val previous = inferred.putIfAbsent(formal.identifier, expected)
            return previous == null || previous.typeId == expected.typeId
        }
        return matchTypeStructure(formal, expected, ::matchResult)
    }
    return inferred.takeIf { matchResult(result, expectedResult) }
}

private fun matchTypeStructure(
    pattern: MCFPPType, actual: MCFPPType, match: (MCFPPType, MCFPPType) -> Boolean,
): Boolean {
    if (pattern is MCFPPObjectType) {
        val alternatives = if (actual is MCFPPUnionType) actual.types.toList() else listOf(actual)
        val shapes = alternatives.map { TypeCompositions.objectShape(it) ?: return true }
        return pattern.fields.all { field ->
            val supplied = shapes.mapNotNull { it.fieldsByName[field.name]?.type }
            supplied.isEmpty() || match(field.type, TypeCompositions.union(supplied))
        }
    }
    if (pattern is MCFPPTypeWithGeneric && actual is MCFPPTypeWithGeneric &&
        pattern.javaClass == actual.javaClass && pattern.generic.size == actual.generic.size)
        return pattern.generic.zip(actual.generic).all { (formal, value) -> match(formal, value) }
    return true
}

internal fun <T> T.inferReadonlyArguments(readonly: List<Var<*>>, normal: List<Var<*>>): LinkedHashMap<String, Var<*>>
    where T : Function, T : Generic<*> {
    val args = mapReadonlyArgs(readonly)
    val missing = readOnlyParams.drop(readonly.size).filterNot { it.hasDefault }
    inferReadonlyTypes(this, missing, normal.map(ParameterMatcher::argumentType)).orEmpty().forEach { (name, type) ->
        args[name] = MCFPPTypeVar(type)
    }
    return args
}
