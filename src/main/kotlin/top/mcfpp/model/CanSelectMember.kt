package top.mcfpp.model

import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.PropertyVar
import top.mcfpp.model.function.Function

/**
 * 实现此抽象类即代表这个Kotlin类所代表的mcfpp数据结构能够被访问成员。
 * 在mcfpp中，成员的访问通常通过`.`运算符完成。最常见的可以访问成员的结构便是类，其次也包含了结构体和部分基本类型。
 *
 */
interface CanSelectMember{

    /**
     * 根据标识符获取一个成员。
     *
     * @param key 成员的mcfpp标识符
     * @param accessModifier 访问者的访问权限
     * @return The member lookup result, including missing, inaccessible and rejected members.
     */
    fun getMemberVar(key: String, accessModifier: Member.AccessModifier): MemberLookup<Var<*>>

    fun getMemberVar(key: String, function: Function): MemberLookup<Var<*>> {
        val selected = getMemberVar(key, Member.AccessModifier.PUBLIC)
        val candidate = selected.candidate ?: return selected
        if (selected is MemberLookup.Rejected) return selected
        val owner = if (candidate is PropertyVar) candidate.property.declaredParentTemplate
            else candidate.declaredParentTemplate
        val access = if (candidate is PropertyVar) candidate.property.accessModifier else candidate.accessModifier
        return if (owner == null) selected else candidate withAccess (function.accessTo(owner) >= access)
    }

    /**
     * 根据方法标识符和方法的参数列表获取一个方法。如果没有这个方法，则返回null
     *
     * @param key 成员方法的标识符
     * @param readOnlyArgs 成员方法的只读参数
     * @param normalArgs 成员方法的普通参数
     * @param accessModifier 访问者的访问权限
     * @return The member lookup result, including missing, inaccessible and rejected members.
     */
    fun getMemberFunction(key: String, readOnlyArgs: List<Var<*>>, normalArgs: List<Var<*>>, accessModifier: Member.AccessModifier): MemberLookup<Function>

    /**
     * 某函数能对此变量/域的访问权限
     * @param function 访问者函数
     * @return Access available to the given function.
     */
    fun getAccess(function: Function): Member.AccessModifier

    /**
     * 替换成员变量
     *
     * @param v 新的成员变量
     */
    fun replaceMemberVar(v: Var<*>)

    /**
     * @param member 更改之后的成员变量
     *
     * 当成员变量发生变化时，会调用此方法
     */
    fun onMemberVarChanged(member: Var<*>) {}
}
