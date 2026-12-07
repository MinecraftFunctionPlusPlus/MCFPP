package top.mcfpp.backend

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageLayout
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.ScoreOperation
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.nbt.MCString
import top.mcfpp.core.lang.nbt.NBTBasedData
import top.mcfpp.core.lang.ref.ReferenceAccess
import top.mcfpp.core.lang.ref.ReferenceValues
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.ByteTag
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.util.TempPool

/** 运行时分数地址先解析成持有者，再按原版运算顺序对两端执行命令。 */
internal object ScoreOperationCommands {
    /** 将当前实体保存为可独立寻址的持有者。只插入原版 UUID 数组，选择器文本不会经过字符串转义。 */
    fun captureEntity(holders: NBTPath, scratch: NBTPath) {
        Function.addCommand(Command("data modify").build(scratch.toCommandPart()).build("set from entity @s UUID"))
        val uuid = StorageAccess.publishNbt(NBTBasedData().apply { nbtPath = scratch })
        Function.addCommands(Command("data modify").build(holders.toCommandPart())
            .build("append value \"@e[nbt={UUID:").buildMacro(uuid, false).build("},limit=1]\"", false)
            .buildMacroFunction())
    }

    /** 两端列表在运算前冻结。交换和其他有顺序的操作仍按目标优先、来源次之的顺序执行。 */
    fun operate(target: Var<*>, source: Var<*>?, register: StorageLayout.Scoreboard?, operation: ScoreOperation) {
        val state = NBTPath.stack.intIndex(0).memberIndex(TempPool.getVarIdentify())
        val targets = state.memberIndex("targets")
        val sources = state.memberIndex("sources")
        val targetObjective = state.memberIndex("targetObjective")
        val sourceObjective = state.memberIndex("sourceObjective")
        val remaining = state.memberIndex("remaining")
        val ok = state.memberIndex("ok")
        Function.addCommand(Commands.dataSetValue(state, CompoundTag("targets" to ListTag(), "sources" to ListTag(), "ok" to ByteTag(1))))
        collect(target, targets, targetObjective)
        val owner = Function.currFunction
        val sourceLoop = source?.let {
            collect(it, sources, sourceObjective)
            Commands.tempFunction("score_sources", owner) { loop ->
                emitOperation(ok, operation.command(address(targets.intIndex(0), targetObjective),
                    address(remaining.intIndex(0), sourceObjective)))
                remove(remaining.intIndex(0))
                continueWith(state, remaining, Command("function ${loop.namespaceID}"))
            }.first
        }
        val (targetLoop, _) = Commands.tempFunction("score_targets", owner) { loop ->
            if (sourceLoop != null) {
                Function.addCommand(Commands.dataSetFrom(remaining, sources))
                Function.addCommand(sourceLoop)
            } else {
                // 寄存器地址直接出现在宏的命令中，让优化器保留调用方生成的右值写入。
                val score = requireNotNull(register)
                emitOperation(ok, operation.command(address(targets.intIndex(0), targetObjective),
                    Command("${score.player} ${score.objective}")))
            }
            remove(targets.intIndex(0))
            continueWith(state, targets, Command("function ${loop.namespaceID}"))
        }
        val start = Command("execute if data").build(targets.intIndex(0).toCommandPart())
        if (sourceLoop != null) start.build("if data").build(sources.intIndex(0).toCommandPart())
        Function.addCommand(start.build("run").build(targetLoop))
        remove(state)
    }

    /** 原版在除零等失败处停止。记录成功状态，让余下的循环跳过。 */
    private fun emitOperation(success: NBTPath, command: Command) {
        Function.addCommands(Command("execute store success").build(success.toCommandPart()).build("byte 1 run")
            .build(command).buildMacroFunction())
    }

    /** 单个地址的 helper 请求可在下一次解析前清理，两个持有者列表在独立栈槽中共存。 */
    private fun collect(reference: Var<*>, holders: NBTPath, objective: NBTPath) {
        StorageAccess.encodeTo(objective, ReferenceValues.field(reference, "objective", MCFPPBaseType.String))
        ReferenceAccess.collectScoreHolders(reference, holders)
    }

    private fun stringAt(path: NBTPath): MCString = StorageAccess.publishNbt(MCString().apply { nbtPath = path })

    private fun address(holder: NBTPath, objective: NBTPath): Command =
        Command().buildMacro(stringAt(holder)).buildMacro(stringAt(objective))

    private fun remove(path: NBTPath) {
        Function.addCommand(Command("data remove").build(path.toCommandPart()))
    }

    private fun continueWith(state: NBTPath, holders: NBTPath, invocation: Command) {
        Function.addCommand(Command("execute if data").build(state.toCommandPart()).build("{ok:1b}", false)
            .build("if data").build(holders.intIndex(0).toCommandPart()).build("run").build(invocation))
    }
}
