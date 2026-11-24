package top.mcfpp.core.lang.ref

import top.mcfpp.analysis.*
import top.mcfpp.backend.EntityContextCommandOperations
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.backend.ReferenceAccessHelpers
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.ReferenceCommands
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.Void
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.context.*
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.primitive.ByteTag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor

/** The shared public-reference boundary for source methods, projections and MNI. */
object ReferenceAccess {
    fun requireReadable(reference: Var<*>) {
        top.mcfpp.core.lang.entity.DisplayProperties.readable(reference)
        requireReference(reference)
        ReferenceValues.provenance(reference).forEach(ContextBorrowing::requireUsable)
        val metadata = ReferenceValues.metadata(reference)
        val descriptor = metadata?.staticDescriptor
        if (descriptor != null && descriptor.kind in setOf(ReferenceKind.SCORE_ENTITY, ReferenceKind.NBT_ENTITY) &&
            metadata?.targetFacts?.selectingSingleEntity != true)
            throw ContextAccessException("Entity data references require a provably single target for tryRead; enter withEntityCtx or use a known limit of 1")
    }

    fun set(reference: Var<*>, input: Var<*>): Var<*> = try {
        if (top.mcfpp.core.lang.entity.DisplayProperties.recognizes(reference))
            return top.mcfpp.core.lang.entity.DisplayProperties.set(reference, input)
        val type = requireReference(reference)
        ReferenceValues.provenance(reference).forEach(ContextBorrowing::requireUsable)
        ContextBorrowing.escapeDiagnostic(input, "an external reference target")?.let { throw ContextAccessException(it) }
        if (reference.isError || input.isError) returnError("Cannot write an invalid reference or value") else {
            if (TypeRelations.resolveImplicitConversion(input.type, type.valueType) == null)
                returnError("Cannot assign '${input.type.typeName}' to '${type.valueType.typeName}' reference target")
            else {
                // Capture shared operands before flushing or invalidating aliases.
                val fixed = ReferenceValues.fixedScore(reference)
                val owned = if (fixed != null) reference else StorageAccess.capture(reference)
                val converted = input.implicitCast(type.valueType)
                val scoreTemporary = fixed != null && converted is MCInt && converted.isTemp &&
                    converted.storageBinding?.let { binding ->
                        binding.place == binding.data.root && binding.location.frameOffset == 0 &&
                            binding.data.layout is StorageLayout.Scoreboard &&
                            binding.data.facts.read(binding.place)?.state == ValueState.INITIALIZED
                    } == true
                val value = if (scoreTemporary) converted else StorageAccess.capture(converted)
                if (owned.isError || value.isError) returnError("Cannot capture reference write operands") else {
                    val observed = StorageAccess.visibleValues(Function.currFunction.scope)
                    val descriptor = if (fixed != null) ReferenceValues.descriptor(reference) else ReferenceValues.descriptor(owned)
                    flushAliased(observed, descriptor)
                    if (fixed != null) writeFixedScore(fixed, value as MCInt)
                    else {
                        // Block writes use the captured storage payload across the dimension boundary.
                        val literal = if (descriptor?.kind in setOf(ReferenceKind.NBT_STORAGE, ReferenceKind.NBT_ENTITY))
                            StorageAccess.constantEncoding(value)?.let(NbtEncoding::snbt) else null
                        if (literal == null) StorageAccess.materialize(value)
                        if (descriptor != null) emitKnown(owned, descriptor) { target ->
                            ReferenceCommands.write(owned, descriptor.kind,
                                if (literal != null) top.mcfpp.lib.NBTPath.temp else StorageAccess.ensure(value).path, target,
                                multiple = descriptor.kind == ReferenceKind.NBT_ENTITY &&
                                    ReferenceValues.metadata(owned)?.targetFacts?.selectingSingleEntity != true,
                                pathShape = descriptor.pathShape, literalValue = literal)
                        } else dynamic(owned, value, reading = false)
                    }
                    barrierAliased(observed, descriptor)
                    EffectAnalysis.recordEffect(Effect.Unknown)
                    Void
                }
            }
        }
    } catch (failure: ContextAccessException) { returnError(failure.message.orEmpty()) }

    /** The result slot is empty on failure; success is independent of the numeric value. */
    fun readInto(reference: Var<*>, destination: Var<*>, success: ScoreBool) {
        requireReadable(reference)
        if (top.mcfpp.core.lang.entity.DisplayProperties.recognizes(reference)) {
            top.mcfpp.core.lang.entity.DisplayProperties.readInto(reference, destination, success)
            return
        }
        val type = requireReference(reference)
        if (destination.type != type.valueType)
            throw ContextAccessException("Reference read destination must have type '${type.valueType.typeName}'")
        val fixed = ReferenceValues.fixedScore(reference)
        val owned = if (fixed != null) reference else StorageAccess.capture(reference)
        if (owned.isError) throw ContextAccessException("Cannot capture reference read operand")
        val descriptor = ReferenceValues.descriptor(owned)
        flushAliased(StorageAccess.visibleValues(Function.currFunction.scope), descriptor)
        val destinationPath = StorageAccess.ensure(destination).path
        val enum = destination.type as? MCFPPEnumType
        val decoded = enum != null && ReferenceValues.fixedStorageMembers(owned)?.let { (storage, fields) ->
            top.mcfpp.backend.EnumLookup().decodeStorage(enum.enum, storage, fields, destinationPath)
        } == true
        if (!decoded) {
            val path = if (enum == null) destinationPath else top.mcfpp.lib.NBTPath.stack.intIndex(0)
                .memberIndex(top.mcfpp.util.TempPool.getVarIdentify())
            // An unconditional fixed score read sets both stores even when the score is absent.
            if (fixed == null) {
                Function.addCommand(Command("data remove").build(path.toCommandPart()))
                Function.addCommand("scoreboard players set ${success.name} ${success.boolObject} 0")
            }
            if (descriptor != null) emitKnown(owned, descriptor) { target ->
                ReferenceCommands.read(owned, descriptor.kind, path,
                    Command("execute store success score ${success.name} ${success.boolObject} run"), target, descriptor.pathShape)
            } else {
                dynamic(owned, null, reading = true)
                Function.addCommand(Command("execute store result score ${success.name} ${success.boolObject} run data get")
                    .build(ReferenceAccessHelpers.request.memberIndex("success").toCommandPart()).build("1"))
                Function.addCommand(Commands.dataSetFrom(path, ReferenceAccessHelpers.request.memberIndex("value")))
                Function.addCommand(Command("data remove").build(ReferenceAccessHelpers.request.toCommandPart()))
            }
            Function.addCommand(Command("execute if score ${success.name} ${success.boolObject} matches 0 run data remove")
                .build(path.toCommandPart()))
            if (enum != null) top.mcfpp.backend.EnumLookup().decode(enum.enum, path, destinationPath)
        }
        if (enum != null) {
            Function.addCommand(Command("execute store success score ${success.name} ${success.boolObject} if data")
                .build(destinationPath.toCommandPart()))
        }
        StorageAccess.publishNbt(destination)
        StorageAccess.publishBoolean(success, StorageLayout.Scoreboard(success.name, success.boolObject.toString()))
        EffectAnalysis.recordEffect(Effect.ReadsRuntime)
    }

    internal fun flushAliased(observed: Collection<Var<*>>, descriptor: ReferenceDescriptor?) {
        if (observed.isEmpty()) return
        when (descriptor?.kind) {
            null -> StorageAccess.flush(observed)
            ReferenceKind.NBT_ENTITY, ReferenceKind.NBT_BLOCK -> Unit
            ReferenceKind.NBT_STORAGE -> {
                val storage = ReferenceValues.storageNamespace(descriptor)
                if (storage == null || storage in setOf("mcfpp:system", "mcfpp:frames")) StorageAccess.flush(observed)
                else StorageAccess.flush(observed.filter {
                    (it.storageBinding?.data?.path?.source as? top.mcfpp.lib.StorageSource)?.storage == storage
                })
            }
            ReferenceKind.SCORE_HOLDER, ReferenceKind.SCORE_ENTITY -> {
                val objective = ReferenceValues.scoreObjective(descriptor)
                if (objective == null) StorageAccess.flush(observed)
                else StorageAccess.flush(observed.filter {
                    it.storageBinding?.data?.usesScoreObjective(objective) == true
                })
            }
        }
    }

    private fun barrierAliased(observed: Collection<Var<*>>, descriptor: ReferenceDescriptor?) {
        if (observed.isEmpty()) return
        when (descriptor?.kind) {
            null -> StorageAccess.applyEffect(observed, Effect.Unknown)
            ReferenceKind.NBT_ENTITY, ReferenceKind.NBT_BLOCK -> Unit
            ReferenceKind.NBT_STORAGE -> {
                val storage = ReferenceValues.storageNamespace(descriptor)
                if (storage == null || storage in setOf("mcfpp:system", "mcfpp:frames"))
                    StorageAccess.applyEffect(observed, Effect.Unknown)
                else StorageAccess.applyEffect(observed.filter {
                    (it.storageBinding?.data?.path?.source as? top.mcfpp.lib.StorageSource)?.storage == storage
                }, Effect.Unknown)
            }
            ReferenceKind.SCORE_HOLDER, ReferenceKind.SCORE_ENTITY -> {
                val objective = ReferenceValues.scoreObjective(descriptor)
                if (objective == null) StorageAccess.applyEffect(observed, Effect.Unknown)
                else StorageAccess.barrierAfterScoreSet(observed, objective)
            }
        }
    }

    private fun writeFixedScore(destination: StorageLayout.Scoreboard, value: MCInt) {
        val closed = (StorageAccess.snapshot(value) as? CompilerValue.Typed)?.payload as? CompilerValue.Integral
        val target = "${destination.player} ${destination.objective}"
        if (closed != null) Function.addCommand("scoreboard players set $target ${closed.value}")
        else {
            val source = StorageAccess.intRegister(value)
            Function.addCommand("scoreboard players operation $target = ${source.player} ${source.objective}")
        }
    }

    private fun requireReference(value: Var<*>): MCFPPReferenceType = value.type as? MCFPPReferenceType
        ?: throw ContextAccessException("Reference access requires ScoreRef or NBTRef<T>")

    internal fun emitKnown(reference: Var<*>, descriptor: ReferenceDescriptor, build: (Command?) -> Command) {
        val command = if (descriptor.targetShape == ReferenceTargetShape.BoundExecutor) {
            val targetRecord = descriptor.fields.fields["target"] as? CompilerValue.Record
            val marker = (targetRecord?.fields?.get("borrow") as? CompilerValue.Text)?.value
            val target = ReferenceValues.metadata(reference)?.borrows.orEmpty().filterIsInstance<ContextBorrowPayload.Executor>()
                .singleOrNull { ReferenceValues.borrowIdentity(it) == marker }
                ?: throw ContextAccessException("Scoped reference requires its retained executor capability")
            EntityContextCommandOperations.command(listOf(target.adapter("reference_executor", MCFPPEntityType.NormalSelector))) {
                build(it.single())
            }
        } else if (descriptor.targetShape == ReferenceTargetShape.UUIDValue) {
            top.mcfpp.backend.UUIDOrigin.access(ReferenceValues.uuidValuePath(reference), build)
        } else build(descriptor.targetShape?.let { requireNotNull(ReferenceValues.entityTarget(reference, descriptor)).toCommandPart() })
        Function.addCommands(command.buildMacroFunction())
    }

    private fun dynamic(reference: Var<*>, input: Var<*>?, reading: Boolean) {
        val request = ReferenceAccessHelpers.request
        Function.addCommand(Commands.dataSetValue(request, CompoundTag("success" to ByteTag(0))))
        StorageAccess.encodeTo(request.memberIndex("reference"), reference)
        Function.addCommand(Command("data remove").build(request.memberIndex("reference").memberIndex("resolvedTarget").toCommandPart()))
        if (input != null) StorageAccess.encodeTo(request.memberIndex("input"), input)
        val method = if (reading) "read" else "write"
        fun dispatch(excludeBound: Boolean) {
            val field = ReferenceValues.field(requestReference(reference), method, MCFPPBaseType.String)
            val commands = Command("function").buildMacro(field).buildMacroFunction()
            val condition = Command("execute if data").build(request.memberIndex("reference").memberIndex(method).toCommandPart())
            if (excludeBound) condition.build("unless data").build(request.memberIndex("reference").memberIndex("target").toCommandPart())
                .build("{kind:\"bound_executor\"}", false)
            commands[commands.lastIndex] = condition.build("run").build(commands.last())
            Function.addCommands(commands)
        }
        // Preserve the entire encoder operation, including any prefix supplied by a custom encoder.
        for (borrow in ReferenceValues.provenance(reference).filterIsInstance<ContextBorrowPayload.Executor>()) {
            ContextBorrowing.requireUsable(borrow)
            val operation = EntityContextCommandOperations.command(listOf(borrow.adapter("reference_executor", MCFPPEntityType.NormalSelector))) { targets ->
                val branch = Commands.tempFunction("reference_borrow", Function.currFunction) {
                    Function.addCommands(Command("data modify").build(request.memberIndex("reference").memberIndex("resolvedTarget").toCommandPart())
                        .build("set value \"").build(targets.single(), false).build("\"", false).buildMacroFunction())
                    dispatch(excludeBound = false)
                }
                branch.second.actualCallBody = true
                branch.first
            }
            val pattern = NbtEncoding.snbt(CompoundTag(
                "kind" to StringTag("bound_executor"), "borrow" to StringTag(ReferenceValues.borrowIdentity(borrow))))
            Function.addCommands(Command("execute if data").build(request.memberIndex("reference").memberIndex("target").toCommandPart())
                .build(pattern, false).build("run").build(operation).buildMacroFunction())
        }
        dispatch(excludeBound = true)
        if (!reading) Function.addCommand(Command("data remove").build(request.toCommandPart()))
    }

    private fun requestReference(original: Var<*>): ReferenceVar = (original.type as MCFPPReferenceType)
        .buildUnConcrete("reference_request").apply {
            nbtPath = ReferenceAccessHelpers.request.memberIndex("reference")
            StorageAccess.publishNbt(this)
        }

    private fun returnError(message: String): Var<*> {
        LogProcessor.error(message)
        return UnknownVar("reference_access").apply { isError = true }
    }
}
