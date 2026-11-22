package top.mcfpp.analysis

import top.mcfpp.backend.NbtEncoding
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.core.lang.context.ContextBorrowing
import top.mcfpp.lib.EncodedChatComponent
import top.mcfpp.lib.ListChatComponent
import top.mcfpp.lib.NBTPath
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool
import top.mcfpp.analysis.StorageBindings.ensure
import top.mcfpp.analysis.StorageBindings.erasedTypes
import top.mcfpp.analysis.StorageBindings.registerMember
import top.mcfpp.analysis.StorageBindings.updateEntityTarget
import top.mcfpp.analysis.StorageLiterals.initializeLiteral
import top.mcfpp.analysis.StorageLiterals.literal
import top.mcfpp.analysis.StoragePathEncoding.emit
import top.mcfpp.analysis.StoragePathEncoding.encodeTo
import top.mcfpp.analysis.StoragePathEncoding.hasRuntimeRepresentation
import top.mcfpp.analysis.StoragePathEncoding.runtimeSnapshot
import top.mcfpp.analysis.StoragePathEncoding.snapshotTag
import top.mcfpp.analysis.StoragePayloads.hasActualPayload
import top.mcfpp.analysis.StorageReads.constantLayoutMatches
import top.mcfpp.analysis.StorageReads.read
import top.mcfpp.analysis.StorageReads.snapshot
import top.mcfpp.analysis.StorageReads.staticLayoutAccessible
import top.mcfpp.analysis.StorageTempAllocation.publishBoolean
import top.mcfpp.analysis.StorageWrites.materialize

internal object StorageConversions {
    fun binary(left: Var<*>, right: Var<*>, operation: String): Var<*> {
        if (left is OptionalExpression || right is OptionalExpression)
            return binary(OptionalExpressions.require(left), OptionalExpressions.require(right), operation)
        if (left.isError) return left
        if (right.isError) return right
        if (left.type is MCFPPLiteralType || right.type is MCFPPLiteralType)
            return binary(primitiveView(left), primitiveView(right), operation)
        if (operation in setOf("==", "!=") && (left.type == MCFPPPrivateType.Null || right.type == MCFPPPrivateType.Null)) {
            val other = if (left.type == MCFPPPrivateType.Null) right else left
            fun nullPayload(value: CompilerValue): Boolean = value == CompilerValue.NullValue ||
                value is CompilerValue.Typed && nullPayload(value.payload)
            val closed = snapshot(other)
            if (closed != null) return literal(MCFPPBaseType.Bool,
                CompilerValue.Bool(nullPayload(closed) == (operation == "==")))
            if (!other.nullable) return literal(MCFPPBaseType.Bool, CompilerValue.Bool(operation == "!="))
            val source = ensure(other)
            if (!hasRuntimeRepresentation(other)) {
                LogProcessor.error("Nullable compiler-only value has no runtime presence representation")
                return UnknownVar(other.identifier).apply { type = MCFPPBaseType.Bool; isError = true }
            }
            source.data.materialize(source.place)
            val result = ScoreBool()
            emit(Command("scoreboard players set ${result.name} ${result.boolObject} 0"))
            emit(Command.buildAll("execute", if (operation == "==") "unless" else "if", "data", source.path,
                "run scoreboard players set ${result.name} ${result.boolObject} 1"))
            return publishBoolean(result, StorageLayout.Scoreboard(result.name, result.boolObject.toString()))
        }
        if (left is top.mcfpp.core.lang.obj.EnumVar && right is top.mcfpp.core.lang.obj.EnumVar &&
            operation in setOf("==", "!=")) {
            if (left.type != right.type) return error(MCFPPBaseType.Bool, "Cannot compare '${left.type}' and '${right.type}'")
            val a = snapshot(left)
            val b = snapshot(right)
            if (a != null && b != null) return ScoreBool((a == b) == (operation == "=="))
            val probe = NBTPath.stack.intIndex(0).memberIndex(TempPool.getVarIdentify())
            encodeTo(probe, left)
            materialize(right)
            val changed = ScoreBool()
            emit(Command("execute store success score ${changed.name} ${changed.boolObject} run")
                .build(Commands.dataSetFrom(probe, ensure(right).path)))
            publishBoolean(changed, StorageLayout.Scoreboard(changed.name, changed.boolObject.toString()))
            return if (operation == "!=") changed else binary(changed, ScoreBool(false), "==")
        }
        if (left.type == right.type && left.type in setOf(MCFPPNBTType.Byte, MCFPPNBTType.Short)) {
            val first = top.mcfpp.backend.NumericConversions.convert(left, MCFPPBaseType.Int)
            val second = top.mcfpp.backend.NumericConversions.convert(right, MCFPPBaseType.Int)
            if (first.isError) return first
            if (second.isError) return second
            val result = binary(first, second, operation)
            return if (result.isError || operation !in setOf("+", "-", "*", "/", "%")) result
                else top.mcfpp.backend.NumericConversions.convert(result, left.type)
        }
        val a = (snapshot(left) as? CompilerValue.Typed)?.payload
        val b = (snapshot(right) as? CompilerValue.Typed)?.payload
        if (left.symbol?.forceRuntime != true && right.symbol?.forceRuntime != true &&
            left.type == right.type && left.type in setOf(MCFPPBaseType.Int, MCFPPBaseType.Float, MCFPPBaseType.Bool) && a != null && b != null) {
            PrimitiveEvaluation.binary(operation, a, b)?.let { result ->
                return literal(if (result is CompilerValue.Bool) MCFPPBaseType.Bool else left.type, result)
            }
        }
        return left.binaryComputation(right, operation)
    }

    fun unary(value: Var<*>, operation: String): Var<*> {
        if (value is OptionalExpression) return unary(OptionalExpressions.require(value), operation)
        if (value is top.mcfpp.core.lang.bool.PresenceBool && operation == "!") return value.negation()
        if (value.isError) return value
        if (value.type is MCFPPLiteralType) return unary(primitiveView(value), operation)
        if (operation == "-" && value.symbol?.isLiteral == true) {
            val payload = (snapshot(value) as? CompilerValue.Typed)?.payload
            val negated = when {
                value.type == MCFPPBaseType.Float && payload is CompilerValue.FloatBits ->
                    CompilerValue.FloatBits(payload.bits xor Int.MIN_VALUE)
                value.type == MCFPPNBTType.Long && payload is CompilerValue.Integral -> CompilerValue.Integral(-payload.value)
                value.type == MCFPPNBTType.Double && payload is CompilerValue.DoubleBits ->
                    CompilerValue.DoubleBits((-Double.fromBits(payload.bits)).toRawBits())
                else -> null
            }
            if (negated != null) return literal(value.type, negated)
        }
        if (value.type in setOf(MCFPPNBTType.Byte, MCFPPNBTType.Short) && operation in setOf("+", "-")) {
            val widened = top.mcfpp.backend.NumericConversions.convert(value, MCFPPBaseType.Int)
            if (widened.isError) return widened
            val result = unary(widened, operation)
            return if (result.isError) result else top.mcfpp.backend.NumericConversions.convert(result, value.type)
        }
        val closed = (snapshot(value) as? CompilerValue.Typed)?.payload
        if (value.symbol?.forceRuntime != true && value.type in setOf(MCFPPBaseType.Int, MCFPPBaseType.Float, MCFPPBaseType.Bool) && closed != null)
            PrimitiveEvaluation.unary(operation, closed)?.let { return literal(value.type, it) }
        if (value is MCFloat && operation == "-") return value.negate()
        if (value is MCInt && operation == "-") return binary(MCInt(0), value, "-")
        return value.unaryComputation(operation)
    }

    fun primitiveView(value: Var<*>): Var<*> = (value.type as? MCFPPLiteralType)?.let {
        view(value, it.primitive, diagnose = false)
    } ?: value

    fun satisfiesContract(value: Var<*>, target: MCFPPType): Boolean = StorageWriteContracts.accepts(value, target)

    fun view(source: Var<*>, target: MCFPPType, diagnose: Boolean = true): Var<*> {
        if (source.isError) return source
        ContextBorrowing.payload(source)?.let { payload ->
            return try {
                ContextBorrowing.requireUsable(payload)
                payload.adapter(source.identifier, target).also { it.setAs(source); it.isTemp = true }
            } catch (failure: ContextAccessException) { error(target, failure.message.orEmpty()) }
        }
        val compatibility = TypeRelations.checkReinterpretation(source.type, target)
        if (diagnose && compatibility is ReinterpretationCompatibility.Result.Unproven && (source !is MCAny || source is MCObject))
            LogProcessor.warn("Unproven reinterpretation from '${source.type}' to '$target': ${compatibility.reason}")
        if (!hasRuntimeRepresentation(source) && !hasActualPayload(source)) {
            return error(target, "Compiler-only value has no complete immutable value accessible as '$target'")
        }
        val binding = ensure(source)
        if (binding.data.layoutAt(binding.place) == StorageLayout.CompilerOnly && !staticLayoutAccessible(actualType(source), target) ||
            binding.data.layoutAt(binding.place) != StorageLayout.CompilerOnly && !target.hasRuntimeRepresentation)
            return error(target, "Source layout cannot be accessed as '$target'")
        val ref = ValueRef.TypedView(target.typeId, ValueRef.Read(source.type.typeId, binding.place), binding.place)
        val trusted = binding.trustConstants && (target in erasedTypes || binding.data.layoutAt(binding.place) == StorageLayout.CompilerOnly || actualType(source) == target ||
            source !is MCAny && compatibility is ReinterpretationCompatibility.Result.Compatible || closedMapEncoding(binding, target) ||
            snapshot(source)?.let { constantLayoutMatches(it, target) } == true)
        val re = adapter(target, source.identifier, binding.copy(view = ref, trustConstants = trusted))
        re.symbol = source.symbol
        re.isConst = source.isConst
        re.isTemp = true
        if (trusted && snapshot(re) != null) {
            return read(re)
        }
        return re
    }

    /** A closed ordered entries payload proves the existing map encoding, not a language subtype. */
    fun closedMapEncoding(binding: StorageBinding, target: MCFPPType): Boolean {
        if (target !is MCFPPMapType) return false
        var value = (binding.data.facts.read(binding.place)?.value as? ValueKnowledge.Constant)?.value ?: return false
        while (value is CompilerValue.Typed) value = value.payload
        val entries = (value as? CompilerValue.Record)?.fields?.get("entries") ?: return false
        fun payload(value: CompilerValue): CompilerValue = if (value is CompilerValue.Typed) payload(value.payload) else value
        val sequence = payload(entries) as? CompilerValue.Sequence ?: return false
        val elementType = target.generic.single()
        return sequence.elements.all { entry ->
            val fields = (payload(entry) as? CompilerValue.Record)?.fields ?: return@all false
            if (fields["key"]?.let(::payload) !is CompilerValue.Text) return@all false
            var member = fields["value"] as? CompilerValue.Typed ?: return@all false
            while (member.type in erasedTypes.map { it.typeId } && member.payload is CompilerValue.Typed)
                member = member.payload as CompilerValue.Typed
            elementType in erasedTypes || member.type == elementType.typeId ||
                binding.data.types[member.type]?.let { TypeRelations.resolveImplicitConversion(it, elementType) } == TypeRelations.Conversion.EXACT
        }
    }

    fun adapter(type: MCFPPType, name: String, binding: StorageBinding): Var<*> {
        // A view is only an access to existing evidence, never a second literal restoration.
        val value = ContextBorrowing.payload(binding)?.let { payload ->
            try { payload.adapter(name, type) } catch (failure: ContextAccessException) { return error(type, failure.message.orEmpty()) }
        } ?: type.buildUnConcrete(name)
        value.type = type
        value.symbol = binding.data.declarations[binding.place]
        value.storageBinding = if (binding.view != null) binding.copy(view = ValueRef.TypedView(type.typeId,
            if (binding.view.place == binding.place) binding.view.source else ValueRef.Read(
                (binding.data.facts.read(binding.place)?.type as? TypeKnowledge.Exact)?.type ?: type.typeId, binding.place),
            binding.place)) else binding
        value.nbtPath = binding.path.clone()
        return value
    }

    fun unionMember(owner: Var<*>, key: String, accessModifier: top.mcfpp.model.Member.AccessModifier): Pair<Var<*>?, Boolean> {
        val union = owner.type as? MCFPPUnionType ?: return null to true
        val fields = union.types.map { TypeCompositions.objectShape(it)?.fieldsByName?.get(key) ?: return null to true }
        val accessible = union.types.all { alternative ->
            val template = (alternative as? MCFPPDataTemplateType)?.template
            val access = template?.scope?.getProperty(key)?.accessModifier
                ?: template?.scope?.getVar(key)?.accessModifier ?: top.mcfpp.model.Member.AccessModifier.PUBLIC
            accessModifier >= access
        }
        val type = TypeCompositions.union(fields.map { it.type })
        val binding = ensure(owner).field(key)
        val field = adapter(type, key, binding).apply {
            parent = owner
            nullable = fields.any { it.optional }
            isConst = fields.any { it.kind == ObjectMemberKind.CONST }
        }
        registerMember(field, binding)
        val property = top.mcfpp.model.property.Property(key,
            if (fields.all { it.readable }) top.mcfpp.model.property.SimpleAccessor() else null,
            if (fields.all { it.writable } && !field.isConst) top.mcfpp.model.property.SimpleMutator() else null)
        return PropertyVar(property, field, owner).apply {
            parent = owner
            nullable = field.nullable
            isConst = field.isConst
        } to accessible
    }

    fun actualType(value: Var<*>): MCFPPType {
        val binding = value.storageBinding
        val producer = (binding?.data?.facts?.read(binding.place)?.type as? TypeKnowledge.Exact)?.type
            ?.let { binding.data.types[it] }
        return producer ?: value.type
    }

    internal fun restore(type: MCFPPType, snapshot: CompilerValue, name: String,
                        types: Map<TypeId, MCFPPType> = emptyMap()): Var<*>? {
        if (type is MCFPPLiteralType) {
            var payload = snapshot
            while (payload is CompilerValue.Typed) payload = payload.payload
            if (payload != type.value) return null
            return initializeLiteral(type.buildUnConcrete(name), CompilerValue.Typed(type.typeId, type.value), types)
        }
        if (type is MCFPPDataTemplateType && snapshot is CompilerValue.Typed && snapshot.type == type.typeId) {
            val producer = types[snapshot.type] as? MCFPPDataTemplateType
            if (producer != null && producer !== type) {
                val restored = restore(producer, snapshot, name, types) ?: return null
                return adapter(type, name, ensure(restored))
            }
        }
        if (type is MCFPPUnionType) {
            var represented = snapshot
            if (represented is CompilerValue.Typed && represented.type == type.typeId) represented = represented.payload
            val actual = represented as? CompilerValue.Typed ?: return null
            val producer = types[actual.type] ?: type.types.firstOrNull { it.typeId == actual.type } ?: return null
            if (type.types.none { producer.isSubOf(it) }) return null
            val restored = restore(producer, actual, name, types) ?: return null
            val binding = ensure(restored)
            return adapter(type, name, binding.copy(view = ValueRef.TypedView(type.typeId,
                ValueRef.Read(producer.typeId, binding.place), binding.place)))
        }
        if (type is MCFPPDataTemplateType && snapshot is CompilerValue.Typed && snapshot.type != type.typeId) {
            val producer = types[snapshot.type] as? MCFPPDataTemplateType ?: return null
            if (!producer.isSubOf(type)) return null
            val restored = restore(producer, snapshot, name, types) ?: return null
            val binding = ensure(restored)
            binding.data.types.putAll(types)
            return adapter(type, name, binding.copy(view = ValueRef.TypedView(type.typeId,
                ValueRef.Read(producer.typeId, binding.place), binding.place)))
        }
        val payload = if (snapshot is CompilerValue.Typed) snapshot.payload else snapshot
        if (type is MCFPPReferenceType) {
            // References own extensible NBT descriptors, including backend helper IDs and
            // captured projections. Their language identity validates T; copying a descriptor
            // must not impose the field schema of an ordinary data template or dictionary.
            if (snapshot !is CompilerValue.Typed || snapshot.type != type.typeId || payload !is CompilerValue.Record ||
                !runtimeSnapshot(snapshot, types) || snapshotTag(snapshot) == null) return null
            return initializeLiteral(type.buildUnConcrete(name), snapshot, types)
        }
        if (type is MCFPPVectorType) {
            if (snapshot !is CompilerValue.Typed || snapshot.type != type.typeId || payload !is CompilerValue.Sequence ||
                payload.elements.size != type.dimension) return null
            if (payload.elements.any { part ->
                val typed = part as? CompilerValue.Typed ?: return null
                val number = typed.payload as? CompilerValue.Integral ?: return null
                typed.type != MCFPPBaseType.Int.typeId || number.value !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
            }) return null
            return initializeLiteral(type.buildUnConcrete(name), snapshot, types)
        }
        if (type == MCFPPPrivateType.MCFPPCoordinateDimension || type == MCFPPBaseType.Pos2 || type == MCFPPBaseType.Pos3) {
            if (snapshot !is CompilerValue.Typed || snapshot.type != type.typeId || payload !is CompilerValue.Sequence) return null
            if (type == MCFPPPrivateType.MCFPPCoordinateDimension) {
                if (payload.elements.size != 2) return null
                val prefix = (payload.elements[0] as? CompilerValue.Text)?.value ?: return null
                if (prefix !in setOf("", "~", "^")) return null
                val number: Number = when (val numeric = payload.elements[1]) {
                    is CompilerValue.Integral -> numeric.value
                    is CompilerValue.FloatBits -> Float.fromBits(numeric.bits)
                    is CompilerValue.DoubleBits -> Double.fromBits(numeric.bits)
                    else -> return null
                }
                return PosDimension(prefix, number, name)
            }
            val names = if (type == MCFPPBaseType.Pos2) listOf("x", "z") else listOf("x", "y", "z")
            if (payload.elements.size != names.size) return null
            val dimensions = payload.elements.mapIndexed { index, part ->
                restore(MCFPPPrivateType.MCFPPCoordinateDimension, part, names[index], types) as? PosDimension ?: return null
            }
            return if (type == MCFPPBaseType.Pos2) Pos2Var(name).apply { value = ArrayList(dimensions) }
            else Pos3Var(name).apply { value = ArrayList(dimensions) }
        }
        val enumType = type as? MCFPPEnumType
        if (enumType != null) {
            if (snapshot !is CompilerValue.Typed || snapshot.type != enumType.typeId || payload !is CompilerValue.Record) return null
            val ordinal = (payload.fields["ordinal"] as? CompilerValue.Integral)?.value ?: return null
            if (ordinal !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) return null
            val member = enumType.enum.getMember(ordinal.toInt()) ?: return null
            val data = payload.fields["data"] as? CompilerValue.Nbt ?: return null
            if (data.snbt != NbtEncoding.snbt(member.data)) return null
            return type.build(name, member)
        }
        if (type is MCFPPEntityType && snapshot is CompilerValue.Typed) {
            val expression = top.mcfpp.lib.SelectorExpression.restore(snapshot) ?: return null
            val descriptors = types.toMutableMap()
            val session = top.mcfpp.Project.libraryImportSession
            fun register(identity: TypeId) {
                if (identity !in descriptors) session?.resolveTypeIdentity(identity)?.let { descriptors[identity] = it }
            }
            fun collect(value: CompilerValue) {
                when (value) {
                    is CompilerValue.Typed -> { register(value.type); collect(value.payload) }
                    is CompilerValue.TypeValue -> register(value.id)
                    is CompilerValue.Sequence -> value.elements.forEach(::collect)
                    is CompilerValue.Record -> value.fields.values.forEach(::collect)
                    else -> Unit
                }
            }
            collect(snapshot)
            val entity = expression.target(descriptors) ?: return null
            return top.mcfpp.core.lang.entity.SelectorVar(name).also {
                it.type = type
                updateEntityTarget(it, entity)
                ensure(it).data.types.putAll(descriptors)
            }.takeIf { it.type.typeId == type.typeId }
        }
        if (type is MCFPPTypeDataTemplateType) {
            val delegate = restore(type.typeAs, CompilerValue.Typed(type.typeAs.typeId, payload), name, types) ?: return null
            return type.buildUnConcrete(name).let { it as top.mcfpp.core.lang.obj.TypeDataTemplateObject }.apply {
                delegateVar = delegate.also { it.parent = this }
            }
        }
        if (type is MCFPPDataTemplateType && payload is CompilerValue.Record) {
            if (snapshot !is CompilerValue.Typed || snapshot.type != type.typeId) return null
            for (field in type.instanceFields) {
                val part = payload.fields[field.identifier] ?: if (field.nullable) continue else return null
                restore(field.type, part, field.identifier, types) ?: return null
            }
            return type.buildUnConcrete(name).also { initializeLiteral(it, snapshot, types) }
        }
        if (type == MCFPPNBTType.NBT) return snapshotTag(snapshot, type.typeId)?.let { type.build(name, it) }
        if (type == MCFPPBaseType.Range && payload is CompilerValue.Record) {
            fun endpoint(name: String): Number? {
                val part = payload.fields[name] ?: return null
                val raw = if (part is CompilerValue.Typed) part.payload else part
                return when (raw) {
                    is CompilerValue.Integral -> raw.value.toInt()
                    is CompilerValue.FloatBits -> Float.fromBits(raw.bits)
                    else -> return null
                }
            }
            return RangeVar(endpoint("left") to endpoint("right"), name)
        }
        if (type in erasedTypes) {
            var actual = if (snapshot is CompilerValue.Typed && snapshot.type !in erasedTypes.map { it.typeId }) snapshot else payload
            while (actual is CompilerValue.Typed && actual.type in erasedTypes.map { it.typeId }) actual = actual.payload
            if (actual !is CompilerValue.Typed) return null
            val actualType = types[actual.type] ?: return null
            val restored = restore(actualType, actual, name, types) ?: return null
            val binding = ensure(restored)
            binding.data.types.putAll(types)
            binding.data.types[actualType.typeId] = actualType
            return adapter(type, name, binding.copy(view = ValueRef.TypedView(type.typeId,
                ValueRef.Read(actualType.typeId, binding.place), binding.place)))
        }
        if (payload is CompilerValue.Sequence && (type is MCFPPListType || type is MCFPPImmutableListType)) {
            val generic = (type as MCFPPTypeWithGeneric).generic.single()
            if (payload.elements.any { part ->
                val id = (part as? CompilerValue.Typed)?.type ?: return null
                val producer = types[id] ?: MCFPPType.resolveTypeId(id) ?: return null
                generic !== MCFPPBaseType.Any && generic !== MCFPPPrivateType.Wildcard && !producer.isSubOf(generic)
            }) return null
            return initializeLiteral(type.buildUnConcrete(name), payload, types)
        }
        if (payload is CompilerValue.Record && type is MCFPPFunctionType)
            return initializeLiteral(type.buildUnConcrete(name), payload, types)
        if (payload is CompilerValue.Record && type is MCFPPDictType) {
            val generic = type.generic.single()
            if (payload.fields.values.any { part ->
                val id = (part as? CompilerValue.Typed)?.type ?: return null
                val producer = types[id] ?: MCFPPType.resolveTypeId(id) ?: return null
                generic !== MCFPPBaseType.Any && !producer.isSubOf(generic)
            }) return null
            return initializeLiteral(type.buildUnConcrete(name), payload, types)
        }
        if (payload is CompilerValue.Record && type is MCFPPMapType) {
            fun unwrapped(part: CompilerValue): CompilerValue = if (part is CompilerValue.Typed) unwrapped(part.payload) else part
            val entries = payload.fields["entries"]?.let(::unwrapped) as? CompilerValue.Sequence ?: return null
            val keys = linkedSetOf<String>()
            for (entry in entries.elements) {
                val row = unwrapped(entry) as? CompilerValue.Record ?: return null
                val key = row.fields["key"]?.let(::unwrapped) ?: return null
                val text = when (key) {
                    is CompilerValue.Text -> key.value
                    is CompilerValue.Nbt -> (Tag.toNBT(key.snbt) as? top.mcfpp.nbt.tags.primitive.StringTag)?.value
                    else -> null
                } ?: return null
                if (!keys.add(text)) return null
                val part = row.fields["value"] ?: return null
                val id = (part as? CompilerValue.Typed)?.type ?: return null
                val elementType = types[id] ?: MCFPPType.resolveTypeId(id) ?: return null
                if (type.generic.single() !== MCFPPBaseType.Any && !elementType.isSubOf(type.generic.single())) return null
            }
            return initializeLiteral(type.buildUnConcrete(name), payload, types)
        }
        if (type == MCFPPUUIDType && payload is CompilerValue.Nbt)
            return initializeLiteral(type.buildUnConcrete(name), snapshot, types)
        if (payload is CompilerValue.Sequence && type in setOf(MCFPPNBTType.ByteArray, MCFPPNBTType.IntArray, MCFPPNBTType.LongArray)) {
            return snapshotTag(payload, type.typeId)?.let { type.build(name, it) }
        }
        val raw: Any = when (payload) {
            is CompilerValue.Typed -> return restore(type, payload, name, types)
            is CompilerValue.TypeValue -> return types[payload.id]?.let { MCFPPTypeVar(it, name) }
            is CompilerValue.Integral -> when (type) {
                MCFPPNBTType.Byte -> payload.value.toByte()
                MCFPPNBTType.Short -> payload.value.toShort()
                MCFPPNBTType.Long -> top.mcfpp.nbt.tags.primitive.LongTag(payload.value)
                else -> payload.value.toInt()
            }
            is CompilerValue.Bool -> payload.value
            is CompilerValue.FloatBits -> Float.fromBits(payload.bits)
            is CompilerValue.DoubleBits -> top.mcfpp.nbt.tags.primitive.DoubleTag(Double.fromBits(payload.bits))
            is CompilerValue.Nbt -> NbtEncoding.parse(payload.snbt)
            is CompilerValue.Text -> top.mcfpp.nbt.tags.primitive.StringTag(payload.value)
            else -> return null
        }
        if (type == MCFPPBaseType.JsonText) {
            val encoded = raw as? ListTag ?: return null
            val components = ListChatComponent()
            for (component in encoded) {
                components.components.add(EncodedChatComponent(NbtEncoding.snbt(component)))
            }
            return type.build(name, components)
        }
        if (type is MCFPPDataTemplateType || type in erasedTypes) return null
        return type.build(name, raw)
    }

    fun error(type: MCFPPType, message: String): Var<*> {
        LogProcessor.error("Cannot generate reinterpretation access: $message; use a conversion function when a value conversion is intended")
        return UnknownVar(TempPool.getVarIdentify()).apply { this.type = type; isError = true }
    }
}
