package top.mcfpp.analysis

import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.context.ContextBorrowing
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool
import top.mcfpp.analysis.StorageBindings.ensure
import top.mcfpp.analysis.StorageBindings.erasedTypes
import top.mcfpp.analysis.StorageConversions.error
import top.mcfpp.analysis.StoragePathEncoding.emit
import top.mcfpp.analysis.StoragePathEncoding.encodeTo
import top.mcfpp.analysis.StoragePathEncoding.hasRuntimeRepresentation
import top.mcfpp.analysis.StoragePayloads.capture
import top.mcfpp.analysis.StoragePayloads.copyCallableEvidence
import top.mcfpp.analysis.StorageReads.snapshot
import top.mcfpp.analysis.StorageTempAllocation.publishNbt

internal object StorageLiterals {
    fun literal(type: MCFPPType, value: CompilerValue, name: String = TempPool.getVarIdentify(), types: Map<TypeId, MCFPPType> = emptyMap()): Var<*> {
        val payload = (value as? CompilerValue.Typed)?.payload ?: value
        if (type == MCFPPBaseType.Float && payload is CompilerValue.FloatBits && !Float.fromBits(payload.bits).isFinite()) {
            LogProcessor.error("Float values must be finite")
            return UnknownVar(name, type)
        }
        val adapter = if (type == MCFPPPrivateType.Null) Null else type.buildUnConcrete(name)
        return initializeLiteral(adapter, value, types)
    }

    fun <T : Var<*>> initializeLiteral(adapter: T, value: CompilerValue, types: Map<TypeId, MCFPPType> = emptyMap()): T {
        val type = adapter.type
        val name = adapter.identifier
        if (type is MCFPPLiteralType)
            require(type.matches(value)) { "Literal value does not match its literal type" }
        val closed = if (type is MCFPPLiteralType) CompilerValue.Typed(type.typeId, type.value) else if (value is CompilerValue.Typed) {
            require(value.type == type.typeId || type in erasedTypes || type is MCFPPUnionType &&
                type.types.any { it.typeId == value.type }) { "Literal type does not match its payload" }
            if (value.type == type.typeId) value else CompilerValue.Typed(type.typeId, value)
        } else CompilerValue.Typed(type.typeId, value)
        val symbol = Symbol(SymbolId.fresh(), name, type.typeId, mutable = false, isLiteral = true)
        val place = Place(symbol.id)
        val data = StoredData(place, adapter.nbtPath.clone(), layout = StorageLayout.Constant)
        data.types.putAll(types)
        data.types[type.typeId] = type
        if (type is MCFPPLiteralType) data.types[type.primitive.typeId] = type.primitive
        data.declarations[place] = symbol
        MCFPPType.registerSnapshotTypes(closed, data.types)
        EffectAnalysis.declared(place)
        var actual = closed
        while ((actual.type in erasedTypes.map { it.typeId } || actual.type == type.typeId && type is MCFPPUnionType) && actual.payload is CompilerValue.Typed)
            actual = actual.payload as CompilerValue.Typed
        data.facts.initialize(place, ValueFacts(TypeKnowledge.Exact(actual.type), ValueKnowledge.Constant(closed),
            reference = previousReferenceMetadata(type, closed)))
        adapter.symbol = symbol
        adapter.storageBinding = StorageBinding(data, place, data.path)
        seedSnapshot(data, place, closed)
        if (type is MCFPPFunctionType) {
            val payload = closed.payload
            val target = ((payload as? CompilerValue.Record)?.fields?.get("target") as? CompilerValue.Text)?.value
            if (target != null) data.callableTargets[place] = setOf(target)
        }
        return adapter
    }

    fun seedSnapshot(data: StoredData, place: Place, value: CompilerValue) {
        seedSnapshot(data.facts, data.types, place, value) { callable, target ->
            data.callableTargets[callable] = setOf(target)
        }
    }

    fun seedSnapshot(facts: FlowFacts, types: Map<TypeId, MCFPPType>, place: Place, value: CompilerValue,
                     onCallableTarget: (Place, String) -> Unit = { _, _ -> }) {
        if (value is CompilerValue.Typed && types[value.type] is MCFPPFunctionType) {
            val target = ((value.payload as? CompilerValue.Record)?.fields?.get("target") as? CompilerValue.Text)?.value
            if (target != null) onCallableTarget(place, target)
        }
        var payload = value
        while (payload is CompilerValue.Typed) payload = payload.payload
        if (payload is CompilerValue.Sequence) facts.setLength(place, payload.elements.size)
        val children = when (payload) {
            is CompilerValue.Sequence -> payload.elements.mapIndexed { index, child -> place.index(index) to child }
            is CompilerValue.Record -> payload.fields.map { (key, child) -> place.field(key) to child }
            else -> emptyList()
        }
        for ((childPlace, child) in children) {
            var actual = child
            while (actual is CompilerValue.Typed && actual.type in erasedTypes.map { it.typeId } && actual.payload is CompilerValue.Typed)
                actual = actual.payload
            val type = (actual as? CompilerValue.Typed)?.type
            facts.initialize(childPlace, ValueFacts(type?.let(TypeKnowledge::Exact) ?: TypeKnowledge.Unknown,
                ValueKnowledge.Constant(child), reference = type?.let { types[it] ?: MCFPPType.resolveTypeId(it) }
                    ?.let { previousReferenceMetadata(it, child) }))
            seedSnapshot(facts, types, childPlace, child, onCallableTarget)
        }
    }

    private fun previousReferenceMetadata(type: MCFPPType, value: CompilerValue): top.mcfpp.core.lang.ref.ReferenceMetadata? =
        if (type is MCFPPReferenceType || value is CompilerValue.Typed &&
            (value.type == MCFPPScoreRefType.typeId || value.type is TypeId.Applied &&
                value.type.constructor in setOf(TypeId.Builtin("NBTRef"), TypeId.Builtin("NBTView"))))
            top.mcfpp.core.lang.ref.ReferenceValues.metadataFromSnapshot(value)
        else if (value is CompilerValue.Typed && value.payload is CompilerValue.Typed)
            previousReferenceMetadata(type, value.payload) else null

    fun boundTypes(value: Var<*>): Map<TypeId, MCFPPType> = value.storageBinding?.data?.types.orEmpty()

    fun resolveTypeValue(value: Var<*>): MCFPPType? {
        var snapshot = snapshot(value) ?: return null
        while (snapshot is CompilerValue.Typed) snapshot = snapshot.payload
        val id = (snapshot as? CompilerValue.TypeValue)?.id ?: return null
        return boundTypes(value)[id] ?: MCFPPType.resolveTypeId(id)
    }

    fun listLiteral(type: MCFPPType, elements: List<Var<*>>, name: String = TempPool.getVarIdentify()): Var<*> {
        elements.firstNotNullOfOrNull { ContextBorrowing.escapeDiagnostic(it, "a list") }?.let { return error(type, it) }
        val values = elements.map { top.mcfpp.analysis.StorageAccess.snapshot(it) }
        val types = linkedMapOf<TypeId, MCFPPType>()
        elements.forEach { types.putAll(boundTypes(it)); types[it.type.typeId] = it.type }
        if (values.all { it != null }) {
            val result = literal(type, CompilerValue.Sequence(values.filterNotNull()), name, types)
            val binding = ensure(result)
            elements.forEachIndexed { index, element -> element.storageBinding?.let { source ->
                copyCallableEvidence(source, binding.copy(place = binding.place.index(index), path = binding.path.intIndex(index)))
            } }
            return result
        }
        if (elements.any { it.isError || !hasRuntimeRepresentation(it) }) {
            LogProcessor.error("Runtime list literal requires physically encodable elements")
            return UnknownVar(name, type)
        }
        val result = type.buildUnConcrete(name)
        val binding = ensure(result)
        emit(Commands.dataSetValue(binding.path, ListTag()))
        publishNbt(result)
        binding.data.types.putAll(types)
        elements.forEachIndexed { index, element ->
            val captured = capture(element)
            if (captured.isError) { result.isError = true; return result }
            val source = ensure(captured)
            source.data.materialize(source.place)
            emit(Command.buildAll("data modify", binding.path, "append from", source.path))
            binding.data.facts.copyFrom(source.data.facts, source.place, binding.place.index(index))
            copyCallableEvidence(source, binding.copy(place = binding.place.index(index), path = binding.path.intIndex(index)))
            binding.data.inheritSources(source.data)
        }
        binding.data.facts.setLength(binding.place, elements.size)
        return result
    }

    fun dictionaryLiteral(type: MCFPPType, elements: Map<String, Var<*>>, name: String = TempPool.getVarIdentify()): Var<*> =
        encodeRecord(type, elements, name, ::capture)

    /** Fields already captured in source order, before evaluating any later field. */
    fun encodeCapturedRecord(type: MCFPPType, fields: Map<String, Var<*>>): Var<*> =
        encodeRecord(type, fields, TempPool.getVarIdentify()) { it }

    private fun encodeRecord(type: MCFPPType, elements: Map<String, Var<*>>, name: String,
                             snapshotField: (Var<*>) -> Var<*>): Var<*> {
        elements.values.firstNotNullOfOrNull { ContextBorrowing.escapeDiagnostic(it, "a dictionary") }?.let { return error(type, it) }
        val values = elements.mapValues { top.mcfpp.analysis.StorageAccess.snapshot(it.value) }
        val types = linkedMapOf<TypeId, MCFPPType>()
        elements.values.forEach { types.putAll(boundTypes(it)); types[it.type.typeId] = it.type }
        if (values.values.all { it != null } && elements.values.none { NullableStorage.isOptional(it) && NullableStorage.knownPresence(it) != Presence.Present }) {
            val result = literal(type, CompilerValue.Record(values.mapValues { it.value!! }), name, types)
            val binding = ensure(result)
            elements.forEach { (key, element) -> element.storageBinding?.let { copyCallableEvidence(it, binding.field(key)) } }
            return result
        }
        if (elements.values.any { it.isError || !hasRuntimeRepresentation(it) }) {
            LogProcessor.error("Runtime dictionary literal requires physically encodable fields")
            return UnknownVar(name, type)
        }
        val result = type.buildUnConcrete(name)
        val binding = ensure(result)
        emit(Commands.dataSetValue(binding.path, CompoundTag()))
        publishNbt(result)
        binding.data.types.putAll(types)
        for ((key, element) in elements) {
            if (NullableStorage.isOptional(element) && NullableStorage.knownPresence(element) != Presence.Present) {
                if (NullableStorage.knownPresence(element) == Presence.Absent) continue
                val captured = snapshotField(element)
                if (captured.isError) { result.isError = true; return result }
                NullableStorage.encodeOptionalTo(binding.path.fieldIndex(key), captured, captured.type, targetAlreadyEmpty = true)
                val source = ensure(captured)
                NullableStorage.copyOptionalEvidence(source, binding.field(key), captured.type)
                continue
            }
            val captured = snapshotField(element)
            if (captured.isError) { result.isError = true; return result }
            encodeTo(binding.path.fieldIndex(key), captured)
            val source = ensure(captured)
            binding.data.facts.copyFrom(source.data.facts, source.place, binding.place.field(key))
            copyCallableEvidence(source, binding.field(key))
            binding.data.inheritSources(source.data)
        }
        return result
    }
}
