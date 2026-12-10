package top.mcfpp.type

import top.mcfpp.model.compound.DataTemplate
import java.util.Collections
import java.util.IdentityHashMap

/** All reachable stored leaves must have a runtime representation. Recursive shapes share one query. */
internal object RuntimeRepresentation {
    fun supports(root: MCFPPType): Boolean {
        val templates = Collections.newSetFromMap(IdentityHashMap<DataTemplate, Boolean>())
        val seen = Collections.newSetFromMap(IdentityHashMap<MCFPPType, Boolean>())
        val pending = ArrayDeque<MCFPPType>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            val type = pending.removeLast()
            if (!seen.add(type)) continue
            when (type) {
                is MCFPPTypeDataTemplateType -> pending.add(type.typeAs)
                is MCFPPObjectType -> type.fields.forEach { field ->
                    if (!field.optional || field.type !== MCFPPNeverType) pending.add(field.type)
                }
                is MCFPPDataTemplateType -> {
                    if (type.template.isEntityTemplate) return false
                    if (templates.add(type.template)) {
                        type.instanceFields.forEach { field ->
                            if (!field.nullable || field.type !== MCFPPNeverType) pending.add(field.type)
                        }
                    }
                }
                is MCFPPListType -> if (type.generic[0] !== MCFPPPrivateType.Wildcard) pending.addAll(type.generic)
                is MCFPPImmutableListType -> pending.addAll(type.generic)
                is MCFPPCompoundType -> pending.addAll(type.generic)
                is MCFPPUnionType -> pending.addAll(type.types)
                is MCFPPLiteralType -> pending.add(type.primitive)
                else -> if (!type.hasRuntimeRepresentation) return false
            }
        }
        return true
    }
}
