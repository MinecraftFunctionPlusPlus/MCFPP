package top.mcfpp.core.lang.obj

import top.mcfpp.model.MemberLookup
import top.mcfpp.model.withAccess

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.EnumField
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.dataConstant
import top.mcfpp.backend.EnumLookup
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.FunctionValue
import top.mcfpp.core.lang.FunctionTargetResolver
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.nbt.NBTBasedData
import top.mcfpp.core.lang.nbt.MCString
import top.mcfpp.lib.NBTPath
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.nbt.tags.primitive.IntTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.model.Member
import top.mcfpp.model.compound.Enum
import top.mcfpp.model.compound.EnumMember
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPNBTType
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool

/** The declaration descriptor carries no mutable member value. */
class EnumVar : Var<EnumVar> {
    val enum: Enum
    constructor(enum: Enum, identifier: String = TempPool.getVarIdentify()) : super(identifier) {
        this.enum = enum
        type = enum.getType()
    }
    constructor(other: EnumVar) : super(other) { enum = other.enum; type = other.type }
    constructor(enum: Enum, member: EnumMember, identifier: String = TempPool.getVarIdentify()) : this(enum, identifier) {
        initialize(member)
    }
    constructor(enum: Enum, ordinal: Int, identifier: String = TempPool.getVarIdentify()) : this(enum, identifier) {
        val member = enum.getMember(ordinal)
        if (member == null) { LogProcessor.error("Enum member not found: $ordinal"); isError = true }
        else initialize(member)
    }
    private fun initialize(member: EnumMember) {
        StorageAccess.initializeLiteral(this, enum.getType().snapshot(member))
    }
    val value: EnumMember
        get() = constantMember() ?: error("Enum member has no complete compile-time value")

    private fun constantMember(): EnumMember? = enum.getType().member(StorageAccess.snapshot(this))
    override fun doAssignedBy(b: Var<*>): EnumVar { StorageAccess.write(this, b); return this }
    override fun clone() = EnumVar(this)
    override fun getTempVar() = StorageAccess.capture(this) as EnumVar
    override fun storeToStack() { StorageAccess.materialize(this) }
    override fun getFromStack() { StorageAccess.invalidateReads(listOf(this)) }
    override fun getMemberVar(key: String, accessModifier: Member.AccessModifier): MemberLookup<Var<*>> = when (key) {
        "value" -> asIntVar() withAccess true
        "identifier" -> memberIdentifier() withAccess true
        "data" -> memberData() withAccess true
        else -> null withAccess true
    }
    internal fun getWidenedMemberVar(key: String): MemberLookup<Var<*>> =
        if (key == "data") memberData(useMemberType = false) withAccess true
        else getMemberVar(key, Member.AccessModifier.PUBLIC)
    override fun getMemberFunction(key: String, readOnlyArgs: List<Var<*>>, normalArgs: List<Var<*>>,
                                  accessModifier: Member.AccessModifier): MemberLookup<Function> = MemberLookup.Missing
    private fun memberIdentifier(): MCString {
        constantMember()?.let { return MCString(StringTag(it.identifier)) }
        return project(MCString()) { StringTag(it.identifier) }
    }

    private fun memberResultPath(result: Var<*>) = result.run {
        isConst = true
        bindDeclaration()
        StorageAccess.ensure(this).path
    }

    private fun <T : Var<*>> project(result: T, property: (EnumMember) -> Tag<*>): T {
        StorageAccess.materialize(this)
        EnumLookup().project(enum, StorageAccess.ensure(this).path, memberResultPath(result), property)
        return StorageAccess.publishNbt(result)
    }

    fun asIntVar(): MCInt = constantMember()?.let { MCInt(it.value) } ?: project(MCInt()) { IntTag(it.value) }

    private fun memberData(useMemberType: Boolean = true): Var<*> {
        constantMember()?.let { member ->
            val target = EnumField.DATA.type(enum.getType(), member.takeIf { useMemberType })
            member.dataConstant(target)?.let {
                val literal = StorageAccess.literal(target, it, types = member.dataValueTypes)
                if (literal is FunctionValue) {
                    val resolver = member.dataCallableResolver ?: member.dataCallable?.let { function ->
                        FunctionTargetResolver { id -> function.takeIf { it.namespaceID.toString() == id } }
                    }
                    resolver?.let(literal::bindTargets)
                }
                return literal
            }
        }
        val result = copyPayload(EnumField.DATA.type(enum.getType()).buildUnConcrete(TempPool.getVarIdentify()))
        if (result is FunctionValue) {
            val declarations = enum.members.values.mapNotNull { it.dataCallable }.associateBy { it.namespaceID.toString() }
            val source = FunctionTargetResolver(declarations::get)
            val targets = enum.members.values.mapNotNull { member ->
                val value = member.dataConstant(result.type)?.payload as? CompilerValue.Record
                (value?.fields?.get("target") as? CompilerValue.Text)?.value?.let { id ->
                    id to (member.dataCallableResolver ?: source.takeIf { id in declarations })
                }
            }
            val binding = StorageAccess.ensure(result)
            binding.data.callableTargets[binding.place] = targets.mapTo(linkedSetOf()) { it.first }
            binding.data.callableBindings[binding.place] = targets.filter { it.second != null }
                .groupBy({ it.first }, { checkNotNull(it.second) }).mapValues { it.value.toSet() }
        }
        return result
    }

    fun asNBTVar(): NBTBasedData {
        val payload = (StorageAccess.snapshot(this) as? CompilerValue.Typed)?.payload
        val data = when (payload) {
            is CompilerValue.Record -> payload.fields["data"]
            is CompilerValue.Text -> enum.getMember(payload.value)?.data?.let {
                CompilerValue.Nbt(top.mcfpp.backend.NbtEncoding.snbt(it))
            }
            else -> null
        }
        if (data != null) return StorageAccess.literal(MCFPPNBTType.NBT, data) as NBTBasedData
        return copyPayload(NBTBasedData())
    }

    private fun <T : Var<*>> copyPayload(result: T): T {
        StorageAccess.materialize(this)
        val source = StorageAccess.ensure(this).path
        val destination = NBTPath.getNormalStackPath(result)
        result.nbtPath = destination
        EnumLookup().copyData(enum, source, destination, result.type == MCFPPNBTType.NBT) {
            Function.addCommands(Commands.dataSetFrom(destination, source).buildMacroFunction())
        }
        result.isConst = true
        return StorageAccess.publishNbt(result)
    }
    override fun toNBTVar() = asNBTVar()
}
