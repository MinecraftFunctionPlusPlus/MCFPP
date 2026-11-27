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

/** A template property addresses a field directly. The property never exposes an NBTRef value. */
internal class EntityFieldAccessor(private var receiver: EntityRefVar, private val path: String) : AbstractAccessor() {
    override fun getter(caller: CanSelectMember, field: Var<*>): Var<*> {
        val result = field.type.buildUnConcrete(TempPool.getVarIdentify()).apply { isTemp = true }
        if (receiver.isExecutorReceiver && field.type == MCFPPBaseType.Int && result is MCInt) {
            val score = StorageLayout.Scoreboard(result.name, result.sbObject.toString())
            Function.addCommand("execute store result score ${score.player} ${score.objective} run data get entity @s $path 1")
            EffectAnalysis.recordEffect(Effect.ReadsRuntime)
            return StorageAccess.publishScore(result, score)
        }
        return readInto(result)
    }

    fun readInto(destination: Var<*>): Var<*> {
        val output = StorageAccess.ensure(destination).path
        val enum = destination.type as? MCFPPEnumType
        val raw = if (enum == null) output else top.mcfpp.lib.NBTPath.stack.intIndex(0)
            .memberIndex(TempPool.getVarIdentify())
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

    fun freezeWriteTarget() {
        // A global or projected receiver can be reassigned while evaluating the right-hand side.
        if (!receiver.isStableCallOperand()) {
            receiver = StorageAccess.capture(receiver) as? EntityRefVar ?: receiver
        }
    }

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

    private fun emit(operation: (Command) -> Command) = Function.addCommands(receiver.access(operation).buildMacroFunction())
}
