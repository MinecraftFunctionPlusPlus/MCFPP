package top.mcfpp.core.lang.entity

import top.mcfpp.model.MemberLookup
import top.mcfpp.model.withAccess

import top.mcfpp.core.lang.Var
import top.mcfpp.model.Member
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.util.LogProcessor

/**
 * 在一个实体 NBT 子树上查找声明的属性。例如 display.transform 用此视图继续绑定分量的 getter。
 */
internal class EntityPropertyView(
    /** 子属性共享的实体目标。 */
    val target: Var<*>,
    /** 视图根相对于实体的 NBT 路径，子属性的 MNI getter 在此基础上定位字段。 */
    val path: String,
    /** 声明子属性及其访问器的模板类型。 */
    private val viewType: MCFPPDataTemplateType,
) : Var<EntityPropertyView>() {
    init { type = viewType }

    /** 查找模板中的子属性，并把访问器绑定到当前视图。第二个返回值表示能否访问。 */
    override fun getMemberVar(key: String, accessModifier: Member.AccessModifier): MemberLookup<Var<*>> {
        val scope = viewType.template.scope
        val field = scope.getVar(key) ?: return null withAccess true
        return EntityMembers.bindDeclaredProperty(this, field, scope.getProperty(key), accessModifier)
    }

    /** 创建同一实体和路径的视图副本。 */
    override fun clone() = EntityPropertyView(target, path, viewType)

    /** 暂存属性链求值时保留原实体和路径。 */
    override fun getTempVar() = clone()

    /** 视图作为整体不可赋值。报告错误并返回占位视图。 */
    override fun doAssignedBy(b: Var<*>) = clone().apply {
        LogProcessor.error("Assign a property of the entity view '$type'")
        isError = true
    }
}
