package top.mcfpp.analysis

import java.util.Collections
import java.util.IdentityHashMap
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.command.Command
import top.mcfpp.command.FloatProviders
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.context.ContextBorrowing
import top.mcfpp.core.lang.nbt.MCString
import top.mcfpp.core.lang.nbt.NBTDictionary
import top.mcfpp.core.lang.nbt.NBTList
import top.mcfpp.core.lang.nbt.NBTMap
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.model.compound.ObjectCompoundData
import top.mcfpp.model.function.Function
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool
import top.mcfpp.analysis.StorageBindings.bindStaticField
import top.mcfpp.analysis.StorageBindings.ensure
import top.mcfpp.analysis.StorageBindings.erasedTypes
import top.mcfpp.analysis.StorageConversions.actualType
import top.mcfpp.analysis.StorageConversions.adapter
import top.mcfpp.analysis.StorageConversions.closedMapEncoding
import top.mcfpp.analysis.StorageConversions.error
import top.mcfpp.analysis.StorageConversions.restore
import top.mcfpp.analysis.StorageLiterals.literal
import top.mcfpp.analysis.StoragePathEncoding.emit
import top.mcfpp.analysis.StoragePathEncoding.hasRuntimeRepresentation
import top.mcfpp.analysis.StoragePathEncoding.quotedKey
import top.mcfpp.analysis.StoragePayloads.capture
import top.mcfpp.analysis.StoragePayloads.selectorProgram

internal object StorageReads {
    fun element(container: Var<*>, index: Var<*>, type: MCFPPType): Var<*> {
        val payload = snapshot(index).let { if (it is CompilerValue.Typed) it.payload else it }
        val number = (payload as? CompilerValue.Integral)?.value?.toInt()
        val key = when (payload) {
            is CompilerValue.Text -> payload.value
            is CompilerValue.Nbt -> (NbtEncoding.parse(payload.snbt) as? top.mcfpp.nbt.tags.primitive.StringTag)?.value
            else -> null
        }
        if (index is MCString && key == null) {
            LogProcessor.error("Cannot generate dictionary access with an unknown string key: no verified NBT-path escaping backend is available")
            return UnknownVar(TempPool.getVarIdentify())
        }
        if (index is MCInt && number == null && top.mcfpp.command.TargetCapabilities.forVersion(top.mcfpp.Project.config.version)?.functionMacros != true) {
            LogProcessor.error("Target '${top.mcfpp.Project.config.version}' cannot access a runtime index without function macros")
            return UnknownVar(TempPool.getVarIdentify())
        }
        if (key?.isEmpty() == true && hasRuntimeRepresentation(container) && top.mcfpp.command.TargetCapabilities
                .forVersion(top.mcfpp.Project.config.version)?.emptyNbtPathKeys != true) {
            LogProcessor.error("Target '${top.mcfpp.Project.config.version}' cannot traverse an empty NBT path key")
            return UnknownVar(TempPool.getVarIdentify())
        }
        val root = ensure(container)
        if (root.data.facts.readAccess(root.place, root.data.declarations, root.data.types)?.state != ValueState.INITIALIZED)
            return error(type, "Cannot access an uninitialized collection '${container.identifier}'")
        if (root.data.layout == StorageLayout.CompilerOnly && number == null && key == null) {
            LogProcessor.error("Compiler-only collection access requires a known constant index and element")
            return UnknownVar(TempPool.getVarIdentify())
        }
        root.data.types[type.typeId] = type
        val size = root.data.facts.length(root.place)
        val normalized = number?.let { if (it < 0) size?.let { size -> size + it } else it }
        if (index is MCInt && normalized != null && size != null && normalized !in 0 until size) {
            LogProcessor.error("Index $number out of bounds for length $size")
            return UnknownVar(TempPool.getVarIdentify())
        }
        val place = if (index is MCInt && normalized != null) root.place.index(normalized)
            else if (index is MCString && key != null) root.place.field(key) else root.place.unknownIndex()
        val selected = if (key != null || number != null) null else {
            // The evaluated index belongs to the caller's frame and survives later/recursive RHS calls.
            capture(index).also { if (!it.isError) ensure(it).data.materialize() }
        }
        if (selected?.isError == true) return selected
        val path = if (index is MCInt) if (selected != null) root.path.intIndex(selected as MCInt) else root.path.intIndex(number!!)
            else if (selected != null) root.path.memberIndex(selected as MCString) else root.path.memberIndex(quotedKey(key!!))
        if (root.data.facts.read(place) == null && key == null) {
            val actual = if (type in erasedTypes) root.data.facts.read(root.place.unknownIndex())?.type
                ?: if (place.path.last() == PathSegment.UnknownIndex) root.data.facts.children(root.place).values
                    .map { it.type }.reduceOrNull(TypeKnowledge::join) ?: TypeKnowledge.Unknown else TypeKnowledge.Unknown
                else TypeKnowledge.Exact(type.typeId)
            root.data.facts.initialize(place, ValueFacts(actual, ValueKnowledge.Unknown,
                readableLayout = RuntimeObjectLayouts.identity(type)?.takeIf { actual == TypeKnowledge.Exact(it) }))
        }
        return adapter(type, TempPool.getVarIdentify(), root.copy(place = place, path = path)).apply { parent = container }
    }

    fun snapshot(value: Var<*>): CompilerValue? {
        val binding = value.storageBinding ?: return null
        if (runtimeOnly(binding)) return null
        return constantFor(value.type, binding, value is DataTemplateObject)
    }

    internal fun runtimeOnly(binding: StorageBinding): Boolean {
        val ancestors = binding.data.declarations.filterKeys { place ->
            place.root == binding.place.root && binding.place.path.take(place.path.size) == place.path
        }
        val runtime = ancestors.filterValues { it.forceRuntime }.keys.maxOfOrNull { it.path.size } ?: return false
        // An intrinsic constant below a mutable runtime object has its own complete declaration value.
        return ancestors.none { (place, declaration) -> place.path.size > runtime &&
            ConstantBinding.protected(declaration, place, binding.data.facts) }
    }

    internal fun constantLayoutMatches(value: CompilerValue, target: MCFPPType): Boolean {
        if (target in erasedTypes) return true
        if (value is CompilerValue.Typed && value.type == target.typeId) return true
        if (target is MCFPPVectorType) return closedVector(value, target) != null
        val payload = if (value is CompilerValue.Typed) value.payload else value
        if (payload is CompilerValue.Typed) return constantLayoutMatches(payload, target)
        return when {
            target is MCFPPDataTemplateType && payload is CompilerValue.Record -> target.instanceFields.all { field ->
                val part = payload.fields[field.identifier]
                if (part == null) field.nullable else constantLayoutMatches(part, field.type) &&
                    (!field.isConst || field.declarationConstant == part)
            }
            target is MCFPPListType && payload is CompilerValue.Sequence -> payload.elements.all { constantLayoutMatches(it, target.generic.single()) }
            target is MCFPPDictType && payload is CompilerValue.Record -> payload.fields.values.all { constantLayoutMatches(it, target.generic.single()) }
            else -> false
        }
    }

    fun constantFor(type: MCFPPType, binding: StorageBinding, template: Boolean = false): CompilerValue? {
        if (!binding.trustConstants) return null
        val fact = binding.data.facts.read(binding.place) ?: return null
        if (fact.state != ValueState.INITIALIZED) return null
        if (type is MCFPPVectorType && binding.view != null) {
            val value = (fact.value as? ValueKnowledge.Constant)?.value ?: return null
            return closedVector(value, type)
        }
        if (type is MCFPPLiteralType && fact.type == TypeKnowledge.Exact(type.primitive.typeId)) {
            if (type.matches((fact.value as? ValueKnowledge.Constant)?.value)) return CompilerValue.Typed(type.typeId, type.value)
            if (fact.value == ValueKnowledge.Unknown) {
                val field = binding.place.path.lastOrNull() as? PathSegment.Field
                val parent = Place(binding.place.root, binding.place.path.dropLast(1))
                val producer = binding.data.facts.read(parent)?.takeIf { it.state == ValueState.INITIALIZED }
                    ?.let { (it.type as? TypeKnowledge.Exact)?.type }?.let(binding.data.types::get) as? MCFPPObjectType
                val singleton = field?.let { producer?.fieldsByName?.get(it.name)?.type } as? MCFPPLiteralType
                if (singleton != null && singleton.primitive.typeId == type.primitive.typeId && singleton.value == type.value)
                    return CompilerValue.Typed(type.typeId, type.value)
            }
        }
        val delegated = binding.view != null && (fact.type as? TypeKnowledge.Exact)?.type
            ?.let(binding.data.types::get)?.let { it is MCFPPTypeDataTemplateType && it.typeAs == type } == true
        val producer = (fact.type as? TypeKnowledge.Exact)?.type?.let(binding.data.types::get)
        val exactLiteral = producer as? MCFPPLiteralType
        val baseView = producer != null && producer != type && TypeCompositions.runtimeBase(producer) == type
        if (type !in erasedTypes && type !is MCFPPUnionType && fact.type != TypeKnowledge.Exact(type.typeId) && !template &&
            !baseView &&
            !delegated && !closedMapEncoding(binding, type) &&
            !(binding.data.layoutAt(binding.place) == StorageLayout.CompilerOnly && (fact.type as? TypeKnowledge.Exact)?.type
                ?.let(binding.data.types::get)?.let { staticLayoutAccessible(it, type) } == true)) return null
        val constant = when (val value = fact.value) {
            is ValueKnowledge.Constant -> value.value
            is ValueKnowledge.Program -> value.expression.snapshot((fact.type as? TypeKnowledge.Exact)?.type ?: type.typeId)
            // A trusted initialized singleton contract already determines its complete value,
            // including a fixed field whose surrounding runtime object has no known payload.
            else -> exactLiteral?.let { CompilerValue.Typed(it.typeId, it.value) }
        } ?: run {
            if (binding.data.layoutAt(binding.place) != StorageLayout.CompilerOnly || type !is MCFPPDataTemplateType ||
                type is MCFPPTypeDataTemplateType) return null
            val fields = linkedMapOf<String, CompilerValue>()
            val producerType = (fact.type as? TypeKnowledge.Exact)?.type?.let(binding.data.types::get)
                as? MCFPPDataTemplateType ?: type
            for (field in producerType.instanceFields) {
                val child = binding.field(field.identifier)
                val childFact = binding.data.facts.read(child.place) ?: return null
                if (childFact.state != ValueState.INITIALIZED) {
                    if (field.nullable && childFact.state == ValueState.UNINITIALIZED) continue
                    return null
                }
                fields[field.identifier] = constantFor(field.type, child) ?: return null
            }
            CompilerValue.Typed(producerType.typeId, CompilerValue.Record(fields))
        }
        var represented = constant
        if (type !in erasedTypes) while (represented is CompilerValue.Typed &&
            represented.type in erasedTypes.map { it.typeId } && represented.payload is CompilerValue.Typed)
            represented = represented.payload
        if (represented is CompilerValue.Typed && represented.type == type.typeId) return represented
        if (baseView) {
            var selected = represented
            while (selected is CompilerValue.Typed && selected.payload is CompilerValue.Typed) selected = selected.payload
            val literal = exactLiteral ?: (selected as? CompilerValue.Typed)?.type?.let(binding.data.types::get) as? MCFPPLiteralType
            val payload = literal?.widenedValue() ?: (selected as? CompilerValue.Typed)?.payload ?: selected
            return CompilerValue.Typed(type.typeId, payload)
        }
        if (type is MCFPPUnionType && represented is CompilerValue.Typed && type.types.any { it.typeId == represented.type })
            return represented
        if (type is MCFPPDataTemplateType && represented is CompilerValue.Typed &&
            binding.data.types[represented.type]?.isSubOf(type) == true) return represented
        val payload = if (type in erasedTypes) {
            if (represented is CompilerValue.Typed) represented else (fact.type as? TypeKnowledge.Exact)?.type
                ?.let { CompilerValue.Typed(it, represented) } ?: return null
        } else if (represented is CompilerValue.Typed) represented.payload else represented
        if (binding.data.layoutAt(binding.place) == StorageLayout.CompilerOnly && type is MCFPPDataTemplateType &&
            type !is MCFPPTypeDataTemplateType && payload is CompilerValue.Record) {
            val fields = linkedMapOf<String, CompilerValue>()
            for (field in type.instanceFields) {
                val part = payload.fields[field.identifier]
                if (part == null) {
                    if (field.nullable) continue
                    return null
                }
                fields[field.identifier] = part
            }
            return CompilerValue.Typed(type.typeId, CompilerValue.Record(fields))
        }
        return CompilerValue.Typed(type.typeId, payload)
    }

    /** A complete sequence proves the fixed dimension and component encoding. */
    internal fun closedVector(value: CompilerValue, type: MCFPPVectorType): CompilerValue.Typed? {
        val sequence = ((value as? CompilerValue.Typed)?.payload ?: value) as? CompilerValue.Sequence ?: return null
        if (sequence.elements.size != type.dimension) return null
        val component = type.componentType.typeId
        val elements = sequence.elements.map { element ->
            val part = element as? CompilerValue.Typed ?: return null
            val actual = (MCFPPType.resolveTypeId(part.type) as? MCFPPLiteralType)?.primitive?.typeId ?: part.type
            if (actual != component) return null
            val valid = when (val number = part.payload) {
                is CompilerValue.FloatBits -> type.floating && Float.fromBits(number.bits).isFinite()
                is CompilerValue.Integral -> !type.floating && number.value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
                else -> false
            }
            if (!valid) return null
            CompilerValue.Typed(component, part.payload)
        }
        return CompilerValue.Typed(type.typeId, CompilerValue.Sequence(elements))
    }

    fun staticLayoutAccessible(actual: MCFPPType, target: MCFPPType) = target in erasedTypes || actual == target ||
        TypeCompositions.runtimeBase(actual) == target ||
        actual is MCFPPEntityType && target is MCFPPEntityType ||
        target is MCFPPUnionType && target.types.any { actual.isSubOf(it) } ||
        actual is MCFPPDataTemplateType && target is MCFPPDataTemplateType && actual.isSubOf(target) ||
        (actual is MCFPPListType || actual is MCFPPImmutableListType) && (target is MCFPPListType || target is MCFPPImmutableListType) ||
        (actual is MCFPPDictType || actual is MCFPPMapType) && (target is MCFPPDictType || target is MCFPPMapType)

    /** An unchecked runtime view grants access, without claiming a producer type or constant. */
    fun accessFacts(value: Var<*>, seen: MutableSet<Var<*>> = Collections.newSetFromMap(IdentityHashMap())): ValueFacts? {
        if (!seen.add(value)) return null
        val binding = value.storageBinding ?: return null
        binding.data.facts.readAccess(binding.place, binding.data.declarations, binding.data.types)?.let { return it }
        if (binding.view == null || binding.data.layoutAt(binding.place) == StorageLayout.CompilerOnly || !value.type.hasRuntimeRepresentation) return null
        val owner = value.parent as? Var<*> ?: return null
        val parent = owner.storageBinding ?: return null
        if (parent.data !== binding.data || parent.place.root != binding.place.root ||
            binding.place.path.take(parent.place.path.size) != parent.place.path) return null
        val evidence = accessFacts(owner, seen) ?: return null
        if (evidence.state != ValueState.INITIALIZED) return null
        val unknown = evidence.type == TypeKnowledge.Unknown || evidence.type is TypeKnowledge.Candidates ||
            (evidence.type as? TypeKnowledge.Exact)?.type in erasedTypes.map { it.typeId }
        // A guard proves the selected branch's required fields even when the store retains
        // the declared union layout. Keep that proof local to reads through the narrowed view.
        if (!unknown && top.mcfpp.antlr.BranchNarrowing.readType(owner) != owner.type) return null
        var type = owner.type
        for (segment in binding.place.path.drop(parent.place.path.size)) {
            type = when (segment) {
                is PathSegment.Field -> {
                    val field = RuntimeObjectLayouts.field(type, segment.name) ?: return null
                    if (field.optional) return null
                    field.type
                }
                is PathSegment.Index, PathSegment.UnknownIndex -> when (type) {
                    is MCFPPListType -> type.generic.single()
                    is MCFPPImmutableListType -> type.generic.single()
                    is MCFPPVectorType -> type.componentType
                    else -> return null
                }
            }
        }
        return ValueFacts(TypeKnowledge.Unknown, ValueKnowledge.Unknown)
    }

    fun read(value: Var<*>): Var<*> {
        if (value is OptionalExpression) return OptionalExpressions.require(value)
        if (value is top.mcfpp.core.lang.bool.RuntimePredicate) return value
        if (value.isError) return value
        if (value.storageBinding != null) StorageWriteContracts.accessRejection(value, write = false)?.let {
            LogProcessor.error(it)
            return UnknownVar(value.identifier, value.type)
        }
        top.mcfpp.core.lang.entity.EntityDataAddress.selected(value)?.let { return it.bareRead() }
        ContextBorrowing.payload(value)?.let { payload ->
            ContextBorrowing.diagnostic(value)?.let { return error(value.type, it) }
            return value.storageBinding?.let { adapter(value.type, value.identifier, it).apply { setAs(value) } }
                ?: payload.adapter(value.identifier, value.type).also { it.setAs(value) }
        }
        if (value.storageBinding == null && value.isStatic) {
            (value.declaredParentTemplate as? ObjectCompoundData)?.let { owner ->
                value.nbtPath = owner.nbtPath.fieldIndex(value.identifier)
                bindStaticField(value)
            }
        }
        val binding = value.storageBinding ?: return value
        val data = binding.data
        val state = accessFacts(value)?.state
        if (state != ValueState.INITIALIZED) {
            LogProcessor.error("Cannot read uninitialized variable '${value.identifier}'")
            return UnknownVar(value.identifier, value.type)
        }
        val version = Function.currFunction to data.versions.version(binding.place)
        if (actualType(value) is MCFPPEntityType && selectorProgram(binding) == null)
            return error(value.type, "Entity target structure is unknown at runtime; an accessible captured target is required")
        // Selector operands must be relocated from the current binding after a caller-frame rebase.
        if (selectorProgram(binding) == null &&
            value.storageReadVersion?.let { it.first === version.first && it.second == version.second } == true) return value
        if (data.layoutAt(binding.place) == StorageLayout.CompilerOnly) {
            // A receiver address is usable while its constructor is filling individual fields.
            // Consumers of a whole value still require a complete snapshot at capture/write.
            if (value is DataTemplateObject && snapshot(value) == null) return value
            if (snapshot(value) == null && selectorProgram(binding) == null) return error(value.type, "Compiler-only place has no known value for '${value.type}'")
            return adapter(value.type, value.identifier, binding).apply {
                setAs(value)
                parent = value.parent
                storageReadVersion = version
            }
        }
        if (value is DataTemplateObject || value is NBTList || value is NBTDictionary || value is NBTMap) {
            value.storageReadVersion = version
            return value
        }
        if (value is MCAny) return value
        if (value is top.mcfpp.core.lang.obj.TypeDataTemplateObject) {
            value.storageReadVersion = version
            return value
        }
        val constant = snapshot(value)
        if (constant != null && value.symbol?.forceRuntime != true) {
            restore(value.type, constant, value.identifier, data.types)?.let { re ->
                re.setAs(value)
                re.parent = value.parent
                re.storageReadVersion = version
                return re
            }
        }
        val re = adapter(value.type, value.identifier, binding).apply { setAs(value); parent = value.parent; storageReadVersion = version }
        val primaryScore = (data.layout as? StorageLayout.Scoreboard)?.takeIf {
            binding.place == data.root && binding.location.frameOffset == 0
        }
        if (primaryScore != null && re is MCInt) {
            re.name = primaryScore.player
            re.sbObject = top.mcfpp.lib.SbObject(primaryScore.objective)
            re.isDataOnly = false
            return re
        }
        if (primaryScore != null && re is ScoreBool) {
            re.name = primaryScore.player
            re.boolObject = top.mcfpp.lib.SbObject(primaryScore.objective)
            re.isDataOnly = false
            return re
        }
        data.materialize(binding.place)
        when (re) {
            is MCInt -> {
                val register = data.register(binding.place, re.type.typeId, re.sbObject.toString(), binding.location)
                re.name = register.player
                re.isDataOnly = false
                loadScore(binding, register)
            }
            is ScoreBool -> {
                val register = data.register(binding.place, re.type.typeId, re.boolObject.toString(), binding.location)
                re.name = register.player
                re.isDataOnly = false
                loadScore(binding, register)
            }
            is MCFloat -> if (!FloatProviders.enabled) {
                if ((data.facts.read(binding.place)?.type as? TypeKnowledge.Exact)?.type in
                    setOf(MCFPPBaseType.Int.typeId, MCFPPBaseType.Bool.typeId, MCFPPNBTType.Byte.typeId, MCFPPNBTType.Short.typeId))
                    return error(re.type, "Legacy float requires its four-component layout; use toFloat(value) for numeric conversion")
                val registers = listOf("sign" to re.sign, "int0" to re.int0, "int1" to re.int1, "exp" to re.exp)
                for ((key, score) in registers) {
                    val field = binding.field(key)
                    val register = data.register(field.place, re.type.typeId, score.sbObject.toString(), field.location)
                    score.name = register.player
                    loadScore(field, register)
                }
            }
        }
        return re
    }

    fun loadScore(binding: StorageBinding, layout: StorageLayout.Scoreboard) {
        if (binding.data.versions.isMaterialized(binding.place, layout, Function.currFunction, binding.location)) return
        emit(Command("execute store result score ${layout.player} ${layout.objective} run data get")
            .build(binding.path.toCommandPart()).build("1"))
        binding.data.versions.materialize(binding.place, layout, Function.currFunction, binding.location)
    }

    internal fun presence(property: top.mcfpp.core.lang.PropertyVar, present: Boolean): Var<*> {
        val descriptor = MemberDescriptor.of(property.field, property.property)
        if (!descriptor.backed) return error(MCFPPBaseType.Bool, "Property '${property.identifier}' has no backing position for an existence check")
        val binding = ensure(property.field)
        val fact = binding.data.facts.read(binding.place)
        val known = when {
            fact?.presence == Presence.Absent || (fact?.value as? ValueKnowledge.Constant)?.value.let {
                it == CompilerValue.NullValue || it is CompilerValue.Typed && it.payload == CompilerValue.NullValue
            } -> false
            fact?.presence == Presence.Present || fact?.state == ValueState.INITIALIZED &&
                (fact.value is ValueKnowledge.Constant || !descriptor.optional) -> true
            fact?.state == ValueState.UNINITIALIZED && descriptor.optional -> false
            else -> null
        }
        return if (known != null) literal(MCFPPBaseType.Bool, CompilerValue.Bool(known == present))
        else top.mcfpp.core.lang.bool.PresenceBool(binding, present)
    }

    internal fun canReadOptional(property: top.mcfpp.core.lang.PropertyVar): Boolean {
        val descriptor = MemberDescriptor.of(property.field, property.property)
        if (!descriptor.optional || !descriptor.backed) return true
        val binding = ensure(property.field)
        val fact = binding.data.facts.read(binding.place)
        val value = (fact?.value as? ValueKnowledge.Constant)?.value
        if (fact?.presence == Presence.Present || value != null && value != CompilerValue.NullValue &&
            !(value is CompilerValue.Typed && value.payload == CompilerValue.NullValue)) return true
        LogProcessor.error("Optional field '${property.identifier}' may be absent; check '${property.identifier} != null' before reading")
        return false
    }
}
