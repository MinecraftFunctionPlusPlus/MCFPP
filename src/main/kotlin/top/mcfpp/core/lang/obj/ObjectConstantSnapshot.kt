package top.mcfpp.core.lang.obj

import top.mcfpp.Project
import top.mcfpp.analysis.MemberDescriptor
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.ValueState
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.model.Member
import top.mcfpp.type.MCFPPObjectDataTemplateType
import top.mcfpp.type.MCFPPObjectType
import top.mcfpp.type.ObjectFieldContract
import top.mcfpp.util.LogProcessor

/** A singleton has no ordinary value adapter. Copy its visible stored fields into a record. */
internal fun StaticMemberView.snapshotObject(): Var<*>? {
    val objectType = declaration as? MCFPPObjectDataTemplateType ?: return null
    val template = objectType.template
    Project.prepareObjectInitializer(template)
    val fields = linkedMapOf<String, Var<*>>()
    val contracts = arrayListOf<ObjectFieldContract>()
    for (field in template.scope.allVars) {
        val member = MemberDescriptor.of(field, template.scope.getProperty(field.identifier))
        if (!field.isStatic || !member.readable || !member.backed || member.access != Member.AccessModifier.PUBLIC) continue
        val name = field.identifier
        contracts += ObjectFieldContract(name, member.type, member.optional)
        if (StorageAccess.constantEncoding(field) == null) {
            val binding = field.storageBinding
            if (member.optional && binding?.data?.facts?.read(binding.place)?.state == ValueState.UNINITIALIZED) continue
            LogProcessor.error("Object '${template.identifier}' does not have a compile-time NBT value for field '$name'")
            return UnknownVar(template.identifier)
        }
        fields[name] = field
    }
    return StorageAccess.dictionaryLiteral(MCFPPObjectType(contracts), fields)
}
