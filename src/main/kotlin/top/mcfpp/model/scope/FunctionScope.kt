package top.mcfpp.model.scope

import top.mcfpp.model.MemberLookup
import top.mcfpp.model.withAccess

import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.model.compound.ObjectDataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPType

/**
 * 一个函数的域。储存了这个函数中的变量
 *
 * @constructor Create empty Function field
 */
open class FunctionScope : SimpleScopeWithVar, SimpleScopeWithType {

    override var parent: ArrayList<IScope?> = ArrayList()

    val fieldVarSet = HashSet<String>()

    override val fieldTypeSet = HashSet<String>()

    /**
     * 变量
     */
    override val vars: LinkedHashMap<String, Var<*>> = LinkedHashMap()

    /**
     * 类型
     */
    override val types : HashMap<String, MCFPPType> = HashMap()

    /**
     * 创建一个域，并指定它的父级
     * @param parent 父级域。若没有则设置为null
     */
    constructor(parent: IScope?) {
        this.parent.add(parent)
    }

    constructor(parents: List<IScope?>){
        this.parent.addAll(parents)
    }


    //region Var
    /**
     * 向此域中添加一个新的变量键值对。如果已存在此对象，将不会进行覆盖。
     * @param key 变量的标识符
     * @param var 变量的对象
     * @return 如果域中已经存在此对象，则返回false，否则返回true。
     */
    override fun putVar(key: String, `var`: Var<*>, forced: Boolean): Boolean {
        fieldVarSet.add(key)
        if(forced){
            `var`.bindDeclaration(key, vars[key])
            vars[key] = `var`
            return true
        }
        return if (vars.containsKey(key)) {
            false
        } else {
            `var`.bindDeclaration(key)
            vars[key] = `var`
            true
        }
    }

    fun replaceVar(key: String, `var`: Var<*>): Boolean {
        return if (vars.containsKey(key)) {
            `var`.bindDeclaration(key, vars[key])
            vars[key] = `var`
            true
        } else {
            false
        }
    }

    /**
     * 从域中取出一个变量。如果此域中没有，则从父域中寻找。
     * @param key 变量的标识符
     * @return 变量的对象。若不存在，则返回null。
     */
    override fun getVar(key: String): Var<*>? {
        val re = vars[key]
        if (re != null) {
            re.stackIndex = 0
            return re
        }
        val p = parent.getOrNull(0)
        return if (p is IScopeWithVar) {
            p.getVar(key)
        } else null
    }

    fun getVar(key: String, caller: Function): MemberLookup<Var<*>> {
        val value = getVar(key)
        var source: IScope? = this
        while (source is FunctionScope) {
            if (source.vars.containsKey(key)) return value withAccess true
            source = source.parent.firstOrNull()
        }
        if (source is CompoundDataScope) {
            val declaration = value ?: source.getVar(key) ?: return value withAccess true
            val property = source.getProperty(key)
            val owner = if (property != null) property.declaredParentTemplate else declaration.declaredParentTemplate
            val access = property?.accessModifier ?: declaration.accessModifier
            if (owner != null && owner !is ObjectDataTemplate && !declaration.isStatic) {
                val receiver = getVar("this")
                if (receiver != null) {
                    if (caller.accessTo(owner) < access) return value withAccess false
                    return receiver.getMemberVar(key, caller)
                }
            }
            if (value != null && owner != null) return value withAccess (caller.accessTo(owner) >= access)
        }
        return value withAccess true
    }

    override val allVars: Collection<Var<*>>
        /**
         * 获取此域中的全部变量。不会从父域搜索。
         * @return 一个包含了此域全部变量的集合。
         */
        get() = vars.values

    /**
     * 域中是否包含某个变量
     * @param id 变量名
     * @return 如果包含则返回true，否则返回false
     */
    override fun containVar(id: String): Boolean {
        return vars.containsKey(id)
    }

    /**
     * 移除域中的某个变量
     *
     * @param id 变量名
     * @return 若变量存在，则返回被移除的变量，否则返回空
     */
    override fun removeVar(id : String): Var<*>?{
        fieldVarSet.remove(id)
        return vars.remove(id)
    }

    fun clearVar(){
        fieldVarSet.clear()
        vars.clear()
    }

    override fun forEachVar(action: (Var<*>) -> Unit) {
        for (v in vars.values){
            action(v)
        }
    }

    override fun putType(key: String, type: MCFPPType, forced: Boolean): Boolean {
        fieldTypeSet.add(key)
        if(forced){
            types[key] = type
            return true
        }
        return if (types.containsKey(key)) {
            false
        } else {
            types[key] = type
            true
        }
    }

    override fun getType(key: String): MCFPPType? = types[key]
        ?: parent.filterIsInstance<IScopeWithType>().firstNotNullOfOrNull { it.getType(key) }

    override fun containType(id: String): Boolean {
        return types.containsKey(id) || parent.filterIsInstance<IScopeWithType>().any { it.containType(id) }
    }

    override fun removeType(id: String): MCFPPType? {
        return types.remove(id)
    }

    override fun forEachType(action: (MCFPPType) -> Any?) {
        for (t in types.values){
            action(t)
        }
    }

    override val allTypes: Collection<MCFPPType>
        get() = types.values

    open fun clone(): FunctionScope {
        return clone(this)
    }

    companion object{
        /**
         * 复制一个域。
         * @param functionField 原来的域
         */
        fun clone(functionField: FunctionScope): FunctionScope {
            val newFunctionField = FunctionScope(functionField.parent)
            //变量复制
            for (key in functionField.vars.keys) {
                val `var`: Var<*>? = functionField.vars[key]
                newFunctionField.vars[key] = `var`!!.clone()
            }
            newFunctionField.fieldVarSet.addAll(functionField.fieldVarSet)
            //类型复制
            for (key in functionField.types.keys) {
                val type = functionField.types[key]
                newFunctionField.types[key] = type!!
            }
            newFunctionField.fieldTypeSet.addAll(functionField.fieldTypeSet)
            return newFunctionField
        }
    }

//endregion
}
