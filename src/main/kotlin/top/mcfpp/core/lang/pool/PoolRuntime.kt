package top.mcfpp.core.lang.pool

import top.mcfpp.analysis.Effect
import top.mcfpp.analysis.EffectAnalysis
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageLayout
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.Void
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.type.MCFPPType
import top.mcfpp.util.MCUUID
import top.mcfpp.util.TempPool
import java.util.UUID

internal class PoolRuntime(val layout: PoolLayout) {
    private val spawningTag = "mcfpp.ep.spawning"
    private val liveTag = "mcfpp.ep.live"

    fun initialize(dimension: String, position: String, discardResult: Boolean): Var<*> {
        val init = helper("pool_init") {
            val carriers = listOf(layout.active, layout.free)
            for (uuid in carriers) {
                emit("execute unless entity $uuid run summon minecraft:item_display ~ ~ ~ " +
                    "{UUID:${uuidTag(uuid)},Invulnerable:1b,Tags:[${quote(layout.ownerTag)}]}")
            }
            // The staged carrier also resolves a handle's UUID through its origin.
            emit("execute unless entity ${layout.staged} run summon minecraft:item ~ ~ ~ " +
                "{UUID:${uuidTag(layout.staged)},Invulnerable:1b," +
                "Item:{id:\"minecraft:structure_void\",count:1},Age:-32768s,PickupDelay:32767s,NoGravity:1b," +
                "Tags:[${quote(layout.ownerTag)}]}")
            for (objective in layout.fields.flatMap { it.leaves() }.mapNotNull { it.objective }) {
                emit("scoreboard objectives add $objective dummy")
            }
            emit("return run execute if entity ${layout.active} if entity ${layout.free} if entity ${layout.staged}")
        }
        return success(Command("execute in $dimension positioned $position run $init"), discardResult)
    }

    fun register(state: Var<*>, resultType: MCFPPType?, asTarget: (Command) -> Command): Var<*> {
        val input = temporary(layout.state)
        val target = NBTPath.stack.intIndex(0).memberIndex(TempPool.getVarIdentify()).toCommandPart()
        val result = resultType?.let(::temporary)
        StorageAccess.encodeTo(input.nbtPath, state)
        if (result != null) Function.addCommand(Commands.dataSetValue(result.nbtPath, CompoundTag()))
        val handle = result?.nbtPath?.memberIndex("handle")?.toCommandPart()
        val activate = helper("pool_activate") {
            emit("data modify entity @s Thrower set from $target")
            PoolStateStorage.replace(layout.fields, input.nbtPath, "")
            emit("tag @s add $liveTag")
            moveTo(layout.staged)
            if (handle != null) {
                // A set on a nested path creates the surrounding compound.
                emit("data modify $handle.slot set from entity @s UUID")
            }
            emit("return 1")
        }
        val create = helper("pool_spawn_slot") {
            emit("ride @s mount ${layout.free}")
            emit("tag @s remove $spawningTag")
        }
        val spawn = "summon minecraft:item ~ ~ ~ {Item:{id:\"minecraft:barrier\",count:1},Age:-32768s," +
            "PickupDelay:32767s,NoGravity:1b,Invulnerable:1b," +
            "Tags:[${quote(layout.ownerTag)},${quote(spawningTag)}]}"
        val caller = Function.currFunction
        val (select, selectFn) = Commands.tempFunction("pool_take_free_slot", caller) {
            emit("execute as ${layout.free} on passengers run return run $activate")
            emit("return fail")
        }
        caller.recordCall(selectFn)
        val register = helper("pool_register") {
            emit("data modify $target set from entity @s UUID")
            emit("execute if function ${selectFn.namespaceID} run return 1")
            repeat(8) { emit("execute at ${layout.free} run $spawn") }
            emit("execute at ${layout.free} as @e[type=minecraft:item,tag=${layout.ownerTag},tag=$spawningTag,distance=..1] run $create")
            emit("return run $select")
        }
        Function.addCommands(asTarget(register).buildMacroFunction())
        EffectAnalysis.recordEffect(Effect.ReadsRuntime)
        return result?.let(StorageAccess::publishNbt) ?: Void
    }

    fun each(action: Function, discardResult: Boolean): Var<*> {
        val publish = helper("pool_publish_slot") { moveTo(layout.active) }
        emit("execute as ${layout.staged} on passengers run $publish")
        val visit = "on passengers run function ${action.namespaceID}"
        if (discardResult) {
            Function.currFunction.recordCall(action)
            return success(Command("execute as ${layout.active} $visit"), discardResult = true)
        }
        val traverse = helper("pool_traverse") {
            Function.currFunction.recordCall(action)
            emit("execute $visit")
            emit("return 1")
        }
        return success(Command("execute as ${layout.active} run $traverse"))
    }

    /** A pending registration can be looked up or cancelled before its first traversal. */
    fun lookup(handle: Var<*>, discardResult: Boolean = false, visit: () -> Unit): Var<*> {
        val address = StorageAccess.ensure(handle).path
        StorageAccess.materialize(handle)
        val action = helper("pool_on_slot") {
            visit()
            emit("return 1")
        }
        Function.addCommands(Command("data modify entity ${layout.staged} Thrower set from")
            .build(address.memberIndex("slot").toCommandPart()).buildMacroFunction())
        return success(Command("execute as ${layout.staged} on origin if entity @s[tag=${layout.ownerTag},tag=$liveTag] run $action"), discardResult)
    }

    fun removeCurrent() {
        EffectAnalysis.recordEffect(Effect.ReadsRuntime)
        emit("tag @s remove $liveTag")
        emit("data remove entity @s Thrower")
        emit("data remove entity @s ${PoolStateStorage.path}")
        layout.fields.flatMap { it.leaves() }.mapNotNull { it.objective }.forEach {
            emit("scoreboard players reset @s $it")
        }
        moveTo(layout.free)
    }

    private fun moveTo(carrier: UUID) {
        emit("ride @s dismount")
        emit("ride @s mount $carrier")
    }
}

internal fun poolScore(): StorageLayout.Scoreboard =
    StorageLayout.Scoreboard(TempPool.getVarIdentify(), top.mcfpp.lib.SbObject.MCFPP_TEMP.name)

internal fun temporary(type: MCFPPType): Var<*> = type.buildUnConcrete(TempPool.getVarIdentify()).apply {
    isTemp = true
    nbtPath = NBTPath.stack.intIndex(0).memberIndex(identifier)
}

internal fun emit(command: String) = Function.addCommand(command)

internal fun helper(name: String, body: () -> Unit): Command {
    val caller = Function.currFunction
    val (command, function) = Commands.tempFunction(name, caller) { body() }
    caller.recordCall(function)
    return command
}

internal fun success(command: Command, discardResult: Boolean = false): Var<*> {
    EffectAnalysis.recordEffect(Effect.ReadsRuntime)
    if (discardResult) {
        Function.addCommands(command.buildMacroFunction())
        return Void
    }
    val result = ScoreBool(TempPool.getVarIdentify()).apply { isTemp = true }
    emit("scoreboard players set ${result.name} ${result.boolObject} 0")
    Function.addCommands(Command("execute store success score ${result.name} ${result.boolObject} run")
        .build(command).buildMacroFunction())
    return StorageAccess.publishBoolean(result, StorageLayout.Scoreboard(result.name, result.boolObject.name))
}

internal fun quote(text: String) = NbtEncoding.snbt(StringTag(text))
private fun uuidTag(uuid: UUID) = NbtEncoding.snbt(MCUUID(uuid).uuidNBT)
