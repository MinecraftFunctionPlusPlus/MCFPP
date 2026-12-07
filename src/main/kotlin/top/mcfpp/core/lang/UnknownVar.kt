package top.mcfpp.core.lang

import top.mcfpp.model.MemberLookup
import top.mcfpp.model.withAccess

import top.mcfpp.core.lang.nbt.NBTBasedData
import top.mcfpp.model.Member
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.util.TempPool

class UnknownVar(identifier: String, type: MCFPPType = MCFPPBaseType.Any) : Var<UnknownVar>(identifier) {

    init {
        this.type = type
        isError = true
    }

    constructor(): this(TempPool.getVarIdentify())

    override fun doAssignedBy(b: Var<*>) : UnknownVar {
        return this
    }

    override fun explicitCast(type: MCFPPType): Var<*> = UnknownVar(identifier, type)

    override fun canExplicitCast(type: MCFPPType) = true

    override fun implicitCast(type: MCFPPType): Var<*> = explicitCast(type)

    override fun canImplicitCast(type: MCFPPType) = true

    override fun clone(): UnknownVar = this

    override fun getTempVar(): UnknownVar = this

    override fun storeToStack(){}

    override fun getFromStack() {}

    override fun getMemberVar(key: String, accessModifier: Member.AccessModifier): MemberLookup<Var<*>> {
        return UnknownVar(key) withAccess true
    }

    override fun getMemberFunction(
        key: String,
        readOnlyArgs: List<Var<*>>,
        normalArgs: List<Var<*>>,
        accessModifier: Member.AccessModifier
    ): MemberLookup<Function> {
        return MemberLookup.Failed
    }

    override fun toNBTVar(): NBTBasedData {
        return NBTBasedData(identifier).apply { isError = true }
    }

}
