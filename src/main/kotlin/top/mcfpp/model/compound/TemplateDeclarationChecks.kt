package top.mcfpp.model.compound

import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.MCFPPType
import top.mcfpp.util.LogProcessor
import top.mcfpp.model.compound.DataTemplate.Companion.currTemplate
import top.mcfpp.model.compound.DataTemplate.Companion.baseDataTemplate

internal fun DataTemplate.applyTemplateAnnotations() {
    val apply = {
        val callerTemplate = currTemplate
        currTemplate = this
        try {
            pendingDeclarationAnnotations.forEach { it.on(this) }
            pendingDeclarationAnnotations.clear()
            for ((name, annotations) in pendingFieldAnnotations) {
                val field = scope.getVar(name)
                if (field == null) {
                    LogProcessor.error("Cannot apply annotations to unresolved template field '$name'")
                    continue
                }
                annotations.forEach { it.on(field) }
                field.annotations.addAll(annotations)
            }
            pendingFieldAnnotations.clear()
        } finally {
            currTemplate = callerTemplate
        }
    }
    val file = restoreDeclarationEnvironment()
    if (file == null) apply() else file.withDeclarationContext(apply)
}

internal fun DataTemplate.buildTemplateType(
    buildingTypes: ThreadLocal<java.util.IdentityHashMap<DataTemplate, MCFPPDataTemplateType>>,
): MCFPPDataTemplateType {
    val existing = buildingTypes.get()
    val building = existing ?: java.util.IdentityHashMap<DataTemplate, MCFPPDataTemplateType>().also(buildingTypes::set)
    try {
        building[this]?.let { return it }
        // Publish the shell first: shared ancestors and recursive shells retain one identity
        // during this traversal, without retaining mutable descriptors across compilations.
        val parents = arrayListOf<MCFPPType>()
        val type = if (this is ObjectDataTemplate) top.mcfpp.type.MCFPPObjectDataTemplateType(this, parents)
            else MCFPPDataTemplateType(this, parents)
        building[this] = type
        parent.filterIsInstance<DataTemplate>().forEach { parents.add(it.getType()) }
        if (this !is ObjectDataTemplate) parents.add(MCFPPBaseType.Object)
        return type
    } finally {
        if (existing == null) buildingTypes.remove()
    }
}

internal fun DataTemplate.validateTemplateContract(inheritanceContractDiagnostics: MutableSet<String>): Boolean {
    scope.ensureMembers()
    if (isEntityTemplate) top.mcfpp.core.lang.entity.EntityTemplates.installDefaultSummon(this)
    val result = top.mcfpp.analysis.InheritanceContractValidator.check(this)
    val initialization = if (isEntityTemplate || this is ObjectCompoundData || this is TypeDataTemplate)
        top.mcfpp.model.function.ConstructorPlan.build(this) else null
    val entityParents = parent.filterIsInstance<DataTemplate>().filter { it.isEntityTemplate }
    val ordinaryParents = parent.filterIsInstance<DataTemplate>().filter { !it.isEntityTemplate && it !== baseDataTemplate }
    val entityDiagnostics = buildList {
        if (isEntityTemplate && !(namespace == "mcfpp.minecraft.entity" && identifier == "Entity") &&
            (entityParents.size != 1 || ordinaryParents.isNotEmpty()))
            add("Entity template '$namespaceID' must extend exactly one entity template")
        if (!isEntityTemplate && entityParents.isNotEmpty())
            add("Data template '$namespaceID' cannot inherit an entity template; use an entity declaration")
    }
    (result.diagnostics + initialization?.diagnostics.orEmpty() + entityDiagnostics).forEach {
        if (inheritanceContractDiagnostics.add(it)) LogProcessor.error(it)
    }
    return result.isValid && initialization?.isValid != false && entityDiagnostics.isEmpty()
}

internal fun DataTemplate.checkTemplateInstantiation(inheritanceContractDiagnostics: MutableSet<String>): Boolean {
    val valid = validateInheritance()
    if (isAbstract) {
        val message = "Cannot instantiate abstract template '$namespaceID'"
        if (inheritanceContractDiagnostics.add(message)) LogProcessor.error(message)
        return false
    }
    return valid
}
