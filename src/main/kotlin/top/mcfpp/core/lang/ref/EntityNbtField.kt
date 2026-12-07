package top.mcfpp.core.lang.ref

import top.mcfpp.analysis.*
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.core.lang.entity.VanillaFloatEncoding
import top.mcfpp.core.lang.nbt.MCString
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.type.*
import top.mcfpp.util.TempPool

/**
 * 声明式实体属性的读写规则，例如 display 的 viewRange。
 * [bind] 把规则和实体地址一起保存到 NBTRef。[from] 在生成访问命令时取回规则。
 */
internal data class EntityNbtField(
    /** MCFPP 属性名，用于报告字段类型和访问错误。 */
    val name: String,
    /** 相对于目标实体根 NBT 的原版路径，例如 `view_range`。 */
    val path: String,
    /** 原始 NBT 缺少该字段时使用的 SNBT 字面量。null 表示字段没有默认值。 */
    val defaultSnbt: String?,
    /** 在原版标签与属性公开的 MCFPP 类型之间转换的规则。 */
    val encoding: EntityNbtEncoding,
    /** 是否允许赋值 null 来移除原版标签。 */
    val removeOnNull: Boolean,
    /** 是否拒绝读取。用于写入会触发行为的字段。 */
    val writeOnly: Boolean,
) {
    /** 检查是否允许读取。只写字段会抛出 ContextAccessException。 */
    fun requireReadable() {
        if (writeOnly) throw ContextAccessException("$name is a write-only trigger")
    }

    /** 应用字段编码后写入实体。配置了 removeOnNull 的字段接受 null 作为删除指令。 */
    fun write(reference: Var<*>, input: Var<*>): Var<*> {
        if (input.isError) return input
        if (input.type == MCFPPPrivateType.Null && removeOnNull) {
            emit(reference) { target -> Command("data remove entity").build(target).build(path) }
        } else {
            val type = (reference.type as MCFPPNBTRefType).valueType
            val value = encoding.encode(name, type, input)
            if (value.isError) return value
            // 先生成来源值的写入命令，再切换执行实体。临时函数只消费已备好的 NBT。
            StorageAccess.materialize(value)
            val source = StorageAccess.ensure(value).path
            asEntity(reference, "entity_field_write") {
                Function.addCommand(Command("data modify entity @s").build(path).build("set from").build(source.toCommandPart()))
            }
        }
        EffectAnalysis.recordEffect(Effect.Unknown)
        return Void
    }

    /** 把整数分数按比例直接写入原版浮点标签，供浮点属性赋值优化使用。 */
    fun writeScaledFloat(reference: Var<*>, input: MCInt, scale: Double) {
        val score = StorageAccess.intRegister(input)
        asEntity(reference, "entity_field_write") {
            Function.addCommand("execute store result entity @s $path float $scale run scoreboard players get ${score.player} ${score.objective}")
        }
        EffectAnalysis.recordEffect(Effect.Unknown)
    }

    /** 在目标实体存在时读入原始标签，应用默认值并解码结果。 */
    fun readInto(reference: Var<*>, destination: Var<*>, success: ScoreBool) {
        requireReadable()
        val output = StorageAccess.ensure(destination).path
        val raw = NBTPath.stack.intIndex(0).memberIndex(TempPool.getVarIdentify())
        // 默认值只适用于已找到的实体。未找到实体时保持失败和空结果。
        Function.addCommand(Command("data remove").build(output.toCommandPart()))
        Function.addCommand("scoreboard players set ${success.name} ${success.boolObject} 0")
        asEntity(reference, "entity_field_read") {
            // 原始槽先填默认值。实体上的字段存在时，set from 会覆盖该槽。
            Function.addCommand(if (defaultSnbt == null) Command("data remove").build(raw.toCommandPart())
                else Command("data modify").build(raw.toCommandPart()).build("set value").build(defaultSnbt))
            Function.addCommand(Command("data modify").build(raw.toCommandPart()).build("set from entity @s").build(path))
            encoding.decode(destination.type, raw, output)
            // 成功标志依据解码后的值。存在原始标签也可能因无法解码而读不到属性值。
            Function.addCommand(Command("execute if data").build(output.toCommandPart())
                .build("run scoreboard players set ${success.name} ${success.boolObject} 1"))
        }
        StorageAccess.publishNbt(destination)
        StorageAccess.publishBoolean(success, StorageLayout.Scoreboard(success.name, success.boolObject.toString()))
        EffectAnalysis.recordEffect(Effect.ReadsRuntime)
    }

    /** 生成以目标实体为 @s 的临时函数，供多条字段转换命令共用。 */
    private fun asEntity(reference: Var<*>, hint: String, operation: () -> Unit) {
        val function = Commands.tempFunction(hint, Function.currFunction) { operation() }.first
        emit(reference) { target -> Command("execute as").build(target).build("run").build(function) }
    }

    companion object {
        /** 地址记录中存放字段规则的键。原版 NBT 路径仍存于通用的 path 字段。 */
        private const val PROJECTION = "entityFieldProjection"

        /**
         * 为 target 创建类型为 type 的实体 NBT 引用，并把属性规则附加到地址记录。
         * defaultValue 是原版标签，编码为 SNBT 后供读取命令补默认值。
         */
        fun bind(target: Var<*>, type: MCFPPNBTRefType, name: String, path: String,
                 defaultValue: Tag<*>? = null, encoding: EntityNbtEncoding = EntityNbtEncoding.DIRECT,
                 removeOnNull: Boolean = false, writeOnly: Boolean = false): ReferenceVar {
            val policy = linkedMapOf<String, CompilerValue>(
                "name" to CompilerValue.Text(name), "encoding" to CompilerValue.Text(encoding.name),
                "removeOnNull" to CompilerValue.Bool(removeOnNull), "writeOnly" to CompilerValue.Bool(writeOnly),
            )
            defaultValue?.let { policy["default"] = CompilerValue.Text(NbtEncoding.snbt(it)) }
            return ReferenceValues.create(type, ReferenceKind.NBT_ENTITY, mapOf("path" to MCString(StringTag(path))), target,
                metadataFields = mapOf(PROJECTION to CompilerValue.Record(policy)))
        }

        /** 从编译期的地址描述还原规则。引用缺少已知描述或字段策略时返回 null。 */
        fun from(reference: Var<*>): EntityNbtField? {
            val fields = ReferenceValues.descriptor(reference)?.fields?.fields ?: return null
            val policy = (fields[PROJECTION] as? CompilerValue.Record)?.fields ?: return null
            fun text(key: String) = (policy[key] as CompilerValue.Text).value
            fun flag(key: String) = (policy[key] as CompilerValue.Bool).value
            var path = fields.getValue("path")
            while (path is CompilerValue.Typed) path = path.payload
            return EntityNbtField(text("name"), (path as CompilerValue.Text).value,
                (policy["default"] as? CompilerValue.Text)?.value, EntityNbtEncoding.valueOf(text("encoding")),
                flag("removeOnNull"), flag("writeOnly"))
        }

        /** 检查引用借用仍可使用，再以解析后的实体目标生成命令。 */
        fun emit(reference: Var<*>, build: (Command) -> Command) {
            val descriptor = requireNotNull(ReferenceValues.descriptor(reference))
            ReferenceValues.provenance(reference).forEach(top.mcfpp.core.lang.context.ContextBorrowing::requireUsable)
            ReferenceAccess.emitKnown(reference, descriptor) { target -> build(requireNotNull(target)) }
        }
    }
}
