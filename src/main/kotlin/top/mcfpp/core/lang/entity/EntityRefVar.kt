package top.mcfpp.core.lang.entity

import top.mcfpp.model.MemberLookup
import top.mcfpp.model.withAccess

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.backend.UUIDOrigin
import top.mcfpp.command.Command
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.nbt.MCString
import top.mcfpp.lib.EntityFacts
import top.mcfpp.lib.EntitySelector
import top.mcfpp.lib.EntitySource
import top.mcfpp.lib.EntityTarget
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.CanSelectMember
import top.mcfpp.model.Member
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.ParameterMatcher
import top.mcfpp.model.property.*
import top.mcfpp.nbt.tags.collection.IntArrayTag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.type.*
import top.mcfpp.util.MCUUID

/**
 * 带实体模板类型的单实体引用，例如 EntityRef<ItemDisplay>。
 * 运行时用 UUID 寻址，模板类型用于成员查找和类型转换。
 *
 * @param refType 此引用的声明类型，用于确定实体模板。
 * @param identifier 编译器中的变量名。
 */
class EntityRefVar(refType: MCFPPEntityRefType, identifier: String) : SelectorVar(identifier) {
    init { type = refType }
    /** 从当前 Var 类型取出实体引用的模板信息。 */
    private val refType get() = type as MCFPPEntityRefType

    /** 绑定直接指向当前执行者的 UUID 时，命令可以直接用 @s 访问该实体。 */
    internal val isExecutorReceiver: Boolean get() =
        storageBinding?.path?.let { it.source is EntitySource && it.toCommandPart().toString() == "entity @s UUID" } == true

    /** 检查此引用是否可以直接作为调用操作数，或是否需要捕获到独立槽中。 */
    internal fun isStableCallOperand(): Boolean {
        if (isExecutorReceiver) return true
        val binding = StorageAccess.ensure(this)
        if (isStatic || binding.place != binding.data.root) return false
        val address = binding.path.toCommandPart()
        return !address.isMacro && address.toString().startsWith("storage mcfpp:system stack_frame[0].")
    }

    /** 引用至多指向一个实体，已知种类与玩家限制来自声明的实体模板。 */
    override val entityFacts: EntityFacts get() = requireNotNull(EntityMembers.facts(refType, null))

    /** 取得可传给选择器接口的 UUID 目标。UUID 由运行时产生时生成转换命令。 */
    override fun entityTargetOrNull(): EntityTarget {
        when (val known = StorageAccess.constantEncoding(this)) {
            is StringTag -> return EntityTarget.UUIDText(MCString(known))
            is IntArrayTag -> return EntityTarget.UUIDText(MCString(StringTag(
                if (known.value.isEmpty()) "" else MCUUID(known).uuid.toString(),
            )))
            else -> Unit
        }
        StorageAccess.materialize(this)
        return EntityTarget.UUIDText(UUIDOrigin.text(StorageAccess.ensure(this).path))
    }

    /** 用 @s、已知 UUID 或运行时解析的目标构造一条实体命令。 */
    internal fun access(operation: (Command) -> Command): Command {
        if (isExecutorReceiver) return operation(Command("@s"))
        val known = StorageAccess.constantEncoding(this) as? StringTag
        if (known != null) return operation(Command(known.value))
        StorageAccess.materialize(this)
        return UUIDOrigin.access(StorageAccess.ensure(this).path, operation = operation)
    }

    /** 从实体模板查找实例字段。模板中没有该名称时，继续查找通用实体成员。 */
    override fun getMemberVar(key: String, accessModifier: Member.AccessModifier): MemberLookup<Var<*>> {
        val declaration = refType.templateType.template.scope.getVar(key)
        if (declaration?.isEntityMember != true) return if (declaration != null) null withAccess true
            else EntityMembers.member(this, key, accessModifier)
        val declaredProperty = refType.templateType.template.scope.getProperty(key)
        return EntityMembers.bindDeclaredProperty(this, declaration, declaredProperty, accessModifier)
    }

    /** 把模板的存储字段绑定到当前实体。属性对象保留声明的可见性和显式访问器。 */
    internal fun bindStoredField(declaration: Var<*>, declaredProperty: Property?): PropertyVar {
        val key = declaration.identifier
        val accessor = EntityFieldAccessor(this, EntityTemplates.fieldPath(declaration))
        val field = declaration.type.buildUnConcrete(key)
        Property.copyFieldMetadata(declaration, field)
        field.parent = this
        StorageAccess.bindIncomingParameter(field)
        // 默认的 getter 和 setter 直接操作实体字段。显式访问器仍按模板声明调用。
        val getter = when (val declared = declaredProperty?.accessor) {
            is SimpleAccessor -> accessor
            else -> if (declaredProperty == null) accessor else declared
        }
        val setter = when {
            declaration.isConst || declaredProperty != null && declaredProperty.mutator == null -> null
            declaredProperty?.mutator != null && declaredProperty.mutator !is SimpleMutator -> declaredProperty.mutator
            else -> AnonymousNativeMutator { _, input ->
            if (accessor.write(field.type, input)) field else UnknownVar(key)
            }
        }
        val property = Property(key, getter, setter).apply {
            declaredParentTemplate = declaration.declaredParentTemplate
            accessModifier = declaredProperty?.accessModifier ?: declaration.accessModifier
            isStatic = false
        }
        return PropertyVar(property, field, this).also { Property.copyFieldMetadata(declaration, it) }
    }

    /** 从模板的实体方法中选择匹配重载，并返回调用方是否具备访问权限。 */
    override fun getMemberFunction(key: String, readOnlyArgs: List<Var<*>>, normalArgs: List<Var<*>>,
                                   accessModifier: Member.AccessModifier): MemberLookup<Function> {
        val candidates = refType.templateType.template.scope.getFunctionCandidates(key, Function.currFunction).filter { it.isEntityMember }
        val selection = ParameterMatcher.selectValues(candidates, key, readOnlyArgs, normalArgs)
        if (selection == ParameterMatcher.TypeSelection.Missing && !refType.templateType.template.scope.functions.containsKey(key))
            return super.getMemberFunction(key, readOnlyArgs, normalArgs, accessModifier)
        return ParameterMatcher.memberResult(key, selection) { accessModifier >= it.accessModifier }
    }

    /** 用语言类型关系检查隐式转换是否可用。 */
    override fun canImplicitCast(type: MCFPPType) = TypeRelations.resolveImplicitConversion(this.type, type) != null

    /** 转成普通实体目标时解析 UUID，其他允许的转换共用原绑定的类型视图。 */
    override fun implicitCast(type: MCFPPType): Var<*> {
        if (!canImplicitCast(type)) return buildCastErrorVar(type)
        if (type is MCFPPEntityType) return SelectorVar().also { target ->
            target.type = EntityTypes.all.firstOrNull { it.entityKinds == entityFacts.knownKinds } ?: type
            StorageAccess.updateEntityTarget(target, entityTargetOrNull())
        }
        return StorageAccess.view(this, type, diagnose = false)
    }
    /** 实体引用之间的显式转换要求两个模板存在继承关系。 */
    override fun canExplicitCast(type: MCFPPType): Boolean = type is MCFPPEntityRefType &&
        (this.type.isSubOf(type) || type.isSubOf(this.type))

    /** 创建同一实体引用的目标类型视图，并在类型不兼容时报告错误。 */
    override fun explicitCast(type: MCFPPType): Var<*> = if (canExplicitCast(type))
        StorageAccess.view(this, type, diagnose = false) else buildCastErrorVar(type)

    /** 创建保留类型和绑定的引用适配器副本。 */
    override fun clone(): EntityRefVar = EntityRefVar(refType, identifier).also { it.setAs(this) }

    /** 捕获当前实体引用供后续求值使用。 */
    override fun getTempVar(): SelectorVar = StorageAccess.capture(this) as EntityRefVar

    companion object {
        /** 建立实体方法的 this 绑定。rebindable 允许接收者在方法中重新赋值。 */
        internal fun receiver(type: MCFPPEntityRefType, rebindable: Boolean): EntityRefVar = EntityRefVar(type, "this").apply {
            val executor = NBTPath(EntitySource(SelectorVar(EntitySelector('s')))).memberIndex("UUID")
            // UUID 起源优化可直接引用当前执行者。需要让 this 可写时，先把 UUID 复制到栈帧。
            nbtPath = if (UUIDOrigin.enabled && !rebindable) executor else NBTPath.stack.intIndex(0).memberIndex("this")
            StorageAccess.bindIncomingParameter(this)
            if (UUIDOrigin.enabled && rebindable)
                Function.addCommand(top.mcfpp.command.Commands.dataSetFrom(nbtPath, executor))
        }
    }
}
