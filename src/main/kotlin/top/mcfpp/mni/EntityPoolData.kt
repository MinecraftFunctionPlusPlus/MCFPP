package top.mcfpp.mni

import top.mcfpp.Project
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.annotations.MNIFunction
import top.mcfpp.api.resources.MinecraftNames
import top.mcfpp.backend.UUIDOrigin
import top.mcfpp.command.Command
import top.mcfpp.core.lang.Pos3Var
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.Void
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.core.lang.context.ContextEntryOperations
import top.mcfpp.core.lang.context.ExecutionContextVar
import top.mcfpp.core.lang.entity.EntityRefVar
import top.mcfpp.core.lang.entity.EntityTargetAccess
import top.mcfpp.core.lang.pool.PoolLayout
import top.mcfpp.core.lang.pool.PoolRuntime
import top.mcfpp.core.lang.pool.PoolTypes
import top.mcfpp.model.Member
import top.mcfpp.util.LogProcessor

object EntityPoolFactory {
    @top.mcfpp.mni.annotation.NoExternalWrites
    @JvmStatic
    @MNIFunction(readOnlyParams = ["type", "type"], normalParams = ["string"], returnType = "EntityPool<T, S>")
    fun create(context: NativeCallContext) = EntityPoolData.operation(context) {
        val id = (PoolTypes.payload(argumentSnapshot(2)) as? CompilerValue.Text)?.value
            ?: throw ContextAccessException("EntityPool ID must be a compile-time string")
        val types = PoolTypes.pool(declaredReturnType)
            ?: throw ContextAccessException("EntityPool expects an entity template and a storable data template")
        val layout = PoolLayout(id, types[0], types[1])
        StorageAccess.literal(declaredReturnType, CompilerValue.Record(mapOf("id" to CompilerValue.Text(layout.id))))
    }
}

@top.mcfpp.mni.annotation.NoExternalWrites
object EntityPoolData {
    private const val receiver = "mcfpp.minecraft.entity:EntityPool<T, S>"
    private const val registration = "mcfpp.minecraft.entity:PoolRegistration"
    /** Initializes or reopens the pool at the specified carrier position. */
    @JvmStatic
    @MNIFunction(caller = receiver, genericType = ["T", "S"], normalParams = ["mcfpp.minecraft.resource:Dimension", "pos3"],
        parameterNames = ["dimension", "position"], returnType = "bool")
    fun init(context: NativeCallContext) = operation(context) {
        val dimension = ContextEntryOperations.knownResourceId(argumentSnapshot(0))
            ?.takeIf(MinecraftNames::isQualifiedResource)
            ?: throw ContextAccessException("EntityPool.init requires a known dimension")
        val position = argument(1) as? Pos3Var ?: throw ContextAccessException("EntityPool.init requires an absolute position")
        if (position.value.any { it.prefix.isNotEmpty() || !it.number.toDouble().isFinite() })
            throw ContextAccessException("EntityPool.init requires an absolute finite position")
        runtime().initialize(dimension, position.toCommandPart().toString(), discardResult)
    }

    /** Registers one task and returns its handle if the target is available. */
    @JvmStatic
    @MNIFunction(caller = receiver, genericType = ["T", "S"], normalParams = ["EntityRef<T>", "S"],
        parameterNames = ["target", "initialState"], returnType = registration)
    fun add(context: NativeCallContext) = operation(context) { register(argument(0)) }

    /** Registers one task for the current entity context. */
    @JvmStatic
    @MNIFunction(caller = receiver, genericType = ["T", "S"], identifier = "add", normalParams = ["EntityContext", "S"],
        parameterNames = ["target", "initialState"], returnType = registration)
    fun addContext(context: NativeCallContext) = operation(context) {
        val target = (argument(0) as? ExecutionContextVar)?.getMemberVar("executor", Member.AccessModifier.PUBLIC)?.candidate
            ?: throw ContextAccessException("EntityPool.add requires a bound entity context")
        register(target)
    }

    /** Cancels the task associated with the handle. */
    @JvmStatic
    @MNIFunction(caller = receiver, genericType = ["T", "S"], normalParams = ["mcfpp.minecraft.entity:PoolHandle"],
        parameterNames = ["handle"], returnType = "bool")
    fun remove(context: NativeCallContext) = operation(context) {
        val pool = runtime()
        pool.lookup(argument(0), discardResult, pool::removeCurrent)
    }

    private fun NativeCallContext.register(target: Var<*>): Var<*> {
        val pool = runtime()
        val entity = target as? EntityTargetAccess ?: throw ContextAccessException("EntityPool.add requires one entity")
        return pool.register(argument(1), declaredReturnType.takeUnless { discardResult }) { call ->
            fun executeAs(resolved: Command): Command =
                if (resolved.toString() == "@s") call else Command("execute as").build(resolved).build("run").build(call)

            if (target is EntityRefVar) target.access(::executeAs) else executeAs(entity.toEntityTargetCommand())
        }
    }

    private fun NativeCallContext.runtime() = PoolRuntime(PoolTypes.descriptor(receiverValue()))

    internal fun requireTarget() {
        if (!UUIDOrigin.enabled)
            throw ContextAccessException("EntityPool is supported on Minecraft 26.2 and 26.3, found ${Project.config.version}")
    }

    internal fun operation(context: NativeCallContext, action: NativeCallContext.() -> Var<*>) {
        context.function.runInFunction {
            try {
                requireTarget()
                val result = context.action()
                if (context.discardResult && result === Void) context.omitResult()
                else context.publishResult(result)
            } catch (failure: ContextAccessException) {
                LogProcessor.error(failure.message.orEmpty())
            }
        }
    }
}

@top.mcfpp.mni.annotation.NoExternalWrites
object PoolEntryData {
    private const val receiver = "mcfpp.minecraft.entity:PoolEntry<T, S>"

    /** Cancels this entry. */
    @JvmStatic
    @MNIFunction(caller = receiver, genericType = ["T", "S"], returnType = "void")
    fun remove(context: NativeCallContext) = EntityPoolData.operation(context) {
        val slot = top.mcfpp.core.lang.pool.PoolCallbacks.entrySlot(receiverValue())
            ?: throw ContextAccessException("Pool entry requires an active callback")
        slot.inSlot { PoolRuntime(slot.layout).removeCurrent() }
        Void
    }
}
