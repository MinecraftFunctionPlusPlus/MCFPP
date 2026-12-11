package top.mcfpp.model.compound

import top.mcfpp.Project.withCompilationContext
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.PreparationFactFailure
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.core.lang.Var
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.ParameterMatcher
import top.mcfpp.util.LogProcessor

internal fun completeSourceReadonlyArguments(
    template: GenericDataTemplate,
    supplied: List<Var<*>>,
): List<Var<*>>? {
    if (supplied.size >= template.readOnlyParams.size) return supplied
    val syntax = template.sourceReadonlyParameters()
    val result = supplied.toMutableList()
    val file = template.declarationFile
    val frame = file?.topFunction ?: Function.currFunction
    for (index in supplied.size until template.readOnlyParams.size) {
        val parameter = template.readOnlyParams[index]
        val default = syntax.getOrNull(index)?.expression() ?: return supplied
        val expected = parameter.type ?: return supplied
        val preceding = template.readOnlyParams.zip(result)
        val values = preceding.associate { (formal, value) ->
            formal.identifier to DeclarationBinding.Bound(value.type, StorageAccess.snapshot(value),
                descriptors = StorageAccess.boundTypes(value))
        }
        val types = preceding.mapNotNull { (formal, value) ->
            StorageAccess.resolveTypeValue(value)?.let { formal.identifier to it }
        }.toMap()
        val binder = DeclarationBinding(frame, emptyMap(), values, types, declarationConstantsOnly = true)
        val value = withCompilationContext(default) {
            try {
                val bound = binder.readonly(default, expected)
                if (!ParameterMatcher.accepts(bound.type, expected, bound.literalConstant))
                    throw DeclarationBinding.Failure("Expected '${expected.typeName}', found '${bound.type.typeName}'")
                binder.closedValue(binder.constrain(bound, expected))
            } catch (failure: DeclarationBinding.Failure) {
                LogProcessor.error("Default for '${parameter.identifier}': ${failure.message}")
                null
            } catch (failure: PreparationFactFailure) {
                LogProcessor.error("Default for '${parameter.identifier}': ${failure.message}")
                null
            }
        } ?: return null
        result.add(value)
    }
    return result
}
