package top.mcfpp.core.lang.ref

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageLayout
import top.mcfpp.backend.EnumLookup
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.ReferenceCommands
import top.mcfpp.core.lang.Var
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPEnumType
import top.mcfpp.type.TypeCompositions
import top.mcfpp.util.TempPool

/** 生成 storage、实体和方块 NBT 的读写命令，需要时把原始标签解码成声明的类型。 */
internal object NbtReferenceAccess {
    /** 写入已捕获的值，选择直接写常量、复制物化值或通过动态 helper 写入。 */
    fun write(reference: Var<*>, descriptor: ReferenceDescriptor?, value: Var<*>) {
        if (descriptor == null) {
            ReferenceAccess.writeDynamic(reference, value)
            return
        }
        // 方块写入切换到目标维度，并从维度无关的 storage 读取已捕获的值。
        val literal = if (descriptor.kind == ReferenceKind.NBT_BLOCK) null
            else StorageAccess.constantEncoding(value)?.let(NbtEncoding::snbt)
        val source = if (literal == null) {
            StorageAccess.materialize(value)
            StorageAccess.ensure(value).path
        } else null
        ReferenceAccess.emitKnown(reference, descriptor) { target ->
            ReferenceCommands.writeNbt(reference, descriptor.kind, source, target,
                multiple = descriptor.kind == ReferenceKind.NBT_ENTITY &&
                    ReferenceValues.metadata(reference)?.targetFacts?.selectingSingleEntity != true,
                pathShape = descriptor.pathShape, literalValue = literal)
        }
    }

    /** 读取原始标签或经解码的枚举值，并用独立标志报告结果是否有效。 */
    fun read(reference: Var<*>, descriptor: ReferenceDescriptor?, destination: Var<*>, success: StorageLayout.Scoreboard) {
        val destinationPath = StorageAccess.ensure(destination).path
        val status = "${success.player} ${success.objective}"
        val enum = (TypeCompositions.runtimeBase(destination.type) as? MCFPPEnumType)?.enum
        // 固定 storage 路径可从源位置直接解码枚举，省去一份原始标签暂存。
        val decoded = enum != null && ReferenceValues.fixedStorageMembers(reference)?.let { (storage, fields) ->
            EnumLookup().decodeStorage(enum, storage, fields, destinationPath)
        } == true
        if (!decoded) {
            // 枚举查表需要原始标签，先读到独立的槽，再把解码结果写到目标槽。
            val path = if (enum == null) destinationPath else NBTPath.stack.intIndex(0).memberIndex(TempPool.getVarIdentify())
            Function.addCommand(Command("data remove").build(path.toCommandPart()))
            Function.addCommand("scoreboard players set $status 0")
            if (descriptor != null) ReferenceAccess.emitKnown(reference, descriptor) { target ->
                ReferenceCommands.readNbt(reference, descriptor.kind, path, Command("execute store success score $status run"),
                    target, descriptor.pathShape)
            } else ReferenceAccess.readDynamic(reference, success) { payload ->
                Commands.dataSetFrom(path, payload)
            }
            Function.addCommand(Command("execute if score $status matches 0 run data remove").build(path.toCommandPart()))
            if (enum != null) EnumLookup().decode(enum, path, destinationPath)
        }
        // 对枚举来说，命令读到标签后仍可能查表失败。成功标志取决于解码结果是否存在。
        if (enum != null) Function.addCommand(Command("execute store success score $status if data")
            .build(destinationPath.toCommandPart()))
        StorageAccess.publishNbt(destination)
    }
}
