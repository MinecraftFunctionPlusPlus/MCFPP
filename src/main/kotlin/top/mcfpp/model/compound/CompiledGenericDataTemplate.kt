package top.mcfpp.model.compound

import top.mcfpp.Project
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.core.lang.Var
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.MCFPPGenericDataTemplateType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.TypeId
class DataTemplateParam(

    /**
     * 参数类型标识符
     */
    var typeIdentifier: String,

    /**
     * 参数的名字
     */
    var identifier: String,

    /**
     * 参数类型在首次 prepareHeader 后解析；从库恢复的参数已保存该类型。
     */
    var type: MCFPPType? = null,

    /**
     * 协变，逆变和不变
     */
    val variance: DeclarationVariance = DeclarationVariance.INVARIANT
)

enum class DeclarationVariance { INVARIANT, OUT, IN }

open class CompiledGenericDataTemplate(
    identifier: String,
    namespace: String = Project.currNamespace,
    var originTemplate: GenericDataTemplate,
    args: List<Var<*>>,
    argumentValues: List<CompilerValue>
) : DataTemplate(identifier, namespace) {
    init { document = originTemplate.document.copy() }

    val args: List<Var<*>>
        get() = originTemplate.readOnlyParams.map { parameter ->
            requireNotNull(scope.getVar(parameter.identifier)) { "Missing readonly binding '${parameter.identifier}'" }
        }
    protected val identity = TypeId.Specialized(
        originTemplate.nominalIdentity,
        argumentValues
    )

    internal override val inheritanceIdentity: TypeId
        get() = identity

    override val nominalIdentity: TypeId
        get() = identity

    override fun getType(): MCFPPDataTemplateType {
        val t = super.getType()
        return MCFPPGenericDataTemplateType(t.template, t.parentType, identity)
    }
}
