package top.mcfpp.analysis

import top.mcfpp.Project
import top.mcfpp.command.Command
import top.mcfpp.command.CommandTag
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.core.lang.context.ContextBorrowing
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.optimization.PassIds
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool
import top.mcfpp.analysis.StorageBindings.declare
import top.mcfpp.analysis.StorageBindings.ensure
import top.mcfpp.analysis.StorageBindings.erasedTypes
import top.mcfpp.analysis.StorageConversions.actualType
import top.mcfpp.analysis.StorageConversions.adapter
import top.mcfpp.analysis.StorageConversions.error
import top.mcfpp.analysis.StorageConversions.restore
import top.mcfpp.analysis.StorageConversions.view
import top.mcfpp.analysis.StorageLiterals.boundTypes
import top.mcfpp.analysis.StorageLiterals.seedSnapshot
import top.mcfpp.analysis.StoragePathEncoding.emit
import top.mcfpp.analysis.StoragePathEncoding.encodeTo
import top.mcfpp.analysis.StoragePathEncoding.hasRuntimeRepresentation
import top.mcfpp.analysis.StorageReads.accessFacts
import top.mcfpp.analysis.StorageReads.constantFor
import top.mcfpp.analysis.StorageReads.read
import top.mcfpp.analysis.StorageReads.snapshot
import top.mcfpp.analysis.StorageTempAllocation.inFrame
import top.mcfpp.analysis.StorageTempAllocation.publishNbt
import top.mcfpp.analysis.StorageWrites.write

internal object StoragePayloads {
    fun hasActualPayload(value: Var<*>): Boolean {
        ContextBorrowing.payload(value)?.let { return ContextBorrowing.diagnostic(value) == null }
        if (snapshot(value) != null) return true
        val binding = value.storageBinding ?: return false
        if (binding.data.facts.read(binding.place)?.state != ValueState.INITIALIZED) return false
        if (selectorProgram(binding) != null) return true
        val actual = actualType(value)
        if (hasRuntimeRepresentation(value)) return true
        if (actual !is MCFPPDataTemplateType) return false
        return actual.instanceFields.all { field ->
            val child = adapter(field.type, field.identifier, binding.field(field.identifier))
            field.nullable && binding.data.facts.read(child.storageBinding!!.place)?.state.let { it == null || it == ValueState.UNINITIALIZED } || hasActualPayload(child)
        }
    }

    fun actualView(value: Var<*>): Var<*> {
        val binding = value.storageBinding ?: return error(value.type, "Value has no initialized producer")
        val actual = (binding.data.facts.read(binding.place)?.type as? TypeKnowledge.Exact)?.type
            ?.let(binding.data.types::get)
            ?: return error(value.type, "Actual type is unknown; use 'as' before a concrete operation")
        if (actual in erasedTypes) return error(value.type, "Erased type has no concrete producer evidence")
        return read(view(value, actual, diagnose = false))
    }

    fun selectorProgram(binding: StorageBinding): top.mcfpp.lib.SelectorExpression? {
        val value = binding.data.facts.read(binding.place)?.value
        if (value is ValueKnowledge.Program) return value.expression
        var closed = (value as? ValueKnowledge.Constant)?.value ?: return null
        while (closed is CompilerValue.Typed && closed.payload is CompilerValue.Typed) closed = closed.payload
        return (closed as? CompilerValue.Typed)?.let(top.mcfpp.lib.SelectorExpression::restore)
    }

    fun entityTarget(binding: StorageBinding): top.mcfpp.lib.EntityTarget? =
        selectorProgram(binding)?.target(binding.data.types, binding)

    fun capturePayload(type: MCFPPType, source: Var<*>, name: String,
                       sourceFrameOffset: Int = 0, targetFrame: Int = 0): Var<*>? {
        ContextBorrowing.payload(source)?.let { payload ->
            return try {
                ContextBorrowing.requireUsable(payload)
                payload.adapter(name, type).also { captured ->
                    captured.bindDeclaration(name)
                    captured.isTemp = true
                }
            } catch (failure: ContextAccessException) { error(type, failure.message.orEmpty()) }
        }
        val binding = source.storageBinding ?: return null
        val expression = selectorProgram(binding)
        if (expression == null) {
            if (source.type != type && !source.type.isSubOf(type) && type !in erasedTypes) return null
            val closed = snapshot(source)
            if (closed == null) {
                if (actualType(source) is MCFPPReferenceType && hasRuntimeRepresentation(source)) {
                    val result = type.buildUnConcrete(name)
                    result.nbtPath = NBTPath.stack.intIndex(targetFrame).memberIndex(name)
                    encodeTo(result.nbtPath, adapter(source.type, source.identifier, inFrame(binding, sourceFrameOffset)))
                    publishNbt(result)
                    copyRuntimeEvidence(binding, ensure(result))
                    return result
                }
                val actual = actualType(source) as? MCFPPDataTemplateType ?: return null
                if (!hasActualPayload(source)) return null
                val result = type.buildUnConcrete(name)
                val target = declare(result, Symbol(SymbolId.fresh(), name, type.typeId, mutable = true))
                target.data.retainCompilerValue()
                target.data.types.putAll(binding.data.types)
                target.data.types[actual.typeId] = actual
                target.data.path = NBTPath.stack.intIndex(targetFrame).memberIndex(name)
                target.data.write(target.place, ValueFacts(TypeKnowledge.Exact(actual.typeId), ValueKnowledge.Unknown))
                if (actual.instanceFields.any { it.type.hasRuntimeRepresentation }) emit(Commands.dataSetValue(target.path, CompoundTag()))
                for (field in actual.instanceFields) {
                    val original = inFrame(binding, sourceFrameOffset).field(field.identifier)
                    if (original.data.facts.read(original.place)?.state != ValueState.INITIALIZED) continue
                    val input = adapter(field.type, field.identifier, original)
                    val destination = target.field(field.identifier)
                    if (hasRuntimeRepresentation(input)) {
                        target.data.registerLayout(destination.place, StorageLayout.Nbt(destination.path.source.toString(), destination.path.toCommandPart().toString()))
                        encodeTo(destination.path, input)
                        target.data.facts.copyFrom(binding.data.facts, original.place, destination.place)
                        copyCallableEvidence(original, destination)
                    } else {
                        val captured = capturePayload(field.type, input, TempPool.getVarIdentify(), 0, targetFrame) ?: return null
                        val child = captured.storageBinding ?: return null
                        target.data.registerLayout(destination.place, StorageLayout.CompilerOnly)
                        target.data.types.putAll(child.data.types)
                        target.data.inheritSources(child.data)
                        target.data.facts.copyFrom(child.data.facts, child.place, destination.place)
                        copyCallableEvidence(child, destination)
                    }
                }
                return adapter(type, name, target)
            }
            val result = captureClosed(source, closed, name) ?: return null
            val captured = ensure(result)
            val formal = type.buildUnConcrete(name)
            val target = declare(formal, Symbol(SymbolId.fresh(), name, type.typeId, mutable = true))
            target.data.retainCompilerValue()
            target.data.path = NBTPath.stack.intIndex(targetFrame).memberIndex(name)
            target.data.types.putAll(captured.data.types)
            target.data.types.putIfAbsent(type.typeId, type)
            target.data.facts.copyFrom(captured.data.facts, captured.place, target.place)
            copyCallableEvidence(captured, target)
            return adapter(type, name, target)
        }
        if (type !is MCFPPEntityType && type !in erasedTypes) return null
        val actualSource = inFrame(binding, sourceFrameOffset)
        val entity = expression.target(binding.data.types, actualSource) ?: return null
        val symbol = Symbol(SymbolId.fresh(), name, type.typeId, mutable = true)
        val place = Place(symbol.id)
        val path = NBTPath.stack.intIndex(targetFrame).memberIndex(name)
        val data = StoredData(place, path, layout = StorageLayout.CompilerOnly)
        val copied = top.mcfpp.lib.SelectorExpression.capture(entity, data, actualFrame = targetFrame) ?: return null
        data.declarations[place] = symbol
        EffectAnalysis.declared(place)
        data.types.putAll(binding.data.types)
        val producer = actualType(source)
        data.types.putIfAbsent(producer.typeId, producer)
        data.types.putIfAbsent(type.typeId, type)
        data.facts.initialize(place, ValueFacts(TypeKnowledge.Exact(producer.typeId),
            ValueKnowledge.Program(copied)))
        // This declaration owns a new operand copy, even when its public type is erased.
        return adapter(type, name, StorageBinding(data, place, path)).apply {
            this.symbol = symbol
        }
    }

    fun rebasePayload(value: Var<*>, frameOffset: Int): Var<*> {
        val binding = value.storageBinding ?: return value
        return adapter(value.type, value.identifier, inFrame(binding, frameOffset)).apply { symbol = value.symbol }
    }

    internal fun freezeReadonly(value: Var<*>, name: String): Var<*>? {
        ContextBorrowing.escapeDiagnostic(value, "a readonly specialization")?.let {
            LogProcessor.error(it)
            return null
        }
        val snapshot = top.mcfpp.analysis.StorageAccess.snapshot(value) ?: return null
        val types = HashMap(value.storageBinding?.data?.types.orEmpty())
        types.putIfAbsent(value.type.typeId, value.type)
        if (value is MCFPPTypeVar) types[value.value.typeId] = value.value
        MCFPPType.registerSnapshotTypes(snapshot, types)
        val frozen = restore(value.type, snapshot, name, types) ?: return null
        frozen.isConst = true
        frozen.isStatic = true
        val declaration = Symbol(SymbolId.fresh(), name, frozen.type.typeId, mutable = false, readonly = true)
        frozen.symbol = declaration
        val place = Place(declaration.id)
        val data = StoredData(place, frozen.nbtPath.clone(), layout = StorageLayout.CompilerOnly)
        data.types.putAll(types)
        data.declarations[place] = declaration
        data.facts.initialize(place, ValueFacts(TypeKnowledge.Exact((snapshot as? CompilerValue.Typed)?.type
            ?: frozen.type.typeId), ValueKnowledge.Constant(snapshot)))
        seedSnapshot(data, place, snapshot)
        frozen.storageBinding = StorageBinding(data, place, data.path)
        value.storageBinding?.let { copyCallableEvidence(it, frozen.storageBinding!!) }
        return frozen
    }

    fun capture(value: Var<*>): Var<*> = capture(value, keepIntScore = false)

    internal fun capture(value: Var<*>, keepIntScore: Boolean): Var<*> {
        if (value === top.mcfpp.core.lang.Null || value.type == MCFPPPrivateType.Null) return top.mcfpp.core.lang.Null
        if (value is top.mcfpp.core.lang.pool.PoolStateValue) return value.snapshot()
        if (value is OptionalExpression) return capture(OptionalExpressions.require(value))
        if (value is top.mcfpp.core.lang.bool.RuntimePredicate) return capture(value.materializePredicate())
        if (value.isError) return value
        if (NullableStorage.isOptional(value)) {
            when (NullableStorage.knownPresence(value)) {
                Presence.Absent -> return top.mcfpp.core.lang.Null
                Presence.Unknown -> {
                    val actual = NullableStorage.backingVar(value)
                    val result = actual.type.buildUnConcrete(TempPool.getVarIdentify()).apply {
                        isTemp = true
                        nullable = true
                        nbtPath = NBTPath.stack.intIndex(0).memberIndex(identifier)
                    }
                    declare(result, Symbol(SymbolId.fresh(), result.identifier, result.type.typeId, mutable = true))
                    return NullableStorage.writeOptional(result, value)
                }
                Presence.Present -> {}
            }
        }
        // Capture the property value, not the accessor wrapper's uninitialized slot.
        if (value is top.mcfpp.core.lang.PropertyVar) return capture(value.get(), keepIntScore)
        ContextBorrowing.diagnostic(value)?.let { return error(value.type, it) }
        ContextBorrowing.payload(value)?.let {
            return capturePayload(value.type, value, TempPool.getVarIdentify())
                ?: error(value.type, "Cannot borrow scoped context value")
        }
        val sourceBinding = ensure(value)
        val fact = accessFacts(value)
        if (fact?.state != ValueState.INITIALIZED) {
            LogProcessor.error("Cannot capture uninitialized variable '${value.identifier}'")
            return UnknownVar(value.identifier, value.type)
        }
        val score = sourceBinding.data.layout as? StorageLayout.Scoreboard
        if (keepIntScore && value is MCInt && value.type == MCFPPBaseType.Int && score != null &&
            value.name == score.player && value.sbObject.toString() == score.objective && sourceBinding.place == sourceBinding.data.root &&
            sourceBinding.location.frameOffset == 0 && StorageWriteContracts.accessRejection(value, write = false) == null) {
            // The primary score already implements the read expected by the operator.
            value.storageReadVersion = Function.currFunction to sourceBinding.data.versions.version(sourceBinding.place)
            return value
        }
        val loaded = read(value)
        if (loaded.isError) return loaded
        snapshot(loaded)?.let { closed ->
            val captured = captureClosed(loaded, closed, TempPool.getVarIdentify())
                ?: return error(loaded.type, "Cannot capture the actual payload through '${loaded.type}'")
            return ConstantBinding.preserveLiteralIdentity(captured, loaded).apply { isTemp = true }
        }
        if (!Project.config.debugInfo && Project.config.optimization.enabled(PassIds.COPIES) &&
            loaded is MCInt && loaded.type == MCFPPBaseType.Int && score != null &&
            sourceBinding.place == sourceBinding.data.root && sourceBinding.location.frameOffset == 0) {
            // Preserve by-value evaluation while keeping an integer scratch value in its native layout.
            val owned = MCInt().apply { isTemp = true }
            val copy = Command("scoreboard players operation ${owned.name} ${owned.sbObject} = ${score.player} ${score.objective}")
            if (score.player == "@s") copy.tagged(CommandTag.EXECUTOR_SCORE_SNAPSHOT)
            emit(copy)
            return StorageTempAllocation.publishScore(owned, StorageLayout.Scoreboard(owned.name, owned.sbObject.name))
        }
        if (!actualType(loaded).hasRuntimeRepresentation && !PositionPayload.isStored(loaded)) {
            return capturePayload(loaded.type, loaded, TempPool.getVarIdentify())
                ?: error(loaded.type, "Cannot capture an incomplete compiler-only payload '${loaded.identifier}'")
        }
        val captured = run {
            val result = loaded.type.buildUnConcrete(TempPool.getVarIdentify()).apply {
                isTemp = true
                nbtPath = NBTPath.stack.intIndex(0).memberIndex(identifier)
            }
            declare(result, Symbol(SymbolId.fresh(), result.identifier, result.type.typeId, mutable = true))
            write(result, loaded)
        }
        if (captured.nbtPath.pathList.isEmpty()) captured.nbtPath = NBTPath.getNormalStackPath(captured)
        return captured
    }

    internal fun copyRuntimeEvidence(source: StorageBinding, target: StorageBinding, includeRoot: Boolean = true,
                                     preserveShape: Boolean = true) {
        target.data.types.putAll(source.data.types)
        target.data.facts.copyFrom(source.data.facts.withoutValues(initializedOnly = true, preserveShape = preserveShape),
            source.place, target.place, includeRoot = includeRoot)
        // Finite target provenance is independent of whether the root's value facts transfer.
        copyCallableEvidence(source, target)
    }

    /** Session capabilities follow the same rebasing as finite code-target evidence. */
    fun copyCallableEvidence(source: StorageBinding, target: StorageBinding) {
        for ((place, targets) in source.data.callableTargets.toList()) {
            if (place.root != source.place.root || place.path.take(source.place.path.size) != source.place.path) continue
            val destination = Place(target.place.root, target.place.path + place.path.drop(source.place.path.size))
            target.data.callableTargets[destination] = target.data.callableTargets[destination].orEmpty() + targets
        }
        for ((place, bindings) in source.data.callableBindings.toList()) {
            if (place.root != source.place.root || place.path.take(source.place.path.size) != source.place.path) continue
            val destination = Place(target.place.root, target.place.path + place.path.drop(source.place.path.size))
            val current = target.data.callableBindings[destination].orEmpty().toMutableMap()
            bindings.forEach { (id, owners) -> current[id] = current[id].orEmpty() + owners }
            target.data.callableBindings[destination] = current
        }
    }

    fun bindFunctionTargets(value: Var<*>, resolver: FunctionTargetResolver) {
        val binding = ensure(value)
        val targets = binding.data.callableTargets.filterKeys { place ->
            place.root == binding.place.root && place.path.take(binding.place.path.size) == binding.place.path
        }
        targets.forEach { (place, ids) -> ids.forEach { id ->
            check(resolver.resolve(id) != null) { "Function target is absent from its author session: $id" }
            check(binding.data.callableBindings[place]?.get(id).orEmpty().all { it === resolver }) {
                "Function target is already bound to another compilation session: $id"
            }
        } }
        targets.forEach { (place, ids) ->
            binding.data.callableBindings[place] = binding.data.callableBindings[place].orEmpty() + ids.associateWith { setOf(resolver) }
        }
    }

    private fun captureClosed(source: Var<*>, closed: CompilerValue, name: String): Var<*>? {
        val actual = actualType(source)
        val literal = source.type as? MCFPPLiteralType
        var payload = when {
            source.type == actual -> closed
            literal != null && literal.primitive.typeId == actual.typeId &&
                closed == CompilerValue.Typed(literal.typeId, literal.value) -> CompilerValue.Typed(actual.typeId, literal.widenedValue())
            else -> constantFor(actual, ensure(source)) ?: return null
        }
        while (payload is CompilerValue.Typed && payload.type != actual.typeId && payload.payload is CompilerValue.Typed)
            payload = payload.payload
        val captured = restore(actual, payload, name, boundTypes(source)) ?: return null
        val binding = ensure(captured)
        source.storageBinding?.let { sourceBinding ->
            copyCallableEvidence(sourceBinding, binding)
            sourceBinding.data.facts.entries().forEach { (place, fact) ->
                if (fact.reference == null || place.root != sourceBinding.place.root ||
                    place.path.take(sourceBinding.place.path.size) != sourceBinding.place.path) return@forEach
                val destination = Place(binding.place.root,
                    binding.place.path + place.path.drop(sourceBinding.place.path.size))
                binding.data.facts.read(destination)?.let { restored ->
                    binding.data.facts.refine(destination, restored.copy(reference = fact.reference))
                }
            }
        }
        if (source.symbol?.forceRuntime == true || source.storageBinding?.let { it.data.declarations[it.place]?.forceRuntime } == true) {
            val declaration = captured.symbol!!.copy(forceRuntime = true)
            captured.symbol = declaration
            binding.data.declarations[binding.place] = declaration
        }
        binding.data.types.putIfAbsent(source.type.typeId, source.type)
        return adapter(source.type, name, binding.copy(view = ValueRef.TypedView(source.type.typeId,
            ValueRef.Read(actual.typeId, binding.place), binding.location)))
    }
}
