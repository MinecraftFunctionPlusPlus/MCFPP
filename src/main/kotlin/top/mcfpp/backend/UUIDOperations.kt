package top.mcfpp.backend

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.entity.SelectorVar
import top.mcfpp.core.lang.nbt.MCString
import top.mcfpp.core.lang.nbt.NBTBasedData
import top.mcfpp.lib.EntitySelector
import top.mcfpp.lib.EntityTarget
import top.mcfpp.lib.EntityTargetText
import top.mcfpp.lib.NBTPath
import top.mcfpp.lib.SelectorExpression
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.collection.IntArrayTag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.MCUUID
import top.mcfpp.util.TempPool
import java.util.UUID

/** UUID values have a single four-int encoding, including inside ordinary NBT literals. */
internal object UUIDOperations {
    fun fromText(input: Var<*>): Var<*> {
        val text = input as? MCString ?: return fail("UUID requires a string")
        if (StorageAccess.snapshot(text) != null) {
            if (!EntityTargetText.isValid(SelectorExpression.DirectKind.UUID_TEXT, text.value.value))
                return fail(EntityTargetText.description(SelectorExpression.DirectKind.UUID_TEXT))
            return literal(MCUUID(UUID.fromString(text.value.value)).uuidNBT)
        }
        StorageAccess.materialize(text)
        val result = MCFPPUUIDType.buildUnConcrete(TempPool.getVarIdentify())
        val destination = StorageAccess.ensure(result).path
        val owner = Function.currFunction
        val state = NBTPath.stack.intIndex(0).memberIndex(TempPool.getVarIdentify())
        val remaining = state.memberIndex("remaining")
        val objective = MCInt().sbObject
        fun score(name: String) = "$name $objective"
        val prefix = TempPool.getVarIdentify()
        fun variable(name: String) = score("${prefix}_$name")
        val group = variable("group")
        val low = variable("low")
        val high = variable("high")
        val digit = variable("digit")
        val carry = variable("carry")
        val sixteen = variable("sixteen")
        val boundary = variable("boundary")
        val wide = variable("wide")
        val partials = (0..4).map { variable("part$it") }
        val scan = Function(TempPool.getFunctionIdentify("uuid_scan"), owner.namespace, null)
        val finish = Commands.tempFunction("uuid_group", owner) {
            partials.forEachIndexed { index, part ->
                Function.addCommand("execute if score $group matches $index run scoreboard players operation $part = $low")
            }
            Function.addCommand("scoreboard players set $low 0")
            Function.addCommand("scoreboard players add $group 1")
        }.first
        top.mcfpp.model.scope.GlobalScope.getOrCreateNamespace(owner.namespace).scope.addFunction(scan, false)
        owner.child.add(scan)
        scan.parent.add(owner)
        scan.runInFunction {
            Function.addCommand(Command("data modify").build(state.memberIndex("character").toCommandPart())
                .build("set string").build(remaining.toCommandPart()).build("0 1"))
            Function.addCommand(Command("data modify").build(remaining.toCommandPart()).build("set string")
                .build(remaining.toCommandPart()).build("1"))
            Function.addCommand("scoreboard players set $digit -1")
            "0123456789abcdef".forEachIndexed { index, char ->
                for (letter in setOf(char, char.uppercaseChar()))
                    Function.addCommand(Command("execute if data").build(state.toCommandPart())
                        .build("{character:\"$letter\"}", false).build("run scoreboard players set $digit $index"))
            }
            val digitStep = Commands.tempFunction("uuid_digit", scan) {
                Function.addCommand("scoreboard players operation $carry = $low")
                Function.addCommand("scoreboard players operation $carry /= $boundary")
                Function.addCommand("execute if score $carry matches ..-1 run scoreboard players add $carry 16")
                Function.addCommand("scoreboard players operation $high *= $sixteen")
                Function.addCommand("scoreboard players operation $high += $carry")
                Function.addCommand("scoreboard players operation $low *= $sixteen")
                Function.addCommand("scoreboard players operation $low += $digit")
            }.first
            Function.addCommand("execute if score $digit matches 0..15 run $digitStep")
            Function.addCommand("execute if score $digit matches -1 run $finish")
            Function.addCommand(Command("execute unless data").build(state.toCommandPart())
                .build("{remaining:\"\"}", false).build("run function ${scan.namespaceID}"))
        }
        scan.bodyCompiled = true
        val parse = Commands.tempFunction("uuid_parse", owner) {
            Function.addCommand(Commands.dataSetValue(state, top.mcfpp.nbt.tags.CompoundTag()))
            Function.addCommand(Commands.dataSetFrom(remaining, StorageAccess.ensure(text).path))
            for (slot in partials + listOf(group, low, high)) Function.addCommand("scoreboard players set $slot 0")
            Function.addCommand("scoreboard players set $sixteen 16")
            Function.addCommand("scoreboard players set $boundary 268435456")
            Function.addCommand("scoreboard players set $wide 65536")
            Function.addCommand("function ${scan.namespaceID}")
            Function.addCommand("scoreboard players operation ${partials[4]} = $low")
            Function.addCommand("scoreboard players operation ${partials[1]} *= $wide")
            Function.addCommand("scoreboard players operation ${partials[1]} += ${partials[2]}")
            Function.addCommand("scoreboard players operation ${partials[3]} *= $wide")
            // Only the final group can overflow 32 bits. Earlier groups fit their declared widths.
            Function.addCommand("scoreboard players operation ${partials[3]} += $high")
            Function.addCommand(Commands.dataSetValue(destination, IntArrayTag(intArrayOf(0, 0, 0, 0))))
            listOf(partials[0], partials[1], partials[3], partials[4]).forEachIndexed { index, slot ->
                Function.addCommand(Command("execute store result").build(destination.intIndex(index).toCommandPart())
                    .build("int 1 run scoreboard players get $slot"))
            }
        }.first
        Function.addCommand(parse)
        StorageAccess.publishNbt(result)
        return result
    }

    fun fromWords(input: Var<*>): Var<*> {
        val tag = StorageAccess.constantEncoding(input) as? IntArrayTag
        if (tag != null) return if (tag.value.size == 4) literal(tag) else fail("UUID requires exactly four integers")
        val result = MCFPPUUIDType.buildUnConcrete(TempPool.getVarIdentify())
        val path = StorageAccess.ensure(result).path
        StorageAccess.materialize(input)
        Function.addCommand(Commands.dataSetFrom(path, StorageAccess.ensure(input).path))
        StorageAccess.publishNbt(result)
        return result
    }

    fun target(value: Var<*>): SelectorVar {
        val tag = StorageAccess.constantEncoding(value) as? IntArrayTag
        if (tag != null && tag.value.size == 4) return SelectorVar(EntityTarget.UUIDText(MCString(StringTag(MCUUID(tag).uuid.toString()))))
        StorageAccess.materialize(value)
        val state = NBTPath.stack.intIndex(0).memberIndex("uuid_${TempPool.getVarIdentify()}")
        val result = MCString("text").apply { nbtPath = state.memberIndex(identifier) }
        val digit = MCString("digit").apply { nbtPath = state.memberIndex(identifier) }
        val index = MCInt("index").apply { nbtPath = state.memberIndex(identifier); isDataOnly = true }
        Function.addCommand(Commands.dataSetValue(state, CompoundTag().apply {
            put("text", StringTag(""))
            put("hex", ListTag("0123456789abcdef".map { StringTag(it.toString()) }))
        }))
        val source = StorageAccess.ensure(value).path
        val word = MCInt()
        val nibble = MCInt()
        val divisor = StorageAccess.intRegister(MCInt(16))
        val prepend = Command("data modify").build(result.nbtPath.toCommandPart()).build("set value \"")
            .buildMacro(digit, false).buildMacro(result, false).build("\"", false).buildMacroFunction(state)
        val lookup = Commands.dataSetFrom(digit.nbtPath, state.memberIndex("hex").intIndex(index)).buildMacroFunction(state)
        val step = Commands.tempFunction("uuid_digit", Function.currFunction) {
            Function.addCommand("scoreboard players operation ${nibble.name} ${nibble.sbObject} = ${word.name} ${word.sbObject}")
            Function.addCommand(Command("execute store result").build(index.nbtPath.toCommandPart())
                .build("int 1 run scoreboard players operation ${nibble.name} ${nibble.sbObject} %= ${divisor.player} ${divisor.objective}"))
            Function.addCommand("scoreboard players operation ${word.name} ${word.sbObject} /= ${divisor.player} ${divisor.objective}")
            Function.addCommand(lookup)
            Function.addCommand(prepend)
        }.first
        val encode = Commands.tempFunction("uuid_text", Function.currFunction) {
            var digits = 0
            for (index in 3 downTo 0) {
                Function.addCommand(Command("execute store result score ${word.name} ${word.sbObject} run data get")
                    .build(source.intIndex(index).toCommandPart()))
                repeat(8) {
                    Function.addCommand(step)
                    digits++
                    if (digits in setOf(12, 16, 20, 24)) {
                        Function.addCommand(Commands.dataSetValue(digit.nbtPath, StringTag("-")))
                        Function.addCommand(prepend)
                    }
                }
            }
        }.first
        Function.addCommand(encode)
        return SelectorVar(EntityTarget.UUIDText(StorageAccess.publishNbt(result)))
    }

    private fun literal(tag: IntArrayTag) = StorageAccess.literal(MCFPPUUIDType, CompilerValue.Nbt(NbtEncoding.snbt(tag)))
    private fun fail(message: String): Var<*> {
        LogProcessor.error(message)
        return UnknownVar("uuid").apply { type = MCFPPUUIDType; isError = true }
    }
}
