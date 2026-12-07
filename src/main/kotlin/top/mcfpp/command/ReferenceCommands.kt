package top.mcfpp.command

import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.ref.ReferenceKind
import top.mcfpp.core.lang.ref.ReferenceValues
import top.mcfpp.core.lang.ref.ReferencePathShape
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.lib.NBTPath
import top.mcfpp.type.MCFPPBaseType

/** 从已解析的引用字段拼装 Minecraft 命令。直接访问和运行时 helper 使用同一套命令格式。 */
internal object ReferenceCommands {
    /** 生成完整 NBT 路径。静态字段按键名转义，索引值从引用记录的对应槽取得。 */
    private fun path(reference: Var<*>, shape: List<ReferencePathShape>): Command {
        val result = field(reference, "path")
        // 路径片段必须与根路径连写，索引值也必须留在方括号内。
        shape.forEachIndexed { index, part -> when (part) {
            is ReferencePathShape.Field -> result.build("." + StorageAccess.quotedKey(part.name), false)
            ReferencePathShape.Index -> result.build("[", false).build(ReferenceValues.pathIndex(reference, index).toCommandPart(), false).build("]", false)
        } }
        result.build(field(reference, "pathTail"), false)
        return result
    }
    /** 把一个地址字段转成常量命令片段或动态宏参数。坐标字段按整数读取。 */
    private fun field(reference: Var<*>, name: String): Command =
        ReferenceValues.field(reference, name, if (name in setOf("x", "y", "z")) MCFPPBaseType.Int else MCFPPBaseType.String)
            .toCommandPart()

    /** 拼出 NBT 的来源及其定位参数，例如 storage ID、实体目标或方块坐标。 */
    private fun nbtAddress(reference: Var<*>, kind: ReferenceKind, target: Command?): Command = when (kind) {
        ReferenceKind.NBT_STORAGE -> Command("storage").build(field(reference, "storage"))
        ReferenceKind.NBT_ENTITY -> Command("entity").build(requireNotNull(target))
        ReferenceKind.NBT_BLOCK -> Command("block").build(target ?: Command().build(field(reference, "x"))
            .build(field(reference, "y")).build(field(reference, "z")))
        else -> error("A score has no NBT source")
    }

    /** 生成计分板命令的持有者与计分项参数。实体引用使用已解析的目标。 */
    fun scoreAddress(reference: Var<*>, target: Command?): Command =
        Command().build(target ?: field(reference, "holder")).build(field(reference, "objective"))

    /** 生成同时写成功标志与分数结果的读取命令。调用方通过 storeResult 指定结果布局。 */
    fun readScore(reference: Var<*>, storeResult: Command, success: Command?, target: Command?): Command {
        val operation = (success ?: Command()).build("execute store result").build(storeResult)
            .build("run scoreboard players get").build(scoreAddress(reference, target))
        // 实体不存在时会跳过内部两个 store，调用方需要预先初始化成功标志。
        return if (target != null) Command("execute if entity").build(target).build("run").build(operation)
        else operation
    }

    /** 从已物化的数值 NBT 读取整数，并写到目标分数。 */
    fun writeScoreFromNbt(reference: Var<*>, source: NBTPath, target: Command?): Command =
        Command("execute store result score").build(scoreAddress(reference, target))
            .build("run data get").build(source.toCommandPart()).build("1")

    /** 复制目标的原始标签到 destination，并用调用方提供的命令前缀记录成功状态。 */
    fun readNbt(reference: Var<*>, kind: ReferenceKind, destination: NBTPath, success: Command?,
                target: Command?, pathShape: List<ReferencePathShape>): Command {
        val operation = (success ?: Command()).build("data modify").build(destination.toCommandPart()).build("set from")
            .build(dataTarget(reference, kind, target, pathShape))
        return inBlockDimension(reference, kind, target, operation)
    }

    /** 构造 data 子命令使用的完整地址，由来源和其下的路径组成。 */
    fun dataTarget(reference: Var<*>, kind: ReferenceKind, target: Command? = null,
                   pathShape: List<ReferencePathShape> = emptyList()): Command =
        nbtAddress(reference, kind, target).build(path(reference, pathShape))

    /** 生成 NBT 删除命令，按需要切换目标实体或方块维度。 */
    fun remove(reference: Var<*>, kind: ReferenceKind, target: Command?, multiple: Boolean,
               pathShape: List<ReferencePathShape>): Command {
        val operation = Command("data remove").build(dataTarget(reference, kind,
            if (multiple) Command("@s") else target, pathShape))
        return nbtWriteContext(reference, kind, target, multiple, operation)
    }

    /** 生成 NBT 写入命令。提供 literalValue 时直接写 SNBT，否则使用 source 路径。 */
    fun writeNbt(reference: Var<*>, kind: ReferenceKind, source: NBTPath?, target: Command?,
                 multiple: Boolean, pathShape: List<ReferencePathShape>, literalValue: String? = null): Command {
        val operation = Command("data modify").build(dataTarget(reference, kind,
            if (multiple) Command("@s") else target, pathShape))
        if (literalValue != null) operation.build("set value").build(literalValue)
        else operation.build("set from").build(requireNotNull(source).toCommandPart())
        return nbtWriteContext(reference, kind, target, multiple, operation)
    }

    /** 多实体命令已经用 @s 指向单个实体，此处生成逐个执行的外层命令。 */
    private fun nbtWriteContext(reference: Var<*>, kind: ReferenceKind, target: Command?,
                                multiple: Boolean, operation: Command): Command =
        if (multiple) Command("execute as").build(requireNotNull(target)).build("run").build(operation)
        else inBlockDimension(reference, kind, target, operation)

    /** 方块坐标在目标维度中解释。其他地址沿用调用者的维度。 */
    private fun inBlockDimension(reference: Var<*>, kind: ReferenceKind, target: Command?, operation: Command): Command =
        if (kind == ReferenceKind.NBT_BLOCK && target == null)
            Command("execute in").build(field(reference, "dimension")).build("run").build(operation)
        else operation
}
