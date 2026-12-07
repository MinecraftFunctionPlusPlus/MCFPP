package top.mcfpp.model.function

import top.mcfpp.Project.withCompilationContext
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.api.resources.PackResources
import top.mcfpp.library.syntax.ScalarTypeLiteral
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
            val literal = annotation.annotationArgs()?.value()?.singleOrNull()?.LineString()
            val kind = literal?.let { ScalarTypeLiteral.decodeString(it.symbol) }
            when {
                name != RESOURCE_PARAMETER_ANNOTATION -> LogProcessor.error("Unknown parameter annotation '@$name'")
                seen -> LogProcessor.error("Duplicate @Resource annotation on parameter '$identifier'")
                TypeCompositions.normalizeResolved(type) != MCFPPBaseType.String ->
                    LogProcessor.error("@Resource requires a string parameter")
                kind == null || !resourceKindPattern.matches(kind) ->
                    LogProcessor.error("@Resource requires one string literal naming a resource kind")
                else -> resourceKind = PackResources.resourceKind(kind)
            }
            if (name == RESOURCE_PARAMETER_ANNOTATION) seen = true
        }
    }
    return this
}
