package top.mcfpp.model.function

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.command.*
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.model.*
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.ObjectCompoundData
import top.mcfpp.type.*
import top.mcfpp.model.function.Function.SuperFailure
import top.mcfpp.model.function.Function.SuperField

internal fun Function.findSuperCandidates(owner: DataTemplate, name: String): List<Function> {
    // The ordinary resolver already handles canonical generic owners, private visibility,
    // diamond identity and strictly more-specific declarations across all parent scopes.
    val scope = top.mcfpp.model.scope.CompoundDataScope(ArrayList(owner.parent.map { it.scope }))
    return scope.getFunctionCandidates(name, this).filterNot { it.actualCallBody }
}

internal fun Function.selectSuperFunction(owner: DataTemplate, name: String,
                         readonly: List<top.mcfpp.analysis.DeclarationBinding.Bound>,
                         normal: List<MCFPPType>, constants: List<CompilerValue?>): Function {
    return when (val selected = ParameterMatcher.selectDeclaredTypes(superCandidates(owner, name), name, readonly, normal,
        normalConstants = constants)) {
        is ParameterMatcher.TypeSelection.Ambiguous -> throw SuperFailure(
            "Ambiguous super member '$name': ${ParameterMatcher.ambiguity(name, selected.functions)}")
        ParameterMatcher.TypeSelection.Missing -> throw SuperFailure(
            "No callable super member '$name' from ${owner.parent.joinToString { it.namespaceID.toString() }}")
        is ParameterMatcher.TypeSelection.Selected -> selected.function.also { target ->
            val parent = target.owner as? DataTemplate
            if (parent != null && accessTo(parent) < target.accessModifier)
                throw SuperFailure("Cannot access super member '$name' from ${parent.namespaceID}")
            if (target.isAbstract)
                throw SuperFailure("No callable parent implementation for super member '$name' from ${parent?.namespaceID}")
        }
    }
}

internal fun Function.resolveSuperField(owner: DataTemplate, name: String): SuperField {
    val fields = owner.parent.filterIsInstance<DataTemplate>().mapNotNull { parent ->
        parent.scope.getVar(name)?.let { field ->
            val property = parent.scope.getProperty(name)
            SuperField(property?.declaredParentTemplate ?: field.declaredParentTemplate ?: parent, field, property)
        }
    }.distinctBy { it.owner.inheritanceIdentity }
    val visible = fields.filter { (it.property?.accessModifier ?: it.field.accessModifier) < Member.AccessModifier.PRIVATE }
    val effective = visible.filter { base -> visible.none { derived ->
        derived.owner.inheritanceIdentity != base.owner.inheritanceIdentity && derived.owner.isSubOf(base.owner) &&
            !base.owner.isSubOf(derived.owner)
    } }
    if (effective.size > 1) throw SuperFailure("Ambiguous super member '$name': ${effective.joinToString { it.owner.namespaceID.toString() }}")
    val selected = effective.singleOrNull() ?: throw SuperFailure(
        if (fields.isNotEmpty()) "Cannot access super member '$name'" else "No super field '$name' in ${owner.namespaceID}")
    if (accessTo(selected.owner) < (selected.property?.accessModifier ?: selected.field.accessModifier))
        throw SuperFailure("Cannot access super member '$name' from ${selected.owner.namespaceID}")
    return selected
}

internal fun Function.resolveSuperMember(receiver: DataTemplateObject, owner: DataTemplate, name: String): Var<*> {
    val selected = superField(owner, name)
    val property = selected.property?.clone() ?: throw SuperFailure("No super property '$name'")
    val location = top.mcfpp.analysis.StorageAccess.inFrame(top.mcfpp.analysis.StorageAccess.ensure(receiver), receiver.stackIndex).field(name)
    top.mcfpp.analysis.StorageAccess.registerMember(selected.field, location)
    val field = top.mcfpp.analysis.StorageAccess.adapter(selected.field.type, name, location)
    top.mcfpp.model.property.Property.copyFieldMetadata(selected.field, field)
    field.parent = receiver
    property.parent = receiver
    return top.mcfpp.core.lang.PropertyVar(property, field, receiver).also {
        top.mcfpp.model.property.Property.copyFieldMetadata(selected.field, it)
        it.parent = receiver
    }
}

internal fun Function.accessFromFunction(
    template: DataTemplate,
    declarationOwner: (Function) -> CompoundData?,
    declarationActive: (Function) -> Boolean,
): Member.AccessModifier {
    var caller = this
    while (true) {
        if (declarationActive(caller)) return (declarationOwner(caller) as? DataTemplate)?.getAccess(template) ?: Member.AccessModifier.PUBLIC
        if (caller !is NoStackFunction && caller !is InternalFunction) break
        caller = caller.parent.first()
    }
    return caller.parentTemplate()?.getAccess(template) ?: Member.AccessModifier.PUBLIC
}

internal fun Function.resolveSuperDeclarationOwner(
    declarationOwner: (Function) -> CompoundData?,
    declarationActive: (Function) -> Boolean,
): DataTemplate {
    var declaration = this
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Function, Boolean>())
    while (declaration is NoStackFunction || declaration is InternalFunction) {
        if (!seen.add(declaration)) throw SuperFailure("'super' requires a member declaration")
        if (declarationActive(declaration)) break
        declaration = declaration.parent.firstOrNull()
            ?: throw SuperFailure("'super' requires a member declaration")
    }
    val owner = (if (declarationActive(declaration)) declarationOwner(declaration) else declaration.owner) as? DataTemplate
        ?: throw SuperFailure("'super' requires a member declaration")
    if (declaration.isStatic || owner is ObjectCompoundData)
        throw SuperFailure("'super' cannot be used in a static member")
    if (owner.parent.filterIsInstance<DataTemplate>().none {
            it.inheritanceIdentity != DataTemplate.baseDataTemplate.inheritanceIdentity })
        throw SuperFailure("'super' requires a parent declaration of ${owner.namespaceID}")
    return owner
}
