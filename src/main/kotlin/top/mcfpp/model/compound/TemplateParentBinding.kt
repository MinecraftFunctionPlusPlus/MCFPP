package top.mcfpp.model.compound

import top.mcfpp.Project
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.TypeId
import top.mcfpp.util.LogProcessor
import top.mcfpp.model.compound.DataTemplate.Companion.currTemplate

internal fun DataTemplate.bindTemplateParents(
    restoredParentTypes: Boolean,
    structuredParentResolver: (() -> List<MCFPPDataTemplateType>)?,
    pendingParentTypes: List<TypeId>,
    onResolved: () -> Unit,
): Boolean {
        currTemplate = this
        val errorsBefore = Project.errorCount
    val declarations = if (restoredParentTypes && structuredParentResolver != null) structuredParentResolver().map { declared ->
            declared.tryResolve()
            val id = declared.typeId
            id.toString() to declared.template.takeIf { it.inheritanceIdentity == id }
        } else if (restoredParentTypes) pendingParentTypes.map { id ->
            val declared = MCFPPType.resolveTypeId(id) as? MCFPPDataTemplateType
            declared?.tryResolve()
            val parent = declared?.template
            id.toString() to parent?.takeIf { it.inheritanceIdentity == id }
        } else parentID.map { name ->
            val declared = MCFPPType.parseFromString(name, scope) as? MCFPPDataTemplateType
            declared?.tryResolve()
            name to declared?.template
        }
        for ((name, parent) in declarations) {
            when {
                parent == null -> LogProcessor.error("Undefined template: $name")
                parent.isFinal -> LogProcessor.error("Cannot extends ${parent.identifier} because it's final")
            }
        }
        return if (Project.errorCount != errorsBefore) false
        else {
            val originalParents = parent.toList()
            val originalScopes = scope.parent.toList()
            var committed = false
            try {
                // Reuse the canonical cycle/duplicate checks; publish no partial parent graph.
                declarations.forEach { (_, parent) -> extends(parent!!) }
                committed = Project.errorCount == errorsBefore
            if (committed) onResolved()
                committed
            } finally {
                if (!committed) {
                    parent.clear()
                    parent.addAll(originalParents)
                    scope.parent.clear()
                    scope.parent.addAll(originalScopes)
                }
            }
        }
}
