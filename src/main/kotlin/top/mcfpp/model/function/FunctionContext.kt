package top.mcfpp.model.function

import top.mcfpp.command.*
import top.mcfpp.model.*
import top.mcfpp.type.*
import java.io.Serializable

/**
 * 描述一个函数执行的上下文。函数执行的上下文包括函数的执行者，执行坐标等。
 */
class FunctionContext: Serializable{
    var caller: CanSelectMember? = null
}
