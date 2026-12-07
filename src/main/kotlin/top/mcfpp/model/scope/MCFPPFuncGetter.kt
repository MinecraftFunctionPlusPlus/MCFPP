package top.mcfpp.model.scope

import top.mcfpp.core.lang.Var
import top.mcfpp.model.Member
import top.mcfpp.model.MemberLookup
import top.mcfpp.model.function.Function
import top.mcfpp.util.LogProcessor

/**
 * 获取函数用的visitor
 */
object MCFPPFuncGetter{

    /**
     * 获取成员函数
     *
     * @param curr 一个变量，用于从中选择函数
     * @param identifier 函数的名字
     * @param readOnlyArgs 函数的只读参数
     * @param normalArgs 函数的普通参数
     * @return
     */
    fun getFunction(
        curr: Var<*>,
        identifier: String,
        readOnlyArgs: List<Var<*>>,
        normalArgs: List<Var<*>>
    ): MemberLookup<Function> {
        val func = curr.getMemberFunction(identifier, readOnlyArgs, normalArgs, Member.AccessModifier.PUBLIC)
        val candidate = func.candidate ?: return func
        if (func is MemberLookup.Rejected) return func
        val owner = candidate.parentTemplate()
        val accessible = if (owner != null) {
            Function.currFunction.accessTo(owner) >= candidate.accessModifier
        } else {
            func.accessible
        }
        if (!accessible){
            LogProcessor.error("Cannot access member $identifier")
            return MemberLookup.Inaccessible(candidate)
        }
        return MemberLookup.Found(candidate)
    }
}
