package top.mcfpp.analysis

import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.Null
import top.mcfpp.core.lang.PropertyVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.bool.PresenceBool
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.type.MCFPPType
import top.mcfpp.util.LogProcessor

/** Central helpers for ordinary nullable variables/parameters and presence-preserving forwarding. */
internal object NullableStorage {
    fun isOptional(value: Var<*>): Boolean = when {
        value is PropertyVar -> MemberDescriptor.of(value.field, value.property).optional
        else -> value.nullable
    }

    fun backingVar(value: Var<*>): Var<*> = if (value is PropertyVar) value.field else value

    fun knownPresence(value: Var<*>): Presence {
        if (value === Null || value.type == MCFPPPrivateType.Null) return Presence.Absent
        val target = backingVar(value)
        val optional = isOptional(value)
        val binding = target.storageBinding ?: return if (optional) Presence.Unknown else Presence.Present
        val fact = binding.data.facts.read(binding.place) ?: return if (optional) Presence.Unknown else Presence.Present
        val constant = (fact.value as? ValueKnowledge.Constant)?.value
        val isNullConst = constant == CompilerValue.NullValue ||
            (constant is CompilerValue.Typed && constant.payload == CompilerValue.NullValue)
        return when {
            fact.presence == Presence.Absent || isNullConst -> Presence.Absent
            fact.presence == Presence.Present || fact.state == ValueState.INITIALIZED &&
                (fact.value is ValueKnowledge.Constant || !optional) -> Presence.Present
            fact.state == ValueState.UNINITIALIZED && optional -> Presence.Absent
            else -> Presence.Unknown
        }
    }

    fun presence(value: Var<*>, present: Boolean): Var<*> {
        if (value is PropertyVar) return StorageReads.presence(value, present)
        if (!value.nullable) {
            return StorageAccess.literal(MCFPPBaseType.Bool, CompilerValue.Bool(present))
        }
        val binding = StorageAccess.ensure(value)
        return when (knownPresence(value)) {
            Presence.Present -> StorageAccess.literal(MCFPPBaseType.Bool, CompilerValue.Bool(present))
            Presence.Absent -> StorageAccess.literal(MCFPPBaseType.Bool, CompilerValue.Bool(!present))
            Presence.Unknown -> PresenceBool(binding, present)
        }
    }

    fun canRead(value: Var<*>): Boolean {
        if (value is PropertyVar) return StorageReads.canReadOptional(value)
        if (!value.nullable) return true
        if (knownPresence(value) == Presence.Present) return true
        LogProcessor.error("Optional variable '${value.identifier}' may be absent; check '${value.identifier} != null' before reading")
        return false
    }

    fun initializeAbsent(target: Var<*>, emitRemove: Boolean = false) {
        val binding = StorageAccess.ensure(target)
        if (emitRemove && binding.data.layoutAt(binding.place) != StorageLayout.CompilerOnly) {
            Function.addCommand(Command.buildAll("data remove", binding.path))
        }
        binding.data.facts.forgetDescendants(binding.place)
        // Mutable static/global variables can be reassigned by any function at runtime.
        val initialPresence = if (target.isStatic && !target.isConst) Presence.Unknown else Presence.Absent
        binding.data.write(binding.place, ValueFacts(
            TypeKnowledge.Exact(target.type.typeId),
            ValueKnowledge.Unknown,
            ValueState.INITIALIZED,
            presence = initialPresence
        ))
    }

    fun removeVar(target: Var<*>) {
        if (!target.nullable) {
            LogProcessor.error("Only a nullable variable can be assigned null: '${target.identifier}'")
            return
        }
        val binding = StorageAccess.ensure(target)
        if (binding.data.facts.read(binding.place)?.presence != Presence.Absent &&
            binding.data.layoutAt(binding.place) != StorageLayout.CompilerOnly) {
            Function.addCommand(Command.buildAll("data remove", binding.path))
        }
        binding.data.facts.forgetDescendants(binding.place)
        binding.data.write(binding.place, ValueFacts(
            TypeKnowledge.Exact(target.type.typeId),
            ValueKnowledge.Unknown,
            ValueState.INITIALIZED,
            presence = Presence.Absent
        ))
        EffectAnalysis.recordWrite(binding.place)
    }

    /** New storage receives the source's presence; assignment only writes when the source exists. */
    fun writeOptional(target: Var<*>, source: Var<*>, keepDestinationIfAbsent: Boolean = false): Var<*> {
        val actualSource = backingVar(source)
        return when (knownPresence(source)) {
            Presence.Absent -> {
                if (!keepDestinationIfAbsent) {
                    if (target is PropertyVar) StorageAccess.removeField(target) else removeVar(target)
                }
                target
            }
            Presence.Present -> {
                if (target is PropertyVar) { target.set(actualSource); target } else StorageAccess.write(target, actualSource)
            }
            Presence.Unknown -> {
                val dstVar = backingVar(target)
                if (actualSource.type != dstVar.type) {
                    OptionalExpressions.inspect(source, { present ->
                        val loaded = OptionalExpressions.read(present)
                        if (target is PropertyVar) target.set(loaded) else StorageAccess.write(target, loaded)
                    }, {
                        if (!keepDestinationIfAbsent) {
                            if (target is PropertyVar) StorageAccess.removeField(target) else removeVar(target)
                        }
                    })
                    return target
                }
                val srcBinding = StorageAccess.ensure(actualSource)
                val dstBinding = StorageAccess.ensure(dstVar)
                if (dstBinding.data.layoutAt(dstBinding.place) != StorageLayout.CompilerOnly) {
                    srcBinding.data.materialize(srcBinding.place)
                    dstBinding.data.materialize(dstBinding.place)
                    if (!keepDestinationIfAbsent) Function.addCommand(Command.buildAll("data remove", dstBinding.path))
                    Function.addCommand(Commands.dataSetFrom(dstBinding.path, srcBinding.path))
                }
                val previous = if (keepDestinationIfAbsent)
                    dstBinding.data.facts.read(dstBinding.place)
                        ?: ValueFacts(TypeKnowledge.Exact(dstVar.type.typeId), ValueKnowledge.Unknown)
                else null
                copyOptionalEvidence(srcBinding, dstBinding, dstVar.type, previous)
                EffectAnalysis.recordWrite(dstBinding.place)
                target
            }
        }
    }

    /** Branchless presence-preserving copy from a nullable source to an NBT destination path. */
    fun encodeOptionalTo(
        destination: NBTPath,
        source: Var<*>,
        targetType: MCFPPType,
        targetAlreadyEmpty: Boolean = false,
        localReference: Boolean = false,
    ) {
        val actualSource = backingVar(source)
        when (knownPresence(source)) {
            Presence.Absent -> {
                if (!targetAlreadyEmpty) Function.addCommand(Command.buildAll("data remove", destination))
            }
            Presence.Present -> {
                val converted = if (actualSource.type == targetType) actualSource else actualSource.implicitCast(targetType)
                StoragePathEncoding.encodeTo(destination, converted, localReference = localReference)
            }
            Presence.Unknown -> {
                if (actualSource.type != targetType) {
                    OptionalExpressions.inspect(source, { present ->
                        val loaded = OptionalExpressions.read(present).implicitCast(targetType)
                        StoragePathEncoding.encodeTo(destination, loaded, localReference = localReference)
                    }, {
                        if (!targetAlreadyEmpty) Function.addCommand(Command.buildAll("data remove", destination))
                    })
                    return
                }
                val srcBinding = StorageAccess.ensure(actualSource)
                srcBinding.data.materialize(srcBinding.place)
                if (!targetAlreadyEmpty) Function.addCommand(Command.buildAll("data remove", destination))
                Function.addCommand(Commands.dataSetFrom(destination, srcBinding.path))
            }
        }
    }

    fun copyOptionalEvidence(
        srcBinding: StorageBinding, dstBinding: StorageBinding, targetType: MCFPPType,
        previous: ValueFacts? = null,
    ) {
        dstBinding.data.types.putAll(srcBinding.data.types)
        dstBinding.data.types[targetType.typeId] = targetType
        dstBinding.data.inheritSources(srcBinding.data)
        dstBinding.data.facts.forgetDescendants(dstBinding.place)
        val srcFact = srcBinding.data.facts.read(srcBinding.place)
        val written = ValueFacts(
            TypeKnowledge.Exact(targetType.typeId),
            ValueKnowledge.Unknown,
            ValueState.INITIALIZED,
            readableLayout = srcFact?.readableLayout,
            reference = srcFact?.reference,
            presence = if (previous == null) Presence.Unknown else Presence.Present
        )
        dstBinding.data.write(dstBinding.place, previous?.join(written) ?: written)
        val candidates = srcBinding.data.callableTargets.filterKeys { place ->
            place.root == srcBinding.place.root && place.path.take(srcBinding.place.path.size) == srcBinding.place.path
        }.mapKeys { (place, _) -> Place(dstBinding.place.root, dstBinding.place.path + place.path.drop(srcBinding.place.path.size)) }
        for ((place, ids) in candidates) {
            dstBinding.data.callableTargets[place] = dstBinding.data.callableTargets[place].orEmpty() + ids
        }
        val callableBindings = srcBinding.data.callableBindings.filterKeys { place ->
            place.root == srcBinding.place.root && place.path.take(srcBinding.place.path.size) == srcBinding.place.path
        }.mapKeys { (place, _) -> Place(dstBinding.place.root, dstBinding.place.path + place.path.drop(srcBinding.place.path.size)) }
        for ((place, targets) in callableBindings) {
            val destination = dstBinding.data.callableBindings[place].orEmpty().toMutableMap()
            targets.forEach { (id, owners) -> destination[id] = destination[id].orEmpty() + owners }
            dstBinding.data.callableBindings[place] = destination
        }
    }
}
