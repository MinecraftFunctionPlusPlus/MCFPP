package top.mcfpp.core.lang.ref

import top.mcfpp.analysis.Effect
import top.mcfpp.analysis.EffectAnalysis
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.ReferenceCommands
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.core.lang.context.ContextBorrowing
import top.mcfpp.core.lang.nbt.NBTBasedData
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPNBTRefType
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool

/** 实现 NBTRef 专有的删除和地址间复制，复用公共地址派发和别名同步。 */
internal object ReferenceNbtMutations {
    /** 删除显式 NBT 地址的标签。声明式实体属性只能按字段策略更新。 */
    fun remove(reference: Var<*>) = report {
        EntityNbtField.requirePolicyIntact(reference)?.let { throw ContextAccessException(it) }
        checkAddress(reference)
        if (EntityNbtField.from(reference) != null)
            throw ContextAccessException("remove requires an explicit NBT address. Use nbtEntityRef for raw entity NBT")
        val address = capture(reference)
        val descriptor = ReferenceValues.descriptor(address)
        mutate(descriptor) {
            if (descriptor == null) ReferenceAccess.removeDynamic(address)
            else ReferenceAccess.emitKnown(address, descriptor) { target ->
                ReferenceCommands.remove(address, descriptor.kind, target, multiple(address, descriptor))
            }
        }
    }

    /** 从同类型且可读的引用复制。源缺失时保留目标原值。 */
    fun copyFrom(destination: Var<*>, source: Var<*>) = report {
        EntityNbtField.requirePolicyIntact(destination)?.let { throw ContextAccessException(it) }
        val type = checkAddress(destination)
        if (checkAddress(source) != type)
            throw ContextAccessException("copyFrom requires NBT references with the same stored type")
        ReferenceAccess.requireReadable(source)
        val output = capture(destination)
        val input = capture(source)
        val to = ReferenceValues.descriptor(output)
        val from = ReferenceValues.descriptor(input)
        val projected = EntityNbtField.from(source) != null || EntityNbtField.from(destination) != null
        ReferenceAccess.flushAliased(StorageAccess.visibleValues(Function.currFunction.scope), from)
        mutate(to) {
            // 地址都能在同一个命令上下文解析时，直接用 data modify ... set from ...。
            if (!projected && to != null && from != null && direct(output, to, from)) {
                ReferenceAccess.emitKnown(output, to) { outputTarget ->
                    ReferenceAccess.knownCommand(input, from) { inputTarget ->
                        Command("data modify").build(ReferenceCommands.dataTarget(output, to.kind, outputTarget))
                            .build("set from").build(ReferenceCommands.dataTarget(input, from.kind, inputTarget))
                    }
                }
            } else {
                copyThroughValue(output, to, input, type, projected)
            }
        }
    }

    /** 检查两端能否共用一条命令，跨维度、UUID 解析和多目标写入使用分步复制。 */
    private fun direct(destination: Var<*>, to: ReferenceDescriptor, from: ReferenceDescriptor): Boolean =
        !multiple(destination, to) && to.kind != ReferenceKind.NBT_BLOCK && from.kind != ReferenceKind.NBT_BLOCK &&
            to.targetShape != ReferenceTargetShape.UUIDValue && from.targetShape != ReferenceTargetShape.UUIDValue

    /** 先读到临时槽，再让成功标志守卫对目标的写入。 */
    private fun copyThroughValue(destination: Var<*>, to: ReferenceDescriptor?, source: Var<*>,
                                 type: MCFPPNBTRefType, projected: Boolean) {
        val temporary = if (projected) type.valueType.buildUnConcrete(TempPool.getVarIdentify()) else NBTBasedData()
        val success = ScoreBool()
        // 属性间复制使用字段的语言类型。显式 NBT 地址间复制则保留源标签的原始编码。
        if (projected) ReferenceAccess.readInto(source, temporary, success)
        else ReferenceAccess.readRawNbt(source, temporary, success)
        val payload = StorageAccess.ensure(temporary).path
        val (write, _) = Commands.tempFunction("reference_copy", Function.currFunction) {
            when {
                projected -> ReferenceAccess.set(destination, temporary)
                to == null -> ReferenceAccess.writeDynamic(destination, temporary)
                else -> ReferenceAccess.emitKnown(destination, to) { target ->
                    ReferenceCommands.writeNbt(destination, to.kind, payload, target, multiple(destination, to))
                }
            }
        }
        Function.addCommand(Command("execute if score ${success.name} ${success.boolObject} matches 1 run").build(write))
        Function.addCommand(Command("data remove").build(payload.toCommandPart()))
    }

    /** 在外部写入前同步可能重叠的变量，写入后更新它们的状态。 */
    private fun mutate(descriptor: ReferenceDescriptor?, operation: () -> Unit) {
        val values = StorageAccess.visibleValues(Function.currFunction.scope)
        ReferenceAccess.flushAliased(values, descriptor)
        operation()
        ReferenceAccess.barrierAliased(values, descriptor)
        EffectAnalysis.recordEffect(Effect.Unknown)
    }

    /** 实体地址无法证明至多有一个目标时，写入要对每个选中实体执行。 */
    private fun multiple(address: Var<*>, descriptor: ReferenceDescriptor) = descriptor.kind == ReferenceKind.NBT_ENTITY &&
        ReferenceValues.metadata(address)?.targetFacts?.selectingSingleEntity != true

    /** 取出引用类型，并检查其作用域与可用性。 */
    private fun checkAddress(reference: Var<*>): MCFPPNBTRefType {
        val type = reference.type as? MCFPPNBTRefType
            ?: throw ContextAccessException("NBT address mutation requires NBTRef<T>")
        ReferenceValues.provenance(reference).forEach(ContextBorrowing::requireUsable)
        if (reference.isError) throw ContextAccessException("Invalid NBT address")
        return type
    }

    /** 捕获地址描述，使后续物化或生成命令时仍使用同一份操作数。 */
    private fun capture(address: Var<*>) = StorageAccess.capture(address).also {
        if (it.isError) throw ContextAccessException("Cannot capture NBT address")
    }

    /** 把地址检查异常转换成源码诊断。 */
    private inline fun report(operation: () -> Unit) {
        try { operation() } catch (failure: ContextAccessException) { LogProcessor.error(failure.message.orEmpty()) }
    }
}
