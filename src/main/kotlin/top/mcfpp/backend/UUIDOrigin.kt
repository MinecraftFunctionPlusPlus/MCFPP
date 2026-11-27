package top.mcfpp.backend

import top.mcfpp.Project
import top.mcfpp.UuidOriginMode
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.MCInt
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.nbt.MCString
import top.mcfpp.lib.EntityTarget
import top.mcfpp.lib.EntitySource
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.optimization.PassIds
import top.mcfpp.type.MCFPPUUIDType
import top.mcfpp.util.MCUUID
import java.util.UUID

/** An item's origin resolves a UUID array without formatting it as hexadecimal text. */
internal object UUIDOrigin {
    private val item = UUID.fromString("c49fb9fb-fd06-4ba2-9aa3-f0cdbce46231")
    private const val repairName = "__uuid_origin/ensure"
    private const val forceChunk = "execute in minecraft:overworld run forceload add 0 0"
    private val ensureItem = "execute in minecraft:overworld if loaded 0 300 0 unless entity $item run return run summon minecraft:item 0 300 0 " +
        "{UUID:${NbtEncoding.snbt(MCUUID(item).uuidNBT)},Item:{id:\"minecraft:barrier\",count:1}," +
        "Age:-32768s,PickupDelay:32767s,NoGravity:1b,Invulnerable:1b}"

    // These targets resolve an item's thrower across dimensions.
    val enabled: Boolean get() = Project.config.version in setOf("26.2", "26.3")

    private fun textAt(source: NBTPath): MCString = StorageAccess.publishNbt(MCString().apply { nbtPath = source })

    private fun repair(): Function {
        val load = Project.projectLoad
        val scope = GlobalScope.getOrCreateNamespace(load.namespace).scope
        scope.functions[repairName]?.singleOrNull()?.let { return it }
        val helper = Function(repairName, load.namespace, null).apply {
            isDerivedImplementation = true
            bodyCompiled = true
            commands.add(Command(ensureItem))
            commands.add(Command("return run execute if entity $item"))
        }
        scope.addFunction(helper, false)
        load.commands.add(Command(forceChunk))
        load.commands.add(Commands.function(helper))
        load.recordCall(helper)
        return helper
    }

    // Prepare macro operands in the original context, then return from the enclosing accessor.
    private fun prepareReturningOperation(operation: Command, storedOperand: Var<*>? = null): Command {
        val returning = Command("return run").build(operation)
        val direct = storedOperand?.takeIf { !Project.config.debugInfo && Project.config.optimization.enabled(PassIds.COMMANDS) }
            ?.let { returning.buildMacroFunctionWithStoredField(it, StorageAccess.ensure(it).path) }
        val commands = if (direct == null) returning.buildMacroFunction() else arrayOf(direct)
        Function.addCommands(commands.copyOfRange(0, commands.lastIndex))
        return if (returning.isMacro) Command("return run").build(commands.last()) else commands.last()
    }

    private fun returnOperation(operation: Command, context: Command? = null, storedOperand: Var<*>? = null) {
        val tail = prepareReturningOperation(operation, storedOperand)
        Function.addCommand(context?.build(tail) ?: tail)
    }

    /** Serialized reference descriptors can still contain legacy UUID text. */
    fun access(source: NBTPath, operation: (Command) -> Command): Command = access(source, false, operation)

    fun access(source: NBTPath, knownUuidArray: Boolean, operation: (Command) -> Command): Command {
        if (!enabled) return operation(EntityTarget.UUIDText(textAt(source)).toCommandPart())
        val mode = Project.config.behavior.uuidOrigin
        val repair = if (mode == UuidOriginMode.EPHEMERAL) null else repair()
        val owner = Function.currFunction
        val textBranch = if (knownUuidArray) null else legacyBranch(source, owner, operation)
        return Commands.tempFunction("uuid_access", owner) { accessor ->
            if (textBranch != null) Function.addCommand(Command("execute unless data").build(source.intIndex(3).toCommandPart())
                .build("run").build(textBranch))
            if (mode == UuidOriginMode.EPHEMERAL) {
                ephemeral(source, accessor, operation)
                return@tempFunction
            }
            // A failed write on an unchanged Thrower still leaves the correct origin.
            Function.addCommand(Command("data modify entity $item Thrower set from").build(source.toCommandPart()))
            returnOperation(operation(Command("@s")), Command("execute as $item on origin run"))
            if (mode != UuidOriginMode.GLOBAL_CHECKED) return@tempFunction
            checkNotNull(repair)
            val (recover, recovery) = Commands.tempFunction("uuid_recover", accessor) { recovery ->
                Function.addCommand("execute if function ${repair.namespaceID} run return run function ${accessor.namespaceID}")
                recovery.recordCall(repair)
                // The chunk may still be loading its saved carrier. Resolve the UUID directly for this call.
                val uuid = StorageAccess.publishNbt(MCFPPUUIDType.buildUnConcrete("uuid_operand").apply { nbtPath = source })
                val selector = Command("@e[nbt={UUID:").buildMacro(uuid, false).build("},limit=1]", false)
                returnOperation(operation(selector), storedOperand = uuid)
            }
            // An existing carrier with no origin already establishes an unavailable target.
            Function.addCommand(Command("return run execute unless entity $item run").build(recover))
            accessor.recordCall(recovery)
        }.first
    }

    private fun legacyBranch(source: NBTPath, owner: Function, operation: (Command) -> Command): Command {
        val text = textAt(source)
        val legacy = Commands.fakeFunction(owner) { branch ->
            branch.namespace = owner.namespace
            returnOperation(operation(EntityTarget.UUIDText(text).toCommandPart()), storedOperand = text)
        }
        return legacy.singleOrNull() ?: Command("return run").build(
            Commands.tempFunction("uuid_legacy_target", owner) { Function.addCommands(legacy) }.first)
    }

    private fun ephemeral(source: NBTPath, accessor: Function, operation: (Command) -> Command) {
        val sourcePath = if (source.source is EntitySource) {
            val captured = MCFPPUUIDType.buildUnConcrete("uuid_operand")
            StorageAccess.ensure(captured).path.also { path ->
                Function.addCommand(Commands.dataSetValue(path, top.mcfpp.nbt.tags.collection.IntArrayTag(intArrayOf())))
                Function.addCommand(Commands.dataSetFrom(path, source))
            }
        } else source
        val tail = prepareReturningOperation(operation(Command("@s")))
        val run = Commands.tempFunction("uuid_ephemeral_action", accessor) {
            Function.addCommand(tail)
        }.first
        val result = MCInt()
        val success = MCInt()
        val (summoned, _) = Commands.tempFunction("uuid_ephemeral_item", accessor) {
            Function.addCommand("data merge entity @s {Item:{id:\"minecraft:barrier\",count:1}}")
            Function.addCommand(Command("data modify entity @s Thrower set from").build(sourcePath.toCommandPart()))
            Function.addCommand("scoreboard players set ${success.name} ${success.sbObject} 0")
            Function.addCommand("execute store success score ${success.name} ${success.sbObject} " +
                "store result score ${result.name} ${result.sbObject} on origin run $run")
            Function.addCommand("kill @s")
            Function.addCommand("execute unless score ${success.name} ${success.sbObject} matches 1 run return fail")
            Function.addCommand("return run scoreboard players get ${result.name} ${result.sbObject}")
        }
        Function.addCommand(Command("return run execute summon minecraft:item run").build(summoned))
    }

    /** A bare command argument still needs UUID text. Defer formatting to this boundary. */
    fun text(source: NBTPath, knownUuidArray: Boolean = false): MCString {
        val text = MCString()
        val destination = StorageAccess.ensure(text).path
        if (!enabled) {
            Function.addCommand(Commands.dataSetFrom(destination, source))
            return StorageAccess.publishNbt(text)
        }
        Function.addCommand(Commands.dataSetValue(destination, StringTag("")))
        val arrayBranch = Commands.tempFunction("uuid_to_text", Function.currFunction) {
            val uuid = StorageAccess.publishNbt(MCFPPUUIDType.buildUnConcrete("uuid_operand").apply { nbtPath = source })
            val rendered = UUIDOperations.target(uuid).entityTargetOrNull() as EntityTarget.UUIDText
            StorageAccess.encodeTo(destination, rendered.uuid)
        }.first
        if (knownUuidArray) Function.addCommand(arrayBranch)
        else {
            Function.addCommand(Command("execute if data").build(source.intIndex(3).toCommandPart()).build("run").build(arrayBranch))
            Function.addCommand(Command("execute unless data").build(source.intIndex(3).toCommandPart()).build("run")
                .build(Commands.dataSetFrom(destination, source)))
        }
        return StorageAccess.publishNbt(text)
    }
}
