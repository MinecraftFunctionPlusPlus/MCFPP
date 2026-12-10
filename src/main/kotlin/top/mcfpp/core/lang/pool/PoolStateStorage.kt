package top.mcfpp.core.lang.pool

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.OptionalExpression
import top.mcfpp.analysis.OptionalExpressions
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageLayout
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.ScoreOperation
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.Null
import top.mcfpp.core.lang.PropertyVar
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.core.lang.context.ContextBorrowPayload
import top.mcfpp.core.lang.context.ContextBorrowing
import top.mcfpp.core.lang.context.ContextRuntime
import top.mcfpp.core.lang.context.ExecutionContext
import top.mcfpp.core.lang.context.ScopedContextVar
import top.mcfpp.lib.NBTPath
import top.mcfpp.lib.SbObject
import top.mcfpp.model.CanSelectMember
import top.mcfpp.model.Member
import top.mcfpp.model.MemberLookup
import top.mcfpp.model.function.Function
import top.mcfpp.model.property.AbstractAccessor
import top.mcfpp.model.property.AnonymousNativeMutator
import top.mcfpp.model.property.Property
import top.mcfpp.model.withAccess
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool

internal object PoolStateStorage {
    const val path = "data.mcfpp_pool_state"
    fun field(path: String) = if (path.isEmpty()) this.path else "${this.path}.$path"
    fun child(base: String, path: String) = if (path.isEmpty()) base else "$base.$path"

    /** The input is an owned transfer buffer. Strip integer fields before the single entity write. */
    fun replace(fields: List<PoolField>, ownedInput: NBTPath, prefix: String) {
        val source = ownedInput.toCommandPart()
        val destination = "entity @s ${field(prefix)}"
        for (field in fields.flatMap { it.leaves() }) {
            val score = field.objective ?: continue
            val suffix = relative(prefix, field.nbtPath)
            val value = child(source.toString(), suffix)
            val optional = field.optional || field.presencePaths.isNotEmpty()
            if (optional) emit("scoreboard players reset @s $score")
            val presence = if (optional) "if data $value " else ""
            emit("execute ${presence}store result score @s $score run data get $value 1")
            emit("data remove $value")
        }
        emit("data modify $destination set from $source")
    }

    fun snapshot(target: NBTPath, fields: List<PoolField>, prefix: String) {
        val result = target.toCommandPart().toString()
        emit("data modify $result set from entity @s ${field(prefix)}")
        for (field in fields.flatMap { it.leaves() }) {
            val score = field.objective ?: continue
            val destination = child(result, relative(prefix, field.nbtPath))
            val presence = if (field.optional || field.presencePaths.isNotEmpty())
                "if score @s $score matches ${Int.MIN_VALUE}..${Int.MAX_VALUE} " else ""
            emit("execute ${presence}store result " +
                "$destination int 1 run scoreboard players get @s $score")
        }
    }

    private fun relative(prefix: String, path: String) = if (prefix.isEmpty()) path else path.removePrefix("$prefix.")
}

internal class PoolSlot(val layout: PoolLayout, val context: ExecutionContext) {
    val direct get() = ContextBorrowing.currentContext?.components?.executor == context.components.executor

    fun inSlot(action: () -> Unit) {
        ContextBorrowing.currentScope?.let(context::requireUsableIn)
            ?: throw ContextAccessException("Pool entry requires an active synchronous callback")
        if (direct) action()
        else {
            val slot = ContextRuntime.executor(context.executor)
            val command = helper("pool_slot", action)
            Function.addCommands(Command("execute as").build(slot).build("run").build(command).buildMacroFunction())
        }
    }
}

internal class PoolInteger(identifier: String) : MCInt(identifier)

internal class PoolEntryValue(name: String, type: MCFPPType, val slot: PoolSlot) : ScopedContextVar<PoolEntryValue>(name, type) {
    override val contextScope get() = slot.context.scope
    override fun requireUsableIn(scope: top.mcfpp.core.lang.context.ContextScope) = slot.context.requireUsableIn(scope)
    override fun borrowPayload() = PoolEntryPayload(slot, type)
    override fun clone() = PoolEntryValue(identifier, type, slot)

    override fun getMemberVar(key: String, accessModifier: Member.AccessModifier): MemberLookup<Var<*>> {
        if (key != "state") return MemberLookup.Missing
        requireBoundScope()
        return PoolStateAccessor(slot, slot.layout.state, "", slot.layout.fields).property(this, key) withAccess true
    }
}

internal data class PoolEntryPayload(val slot: PoolSlot, val type: MCFPPType) : ContextBorrowPayload.CustomPayload() {
    override val owner get() = slot.context
    override val encoder get() = ContextRuntime
    override val kind get() = "pool-entry:${slot.layout.id}"
    override val borrowType get() = type
    override fun adapter(name: String, type: MCFPPType): ScopedContextVar<*> {
        if (type != this.type) throw ContextAccessException("Pool entry cannot be erased or stored as '$type'")
        return PoolEntryValue(name, type, slot)
    }
}

internal data class PoolStatePayload(
    val slot: PoolSlot,
    val type: MCFPPType,
    val prefix: String,
    val fields: List<PoolField>,
) : ContextBorrowPayload.CustomPayload() {
    override val owner get() = slot.context
    override val encoder get() = ContextRuntime
    override val kind get() = "pool-state:${slot.layout.id}:$prefix"
    override val borrowType get() = type
    override fun adapter(name: String, type: MCFPPType): ScopedContextVar<*> {
        if (type != this.type) throw ContextAccessException("Pool state cannot be erased or stored as '$type'")
        return PoolStateValue(name, type, slot, prefix, fields)
    }
}

internal class PoolStateValue(
    name: String,
    type: MCFPPType,
    val slot: PoolSlot,
    val prefix: String,
    val fields: List<PoolField>,
) : ScopedContextVar<PoolStateValue>(name, type) {
    override val contextScope get() = slot.context.scope
    override fun requireUsableIn(scope: top.mcfpp.core.lang.context.ContextScope) = slot.context.requireUsableIn(scope)
    override fun borrowPayload() = PoolStatePayload(slot, type, prefix, fields)
    override fun clone() = PoolStateValue(identifier, type, slot, prefix, fields)

    /** A narrower state schema keeps the slot's existing locations and integer objectives. */
    fun narrow(target: MCFPPType): PoolStateValue {
        requireBoundScope()
        if (target !is MCFPPDataTemplateType || !target.isSubOf(type))
            throw ContextAccessException("Pool state requires a narrower data template, found '$target'")
        return PoolStateValue(identifier, target, slot, prefix, projectPoolFields(fields, target))
    }

    override fun getMemberVar(key: String, accessModifier: Member.AccessModifier): MemberLookup<Var<*>> {
        requireBoundScope()
        val field = fields.firstOrNull { it.name == key } ?: return MemberLookup.Missing
        return PoolStateAccessor(slot, field.type, field.nbtPath, field.children, field)
            .property(this, key) withAccess (accessModifier >= field.declaration.accessModifier)
    }

    fun snapshot(): Var<*> {
        return snapshotInto(temporary(type))
    }

    fun snapshotInto(result: Var<*>): Var<*> {
        slot.inSlot { PoolStateStorage.snapshot(result.nbtPath, fields, prefix) }
        // Each entry already satisfies the state schema. Retain field initialization
        // when an intervening call invalidates the snapshot's aggregate type facts.
        return StorageAccess.publishNbt(result).also(StorageAccess::bindIncomingParameter)
    }
}

internal class PoolStateAccessor(
    private val slot: PoolSlot,
    private val type: MCFPPType,
    private val path: String,
    private val children: List<PoolField>?,
    private val field: PoolField? = null,
) : AbstractAccessor() {
    private val score get() = field?.objective
    private val address get() = "entity @s ${PoolStateStorage.field(path)}"

    fun property(caller: Var<*>, name: String): PropertyVar {
        val value = type.buildUnConcrete(name)
        val setter = AnonymousNativeMutator { _, input -> if (write(input)) value else UnknownVar(name, type) }
        return PropertyVar(Property(name, this, setter.takeUnless { field?.declaration?.isConst == true }), value, caller)
    }

    override fun getter(caller: CanSelectMember, field: Var<*>): Var<*> = read()

    fun assumePresent(): Var<*> = readPresent()

    fun readInto(result: Var<*>): Var<*>? {
        if (field?.optional == true || score != null) return null
        val nested = children
        if (nested != null)
            return PoolStateValue(result.identifier, type, slot, path, nested).snapshotInto(result)
        slot.inSlot { emit("data modify ${result.nbtPath.toCommandPart()} set from $address") }
        return publishField(result)
    }

    fun read(): Var<*> {
        if (field?.optional != true) return readPresent()
        return OptionalExpression(type, field.declaration.isConst != true) { yes, no ->
            OptionalExpressions.branch(present(), yes = { yes(readPresent()) }, no = no)
        }
    }

    private fun present(): Var<*> {
        val test = score?.let { "score @s $it matches ${Int.MIN_VALUE}..${Int.MAX_VALUE}" } ?: "data $address"
        val result = top.mcfpp.core.lang.bool.ScoreBool(TempPool.getVarIdentify())
        slot.inSlot { emit("execute store success score ${result.name} ${result.boolObject} if $test") }
        return StorageAccess.publishBoolean(result, StorageLayout.Scoreboard(result.name, result.boolObject.name))
    }

    fun presence(positive: Boolean): Var<*> =
        if (positive) present() else StorageAccess.unary(present(), "!")

    private fun readPresent(): Var<*> {
        children?.let { return PoolStateValue(TempPool.getVarIdentify(), type, slot, path, it) }
        score?.let { objective ->
            val value = PoolInteger(TempPool.getVarIdentify()).apply { isTemp = true }
            val register = if (slot.direct) StorageLayout.Scoreboard("@s", objective) else poolScore().also { result ->
                if (field?.optional == true) emit("scoreboard players set ${result.player} ${result.objective} 0")
                slot.inSlot { emit("scoreboard players operation ${result.player} ${result.objective} = @s $objective") }
            }
            value.sbObject = SbObject(register.objective)
            return StorageAccess.publishScore(value, register)
        }
        val result = temporary(type)
        slot.inSlot { emit("data modify ${result.nbtPath.toCommandPart()} set from $address") }
        return publishField(result)
    }

    private fun publishField(result: Var<*>): Var<*> = StorageAccess.publishNbt(result).also {
        if (type is MCFPPDataTemplateType) StorageAccess.bindIncomingParameter(it)
    }

    fun write(value: Var<*>, operation: ScoreOperation = ScoreOperation.SET): Boolean {
        if (value.isError) return false
        if (field?.declaration?.isConst == true) {
            LogProcessor.error("Cannot change constant EntityPool state field '${field.name}'")
            return false
        }
        if (value === Null) {
            if (field?.optional != true) {
                LogProcessor.error("Only optional EntityPool state fields can be deleted")
                return false
            }
            slot.inSlot {
                if (score != null) emit("scoreboard players reset @s $score")
                else emit("data remove $address")
                children.orEmpty().flatMap { it.leaves() }.mapNotNull { it.objective }.forEach {
                    emit("scoreboard players reset @s $it")
                }
            }
            return true
        }
        val input = when (value) {
            is PoolStateValue -> value.snapshot()
            is OptionalExpression -> OptionalExpressions.require(value)
            else -> value
        }
        val converted = input.implicitCast(type)
        if (converted.isError) return false
        val objective = score
        if (objective != null && converted is MCInt) {
            val target = Command("@s $objective")
            val constant = (PoolTypes.payload(StorageAccess.snapshot(converted)) as? CompilerValue.Integral)?.value
            val command = when {
                constant != null && operation == ScoreOperation.SET -> Command("scoreboard players set @s $objective $constant")
                constant != null && operation.immediate(constant) != null -> requireNotNull(operation.immediate(constant))(target)
                else -> {
                    val source = StorageAccess.intRegister(converted)
                    val stable = if (slot.direct || source.player != "@s") source else poolScore().also {
                        emit("scoreboard players operation ${it.player} ${it.objective} = ${source.player} ${source.objective}")
                    }
                    operation.command(target, Command("${stable.player} ${stable.objective}"))
                }
            }
            slot.inSlot { Function.addCommand(command) }
        } else {
            val transfer = temporary(type)
            StorageAccess.encodeTo(transfer.nbtPath, converted)
            slot.inSlot {
                if (children != null) PoolStateStorage.replace(children, transfer.nbtPath, path)
                else emit("data modify $address set from ${transfer.nbtPath.toCommandPart()}")
            }
        }
        return true
    }

    fun compound(operator: String, value: () -> Var<*>) {
        val operation = ScoreOperation.compoundAssignment(operator)
        if (score != null && operation != null && field?.optional != true) {
            write(value(), operation)
        } else {
            val before = StorageAccess.capture(read())
            write(StorageAccess.binary(before, value(), operator.dropLast(1)))
        }
    }
}
