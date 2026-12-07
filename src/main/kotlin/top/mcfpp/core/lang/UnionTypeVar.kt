package top.mcfpp.core.lang

import top.mcfpp.model.MemberLookup
import top.mcfpp.model.withAccess

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.core.lang.obj.EnumVar
import top.mcfpp.model.Member
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPUnionType
import top.mcfpp.type.TypeCompositions

/** Public union access; the selected producer belongs to the same Place facts. */
class UnionTypeVar : Var<UnionTypeVar> {
    constructor(identifier: String, vararg types: MCFPPType) : super(identifier) {
        type = MCFPPUnionType(*types)
    }
    constructor(other: UnionTypeVar) : super(other)
    val unionTypes: Array<out MCFPPType> get() = (type as MCFPPUnionType).types
    override fun doAssignedBy(b: Var<*>): UnionTypeVar { StorageAccess.write(this, b); return this }
    override fun clone() = UnionTypeVar(this)
    override fun getTempVar() = StorageAccess.capture(this) as UnionTypeVar
    override fun storeToStack() { StorageAccess.materialize(this) }
    override fun getFromStack() { StorageAccess.invalidateReads(listOf(this)) }
    override fun explicitCast(type: MCFPPType) = StorageAccess.view(this, type)
    override fun implicitCast(type: MCFPPType): Var<*> = if (type == this.type) this
        else if (canImplicitCast(type)) StorageAccess.view(this, type, diagnose = false) else buildCastErrorVar(type)
    override fun canImplicitCast(type: MCFPPType) = top.mcfpp.type.TypeRelations.resolveImplicitConversion(this.type, type) != null
    override fun canExplicitCast(type: MCFPPType) = true
    override fun getMemberVar(key: String, accessModifier: Member.AccessModifier): MemberLookup<Var<*>> {
        if (TypeCompositions.runtimeBase(type) == null) return StorageAccess.unionMember(this, key, accessModifier)
        val receiver = StorageAccess.primitiveView(this)
        if (receiver === this) return MemberLookup.Missing
        return if (receiver is EnumVar) receiver.getWidenedMemberVar(key)
        else receiver.getMemberVar(key, accessModifier)
    }
    override fun getMemberFunction(key: String, readOnlyArgs: List<Var<*>>, normalArgs: List<Var<*>>,
                                  accessModifier: Member.AccessModifier): MemberLookup<Function> {
        TypeCompositions.runtimeBase(type)?.let { base ->
            val receiver = base.buildUnConcrete(identifier)
            return receiver.getMemberFunction(key, readOnlyArgs, normalArgs, accessModifier)
        }
        val members = unionTypes.map { it.buildUnConcrete(identifier).getMemberFunction(key, readOnlyArgs, normalArgs, accessModifier) }
        members.firstOrNull { it is MemberLookup.Ambiguous || it is MemberLookup.Rejected || it == MemberLookup.Failed }?.let { return it }
        val first = members.firstOrNull()?.candidate ?: return MemberLookup.Missing
        if (members.any { it.candidate !== first }) return MemberLookup.Missing
        return first withAccess members.all { it.accessible }
    }
}
