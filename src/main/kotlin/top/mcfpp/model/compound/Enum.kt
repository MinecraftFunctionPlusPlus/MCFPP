package top.mcfpp.model.compound

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.antlr.EnumEvaluation
import top.mcfpp.lib.SbObject
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.primitive.IntTag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.type.MCFPPEnumType
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPNBTType.NBT
import top.mcfpp.type.TypeCompositions
import top.mcfpp.type.TypeId
import top.mcfpp.util.LogProcessor

class Enum(identifier: String, namespace: String) : CompoundData(identifier, namespace){
    protected override val sourceNominalIdentity: top.mcfpp.type.TypeId
        get() = top.mcfpp.type.TypeId.Declaration("enum", namespace, identifier)

    val sbObject : SbObject = SbObject("${namespace}.${identifier}")

    var members: HashMap<String, EnumMember> = LinkedHashMap()

    val dataType: MCFPPType
        get() {
            val types = members.values.map { it.dataType }.distinctBy { it.typeId }
            return if (types.isEmpty()) NBT else TypeCompositions.union(types)
        }

    fun getMember(name: String): EnumMember? = members[name] ?: EnumEvaluation.current.member(this, name)

    /**
     * 获取这个枚举对应的enumType
     */
    override fun getType() = MCFPPEnumType(this)

    init {
        GlobalScope.scoreboards[namespaceID] = sbObject
    }

    @JvmOverloads
    fun addMember(member: EnumMember, reject: (String) -> Unit = { LogProcessor.error(it) }) {
        if (member.identifier in members) {
            reject("Duplicate enum member '$identifier.${member.identifier}'")
            return
        }
        if (getMember(member.value) != null) {
            reject("Enum member value conflict: ${member.identifier}(${member.value})")
            return
        }
        val previous = members.values.firstOrNull { EnumBindings.equivalent(it.data, member.data) }
        if (previous != null) {
            reject("Enum members '$identifier.${previous.identifier}' and '$identifier.${member.identifier}' have equivalent NBT bindings")
            return
        }
        members[member.identifier] = member
    }

    fun addMember(identifier: String){
        addMember(EnumMember(identifier, getNextMemberValue()))
    }

    fun getNextMemberValue(): Int{
        return (members.values.maxOfOrNull { it.value } ?: -1) + 1
    }

    fun getNBTCompoundTag(): CompoundTag{
        val tag = CompoundTag()
        members.forEach {
            val memberTag = CompoundTag()
            memberTag.put("identifier", StringTag(it.value.identifier))
            memberTag.put("value", IntTag(it.value.value))
            memberTag.put("data", it.value.data)
            tag.put(it.key, memberTag)
        }
        return tag
    }

    fun getMember(value: Int): EnumMember?{
        return members.values.find { it.value == value }
    }
}

data class EnumMember @JvmOverloads constructor(
    var identifier: String,
    var value: Int,
    var data: Tag<*> = StringTag(identifier),
    val dataType: MCFPPType = if (data is StringTag) MCFPPBaseType.String else NBT,
    val dataValue: CompilerValue? = null,
    val dataValueTypes: Map<TypeId, MCFPPType> = emptyMap(),
    val dataCallable: top.mcfpp.model.function.Function? = null,
    val dataCallableResolver: top.mcfpp.core.lang.FunctionTargetResolver? = null,
) {

    fun dataAsString(): String?{
        return if (data is StringTag) (data as StringTag).value else null
    }

    fun dataAsInt(): Int?{
        return if (data is IntTag) (data as IntTag).asInt() else null
    }

}
