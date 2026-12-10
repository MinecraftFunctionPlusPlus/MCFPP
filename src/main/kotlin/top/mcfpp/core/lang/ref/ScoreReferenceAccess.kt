package top.mcfpp.core.lang.ref

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageLayout
import top.mcfpp.analysis.ValueState
import top.mcfpp.backend.ScoreOperationCommands
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.ReferenceCommands
import top.mcfpp.command.ScoreOperation
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.Var
import top.mcfpp.model.function.Function

/**
 * 生成计分板目标的读写命令。读取值是 int，是否读到分数由独立标志表示。
 * 已能确定持有者和计分项时可以直接读写分数，动态 helper 则通过请求 NBT 传递操作数。
 */
internal object ScoreReferenceAccess {
    /** 固定地址写入可以直接使用已初始化的当前帧临时分数，其余输入先捕获。 */
    fun captureFixedInput(value: MCInt): Var<*> {
        val registerTemporary = value.isTemp && value.storageBinding?.let { binding ->
            binding.place == binding.data.root && binding.location.frameOffset == 0 &&
                binding.data.layout is StorageLayout.Scoreboard &&
                binding.data.facts.read(binding.place)?.state == ValueState.INITIALIZED
        } == true
        return if (registerTemporary) value else StorageAccess.capture(value)
    }

    /** 写入已捕获的整数，按固定分数、已知形状或动态地址选择命令。 */
    fun write(reference: Var<*>, descriptor: ReferenceDescriptor?, fixed: StorageLayout.Scoreboard?, value: Var<*>) {
        when {
            fixed != null -> writeFixed(fixed, value as MCInt)
            descriptor != null -> {
                // 宏地址和实体地址共用从 NBT 输入载入目标分数的命令。
                StorageAccess.materialize(value)
                val source = StorageAccess.ensure(value).path
                ReferenceAccess.emitKnown(reference, descriptor) { target ->
                    ReferenceCommands.writeScoreFromNbt(reference, source, target)
                }
            }
            else -> ReferenceAccess.writeDynamic(reference, value)
        }
    }

    /** 常量直接用 scoreboard set，运行时整数从可用的计分板寄存器复制。 */
    private fun writeFixed(destination: StorageLayout.Scoreboard, value: MCInt) {
        val closed = (StorageAccess.snapshot(value) as? CompilerValue.Typed)?.payload as? CompilerValue.Integral
        if (closed != null) Function.addCommand("scoreboard players set ${destination.player} ${destination.objective} ${closed.value}")
        else {
            val source = StorageAccess.intRegister(value)
            Function.addCommand("scoreboard players operation ${destination.player} ${destination.objective} = ${source.player} ${source.objective}")
        }
    }

    /** 在目标计分板上直接运算。原始分数始终由原版命令访问。 */
    fun operate(reference: Var<*>, descriptor: ReferenceDescriptor?, source: Var<*>,
                sourceDescriptor: ReferenceDescriptor?, operation: ScoreOperation) {
        if (source is MCInt) {
            val closed = (StorageAccess.snapshot(source) as? CompilerValue.Typed)?.payload as? CompilerValue.Integral
            val immediate = closed?.let { operation.immediate(it.value) }
            if (descriptor != null && immediate != null) {
                ReferenceAccess.emitKnown(reference, descriptor) { target ->
                    immediate(ReferenceCommands.scoreAddress(reference, target))
                }
                return
            }
            val register = StorageAccess.intRegister(source)
            if (descriptor == null) ScoreOperationCommands.operate(reference, null, register, operation)
            else ReferenceAccess.emitKnown(reference, descriptor) { target ->
                operation.command(ReferenceCommands.scoreAddress(reference, target), Command("${register.player} ${register.objective}"))
            }
            return
        }
        // UUID 起源寻址可以切换 @s。先解析两端持有者，以保留原来各自的执行者。
        if (descriptor == null || sourceDescriptor == null ||
            descriptor.targetShape == ReferenceTargetShape.UUIDValue || sourceDescriptor.targetShape == ReferenceTargetShape.UUIDValue) {
            ScoreOperationCommands.operate(reference, source, null, operation)
            return
        }
        ReferenceAccess.emitKnown(reference, descriptor) { target ->
            ReferenceAccess.knownCommand(source, sourceDescriptor) { sourceTarget ->
                operation.command(ReferenceCommands.scoreAddress(reference, target),
                    ReferenceCommands.scoreAddress(source, sourceTarget))
            }
        }
    }

    /** A skipped entity access leaves zero. A scoreboard get or data get also stores zero on failure. */
    fun readValue(reference: Var<*>, descriptor: ReferenceDescriptor?): MCInt {
        val destination = MCInt().apply { isTemp = true; setObj(top.mcfpp.lib.SbObject.MCFPP_TEMP) }
        val result = StorageLayout.Scoreboard(destination.name, destination.sbObject.toString())
        val target = "${result.player} ${result.objective}"
        if (descriptor == null) ReferenceAccess.readDynamic(reference, null) { payload ->
            Command("execute store result score $target run data get").build(payload.toCommandPart()).build("1")
        } else {
            if (descriptor.targetShape != null && !provablySelf(reference, descriptor))
                Function.addCommand("scoreboard players set $target 0")
            ReferenceAccess.emitKnown(reference, descriptor) {
                ReferenceCommands.readScore(reference, Command("score $target"), null, it)
            }
        }
        return StorageAccess.publishScore(destination, result)
    }

    private fun provablySelf(reference: Var<*>, descriptor: ReferenceDescriptor?): Boolean = when (val shape = descriptor?.targetShape) {
        is ReferenceTargetShape.Selector -> shape.kind == top.mcfpp.lib.EntitySelector.Companion.SelectorType.SELF && shape.filters.isEmpty()
        ReferenceTargetShape.BoundExecutor -> {
            val current = top.mcfpp.core.lang.context.ContextBorrowing.currentContext?.executor
            current != null && ReferenceValues.provenance(reference).any {
                it is top.mcfpp.core.lang.context.ContextBorrowPayload.Executor && it.binding == current
            }
        }
        else -> false
    }

    /**
     * 读取分数并分别写出结果和成功标志。scoreResult 为 true 时使用计分板寄存器，
     * 其余调用使用 NBT 结果槽。失败后清除对应结果，避免后续访问读到同一槽的旧值。
     */
    fun read(reference: Var<*>, descriptor: ReferenceDescriptor?, fixed: StorageLayout.Scoreboard?,
             destination: Var<*>, success: StorageLayout.Scoreboard, scoreResult: Boolean) {
        val status = "${success.player} ${success.objective}"
        // 回调通过成功标志进入，所以只在读到分数时使用这个临时寄存器。
        val result = if (scoreResult) (destination as MCInt).let { StorageLayout.Scoreboard(it.name, it.sbObject.toString()) }
            else null
        val path = if (result == null) StorageAccess.ensure(destination).path else null
        val storeResult = if (result != null) Command("score ${result.player} ${result.objective}")
            else requireNotNull(path).toCommandPart().build("int 1")
        val storeSuccess = Command("execute store success score $status run")
        // 实体守卫和 helper 可能跳过读取，先准备失败状态。固定持有者读取总会写出成功标志。
        if (fixed == null && !provablySelf(reference, descriptor)) {
            Function.addCommand("scoreboard players set $status 0")
        }
        when {
            fixed != null -> Function.addCommand(storeSuccess.build("execute store result").build(storeResult)
                .build("run scoreboard players get ${fixed.player} ${fixed.objective}"))
            descriptor != null -> ReferenceAccess.emitKnown(reference, descriptor) { target ->
                ReferenceCommands.readScore(reference, storeResult.clone(), storeSuccess.clone(), target)
            }
            else -> ReferenceAccess.readDynamic(reference, success) { payload ->
                // helper 的值按库协议写入 NBT。回调需要分数时，只在读取成功后载入计分板。
                if (result != null) Command("execute if score $status matches 1 store result")
                    .build(storeResult).build("run data get").build(payload.toCommandPart()).build("1")
                else Commands.dataSetFrom(requireNotNull(path), payload)
            }
        }
        // 命令负责产生值和清理失败槽，publish 负责登记后端选定的物理布局。
        if (result != null) {
            StorageAccess.publishScore(destination as MCInt, result)
        } else {
            Function.addCommand(Command("execute if score $status matches 0 run data remove").build(requireNotNull(path).toCommandPart()))
            StorageAccess.publishNbt(destination)
        }
    }
}
