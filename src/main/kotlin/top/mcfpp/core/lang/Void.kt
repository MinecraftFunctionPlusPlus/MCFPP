package top.mcfpp.core.lang

import top.mcfpp.model.MemberLookup
import top.mcfpp.model.withAccess

import top.mcfpp.command.Command
import top.mcfpp.compiler.compilerBuiltin
import top.mcfpp.core.lang.nbt.NBTBasedData
import top.mcfpp.model.Member
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.type.MCFPPType
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TextTranslator
import top.mcfpp.util.TextTranslator.translate

object Void: Var<Void>("void") {

    val data: CompoundData get() = compilerBuiltin(this) { CompoundData("void", "mcfpp") }
    private fun readResolve(): Any = Void

    override var type: MCFPPType = MCFPPPrivateType.Void

    override fun doAssignedBy(b: Var<*>) : Void {
        LogProcessor.error("Cannot assign value to void type variable")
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

    override fun clone(): Void = Void

    override fun getTempVar(): Void = Void

    override fun storeToStack() {
        LogProcessor.error("Cannot store void type variable to stack")
    }

    override fun getFromStack() {
        LogProcessor.error("Cannot get void type variable from stack")
    }

    override fun getMemberVar(key: String, accessModifier: Member.AccessModifier): MemberLookup<Var<*>> {
        LogProcessor.error("Cannot get member from void type variable")
        return UnknownVar(key) withAccess true
    }

    override fun getMemberFunction(
        key: String,
        readOnlyArgs: List<Var<*>>,
        normalArgs: List<Var<*>>,
        accessModifier: Member.AccessModifier
    ): MemberLookup<Function> {
        LogProcessor.error("Cannot get member function from void type variable")
        return MemberLookup.Failed
    }

    override fun toNBTVar(): NBTBasedData {
        LogProcessor.error("Cannot convert void type variable to NBT")
        return NBTBasedData("unknown").apply { isError = true }
    }

    override fun toCommandPart(): Command {
        return Command("Void")
    }
}
