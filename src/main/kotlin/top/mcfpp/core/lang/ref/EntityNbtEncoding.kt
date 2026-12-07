package top.mcfpp.core.lang.ref

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.backend.EnumLookup
import top.mcfpp.backend.NumericConversions
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.entity.VanillaFloatEncoding
import top.mcfpp.core.lang.obj.EnumVar
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.IntTag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor

/** 定义声明式实体属性的转换规则，在原版 NBT 格式和 MCFPP 公开类型间读写。 */
internal enum class EntityNbtEncoding {
    // 各枚举值的名称保存在引用的字段规则中。
    /** 直接使用与声明类型兼容的 NBT 表示。 */
    DIRECT,
    /** 在原版 float 标签和当前目标支持的 MCFPP 浮点布局间转换。 */
    FLOAT,
    /** 写入枚举项对应的标签，读取时按标签查找枚举项。 */
    ENUM,
    /** 读取原版文本标签时，按 MCFPP 文本值需要的列表布局包装。 */
    TEXT,
    /** 将 0 到 255 的整数写成 NBT byte，读取时还原其无符号值。 */
    UNSIGNED_BYTE,
    /** 读取原版物品栈时为缺失的 count 和 components 补默认值。 */
    ITEM_STACK,
    /** 在原版方块状态的 Name、Properties 和 MCFPP 的 name、properties 之间映射。 */
    BLOCK_STATE;

    /** 检查赋值类型，并返回可写入实体的值。无效输入产生诊断并返回错误值。 */
    fun encode(name: String, type: MCFPPType, input: Var<*>): Var<*> {
        val source = when {
            // 文本和部分原版枚举直接以字符串存储，因此也接受字符串输入。
            this in setOf(TEXT, ENUM) && input.type == MCFPPBaseType.String -> input
            TypeRelations.resolveImplicitConversion(input.type, type) != null -> input.implicitCast(type)
            else -> return invalid(name, "Cannot assign '${input.type}' to entity property '$name: $type'")
        }
        return when (this) {
            FLOAT -> VanillaFloatEncoding.encode(source)
            ENUM -> {
                val known = StorageAccess.constantEncoding(source)
                if (type is MCFPPEnumType && known is StringTag && type.enum.members.values.none { it.data == known })
                    invalid(name, "Invalid value for entity property '$name': ${known.value}")
                else if (source is EnumVar) source.asNBTVar() else source
            }
            UNSIGNED_BYTE -> {
                val known = StorageAccess.constantEncoding(source)
                if (known is IntTag && known.value !in 0..255) invalid(name, "$name must be between 0 and 255")
                else NumericConversions.convert(source, MCFPPNBTType.Byte)
            }
            else -> source
        }
    }

    /** 从 raw 读取原版标签，生成在 output 构造声明类型值的命令。 */
    fun decode(type: MCFPPType, raw: NBTPath, output: NBTPath) {
        when (this) {
            FLOAT -> VanillaFloatEncoding.decode(raw, output)
            ENUM -> EnumLookup().decode((type as MCFPPEnumType).enum, raw, output)
            BLOCK_STATE -> {
                // 原版可以省略 Properties。MCFPP 的字段使用空字典作为默认布局。
                Function.addCommand(Commands.dataSetFrom(output, raw))
                defaultMember(output, "Properties", CompoundTag())
            }
            TEXT -> {
                Function.addCommand(Commands.dataSetValue(output, ListTag()))
                Function.addCommand(Command("data modify").build(output.toCommandPart()).build("append from").build(raw.toCommandPart()))
            }
            UNSIGNED_BYTE -> {
                // data get 把 byte 看作有符号数，给负数加 256 即得到原无符号值。
                val alpha = MCInt()
                Function.addCommand(Command("execute store result score ${alpha.name} ${alpha.sbObject} run data get").build(raw.toCommandPart()))
                Function.addCommand("execute if score ${alpha.name} ${alpha.sbObject} matches ..-1 run scoreboard players add ${alpha.name} ${alpha.sbObject} 256")
                Function.addCommand(Command("execute store result").build(output.toCommandPart()).build("int 1 run scoreboard players get ${alpha.name} ${alpha.sbObject}"))
            }
            ITEM_STACK -> {
                Function.addCommand(Commands.dataSetFrom(output, raw))
                defaultMember(output, "count", IntTag(1))
                defaultMember(output, "components", CompoundTag())
            }
            DIRECT -> Function.addCommand(Commands.dataSetFrom(output, raw))
        }
    }

    /** 仅在结果缺少指定字段时补写默认标签。 */
    private fun defaultMember(output: NBTPath, name: String, value: top.mcfpp.nbt.tags.Tag<*>) {
        val path = output.memberIndex(name)
        Function.addCommand(Command("execute unless data").build(path.toCommandPart()).build("run")
            .build(Commands.dataSetValue(path, value)))
    }

    /** 报告无法编码的字段值，并返回供调用方停止写入的错误值。 */
    private fun invalid(name: String, message: String): Var<*> {
        LogProcessor.error(message)
        return UnknownVar(name)
    }
}
