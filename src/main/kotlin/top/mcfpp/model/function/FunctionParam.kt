package top.mcfpp.model.function

import top.mcfpp.antlr.mcfppParser
import top.mcfpp.core.lang.Var
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.scope.SimpleScopeWithType
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPConcreteType
import top.mcfpp.type.MCFPPGenericParamType
import top.mcfpp.type.MCFPPType
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TextTranslator
import top.mcfpp.util.TextTranslator.translate

/**
 * 函数的参数。用于函数声明的时候。
 */
class FunctionParam(

    /**
     * 参数类型
     */
    var type : MCFPPType,
    /**
     * 参数的名字
     */
    var identifier: String,

    /**
     * 属于哪个函数
     */
    val function: Function,

    /**
     * 是否有缺省值
     */
    var hasDefault: Boolean = false,

    /**
     *
     */
    var isReadOnly: Boolean = false,

    /**
     * 参数是否可空（允许传入 null 或缺失变量）
     */
    var nullable: Boolean = false
) {

    var typeName: String = type.toString()

    var resourceKind: String? = null

    var defaultValue: top.mcfpp.analysis.CompilerValue? = null
    var defaultTypes: Map<top.mcfpp.type.TypeId, MCFPPType> = emptyMap()
    var defaultVar: Var<*>?
        get() = defaultValue?.let { value ->
            if (value == top.mcfpp.analysis.CompilerValue.NullValue) return@let top.mcfpp.core.lang.Null
            val types = defaultTypes.toMutableMap().apply { putIfAbsent(type.typeId, type) }
            MCFPPType.registerSnapshotTypes(value, types)
            val sourceId = (value as? top.mcfpp.analysis.CompilerValue.Typed)?.type
            val sourceType = sourceId?.let { types[it] ?: MCFPPType.resolveTypeId(it) } ?: type
            top.mcfpp.analysis.StorageAccess.restore(sourceType, value, identifier, types)
        }
        set(value) {
            if (value === top.mcfpp.core.lang.Null) {
                defaultValue = top.mcfpp.analysis.CompilerValue.NullValue
                defaultTypes = emptyMap()
                return
            }
            defaultValue = value?.let(top.mcfpp.analysis.StorageAccess::snapshot)
            defaultTypes = value?.let {
                top.mcfpp.analysis.StorageAccess.boundTypes(it) + (it.type.typeId to it.type)
            }.orEmpty()
        }
    var defaultContext: org.antlr.v4.runtime.ParserRuleContext? = null
    @Transient var defaultBodyHandle: BodyHandle? = null

    fun defaultSyntax(): org.antlr.v4.runtime.ParserRuleContext? {
        val handle = defaultBodyHandle ?: return defaultContext
        val bound = handle.repository.body(handle)
        val root = bound.root as? top.mcfpp.library.syntax.Expression
            ?: throw IllegalStateException("LIB_BODY_UNSUPPORTED: Parameter default is not an expression")
        val projection = top.mcfpp.library.compiler.CurrentSyntaxProjection(bound.bindings, bound.declarations)
        val context = projection.defaultValue(root)
        handle.repository.registerProjection(handle, projection, context)
        return context
    }

    fun buildVar(): Var<*>{
        if (type is top.mcfpp.type.UnresolvedType || type is MCFPPGenericParamType)
            return top.mcfpp.core.lang.UnknownVar(identifier, this@FunctionParam.type).also { it.nullable = nullable }
        val qwq = type.buildUnConcrete(identifier, function)
        qwq.nullable = nullable
        qwq.nbtPath = NBTPath.getNormalStackPath(qwq)
        return qwq
    }

    override fun toString(): String {
        val suffix = if (nullable) "?" else ""
        return if (isReadOnly && type == MCFPPConcreteType.Type) identifier else "$identifier: $type$suffix"
    }

    companion object {

        /**
         * 是否是给定类型的子类型
         *
         * @param subType 子类型
         * @param parentType 父类型
         * @return
         */

        fun isSubOf(subType: MCFPPType, parentType: MCFPPType): Boolean{
            return top.mcfpp.type.TypeRelations.resolveImplicitConversion(subType, parentType) != null
        }

        /**
         * 将一个变量列表转换为对应的字符串列表
         * @param args 参数列表
         * @return 它的字符串列表
         */
        fun getArgTypeNames(args: ArrayList<Var<*>>): ArrayList<String> {
            val qwq: ArrayList<String> = ArrayList()
            for (arg in args) {
                qwq.add(arg.type.simpleName)
            }
            return qwq
        }

        fun getArgTypes(args: ArrayList<Var<*>>) : ArrayList<MCFPPType>{
            val qwq: ArrayList<MCFPPType> = ArrayList()
            for (arg in args){
                qwq.add(arg.type)
            }
            return qwq
        }

        fun parseReadonlyAndNormalParamTypes(params: mcfppParser.FunctionParamsContext): Pair<ArrayList<MCFPPType>,ArrayList<MCFPPType>>{
            val r = ArrayList<MCFPPType>()
            val n = ArrayList<MCFPPType>()
            val typeScope = SimpleScopeWithType.getTypeScope().apply { parent.add(top.mcfpp.io.MCFPPFile.currFile?.field) }
            //解析只读参数
            params.readOnlyParams()?.let {
                for (param in it.readOnlyParameterList()?.readOnlyParameter()?: emptyList()) {
                    val typeName = top.mcfpp.antlr.ReadonlyParamsDeclarationSyntax.readonlyTypeName(param)
                    val type = MCFPPType.parseFromString(typeName, typeScope)?: run {
                        LogProcessor.error(TextTranslator.INVALID_TYPE_ERROR.translate(typeName))
                        MCFPPBaseType.Any
                    }
                    r.add(type)
                    if(type == MCFPPConcreteType.Type){
                        val name = top.mcfpp.antlr.ReadonlyParamsDeclarationSyntax.readonlyParameterName(param)
                        typeScope.putType(name, MCFPPGenericParamType(name, arrayListOf(MCFPPBaseType.Any)))
                    }
                }
            }
            for (param in (params.normalParams().parameterList()?.parameter()?: emptyList())) {
                n.add(MCFPPType.parseFromString(param.type().text, typeScope)?: run {
                    LogProcessor.error(TextTranslator.INVALID_TYPE_ERROR.translate(param.type().text))
                    MCFPPBaseType.Any
                })
            }
            return r to n
        }

        fun parseNormalParamTypes(params: mcfppParser.NormalParamsContext): ArrayList<MCFPPType>{
            val n = ArrayList<MCFPPType>()
            val typeScope = SimpleScopeWithType.getTypeScope().apply { parent.add(top.mcfpp.io.MCFPPFile.currFile?.field) }
            for (param in (params.parameterList()?.parameter()?: emptyList())) {
                n.add(MCFPPType.parseFromString(param.type().text, typeScope)?: run {
                    LogProcessor.error(TextTranslator.INVALID_TYPE_ERROR.translate(param.type().text))
                    MCFPPBaseType.Any
                })
            }
            return n
        }

        fun ArrayList<MCFPPType>.typeToStringList(): ArrayList<String> {
            val qwq: ArrayList<String> = ArrayList()
            for (param in this) {
                qwq.add(param.toString())
            }
            return qwq
        }

        /**
         * 将一个参数列表转换为对应的字符串列表
         * @return 它的字符串列表
         */
        fun ArrayList<FunctionParam>.paramToStringList(): ArrayList<String> {
            val qwq: ArrayList<String> = ArrayList()
            for (param in this) {
                qwq.add(param.typeName)
            }
            return qwq
        }
    }
}
