package top.mcfpp.core.lang.entity

import top.mcfpp.model.MemberLookup
import top.mcfpp.model.withAccess

import top.mcfpp.core.lang.*
import top.mcfpp.analysis.MemberDescriptor
import top.mcfpp.lib.EntityFacts
import top.mcfpp.model.Member
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.property.Property
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.MCFPPEntityType
import top.mcfpp.type.MCFPPEntityRefType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.TypeCompositions
import top.mcfpp.util.StringHelper.toCamelCase

/** 提供实体模板、原版 NBT schema 和成员的查找入口，普通目标和作用域内借用的执行者共用这些规则。 */
internal object EntityMembers {
    /** 按接收者静态类型找实体模板。EntityRef 直接携带模板，原版实体类型按注册名查找。 */
    fun template(type: MCFPPType): DataTemplate? = when (type) {
        is MCFPPEntityRefType -> type.templateType.template
        is MCFPPEntityType -> type.entityName?.let {
            GlobalScope.getUnsolvedImportNamespace("mcfpp.minecraft.entity")?.scope?.getTemplate(it)
                ?.getType()?.also { template -> template.tryResolve() }?.template
        }
        else -> null
    }

    /** 为声明成员构造绑定到 receiver 的属性，并返回当前访问级别是否满足其权限。 */
    fun bindDeclaredProperty(receiver: Var<*>, declaration: Var<*>, property: Property?,
                             access: Member.AccessModifier): MemberLookup<Var<*>> {
        val descriptor = MemberDescriptor.of(declaration, property)
        val allowed = access >= descriptor.access
        // 有存储的模板字段由 EntityRefVar 绑定物理槽。计算属性保留声明上的 getter 和 setter。
        if (descriptor.backed) return (receiver as? EntityRefVar)?.bindStoredField(declaration, property) withAccess allowed
        val field = declaration.type.buildUnConcrete(declaration.identifier)
        Property.copyFieldMetadata(declaration, field)
        return PropertyVar(requireNotNull(property).clone(), field, receiver) withAccess allowed
    }

    /** 为实体的 dat 查找选择 schema。目标省略时只使用通用实体数据字段。 */
    fun data(target: EntityTargetAccess? = null): DataTemplate {
        val base = SelectorVar.declarationData(MCFPPEntityType.NormalSelector)
        val kind = target?.entityFacts?.knownKinds?.singleOrNull()
        kind?.let(::schemaForKind)?.let(base::extends)
        return base
    }

    private fun schema(name: String): DataTemplate? =
        GlobalScope.getUnsolvedImportNamespace("mcfpp.minecraft.entity")?.scope?.getTemplate(name)?.getType()
            ?.also { it.tryResolve() }?.template

    private fun schemaForKind(kind: String): DataTemplate? =
        kind.takeIf { it.startsWith("minecraft:") }?.substringAfter(':')?.toCamelCase(true)
            ?.let { schema(it + "Data") }

    /** A union retains every known layout so projections require agreement across all possible targets. */
    fun schemaForFacts(facts: EntityFacts?): MCFPPType {
        val common = schema("EntityData") ?: SelectorVar.declarationData(MCFPPEntityType.NormalSelector)
        val kinds = facts?.knownKinds ?: setOf("minecraft:player").takeIf { facts?.playersOnly == true }.orEmpty()
        if (kinds.isEmpty()) return common.getType()
        val commonType = common.getType()
        val layouts = kinds.map { kind ->
            val specific = schemaForKind(kind)?.getType() ?: commonType
            if (specific.isSubOf(commonType)) specific else top.mcfpp.type.MCFPPIntersectionType(listOf(commonType, specific))
        }
        return TypeCompositions.deferUnion(layouts.distinctBy { it.typeId })
    }

    fun facts(type: MCFPPType, value: EntityFacts?): EntityFacts? {
        if (type is MCFPPEntityRefType) {
            val kind = EntityTemplates.kind(type.templateType.template)
            return EntityFacts(1, kind == "minecraft:player", kind?.let(::setOf))
        }
        return (type as? MCFPPEntityType)?.entityKinds?.let {
            EntityFacts(value?.upperBound, it == setOf("minecraft:player"), it)
        } ?: value
    }

    /** 查找实体属性、dat 和 score 入口，或绑定接收者支持的选择器成员。 */
    fun member(receiver: Var<*>, key: String, access: Member.AccessModifier): MemberLookup<Var<*>> {
        val template = template(receiver.type)
        val declaration = template?.scope?.getVar(key)
        if (declaration?.isEntityMember == true) {
            val property = template.scope.getProperty(key)
            if (!MemberDescriptor.of(declaration, property).backed)
                return bindDeclaredProperty(receiver, declaration, property, access)
        }
        // score 先保存目标，等下标选定后再创建引用。
        val target = receiver as EntityTargetAccess
        if (key == "score") return EntityDataAddress.scores(receiver) withAccess true
        val schema = SelectorVar.declarationData(MCFPPEntityType.NormalSelector)
        schema.scope.getProperty(key)?.let { return PropertyVar(it, Void, receiver) withAccess (access >= it.accessModifier) }
        val value = schema.scope.getVar(key)
        if (value is SelectorVar.SelectorParamMap && receiver is SelectorVar) {
            value.selector = receiver
            return value withAccess true
        }
        return null withAccess true
    }
}
