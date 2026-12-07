package top.mcfpp.analysis

import top.mcfpp.backend.isSimpleNbtField
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.FloatProviders
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.context.ContextBorrowing
import top.mcfpp.core.lang.nbt.NBTBasedData
import top.mcfpp.core.lang.nbt.NBTList
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.primitive.IntTag
import top.mcfpp.command.CommandTag
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.analysis.StorageBindings.ensure
import top.mcfpp.analysis.StorageConversions.actualType
import top.mcfpp.analysis.StorageLiterals.boundTypes
import top.mcfpp.analysis.StorageReads.accessFacts
import top.mcfpp.analysis.StorageReads.runtimeOnly
import top.mcfpp.analysis.StorageReads.snapshot

internal object StoragePathEncoding {
    fun emit(command: Command) {
        if (command.isMacro && top.mcfpp.command.TargetCapabilities.forVersion(top.mcfpp.Project.config.version)?.functionMacros != true) {
            LogProcessor.error("Target '${top.mcfpp.Project.config.version}' cannot access a runtime index without function macros")
            return
        }
        Function.addCommands(command.buildMacroFunction())
    }

    fun isLocalRoot(value: Var<*>, binding: StorageBinding): Boolean =
        binding.place == binding.data.root && binding.view == null && value.parent == null && !value.isStatic &&
            (value.symbol ?: binding.data.declarations[binding.place])?.forceRuntime != true

    fun writeLiteral(path: NBTPath, encoded: String, localReference: Boolean) {
        val command = Command.buildAll("data modify", path, "set value", encoded)
        emit(if (localReference && !command.isMacro)
            Command(command.analyze()).tagged(CommandTag.REFERENCE_DESCRIPTOR_ASSIGNMENT) else command)
    }

    /** Freeze source codecs/addresses, including partially known containers, before delayed materialization. */
    private fun frozenWriter(value: Var<*>, path: NBTPath): () -> Unit {
        ContextBorrowing.escapeDiagnostic(value, "a runtime collection")?.let { LogProcessor.error(it); return {} }
        if (!hasRuntimeRepresentation(value)) {
            LogProcessor.error("Compiler-only value '${actualType(value)}' cannot be stored in a runtime collection")
            return {}
        }
        if (!collectionEncodingSupported(value)) { reportListEncoding(); return {} }
        constantEncoding(value)?.let { tag ->
            val snbt = top.mcfpp.backend.NbtEncoding.snbt(tag)
            return { emit(Command.buildAll("data modify", path, "set value", snbt)) }
        }
        value.storageBinding?.let { binding ->
            val source = binding.path.clone()
            val data = binding.data
            return { data.materialize(binding.place); emit(Commands.dataSetFrom(path, source)) }
        }
        LogProcessor.error("Cannot encode a value without an initialized physical producer")
        return {}
    }

    private fun copyWriter(destination: NBTPath, source: NBTPath): () -> Unit {
        val path = source.clone()
        return { emit(Commands.dataSetFrom(destination, path)) }
    }

    fun quotedKey(key: String) = if (key.isSimpleNbtField()) key
        else top.mcfpp.backend.NbtEncoding.snbt(top.mcfpp.nbt.tags.primitive.StringTag(key))

    fun encodeTo(path: NBTPath, source: Var<*>) = encodeTo(path, source, localReference = false)

    fun encodeTo(path: NBTPath, source: Var<*>, localReference: Boolean) {
        if (source is top.mcfpp.core.lang.bool.RuntimePredicate) {
            encodeTo(path, source.materializePredicate())
            return
        }
        val referenceBorrows = top.mcfpp.core.lang.ref.ReferenceValues.provenance(source)
        (if (referenceBorrows.isEmpty()) ContextBorrowing.escapeDiagnostic(source, "runtime storage")
            else ContextBorrowing.diagnostic(source))?.let { LogProcessor.error(it); return }
        if (PositionPayload.supportsProjection(source.type)) {
            val position = (snapshot(source) as? CompilerValue.Typed)?.takeIf { PositionPayload.isPosition(it.type) }
                ?.let(PositionPayload::encode)
            if (position != null) { writeLiteral(path, NbtEncoding.snbt(position), localReference); return }
        }
        if (!hasRuntimeRepresentation(source)) {
            LogProcessor.error("Compiler-only value '${actualType(source)}' cannot be stored in an erased runtime payload")
            return
        }
        if (!collectionEncodingSupported(source)) { reportListEncoding(); return }
        constantEncoding(source)?.let {
            writeLiteral(path, NbtEncoding.snbt(it), localReference && referenceBorrows.isEmpty())
            return
        }
        source.storageBinding?.let {
            val binding = ensure(source)
            if (accessFacts(source)?.state != ValueState.INITIALIZED) {
                LogProcessor.error("Cannot encode uninitialized value '${source.identifier}'")
                return
            }
            binding.data.materialize(binding.place)
            if (path.toCommandPart().toString() != binding.path.toCommandPart().toString())
                emit(Commands.dataSetFrom(path, binding.path))
            return
        }
        LogProcessor.error("Cannot encode a value without an initialized physical producer '${source.identifier}'")
    }

    fun constantEncoding(value: Var<*>, canonicalFloats: Boolean = false): Tag<*>? {
        if (canonicalFloats && PositionPayload.isPosition(value.type.typeId))
            return (snapshot(value) as? CompilerValue.Typed)?.let(PositionPayload::encode)
        if (!hasRuntimeRepresentation(value) || !collectionEncodingSupported(value, canonicalFloats)) return null
        return (snapshot(value) ?: knownRawNbtProducer(value))?.let {
            snapshotTag(it, types = boundTypes(value), canonicalFloats = canonicalFloats)
        }
    }

    /** A raw NBT view may expose the original physical tag without claiming target-type facts. */
    fun knownRawNbtProducer(value: Var<*>): CompilerValue? {
        if (value.type != MCFPPNBTType.NBT) return null
        val binding = value.storageBinding ?: return null
        if (runtimeOnly(binding)) return null
        val fact = binding.data.facts.read(binding.place)?.takeIf { it.state == ValueState.INITIALIZED } ?: return null
        val closed = (fact.value as? ValueKnowledge.Constant)?.value ?: return null
        return closed.takeIf { runtimeSnapshot(it, binding.data.types) && snapshotTag(it, types = binding.data.types) != null }
    }

    fun hasRuntimeRepresentation(value: Var<*>): Boolean {
        if (ContextBorrowing.payload(value) != null) return false
        if (PositionPayload.isStored(value)) return true
        val type = actualType(value)
        if (!type.hasRuntimeRepresentation) return false
        val closed = snapshot(value)
        if (closed != null) {
            val types = boundTypes(value)
            return runtimeSnapshot(closed, types) && snapshotTag(closed, types = types) != null
        }
        val binding = value.storageBinding ?: return type.hasRuntimeRepresentation
        if (binding.data.layoutAt(binding.place) == StorageLayout.CompilerOnly) return false
        return binding.data.facts.entries().none { (place, fact) ->
            place != binding.place && place.root == binding.place.root &&
                place.path.take(binding.place.path.size) == binding.place.path && fact.state == ValueState.INITIALIZED &&
                (binding.data.layoutAt(place) == StorageLayout.CompilerOnly ||
                    (fact.type as? TypeKnowledge.Exact)?.type?.let(binding.data.types::get)?.hasRuntimeRepresentation == false)
        }
    }

    fun runtimeSnapshot(value: CompilerValue, types: Map<TypeId, MCFPPType>): Boolean = when (value) {
        is CompilerValue.Typed -> types[value.type]?.hasRuntimeRepresentation != false && runtimeSnapshot(value.payload, types)
        is CompilerValue.Sequence -> value.elements.all { runtimeSnapshot(it, types) }
        is CompilerValue.Record -> value.fields.values.all { runtimeSnapshot(it, types) }
        is CompilerValue.TypeValue -> false
        else -> true
    }

    private val supportsMixedLists get() = top.mcfpp.command.TargetCapabilities
        .forVersion(top.mcfpp.Project.config.version)?.heterogeneousLists == true

    internal fun collectionEncodingSupported(value: Var<*>, canonicalFloats: Boolean = false): Boolean {
        if (supportsMixedLists) return true
        fun supported(closed: CompilerValue): Boolean = when (closed) {
            is CompilerValue.Typed -> if (PositionPayload.isPosition(closed.type)) PositionPayload.encode(closed) != null
                else supported(closed.payload)
            is CompilerValue.Sequence -> {
                val encodings = closed.elements.map {
                    snapshotTag(it, types = boundTypes(value), canonicalFloats = canonicalFloats)?.javaClass
                }
                (encodings.size <= 1 || encodings.all { it != null } && encodings.distinct().size == 1) && closed.elements.all(::supported)
            }
            is CompilerValue.Record -> closed.fields.values.all(::supported)
            else -> true
        }
        snapshot(value)?.let { return supported(it) }
        val binding = value.storageBinding ?: return true
        if (value.type !is MCFPPListType && value.type !is MCFPPImmutableListType) return true
        val children = binding.data.facts.children(binding.place)
        if (children.size <= 1) return true
        val encodings = children.values.map { fact ->
            (fact.type as? TypeKnowledge.Exact)?.type?.let(binding.data.types::get)?.let(::encoding)
        }
        return encodings.all { it != null } && encodings.distinct().size == 1
    }

    fun listWriteSupported(target: Var<*>, source: Var<*>): Boolean {
        if (supportsMixedLists || target.parent !is NBTList) return true
        val binding = target.storageBinding!!
        val parent = Place(binding.place.root, binding.place.path.dropLast(1))
        val expected = sourceEncoding(source) ?: return false
        return binding.data.facts.children(parent).values.all {
            val type = (it.type as? TypeKnowledge.Exact)?.type?.let(binding.data.types::get) ?: return@all false
            encoding(type) == expected
        }
    }

    internal fun sourceEncoding(value: Var<*>): Class<out Tag<*>>? {
        value.storageBinding?.let { binding ->
            val type = (binding.data.facts.read(binding.place)?.type as? TypeKnowledge.Exact)?.type
                ?.let(binding.data.types::get) ?: value.type
            return encoding(type)
        }
        if (value is NBTBasedData) constantEncoding(value)?.let { return it.javaClass }
        return encoding(actualType(value))
    }

    internal fun encoding(type: MCFPPType): Class<out Tag<*>>? = if (type is MCFPPLiteralType) encoding(type.primitive) else when (type.typeId) {
        MCFPPBaseType.Range.typeId -> CompoundTag::class.java
        MCFPPBaseType.Any.typeId, MCFPPBaseType.Object.typeId, MCFPPNBTType.NBT.typeId -> null
        MCFPPBaseType.Float.typeId -> if (FloatProviders.enabled) top.mcfpp.nbt.tags.primitive.FloatTag::class.java else CompoundTag::class.java
        MCFPPNBTType.Byte.typeId -> top.mcfpp.nbt.tags.primitive.ByteTag::class.java
        MCFPPNBTType.Short.typeId -> top.mcfpp.nbt.tags.primitive.ShortTag::class.java
        MCFPPNBTType.Long.typeId -> top.mcfpp.nbt.tags.primitive.LongTag::class.java
        MCFPPNBTType.Double.typeId -> top.mcfpp.nbt.tags.primitive.DoubleTag::class.java
        MCFPPNBTType.ByteArray.typeId -> top.mcfpp.nbt.tags.collection.ByteArrayTag::class.java
        MCFPPNBTType.IntArray.typeId -> top.mcfpp.nbt.tags.collection.IntArrayTag::class.java
        MCFPPUUIDType.typeId -> top.mcfpp.nbt.tags.collection.IntArrayTag::class.java
        MCFPPNBTType.LongArray.typeId -> top.mcfpp.nbt.tags.collection.LongArrayTag::class.java
        else -> when (type) {
            is MCFPPUnionType -> type.types.map(::encoding).distinct().singleOrNull()
            is MCFPPEnumType -> type.enum.members.values.map { it.data.javaClass }.distinct().singleOrNull()
            is MCFPPVectorType -> type.nbtType
            is MCFPPListType, is MCFPPImmutableListType, is MCFPPCompoundType, is MCFPPDataTemplateType,
            is MCFPPReferenceType -> type.nbtType
            else -> if (type in setOf(MCFPPBaseType.Int, MCFPPBaseType.Bool, MCFPPBaseType.String)) type.nbtType else null
        }
    }

    internal fun reportListEncoding() {
        LogProcessor.error("Target '${top.mcfpp.Project.config.version}' cannot materialize or modify a list with mixed or unproven NBT element encodings; convert elements to a common encoding or select a target with heterogeneous lists")
    }

    private fun primitiveIdentity(type: TypeId?): TypeId? = type?.let { TypeCompositions.runtimeBase(it) ?: it }

    internal fun scoreTag(type: TypeId?): String = when (primitiveIdentity(type)) {
        MCFPPBaseType.Bool.typeId, MCFPPNBTType.Byte.typeId -> "byte"
        MCFPPNBTType.Short.typeId -> "short"
        else -> "int"
    }

    internal fun scoreWriter(path: NBTPath, player: String, objective: String, tag: String): () -> Unit = {
        emit(Command("execute store result").build(path.toCommandPart())
            .build("$tag 1 run scoreboard players get $player $objective"))
    }

    internal fun snapshotTag(value: CompilerValue, type: TypeId? = null, types: Map<TypeId, MCFPPType> = emptyMap(),
                             canonicalFloats: Boolean = false): Tag<*>? =
        runtimeTag(value, primitiveIdentity(type), types, canonicalFloats)

    private fun runtimeTag(value: CompilerValue, type: TypeId?, types: Map<TypeId, MCFPPType>, canonicalFloats: Boolean): Tag<*>? = when (value) {
        is CompilerValue.Typed -> snapshotTag(value.payload, value.type, types, canonicalFloats)
        is CompilerValue.Integral -> when (type) {
            MCFPPNBTType.Byte.typeId -> top.mcfpp.nbt.tags.primitive.ByteTag(value.value.toByte())
            MCFPPNBTType.Short.typeId -> top.mcfpp.nbt.tags.primitive.ShortTag(value.value.toShort())
            MCFPPNBTType.Long.typeId -> top.mcfpp.nbt.tags.primitive.LongTag(value.value)
            else -> IntTag(value.value.toInt())
        }
        is CompilerValue.Bool -> top.mcfpp.nbt.tags.primitive.ByteTag(value.value)
        is CompilerValue.Nbt -> NbtEncoding.parse(value.snbt)
        is CompilerValue.Text -> if (type is TypeId.Declaration && type.kind == "enum" || type is TypeId.Opaque) {
            val enumType = (types[type] ?: MCFPPType.resolveTypeId(type)) as? MCFPPEnumType
            if (enumType == null && type is TypeId.Opaque) top.mcfpp.nbt.tags.primitive.StringTag(value.value)
            else enumType?.member(value)?.data
        } else top.mcfpp.nbt.tags.primitive.StringTag(value.value)
        is CompilerValue.FloatBits -> if (canonicalFloats || FloatProviders.enabled) top.mcfpp.nbt.tags.primitive.FloatTag(Float.fromBits(value.bits)) else {
            val parts = MCFloat.floatToMCFloat(Float.fromBits(value.bits))
            CompoundTag().apply { for ((i, key) in listOf("sign", "int0", "int1", "exp").withIndex()) put(key, IntTag(parts[i])) }
        }
        is CompilerValue.DoubleBits -> top.mcfpp.nbt.tags.primitive.DoubleTag(Double.fromBits(value.bits))
        is CompilerValue.Sequence -> if (type != null && PositionPayload.isPosition(type)) {
            PositionPayload.encode(CompilerValue.Typed(type, value))
        } else {
            val elements = value.elements.map { snapshotTag(it, types = types, canonicalFloats = canonicalFloats) }
            if (elements.any { it == null }) null else when (type) {
                MCFPPNBTType.ByteArray.typeId -> if (elements.all { it is top.mcfpp.nbt.tags.primitive.ByteTag })
                    top.mcfpp.nbt.tags.collection.ByteArrayTag(elements.map { (it as top.mcfpp.nbt.tags.primitive.ByteTag).value }.toByteArray()) else null
                MCFPPNBTType.IntArray.typeId -> if (elements.all { it is IntTag })
                    top.mcfpp.nbt.tags.collection.IntArrayTag(elements.map { (it as IntTag).value }.toIntArray()) else null
                MCFPPNBTType.LongArray.typeId -> if (elements.all { it is top.mcfpp.nbt.tags.primitive.LongTag })
                    top.mcfpp.nbt.tags.collection.LongArrayTag(elements.map { (it as top.mcfpp.nbt.tags.primitive.LongTag).value }.toLongArray()) else null
                else -> top.mcfpp.nbt.tags.collection.ListTag().apply { elements.forEach { add(it!!) } }
            }
        }
        is CompilerValue.Record -> if (type is TypeId.Declaration && type.kind == "enum" || type is TypeId.Opaque &&
            (types[type] ?: MCFPPType.resolveTypeId(type)) is MCFPPEnumType) {
            (value.fields["data"] as? CompilerValue.Nbt)?.let { NbtEncoding.parse(it.snbt) }
        } else {
            fun isNull(part: CompilerValue): Boolean = part == CompilerValue.NullValue ||
                part is CompilerValue.Typed && isNull(part.payload)
            val fields = value.fields.filterValues { !isNull(it) }.mapValues {
                snapshotTag(it.value, types = types, canonicalFloats = canonicalFloats)
            }
            if (fields.values.any { it == null }) null else CompoundTag().apply { fields.forEach { (key, tag) -> put(key, tag!!) } }
        }
        else -> null
    }

    private fun numericTag(type: MCFPPType) = when (type) {
        MCFPPNBTType.Byte -> "byte"
        MCFPPNBTType.Short -> "short"
        else -> "int"
    }
}
