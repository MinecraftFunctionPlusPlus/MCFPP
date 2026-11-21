package top.mcfpp.type

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.obj.EnumVar
import top.mcfpp.model.Member
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.compound.Enum
import top.mcfpp.model.compound.EnumMember

open class MCFPPEnumType(
    var enum: Enum
): MCFPPType(arrayListOf(MCFPPBaseType.Object)) {

    override val typeId: TypeId get() = enum.nominalIdentity

    override val objectData: CompoundData
        get() = enum

    override val typeName: String
        get() = "enum(${enum.namespace}:${enum.identifier})"

    override val simpleName: String
        get() = enum.identifier

    override fun getMemberVar(key: String, accessModifier: Member.AccessModifier): Pair<Var<*>?, Boolean> {
        val member = enum.members[key] ?: return null to true
        return EnumVar(enum, member) to true
    }

    fun snapshot(member: EnumMember) = CompilerValue.Typed(typeId, CompilerValue.Record(mapOf(
        "ordinal" to CompilerValue.Integral(member.value.toLong()),
        "data" to CompilerValue.Nbt(NbtEncoding.snbt(member.data))
    )))

    override fun defaultValue() = enum.members.values.minBy { it.value }

    override fun build(identifier: String, value: Any?): Var<*> = EnumVar(enum, value as EnumMember, identifier)
    override fun buildUnConcrete(identifier: String): Var<*> = EnumVar(enum, identifier)

}
