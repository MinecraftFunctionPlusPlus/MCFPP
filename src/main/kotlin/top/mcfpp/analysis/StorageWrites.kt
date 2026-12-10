package top.mcfpp.analysis

import top.mcfpp.lib.stackFrameDepth
import top.mcfpp.Project
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.core.lang.context.ContextBorrowPayload
import top.mcfpp.core.lang.context.ContextBorrowing
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.analysis.StorageBindings.ensure
import top.mcfpp.analysis.StorageBindings.erasedTypes
import top.mcfpp.analysis.StorageBindings.registerMember
import top.mcfpp.analysis.StorageBindings.seedParts
import top.mcfpp.analysis.StorageConversions.actualType
import top.mcfpp.analysis.StorageConversions.adapter
import top.mcfpp.analysis.StorageConversions.error
import top.mcfpp.analysis.StorageConversions.satisfiesContract
import top.mcfpp.analysis.StorageLiterals.boundTypes
import top.mcfpp.analysis.StoragePathEncoding.collectionEncodingSupported
import top.mcfpp.analysis.StoragePathEncoding.emit
import top.mcfpp.analysis.StoragePathEncoding.encodeTo
import top.mcfpp.analysis.StoragePathEncoding.hasRuntimeRepresentation
import top.mcfpp.analysis.StoragePathEncoding.isLocalRoot
import top.mcfpp.analysis.StoragePathEncoding.knownRawNbtProducer
import top.mcfpp.analysis.StoragePathEncoding.listWriteSupported
import top.mcfpp.analysis.StoragePathEncoding.reportListEncoding
import top.mcfpp.analysis.StoragePayloads.copyCallableEvidence
import top.mcfpp.analysis.StoragePayloads.entityTarget
import top.mcfpp.analysis.StoragePayloads.hasActualPayload
import top.mcfpp.analysis.StorageReads.accessFacts
import top.mcfpp.analysis.StorageReads.runtimeOnly
import top.mcfpp.analysis.StorageReads.snapshot
import top.mcfpp.analysis.StorageTempAllocation.booleanRegister
import top.mcfpp.analysis.StorageTempAllocation.intRegister
import top.mcfpp.analysis.StorageTempAllocation.legacyFloatRegisters
import top.mcfpp.core.lang.entity.EntityDataAddress
import top.mcfpp.core.lang.ref.ReferenceValues
import top.mcfpp.optimization.mir.MirInstruction
import top.mcfpp.optimization.mir.MirLocation

internal object StorageWrites {
    fun writeReceiver(target: Var<*>, source: Var<*>, effect: Effect? = null) {
        if (source.isError) return
        if (effect == Effect.Pure || effect == Effect.ReadsRuntime) return
        ContextBorrowing.escapeDiagnostic(source, "object contents")?.let { LogProcessor.error(it); return }
        val binding = target.storageBinding ?: error("Missing receiver storage binding")
        if (effect is Effect.Writes && effect.places.none { it.overlaps(binding.place) }) return
        if (!checkCallWrites("receiver writeback", effect ?: Effect.Writes(setOf(binding.place)), listOf(target))) return
        val fixed = binding.data.facts.entries().filterKeys { candidate ->
            binding.data.declarations.any { (place, declaration) ->
                ConstantBinding.protected(declaration, place, binding.data.facts) &&
                    place.root == candidate.root && candidate.path.take(place.path.size) == place.path
            }
        }
        if (binding.data.facts.read(binding.place)?.state != ValueState.INITIALIZED) {
            LogProcessor.error("Cannot update contents of an uninitialized value '${target.identifier}'")
            return
        }
        if (binding.data.layoutAt(binding.place) != StorageLayout.CompilerOnly && !hasRuntimeRepresentation(source) && hasActualPayload(source)) {
            if (binding.view != null) {
                LogProcessor.error("A reinterpretation view cannot change its source storage layout")
                return
            }
            binding.data.retainCompilerValue()
        }
        if (binding.data.layoutAt(binding.place) == StorageLayout.CompilerOnly) {
            val errors = Project.errorCount
            val result = writePayload(target, source)
            fixed.forEach { (place, fact) -> binding.data.facts.refine(place, fact) }
            if (!result.isError && Project.errorCount == errors)
                EffectAnalysis.recordEffect(effect ?: Effect.Writes(setOf(binding.place), setOf(binding.place)))
            return
        }
        val original = ensure(source)
        if (original.data.facts.read(original.place)?.state != ValueState.INITIALIZED) {
            LogProcessor.error("Cannot copy contents from an uninitialized value '${source.identifier}'")
            return
        }
        val incoming = original.data.facts.withoutValues()
        // Retain facts proved by the actual constructed payload, not by a possibly narrower view declaration.
        for ((place, fact) in original.data.facts.entries()) {
            if (original.data.declarations.any { (protected, declaration) ->
                    ConstantBinding.protected(declaration, protected, original.data.facts) &&
                        protected.root == place.root && place.path.take(protected.path.size) == protected.path })
                incoming.refine(place, fact)
        }
        val errors = Project.errorCount
        if (!writePhysicalLayout(binding, source)) return
        if (Project.errorCount != errors) return
        binding.data.types.putAll(original.data.types)
        binding.data.inheritSources(original.data)
        binding.data.write(binding.place, incoming.read(original.place)!!)
        binding.data.facts.forgetDescendants(binding.place)
        binding.data.facts.copyFrom(incoming, original.place, binding.place, includeRoot = false)
        fixed.forEach { (place, fact) -> binding.data.facts.refine(place, fact) }
        copyCallableEvidence(original, binding)
        EffectAnalysis.recordEffect(effect ?: Effect.Writes(setOf(binding.place), setOf(binding.place)))
    }

    internal fun removeField(property: PropertyVar) {
        val target = property.field
        val descriptor = MemberDescriptor.of(target, property.property)
        if (!descriptor.backed || !descriptor.optional) {
            LogProcessor.error("Only an optional field with a backing position can be deleted: '${target.identifier}'")
            return
        }
        if (!canWrite(target)) return
        if (!StorageWriteContracts.canRemove(target)) {
            LogProcessor.error("Cannot remove '${target.identifier}': its shared storage contract requires the field")
            return
        }
        val binding = ensure(target)
        if (binding.data.facts.read(binding.place)?.presence != Presence.Absent &&
            binding.data.layoutAt(binding.place) != StorageLayout.CompilerOnly)
            emit(Command.buildAll("data remove", binding.path))
        binding.data.facts.forgetDescendants(binding.place)
        binding.data.write(binding.place, ValueFacts(TypeKnowledge.Exact(target.type.typeId), ValueKnowledge.Unknown,
            ValueState.INITIALIZED, presence = Presence.Absent))
        EffectAnalysis.recordWrite(binding.place)
    }

    internal fun initializeFixedField(target: Var<*>, source: Var<*>): Var<*> {
        val expected = target.declarationConstant
        if (expected == null || if (target.type is MCFPPLiteralType) !satisfiesContract(source, target.type) else snapshot(source) != expected)
            return error(target.type, "Constant '${target.identifier}' has no matching declaration snapshot")
        return writePayload(target, source)
    }

    fun write(target: Var<*>, incoming: Var<*>, scopedEnvironmentMember: Boolean = false): Var<*> {
        if (incoming.isError) return UnknownVar(target.identifier, target.type)
        if (incoming is OptionalExpression) return write(target, OptionalExpressions.require(incoming))
        if (target is EntityDataAddress) {
            LogProcessor.error("Select a score objective to create a reference")
            return UnknownVar(target.identifier, target.type)
        }
        val assignment = StorageWriteContracts.prepare(target, incoming) ?: return UnknownVar(target.identifier, target.type)
        top.mcfpp.core.lang.ref.EntityNbtField.policyDiagnostic(incoming)?.let { diagnostic ->
            val binding = target.storageBinding ?: ensure(target)
            if (target.isStatic || target.parent != null || binding.view != null ||
                (binding.place.path.isNotEmpty() && !scopedEnvironmentMember)) {
                LogProcessor.error(diagnostic)
                return UnknownVar(target.identifier, target.type)
            }
        }
        val referenceBorrows = ReferenceValues.provenance(incoming)
        if (referenceBorrows.isNotEmpty()) {
            val binding = target.storageBinding ?: ensure(target)
            val destination = (target.symbol ?: binding.data.declarations[binding.place])?.contextScope ?: binding.data.contextScope
            try {
                referenceBorrows.forEach { borrow ->
                    ContextBorrowing.requireUsable(borrow)
                    if (target.isStatic || target.parent != null || binding.view != null ||
                        (binding.place.path.isNotEmpty() && !scopedEnvironmentMember))
                        throw ContextAccessException("Scoped reference values cannot escape into globals, object fields or containers")
                    if (destination == null || !borrow.owner.scope.contains(destination))
                        throw ContextAccessException("Scoped reference value cannot be assigned outside its lexical lifetime")
                    destination.requireActive()
                }
            } catch (failure: ContextAccessException) { return error(target.type, failure.message.orEmpty()) }
        }
        if (!canWrite(target)) {
            return UnknownVar(target.identifier, target.type)
        }
        val source = assignment.convert()
        if (source.isError) return UnknownVar(target.identifier, target.type)
        if ((target.isConst || target.symbol?.mutable == false) && target.symbol?.isLiteral != true &&
            !ConstantBinding.requireValue(target.identifier, snapshot(source)))
            return UnknownVar(target.identifier, target.type)
        if (source.type == MCFPPPrivateType.Null && !StorageWriteContracts.canRemove(target)) {
            LogProcessor.error("Cannot remove '${target.identifier}': its shared storage contract requires the field")
            return UnknownVar(target.identifier, target.type)
        }
        if (source.type != MCFPPPrivateType.Null) StorageWriteContracts.sharedRejection(target, source)?.let {
            LogProcessor.error("Write through '${target.identifier}' violates shared storage contract '$it' with '${source.type}'")
            return UnknownVar(target.identifier, target.type)
        }
        val errors = Project.errorCount
        val result = ContextBorrowing.payload(source)?.let { writeBorrow(target, source, it) } ?: writePayload(target, source)
        if (!result.isError && Project.errorCount == errors) {
            if (target.isConst && target.symbol?.isLiteral != true) snapshot(target)?.let {
                ConstantBinding.bindDeclaration(target, it, boundTypes(target))
                result.type = target.type
                result.symbol = target.symbol
            }
            EffectAnalysis.recordWrite((target.storageBinding ?: ensure(target)).place)
        }
        return result
    }

    private fun writeBorrow(target: Var<*>, source: Var<*>, payload: ContextBorrowPayload): Var<*> {
        val binding = target.storageBinding ?: ensure(target)
        val declaration = target.symbol ?: binding.data.declarations[binding.place]
        val destination = if (declaration != null) declaration.contextScope else binding.data.contextScope
        return try {
            ContextBorrowing.requireUsable(payload)
            if (target.isStatic || target.parent != null || binding.place.path.isNotEmpty() || binding.view != null)
                throw ContextAccessException("Scoped context values cannot escape into globals, object fields or containers")
            if (target.symbol?.forceRuntime == true)
                throw ContextAccessException("Scoped context values cannot be stored in dynamic declarations")
            if (destination == null || !payload.owner.scope.contains(destination))
                throw ContextAccessException("Scoped context value cannot be assigned outside its lexical lifetime")
            destination.requireActive()
            val result = payload.adapter(target.identifier, target.type)
            binding.data.retainCompilerValue()
            binding.data.types.putAll(source.storageBinding?.data?.types.orEmpty())
            binding.data.types[target.type.typeId] = target.type
            binding.data.write(binding.place, ValueFacts(TypeKnowledge.Exact(target.type.typeId), ValueKnowledge.Borrow(payload)))
            result.apply { setAs(target) }
        } catch (failure: ContextAccessException) { error(target.type, failure.message.orEmpty()) }
    }

    /**
     * Write through the target's actual physical layout. Scoreboard-backed variables are
     * not NBT locations: projecting them through binding.path leaves the original score
     * unchanged while writing an unrelated temporary storage path.
     */
    private fun writePhysicalLayout(binding: StorageBinding, source: Var<*>, localReference: Boolean = false): Boolean {
        val layout = binding.data.layoutAt(binding.place)
        // The primary scoreboard/float components are only the current frame. A binding
        // rebased to another frame must keep using its offset NBT address, matching the
        // existing intRegister/legacyFloatRegisters direct-primary condition.
        val primary = binding.place == binding.data.root && binding.location.frameOffset == 0
        when (layout) {
            is StorageLayout.Scoreboard -> {
                val operand = if (primary) when (source) {
                    is MCInt -> intRegister(source)
                    is ScoreBool -> booleanRegister(source)
                    else -> null
                } else null
                if (operand == null) {
                    binding.data.materialize(binding.place)
                    encodeTo(binding.path, source)
                } else emit(Command(MirInstruction.ScoreOp(
                    MirLocation.Score(layout.player, layout.objective), "=", MirLocation.Score(operand.player, operand.objective))))
                return true
            }
            is StorageLayout.LegacyFloat -> {
                val components = if (primary) (source as? MCFloat)?.let(::legacyFloatRegisters) else null
                if (components == null) {
                    binding.data.materialize(binding.place)
                    encodeTo(binding.path, source)
                } else components.zip(layout.components).forEach { (from, to) ->
                    emit(Command(MirInstruction.ScoreOp(
                        MirLocation.Score(to.player, to.objective), "=", MirLocation.Score(from.player, from.objective))))
                }
                return true
            }
            else -> {
                binding.data.materialize(binding.place)
                encodeTo(binding.path, source, localReference)
                return true
            }
        }
    }

    private fun writePayload(target: Var<*>, source: Var<*>): Var<*> {
        if (source is top.mcfpp.core.lang.bool.RuntimePredicate) return writePayload(target, source.materializePredicate())
        if (source.isError) return UnknownVar(target.identifier, target.type)
        val sourcePlace = ensure(source)
        val sourceAccess = accessFacts(source)
        if (sourceAccess?.state != ValueState.INITIALIZED) {
            LogProcessor.error("Cannot assign uninitialized value '${source.identifier}'")
            return UnknownVar(target.identifier, target.type)
        }
        val keepConstantLayout = (target.isConst || target.symbol?.mutable == false) && !target.isStatic && target.parent == null &&
            target.storageBinding?.let { it.place == it.data.root && it.view == null && it.data.layout == StorageLayout.Constant } == true &&
            (target.symbol ?: target.storageBinding?.data?.declarations?.get(target.storageBinding!!.place))?.forceRuntime != true
        var binding = if (keepConstantLayout) target.storageBinding!! else ensure(target)
        val candidates = sourcePlace.data.callableTargets.filterKeys { place ->
            place.root == sourcePlace.place.root && place.path.take(sourcePlace.place.path.size) == sourcePlace.place.path
        }.mapKeys { (place, _) -> Place(binding.place.root, binding.place.path + place.path.drop(sourcePlace.place.path.size)) }
        val callableBindings = sourcePlace.data.callableBindings.filterKeys { place ->
            place.root == sourcePlace.place.root && place.path.take(sourcePlace.place.path.size) == sourcePlace.place.path
        }.mapKeys { (place, _) -> Place(binding.place.root, binding.place.path + place.path.drop(sourcePlace.place.path.size)) }
        if (source.type == MCFPPPrivateType.Null) {
            if (!target.nullable) {
                LogProcessor.error("Cannot assign null to non-nullable '${target.identifier}'")
                return target.clone().apply { isError = true }
            }
            if (binding.data.layoutAt(binding.place) != StorageLayout.CompilerOnly)
                emit(Command.buildAll("data remove", binding.path))
            binding.data.facts.forgetDescendants(binding.place)
            binding.data.write(binding.place, ValueFacts(TypeKnowledge.Exact(target.type.typeId),
                ValueKnowledge.Unknown, ValueState.INITIALIZED, presence = Presence.Absent))
            return adapter(target.type, target.identifier, binding).apply { setAs(target) }
        }
        if (actualType(source) is MCFPPEntityType &&
            (target.type is MCFPPEntityType || target.type in erasedTypes)) {
            val entity = entityTarget(sourcePlace) ?: return error(target.type,
                "Entity target structure is unknown at runtime; cannot copy '${source.identifier}'")
            val expression = top.mcfpp.lib.SelectorExpression.capture(entity, binding.data,
                actualFrame = binding.path.stackFrameDepth)
                ?: return error(target.type, "Entity target operands cannot be copied in the current storage layout")
            if (binding.data.layoutAt(binding.place) != StorageLayout.CompilerOnly) {
                if (binding.view != null) return error(target.type, "A reinterpretation view cannot change its source storage layout")
                if (binding.place == binding.data.root) binding.data.retainCompilerValue()
                else binding.data.registerLayout(binding.place, StorageLayout.CompilerOnly)
            }
            binding.data.types.putAll(sourcePlace.data.types)
            val entityType = actualType(source)
            binding.data.types[entityType.typeId] = entityType
            binding.data.write(binding.place, ValueFacts(TypeKnowledge.Exact(entityType.typeId),
                ValueKnowledge.Program(expression)))
            return adapter(target.type, target.identifier, binding).apply { setAs(target) }
        }
        val snapshot = top.mcfpp.analysis.StorageAccess.snapshot(source)
        if (binding.data.layoutAt(binding.place) == StorageLayout.CompilerOnly && binding.view == null &&
            PositionPayload.supportsProjection(target.type) &&
            PositionPayload.isStored(source)) {
            val path = if (binding.path.pathList.isEmpty()) top.mcfpp.lib.NBTPath.getNormalStackPath(target) else binding.path
            binding = PositionPayload.attach(binding, path).also { target.storageBinding = it; target.nbtPath = path }
        }
        // Keep physical producer evidence without interpreting an unchecked view as its
        // target type. Maps use it to validate their layout; raw NBT preserves its tag.
        val producerSnapshot = if (snapshot == null && !runtimeOnly(sourcePlace)) {
            when {
                target.type is MCFPPMapType && source.type is MCFPPMapType && !sourcePlace.trustConstants ->
                    (sourceAccess.value as? ValueKnowledge.Constant)?.value
                target.type == MCFPPNBTType.NBT && source.type == MCFPPNBTType.NBT -> knownRawNbtProducer(source)
                else -> null
            }
        } else null
        if (binding.data.layoutAt(binding.place) != StorageLayout.CompilerOnly && !hasRuntimeRepresentation(source) && hasActualPayload(source)) {
            val receiver = Function.currFunction.constructedReceiver
            val actualConstructorField = binding.view == null && Function.currFunction.actualCallBody &&
                receiver?.storageBinding?.data === binding.data
            val erasedDestination = binding.view == null && target.type in erasedTypes
            val freshNominalRoot = binding.view == null && binding.place == binding.data.root &&
                binding.data.facts.read(binding.place)?.state == ValueState.UNINITIALIZED &&
                target.type is MCFPPDataTemplateType && actualType(source).isSubOf(target.type)
            if (actualConstructorField || erasedDestination || freshNominalRoot) {
                if (binding.place == binding.data.root) binding.data.retainCompilerValue()
                binding.data.registerLayout(binding.place, StorageLayout.CompilerOnly)
            }
        }
        val static = binding.data.layoutAt(binding.place) == StorageLayout.CompilerOnly
        if (static && snapshot == null) {
            val actual = actualType(source) as? MCFPPDataTemplateType
            val original = source.storageBinding
            if (actual != null && original != null && hasActualPayload(source)) {
                binding.data.types.putAll(original.data.types)
                binding.data.types[actual.typeId] = actual
                binding.data.write(binding.place, ValueFacts(TypeKnowledge.Exact(actual.typeId), ValueKnowledge.Unknown))
                if (actual.instanceFields.any { it.type.hasRuntimeRepresentation }) emit(Commands.dataSetValue(binding.path, CompoundTag()))
                for (field in actual.instanceFields) {
                    val input = adapter(field.type, field.identifier, original.field(field.identifier))
                    if (original.data.facts.read(input.storageBinding!!.place)?.state != ValueState.INITIALIZED) continue
                    val destinationBinding = binding.field(field.identifier)
                    registerMember(field, destinationBinding)
                    val destination = adapter(field.type, field.identifier, destinationBinding).apply { nullable = field.nullable }
                    if (writePayload(destination, input).isError) return target.clone().apply { isError = true }
                }
                return target
            }
            LogProcessor.error("Compiler-only place requires a complete compile-time value")
            return target.clone().apply { isError = true }
        }
        if (!static && !hasRuntimeRepresentation(source) &&
            !(PositionPayload.supportsProjection(target.type) && snapshot is CompilerValue.Typed &&
                PositionPayload.isPosition(snapshot.type) && PositionPayload.encode(snapshot) != null)) {
            LogProcessor.error("Compiler-only value '${actualType(source)}' cannot be written to a runtime place")
            return target.clone().apply { isError = true }
        }
        if (!static && (!collectionEncodingSupported(source) || !listWriteSupported(target, source))) {
            reportListEncoding()
            return target.clone().apply { isError = true }
        }
        val original = source.storageBinding
        val parts = FlowFacts()
        original?.let {
            val facts = if (runtimeOnly(it)) it.data.facts.withoutValues() else it.data.facts
            parts.copyFrom(facts, it.place, binding.place, includeRoot = false)
        }
        if (original != null && original.data.facts.read(original.place)?.state != ValueState.INITIALIZED) {
            fun projectionFields(type: MCFPPType, from: Place, to: Place, seen: Set<TypeId> = emptySet()) {
                val accessedType = (original.data.facts.readAccess(from, original.data.declarations,
                    original.data.types)?.type as? TypeKnowledge.Exact)?.type
                val descriptor = accessedType?.let(original.data.types::get) ?: type
                if (descriptor !is MCFPPDataTemplateType || descriptor.typeId in seen) return
                for (field in descriptor.instanceFields) {
                    val sourceField = from.field(field.identifier)
                    val evidence = original.data.facts.readAccess(sourceField, original.data.declarations, original.data.types)
                    if (evidence?.state == ValueState.INITIALIZED) {
                        val targetField = to.field(field.identifier)
                        parts.refine(targetField, evidence.copy(value = ValueKnowledge.Unknown))
                        projectionFields(field.type, sourceField, targetField, seen + descriptor.typeId)
                    }
                }
            }
            projectionFields(actualType(source), original.place, binding.place)
        }
        val seeded = if (original == null) StoredData(binding.place, binding.path, layout = StorageLayout.CompilerOnly).also {
            seedParts(it, binding.place, source)
        } else null
        val deferConstWrite = keepConstantLayout && snapshot != null && sourcePlace.trustConstants
        if (!static && !deferConstWrite) {
            if (binding.data.layout == StorageLayout.Constant) binding = ensure(target)
            if (binding.place == binding.data.root && source.storageBinding?.data !== binding.data)
                binding.data.overwriteRoot()
            val localLiteral = isLocalRoot(target, binding) &&
                (target.type !is MCFPPReferenceType || source.type is MCFPPReferenceType)
            if (!writePhysicalLayout(binding, source, localLiteral))
                return target.clone().apply { isError = true }
        }
        val sourceDescriptor = if (target.type is MCFPPLiteralType) target.type else
            (sourceAccess.type as? TypeKnowledge.Exact)?.type?.let(sourcePlace.data.types::get) ?: actualType(source)
        val writtenDescriptor = StorageWriteContracts.copiedType(target, sourceDescriptor)
        binding.data.types[writtenDescriptor.typeId] = writtenDescriptor
        val represented = (binding.data.declarations[binding.place]?.declaredType
            ?: (binding.data.facts.read(binding.place)?.type as? TypeKnowledge.Exact)?.type)
            ?.let(binding.data.types::get)?.let { it as? MCFPPTypeDataTemplateType }
            ?.takeIf { binding.view != null && it.typeAs == target.type }
        fun copiedSnapshot(value: CompilerValue): CompilerValue = if (value is CompilerValue.Typed) {
            if (value.type == sourceDescriptor.typeId) CompilerValue.Typed(writtenDescriptor.typeId, value.payload)
            else value.copy(payload = copiedSnapshot(value.payload))
        } else value
        val writtenSnapshot = if (producerSnapshot != null) producerSnapshot else if (target.type is MCFPPLiteralType) {
            val literal = target.type as MCFPPLiteralType
            CompilerValue.Typed(literal.typeId, literal.value)
        } else if (represented != null && snapshot != null) CompilerValue.Typed(represented.typeId,
            if (snapshot is CompilerValue.Typed) snapshot.payload else snapshot)
        else if (sourceDescriptor.typeId != writtenDescriptor.typeId) snapshot?.let(::copiedSnapshot) else snapshot
        val writtenType = if (represented != null) TypeKnowledge.Exact(represented.typeId)
            else if (source is MCAny && source.typeKnowledge is TypeKnowledge.Candidates) {
                val candidates = (source.typeKnowledge as TypeKnowledge.Candidates).types.map { identity ->
                    val descriptor = sourcePlace.data.types[identity] ?: return@map identity
                    val copied = StorageWriteContracts.copiedType(target, descriptor)
                    binding.data.types[copied.typeId] = copied
                    copied.typeId
                }.toSet()
                if (candidates.size == 1) TypeKnowledge.Exact(candidates.single()) else TypeKnowledge.Candidates(candidates)
            } else if (source is MCAny && source.typeKnowledge == TypeKnowledge.Unknown) TypeKnowledge.Unknown
            else TypeKnowledge.Exact(writtenDescriptor.typeId)
        binding.data.write(binding.place, ValueFacts(writtenType,
            writtenSnapshot?.let(ValueKnowledge::Constant) ?: ValueKnowledge.Unknown,
            readableLayout = sourceAccess.readableLayout?.takeIf { !static &&
                (writtenType as? TypeKnowledge.Exact)?.type == it }, reference = sourceAccess.reference, presence = Presence.Present))
        if (target.type is MCFPPFunctionType && candidates[binding.place].isNullOrEmpty())
            binding.data.callableTargets.remove(binding.place)
        for ((place, ids) in candidates)
            binding.data.callableTargets[place] = binding.data.callableTargets[place].orEmpty() + ids
        if (PathSegment.UnknownIndex !in binding.place.path) binding.data.callableBindings.keys.removeAll { place ->
            place.root == binding.place.root && place.path.take(binding.place.path.size) == binding.place.path
        }
        for ((place, targets) in callableBindings) {
            val destination = binding.data.callableBindings[place].orEmpty().toMutableMap()
            targets.forEach { (id, owners) -> destination[id] = destination[id].orEmpty() + owners }
            binding.data.callableBindings[place] = destination
        }
        if (PathSegment.UnknownIndex !in binding.place.path) {
            binding.data.facts.forgetDescendants(binding.place)
            original?.data?.let { incoming ->
                incoming.types.forEach { (id, type) -> binding.data.types.putIfAbsent(id, type) }
                binding.data.inheritSources(incoming)
            }
            binding.data.facts.copyFrom(parts, binding.place, binding.place, includeRoot = false)
            seeded?.let {
                binding.data.types.putAll(it.types)
                binding.data.facts.copyFrom(it.facts, binding.place, binding.place, includeRoot = false)
            }
        }
        if (!sourcePlace.trustConstants && binding.view == null && binding.place == binding.data.root &&
            binding.data !== sourcePlace.data) {
            target.storageBinding = binding.copy(trustConstants = false,
                view = ValueRef.TypedView(target.type.typeId,
                    ValueRef.Read(writtenDescriptor.typeId, binding.place), binding.location))
        }
        return adapter(target.type, target.identifier, binding).apply {
            setAs(target)
            parent = target.parent
            if (this is OnScoreboard && target is OnScoreboard) isDataOnly = target.isDataOnly
            annotations.addAll(target.annotations)
            storageReadVersion = null
        }
    }

    internal fun checkCallWrites(name: String, effect: Effect, values: List<Var<*>>, receiver: Var<*>? = null): Boolean {
        if (effect == Effect.Pure || effect == Effect.ReadsRuntime) return true
        for (value in values) {
            val existing = value.storageBinding
            if (effect == Effect.Unknown && existing != null && value.isStatic &&
                value !== receiver && receiver?.storageBinding?.place?.overlaps(existing.place) != true) {
                // A declaration constant is fixed by its source declaration. An opaque call
                // can affect runtime globals, but has no writable reference to this value.
                val layout = existing.data.layoutAt(existing.place)
                if (layout == StorageLayout.CompilerOnly || value.declarationConstant != null ||
                    layout == StorageLayout.Constant && (value.isConst || value.symbol?.mutable == false)) continue
            }
            val binding = ensure(value)
            registerProtectedMembers(value)
            for ((place, declaration) in binding.data.declarations) {
                if (!ConstantBinding.protected(declaration, place, binding.data.facts)) continue
                val conflicts = when (effect) {
                    is Effect.Writes -> effect.places.any { it.overlaps(place) }
                    Effect.Unknown -> place.overlaps(binding.place)
                }
                if (conflicts) {
                    LogProcessor.error("Call '$name' may modify constant '${declaration.name}' through '${value.identifier}'")
                    return false
                }
            }
            StorageWriteContracts.effectRejection(value, effect)?.let {
                LogProcessor.error("Call '$name' may violate shared storage contract '$it' through '${value.identifier}'")
                return false
            }
            StorageWriteContracts.effectAccessRejection(value, effect)?.let {
                LogProcessor.error("Call '$name' may violate shared storage access: $it")
                return false
            }
        }
        return true
    }

    private fun registerProtectedMembers(value: Var<*>) {
        fun register(type: MCFPPType, binding: StorageBinding, seen: Set<TypeId>) {
            if (type !is MCFPPDataTemplateType || type.typeId in seen) return
            for (field in type.instanceFields) {
                val child = binding.field(field.identifier)
                registerMember(field, child, actualDeclaration = true)
                register(field.type, child, seen + type.typeId)
            }
        }
        val binding = value.storageBinding ?: ensure(value)
        val exact = (binding.data.facts.read(binding.place)?.type as? TypeKnowledge.Exact)?.type
            ?.let(binding.data.types::get)
        if (exact != null && exact !in erasedTypes) register(exact, binding, emptySet())
        else if (binding.view == null) register(value.type, binding, emptySet())
        for ((place, fact) in binding.data.facts.entries()) {
            if (place.root != binding.place.root || binding.place.path.take(place.path.size) != place.path) continue
            val identities = when (val type = fact.type) {
                is TypeKnowledge.Exact -> listOf(type.type)
                is TypeKnowledge.Candidates -> type.types.toList()
                TypeKnowledge.Unknown -> emptyList()
            }
            for (identity in identities) {
                val type = binding.data.types[identity] ?: continue
                val depth = place.path.size
                val location = binding.location
                register(type, binding.copy(place = place, location = Location(place,
                    location.indices.filterKeys { it < depth }, location.keys.filterKeys { it < depth }, location.frameOffset,
                    location.captured.filterKeys { it < depth }, location.predicates.filter { it < depth }.toSet(),
                    location.capturedLocations.filterKeys { it < depth })), emptySet())
            }
        }
    }

    fun canWrite(target: Var<*>): Boolean {
        if (target is EntityDataAddress) {
            LogProcessor.error("Select a score objective to create a reference")
            return false
        }
        val binding = target.storageBinding ?: ensure(target)
        registerProtectedMembers(target)
        StorageWriteContracts.accessRejection(target, write = true)?.let {
            LogProcessor.error(it)
            return false
        }
        binding.data.declarations.entries.firstOrNull { (place, declaration) ->
            declaration.lambdaCaptureName != null && place.root == binding.place.root &&
                binding.place.path.take(place.path.size) == place.path
        }?.value?.lambdaCaptureName?.let { name ->
            LogProcessor.error("Cannot modify captured value '$name': a lambda capture is read-only; " +
                "return a new value or accumulate explicitly (for example with fold)")
            return false
        }
        val protected = binding.data.declarations.entries.firstOrNull { (place, declaration) ->
            place.overlaps(binding.place) &&
                !(place.path.size > binding.place.path.size && binding.data.facts.read(binding.place)?.state == ValueState.UNINITIALIZED) &&
                ConstantBinding.protected(declaration, place, binding.data.facts)
        }
        if (protected != null) {
            LogProcessor.error("Cannot modify constant '${protected.value.name}' through '${target.identifier}'")
            return false
        }
        val accessDeclaration = target.symbol
        val sourceDeclaration = binding.data.declarations[binding.place]
        val constantDeclaration = accessDeclaration?.mutable == false || sourceDeclaration?.mutable == false || target.isConst
        if (!constantDeclaration || binding.data.facts.read(binding.place)?.state == ValueState.UNINITIALIZED) return true
        LogProcessor.error("Cannot reassign constant '${target.identifier}'")
        return false
    }

    fun materialize(value: Var<*>) {
        if (!hasRuntimeRepresentation(value)) {
            LogProcessor.error("Compiler-only value '${actualType(value)}' cannot be materialized")
            return
        }
        val binding = ensure(value)
        binding.data.materialize(binding.place)
    }
}
