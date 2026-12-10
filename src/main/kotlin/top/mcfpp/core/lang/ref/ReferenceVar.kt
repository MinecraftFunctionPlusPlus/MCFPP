package top.mcfpp.core.lang.ref

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.core.lang.Indexable
import top.mcfpp.core.lang.PropertyVar
import top.mcfpp.core.lang.ReferenceLvalueAccessor
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.model.Member
import top.mcfpp.model.MemberLookup
import top.mcfpp.model.function.Function
import top.mcfpp.model.property.Property
import top.mcfpp.model.withAccess
import top.mcfpp.type.MCFPPReferenceType
import top.mcfpp.type.MCFPPType
import top.mcfpp.util.LogProcessor

/** 引用值的 Var 适配器。绑定中的载荷描述 Minecraft 地址，读写目标由引用操作显式完成。 */
class ReferenceVar : Var<ReferenceVar>, Indexable {
    constructor(identifier: String, type: MCFPPReferenceType) : super(identifier) { this.type = type }
    private constructor(other: ReferenceVar) : super(other) { type = other.type }
    val referenceType: MCFPPReferenceType get() = type as MCFPPReferenceType
    override var type: MCFPPType = top.mcfpp.type.MCFPPScoreRefType
    /** 普通变量赋值只复制引用记录。写入记录所指的目标由 ReferenceAccess.set 完成。 */
    override fun doAssignedBy(b: Var<*>): ReferenceVar = StorageAccess.write(this, b) as ReferenceVar
    /** 创建同一绑定的适配器，保留引用事实。 */
    override fun clone(): ReferenceVar = ReferenceVar(this)
    /** 捕获当前地址值，供后续求值使用。 */
    override fun getTempVar(): ReferenceVar = StorageAccess.capture(this) as ReferenceVar

    override fun getMemberVar(key: String, accessModifier: Member.AccessModifier): MemberLookup<Var<*>> {
        val declaration = NbtSchemaResolver.declaration(type, key) ?: return null withAccess true
        if (accessModifier < declaration.accessModifier) return declaration withAccess false
        val field = NbtSchemaResolver.field(type, key)
        if (field == null || !field.type.hasRuntimeRepresentation) {
            LogProcessor.error("NBT field '$key' has no writable address")
            return UnknownVar(key) withAccess true
        }
        val value = NbtAddressProjection.field(this, field)
        if (value.isError) return value withAccess true
        return PropertyVar(Property(key, ReferenceLvalueAccessor(value), null), value, this) withAccess true
    }

    override fun getMemberVar(key: String, function: Function): MemberLookup<Var<*>> {
        val declaration = NbtSchemaResolver.declaration(type, key) ?: return null withAccess true
        val access = declaration.declaredParentTemplate?.let(function::accessTo) ?: Member.AccessModifier.PUBLIC
        return getMemberVar(key, access)
    }

    override fun getByIndex(index: Var<*>): PropertyVar {
        val value = NbtAddressProjection.index(this, index)
        return PropertyVar(Property("index", ReferenceLvalueAccessor(value), null), value, this)
    }
}
