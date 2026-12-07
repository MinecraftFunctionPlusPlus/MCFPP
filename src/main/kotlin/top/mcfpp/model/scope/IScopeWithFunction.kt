package top.mcfpp.model.scope

import top.mcfpp.core.lang.Var
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.ParameterMatcher
import top.mcfpp.model.MemberLookup

interface IScopeWithFunction: IScope {

    /**
     * 根据所给的函数名和参数获取一个函数
     * @param key 函数名
     * @param normalArgs 参数类型
     * @return 匹配的函数、缺失或歧义结果。
     */
    fun getFunction(key: String, readOnlyArgs: List<Var<*>>, normalArgs: List<Var<*>>): MemberLookup<Function> =
        ParameterMatcher.memberResult(key, resolveFunction(key, readOnlyArgs, normalArgs))

    fun resolveFunction(key: String, readOnlyArgs: List<Var<*>>, normalArgs: List<Var<*>>): ParameterMatcher.TypeSelection

    /**
     * 添加一个函数
     *
     * @param function
     */
    fun addFunction(function: Function, force: Boolean): Boolean

    /**
     * 这个域中是否有这个函数
     *
     * @param function
     * @return
     */
    fun hasFunction(function: Function, considerParent: Boolean = true): Boolean

    fun forEachFunction(operation: (Function) -> Any?)

    fun removeFunction(function: Function)
}
