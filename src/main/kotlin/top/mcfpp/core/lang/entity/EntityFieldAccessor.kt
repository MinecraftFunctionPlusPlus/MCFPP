package top.mcfpp.core.lang.entity

import top.mcfpp.analysis.Effect
import top.mcfpp.analysis.EffectAnalysis
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageLayout
import top.mcfpp.backend.EnumLookup
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.context.ContextBorrowing
import top.mcfpp.model.CanSelectMember
import top.mcfpp.model.function.Function
import top.mcfpp.model.property.AbstractAccessor
import top.mcfpp.nbt.tags.primitive.IntTag
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPEnumType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.TypeRelations
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool

/** 为实体模板中有存储的字段提供默认访问器，getter 直接返回字段值。 */
internal class EntityFieldAccessor(
    /** 本次访问的实体。求值可能改写原引用时，通过 freezeWriteTarget 保存目标。 */
    private var receiver: EntityRefVar,
    /** 字段在实体根 NBT 下的路径，由所属模板的字段声明确定。 */
    private val path: String
) : AbstractAccessor() {
    /** 生成读取字段值的命令，并返回供表达式继续使用的临时变量。 */
    override fun getter(caller: CanSelectMember, field: Var<*>): Var<*> {
        val result = field.type.buildUnConcrete(TempPool.getVarIdentify()).apply { isTemp = true }
        if (receiver.isExecutorReceiver && field.type == MCFPPBaseType.Int && result is MCInt) {
            // 整数可以直接从 @s 的 NBT 装入计分板，供算术继续使用。
            val score = StorageLayout.Scoreboard(result.name, result.sbObject.toString())
            Function.addCommand("execute store result score ${score.player} ${score.objective} run data get entity @s $path 1")
            EffectAnalysis.recordEffect(Effect.ReadsRuntime)
            return StorageAccess.publishScore(result, score)
        }
        return readInto(result)
    }

    /** 把字段写到调用方指定的结果槽。枚举要先保留原始标签，再查表解码。 */
    fun readInto(destination: Var<*>): Var<*> {
        val output = StorageAccess.ensure(destination).path
        val enum = destination.type as? MCFPPEnumType
        val raw = if (enum == null) output else top.mcfpp.lib.NBTPath.stack.intIndex(0)
            .memberIndex(TempPool.getVarIdentify())
        // 先为本次读取准备结果槽，避免沿用上次读取留下的标签。
        if (destination.type == MCFPPBaseType.Int) {
            Function.addCommand(Commands.dataSetValue(raw, IntTag(0)))
            emit { target -> Command("execute store result").build(raw.toCommandPart())
                .build("int 1 run data get entity").build(target).build(path).build("1") }
        } else {
            Function.addCommand(Command("data remove").build(raw.toCommandPart()))
            emit { target -> Command("data modify").build(raw.toCommandPart()).build("set from entity")
                .build(target).build(path) }
        }
        if (enum != null) EnumLookup().decode(enum.enum, raw, output)
        EffectAnalysis.recordEffect(Effect.ReadsRuntime)
        return StorageAccess.publishNbt(destination)
    }

    /** 在求值右侧前固定本次写入的目标实体。 */
    fun freezeWriteTarget() {
        // 全局引用或通过投影取得的引用可能在右侧求值期间被重新赋值。
        if (!receiver.isStableCallOperand()) {
            receiver = StorageAccess.capture(receiver) as? EntityRefVar ?: receiver
        }
    }

    /** 校验输入能否赋给字段类型，生成写入命令。编译失败时返回 false。 */
    fun write(type: MCFPPType, input: Var<*>): Boolean {
        if (input.isError) return false
        val error = ContextBorrowing.escapeDiagnostic(input, "an entity field")
            ?: if (TypeRelations.resolveImplicitConversion(input.type, type) == null)
                "Cannot assign '${input.type.typeName}' to '${type.typeName}' entity field" else null
        if (error != null) {
            LogProcessor.error(error)
            return false
        }
        val value = input.implicitCast(type)
        if (value.isError) return false
        val literal = StorageAccess.constantEncoding(value)
        // 常量直接写标签。运行时整数有 @s 快速路径，其他布局通过捕获的 NBT 值复制。
        when {
            literal != null -> emit { target -> Command("data modify entity").build(target).build(path)
                .build("set value").build(NbtEncoding.snbt(literal)) }
            receiver.isExecutorReceiver && type == MCFPPBaseType.Int && value is MCInt -> {
                val score = StorageAccess.intRegister(value)
                Function.addCommand("execute store result entity @s $path int 1 run scoreboard players get ${score.player} ${score.objective}")
            }
            else -> {
                val source = StorageAccess.capture(value)
                if (source.isError) return false
                StorageAccess.materialize(source)
                emit { target -> Command("data modify entity").build(target).build(path).build("set from")
                    .build(StorageAccess.ensure(source).path.toCommandPart()) }
            }
        }
        EffectAnalysis.recordEffect(Effect.Unknown)
        return true
    }

    /** 解析接收者后发出命令，并按需生成宏。 */
    private fun emit(operation: (Command) -> Command) = Function.addCommands(receiver.access(operation).buildMacroFunction())
}
