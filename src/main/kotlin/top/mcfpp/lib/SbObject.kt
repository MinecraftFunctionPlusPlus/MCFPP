package top.mcfpp.lib

import top.mcfpp.compiler.CompilationSession
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.util.StringHelper.toSnakeCase
import java.io.Serializable
import java.util.*

/**
 * 一个计分板对象。
 *
 * @constructor 创建一个记分板，它有指定的名字，准则以及显示名称
 */
class SbObject(name: String, rule: String, var display: ListChatComponent?): Serializable {

    /**
     * 记分板的id
     */
    var name: String

    /**
     * 记分板的准则
     */
    var criterion: String

    /**
     * 创建一个记分板，它有指定的名字和准则
     */
    constructor(name: String, rule: String) : this(name, rule, null)

    /**
     * 创建一个记分板，它有指定的名字，且准则默认为dummy
     */
    constructor(name: String) : this(name, "dummy", null)

    init {
        this.name = name.toSnakeCase()
        this.criterion = rule.lowercase(Locale.getDefault())
        if(!GlobalScope.scoreboards.containsKey(this.name)){
            GlobalScope.scoreboards[this.name] = this
        }
    }

    @Override
    override fun toString(): String {
        return name
    }

    @Override
    override fun equals(other: Any?): Boolean {
        return other is SbObject && name == other.name
    }

    override fun hashCode(): Int {
        return name.hashCode()
    }

    companion object {
        private fun builtin(name: String): SbObject =
            CompilationSession.currentState.globalScope.defaultScoreboards.getOrPut(name) { SbObject(name) }

        /**
         * mcfpp默认的计分板变量
         */
        val MCFPP_default: SbObject get() = builtin("mcfpp_default")
        val MCFPP_boolean: SbObject get() = builtin("mcfpp_boolean")

        val MCFPP_INIT: SbObject get() = builtin("mcfpp_init")
        val MCFPP_TEMP: SbObject get() = builtin("mcfpp_temp")
        val MCFPP_POINTER_COUNTER: SbObject get() = builtin("mcfpp_pointer_counter")

        val MCS_float_sign: SbObject get() = builtin("mcs_float_sign")
        val MCS_float_int0: SbObject get() = builtin("mcs_float_int0")
        val MCS_float_int1: SbObject get() = builtin("mcs_float_int1")
        val MCS_float_exp: SbObject get() = builtin("mcs_float_exp")
        val Math_float_sign: SbObject get() = builtin("float_sign")
        val Math_float_int0: SbObject get() = builtin("float_int0")
        val Math_float_int1: SbObject get() = builtin("float_int1")
        val Math_float_exp: SbObject get() = builtin("float_exp")
        val Math_int: SbObject get() = builtin("int")
    }
}
