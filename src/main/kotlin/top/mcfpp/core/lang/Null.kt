package top.mcfpp.core.lang

import top.mcfpp.model.MemberLookup
import top.mcfpp.model.withAccess

import top.mcfpp.command.Command
import top.mcfpp.compiler.compilerBuiltin
import top.mcfpp.core.lang.nbt.NBTBasedData
import top.mcfpp.model.Member
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.type.MCFPPType
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TextTranslator
import top.mcfpp.util.TextTranslator.translate

object Null: Var<Null>("") {

    val data: CompoundData get() = compilerBuiltin(this) { CompoundData("null", "mcfpp") }
    private fun readResolve(): Any = Null

    override var type: MCFPPType = MCFPPPrivateType.Null

    override fun doAssignedBy(b: Var<*>) : Null {
        LogProcessor.error("Cannot assign value to null type variable")
        return this
    }

    override fun explicitCast(type: MCFPPType): Var<*> {
        LogProcessor.error(TextTranslator.VOID_CAST_ERROR.translate())
        return buildCastErrorVar(type)
    }

    override fun canExplicitCast(type: MCFPPType): Boolean = false

    override fun implicitCast(type: MCFPPType): Var<*> {
        LogProcessor.error(TextTranslator.VOID_CAST_ERROR.translate())
        return buildCastErrorVar(type)
    }

    override fun canImplicitCast(type: MCFPPType): Boolean = false

    override fun clone(): Null = Null

    override fun getTempVar(): Null = Null

    override fun storeToStack() {
        LogProcessor.error("$identifier is null")
    }

    override fun getFromStack() {
        LogProcessor.error("$identifier is null")
    }

    override fun getMemberVar(key: String, accessModifier: Member.AccessModifier): MemberLookup<Var<*>> {
        LogProcessor.error("$identifier is null")
        return UnknownVar(key) withAccess true
    }

    override fun getMemberFunction(
        key: String,
        readOnlyArgs: List<Var<*>>,
        normalArgs: List<Var<*>>,
        accessModifier: Member.AccessModifier
    ): MemberLookup<Function> {
        LogProcessor.error("$identifier is null")
        return MemberLookup.Failed
    }

    override fun toNBTVar(): NBTBasedData {
        LogProcessor.error("$identifier is null")
        return NBTBasedData("unknown").apply { isError = true }
    }

    override fun toCommandPart(): Command {
        LogProcessor.error("Null has no command argument encoding")
        return Command("")
    }
}
