package top.mcfpp.model.function

import top.mcfpp.Project
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.model.CanSelectMember

/** Error-recovery declaration used when compilation must preserve a function-shaped result. */
open class UnknownFunction(identifier: String, namespace: String = Project.currNamespace) :
    Function(identifier, namespace, context = null) {
    init {
        returnVar = UnknownVar("return")
    }

    override fun invoke(normalArgs: LinkedHashMap<String, Var<*>>, caller: CanSelectMember?): Var<*> {
        addComment("[Failed to compile]invoke unknown function $namespaceID")
        return returnVar
    }

    override fun toString(): String = "$identifier(${normalParamTypeList.joinToString(",")})"
}
