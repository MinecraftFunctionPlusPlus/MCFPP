package top.mcfpp.type

import top.mcfpp.model.MemberLookup
import top.mcfpp.model.withAccess

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.obj.EnumVar
import top.mcfpp.model.Member
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.compound.Enum
import top.mcfpp.model.compound.EnumMember
import top.mcfpp.syntax.IdentifierSyntax

open class MCFPPEnumType(
    var enum: Enum
): MCFPPType(arrayListOf(MCFPPBaseType.Object)) {

    override val typeId: TypeId get() = enum.nominalIdentity

    override val objectData: CompoundData
        get() = enum

    override val typeName: String
        get() = "${enum.namespace}:${IdentifierSyntax.sourceSpelling(enum.identifier)}"

    override val simpleName: String
        get() = enum.identifier

    override fun getMemberVar(key: String, accessModifier: Member.AccessModifier): MemberLookup<Var<*>> {
        val member = enum.getMember(key) ?: return null withAccess true
        return EnumVar(enum, member) withAccess true
    }

    internal fun member(value: CompilerValue?): EnumMember? {
        var payload = value
        while (payload is CompilerValue.Typed) payload = payload.payload
        if (payload is CompilerValue.Text) return enum.getMember(payload.value)
        val record = payload as? CompilerValue.Record ?: return null
        val ordinal = (record.fields["ordinal"] as? CompilerValue.Integral)?.value ?: return null
        return ordinal.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.let { enum.getMember(it.toInt()) }
    }

    fun snapshot(member: EnumMember) = CompilerValue.Typed(typeId, CompilerValue.Record(mapOf(
        "ordinal" to CompilerValue.Integral(member.value.toLong()),
        "data" to CompilerValue.Nbt(NbtEncoding.snbt(member.data))
    )))

    override fun defaultValue() = enum.members.values.minByOrNull { it.value }

    override fun build(identifier: String, value: Any?): Var<*> =
        if (value == null) EnumVar(enum, identifier) else EnumVar(enum, value as EnumMember, identifier)
    override fun buildUnConcrete(identifier: String): Var<*> = EnumVar(enum, identifier)

}
