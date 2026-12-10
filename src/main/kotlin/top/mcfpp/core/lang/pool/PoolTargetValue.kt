package top.mcfpp.core.lang.pool

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.command.Command
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.core.lang.context.ContextBorrowPayload
import top.mcfpp.core.lang.context.ContextRuntime
import top.mcfpp.core.lang.context.ContextScope
import top.mcfpp.core.lang.context.ExecutionContext
import top.mcfpp.core.lang.context.ScopedContextVar
import top.mcfpp.core.lang.entity.EntityRefVar
import top.mcfpp.core.lang.entity.EntityTargetAccess
import top.mcfpp.model.Member
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPEntityRefType
import top.mcfpp.type.MCFPPType

internal data class PoolTargetPayload(override val owner: ExecutionContext, val type: MCFPPEntityRefType) :
    ContextBorrowPayload.CustomPayload() {
    override val encoder get() = ContextRuntime
    override val kind get() = "pool-target"
    override val borrowType get() = type
    override fun asExecutor() = Executor(owner.executor, encoder)
    override fun adapter(name: String, type: MCFPPType): ScopedContextVar<*> {
        if (type != this.type) throw ContextAccessException("Pool target cannot be erased or stored as '$type'")
        return PoolTargetValue(name, this.type, owner)
    }
}

internal class PoolTargetValue(name: String, private val referenceType: MCFPPEntityRefType, val context: ExecutionContext)
    : ScopedContextVar<PoolTargetValue>(name, referenceType), EntityTargetAccess {
    override val contextScope get() = context.scope
    override val entityFacts get() = context.executorFacts

    override fun requireUsableIn(scope: ContextScope) = context.requireUsableIn(scope)
    override fun borrowPayload() = PoolTargetPayload(context, referenceType)
    override fun clone() = PoolTargetValue(identifier, referenceType, context)
    override fun toEntityTargetCommand(): Command = ContextRuntime.executor(context.executor)
    override fun toCommandPart() = toEntityTargetCommand()

    override fun getMemberVar(key: String, accessModifier: Member.AccessModifier) =
        reference().getMemberVar(key, accessModifier)

    override fun getMemberFunction(key: String, readOnlyArgs: List<Var<*>>, normalArgs: List<Var<*>>,
                                   accessModifier: Member.AccessModifier) =
        reference().getMemberFunction(key, readOnlyArgs, normalArgs, accessModifier)

    private fun reference(): EntityRefVar {
        requireBoundScope()
        val target = toEntityTargetCommand()
        if (target.toString() == "@s") return EntityRefVar.receiver(referenceType, rebindable = false)
        val result = temporary(referenceType) as EntityRefVar
        Function.addCommands(Command("data modify").build(result.nbtPath.toCommandPart())
            .build("set from entity").build(target).build("UUID").buildMacroFunction())
        return StorageAccess.publishNbt(result)
    }
}
