package top.mcfpp.model.scope

import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPType

interface IScopeWithOperator : IScope {

    fun addOperator(identifier: String, type: MCFPPType?, operator: Function, force: Boolean = false): Boolean

    fun removeOperator(identifier: String): MutableCollection<Function>?

    fun removeOperator(identifier: String, type: MCFPPType?): Function?

    fun getOperator(identifier: String, type: MCFPPType?): top.mcfpp.model.MemberLookup<Function>

    fun hasOperator(identifier: String, type: MCFPPType?):Boolean

    fun hasOperator(itf: Function): Boolean

    fun forEachOperator(operation: (Pair<String, Function>) -> Any?)
}
