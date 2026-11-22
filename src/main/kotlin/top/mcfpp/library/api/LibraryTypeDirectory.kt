package top.mcfpp.library.api

import top.mcfpp.library.compiler.*
import top.mcfpp.library.format.*
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import top.mcfpp.model.compound.*
import top.mcfpp.model.function.*
import top.mcfpp.type.*
import java.util.IdentityHashMap

internal fun LibraryStagingIndex.rememberType(type: MCFPPType): MCFPPType {
    if (registeredTypes.putIfAbsent(type.typeId, type) == null) typeDirectoryVersion++
    rememberNominalViews(type)
    return type
}

/** Enroll nested parent descriptors too: changing B then updates A's existing B view in place.
 * The index is session-owned and never resolves a generic shell while inspecting it. */

internal fun LibraryStagingIndex.rememberNominalViews(root: MCFPPType) {
    val seen = java.util.Collections.newSetFromMap(IdentityHashMap<MCFPPType, Boolean>())
    val pending = ArrayDeque<MCFPPType>()
    pending.add(root)
    while (pending.isNotEmpty()) {
        val type = pending.removeLast()
        if (!seen.add(type)) continue
        if (type is MCFPPDataTemplateType) {
            val views = nominalViews.getOrPut(type.rawTemplateDeclaration()) {
                java.util.Collections.newSetFromMap(IdentityHashMap<MCFPPDataTemplateType, Boolean>())
            }
            if (!views.add(type) && type !== root) continue
        }
        pending.addAll(type.parentType)
    }
}

/** Generic descriptors replace their unresolved shell after initial import enrollment. */

internal fun LibraryStagingIndex.trackResolvedTypeView(type: MCFPPDataTemplateType) {
    requireUsable()
    rememberNominalViews(type)
}

/** A resolved parent list changes only this declaration's descriptors. Their parents are
 * shared within this update and enrolled for later delayed-parent notifications. */

internal fun LibraryStagingIndex.refreshNominalViews(owner: DataTemplate) {
    typeDirectoryVersion++
    val views = nominalViews[owner]?.filter { it.rawTemplateDeclaration() === owner }.orEmpty().toMutableList()
    // A generic descriptor can replace its unresolved raw shell after initial enrollment.
    registeredTypes.values.filterIsInstance<MCFPPGenericDataTemplateType>().forEach { type ->
        if (type.rawTemplateDeclaration() === owner && views.none { it === type }) views.add(type)
    }
    if (views.isEmpty()) return
    val parents = owner.getType().parentType
    views.forEach { it.parentType = ArrayList(parents) }
    parents.forEach(::rememberNominalViews)
}

/** Exact session directory lookup; querying never materializes a new generic binding. */

internal fun LibraryStagingIndex.resolveTypeIdentity(identity: TypeId): MCFPPType? {
    repository.requireOpen(); requireUsable()
    return registeredTypes[identity]?.takeUnless { it is UnresolvedType || it is MCFPPGenericParamType }
}
