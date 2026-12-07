package top.mcfpp.type

import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.util.LogProcessor
import kotlin.reflect.KClass

class MCFPPNotCompiledGenericType(val type: KClass<out MCFPPType>): MCFPPType() {

    override val typeId: TypeId = TypeId.Builtin("constructor:" + when (type) {
        MCFPPListType::class -> "list"
        MCFPPDictType::class -> "dict"
        MCFPPMapType::class -> "map"
        MCFPPImmutableListType::class -> "ImmutableList"
        MCFPPNBTViewType::class -> "NBTView"
        MCFPPNBTRefType::class -> "NBTRef"
        MCFPPEntityRefType::class -> "EntityRef"
        else -> error("Unregistered type constructor: $type")
    })

    override val isValueType: Boolean get() = false

    override val typeName: String
        get() = type.simpleName!!

    fun compile(vararg args: MCFPPType): MCFPPType {
        return type.constructors.first().call(*args)
    }

    override fun build(identifier: String, value: Any?): Var<*> {
        LogProcessor.error("Missing readonly parameter(s) for type: $typeName")
        return UnknownVar(identifier)
    }


    override fun buildUnConcrete(identifier: String): Var<*> {
        LogProcessor.error("Missing readonly parameter(s) for type: $typeName")
        return UnknownVar(identifier)
    }

}
