package top.mcfpp.model.function

import top.mcfpp.Project.withCompilationContext
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.api.resources.PackResources
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.PreparationFactFailure
import top.mcfpp.analysis.textValue
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.TypeCompositions
import top.mcfpp.util.LogProcessor

private val resourceKindPattern = Regex("[a-z0-9_]+(?:/[a-z0-9_]+)*")
internal const val RESOURCE_PARAMETER_ANNOTATION = "Resource"

internal fun FunctionParam.bindResourceKind(syntax: mcfppParser.ParameterContext): FunctionParam {
    var seen = false
    for (annotation in syntax.annotation()) {
        withCompilationContext(annotation) {
            val name = annotation.id.text
            when {
                name != RESOURCE_PARAMETER_ANNOTATION -> LogProcessor.error("Unknown parameter annotation '@$name'")
                seen -> LogProcessor.error("Duplicate @Resource annotation on parameter '$identifier'")
                TypeCompositions.normalizeResolved(type) != MCFPPBaseType.String ->
                    LogProcessor.error("@Resource requires a string parameter")
                else -> {
                    val argument = annotation.annotationArgs()?.expressionList()?.expression()?.singleOrNull()
                    val kind = try {
                        argument?.let { DeclarationBinding(function, emptyMap(), declarationConstantsOnly = true)
                            .readonly(it, MCFPPBaseType.String).constant?.textValue() }
                    } catch (_: DeclarationBinding.Failure) {
                        null
                    } catch (_: PreparationFactFailure) {
                        null
                    }
                    if (kind != null && resourceKindPattern.matches(kind)) resourceKind = PackResources.resourceKind(kind)
                    else LogProcessor.error("@Resource requires one constant string naming a resource kind")
                }
            }
            if (name == RESOURCE_PARAMETER_ANNOTATION) seen = true
        }
    }
    return this
}
