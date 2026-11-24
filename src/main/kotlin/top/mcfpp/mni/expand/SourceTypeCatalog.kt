package top.mcfpp.mni.expand

import top.mcfpp.mni.api.*
import top.mcfpp.type.*
import java.util.concurrent.atomic.AtomicLong

internal data class SourceTypeFacts(val id: TypeId, val elementType: TypeId?, val indicesWritable: Boolean,
                                   val captureContract: top.mcfpp.core.lang.LambdaCopyContract)

/** Resolved declaration inputs: no TypeRef, compiler object, parser, or allocated session identity. */
internal sealed interface SourceCallbackType {
    data class Declared(val id: TypeId) : SourceCallbackType
    data class Callback(val signature: SourceCallbackSignature) : SourceCallbackType
}
internal data class SourceCallbackParameter(val type: SourceCallbackType, val mode: ParamMode = ParamMode.VALUE)
internal class SourceCallbackSignature(parameters: List<SourceCallbackParameter>, val returnType: SourceCallbackType) {
    val parameters: List<SourceCallbackParameter> = immutableList(parameters)
    /** Names and source spelling have already been resolved and cannot distinguish callback types. */
    internal fun shape(): String {
        fun type(value: SourceCallbackType): String = when (value) {
            is SourceCallbackType.Declared -> value.id.toString().let { "D${it.length}:$it" }
            is SourceCallbackType.Callback -> value.signature.shape().let { "F${it.length}:$it" }
        }
        return parameters.joinToString(";", "(", ")") { "${it.mode}:${type(it.type)}" } + "->" + type(returnType)
    }
}

private data class SourceCallbackKey(val parameters: List<Pair<TypeKey, ParamMode>>, val result: TypeKey)

/** All callback aliases are resolved before FrozenTypeGraph allocates any public views. */
private class SourceCallbackDomain(
    sourceKeys: Map<TypeId, TypeKey>,
    callbacks: Collection<SourceCallbackSignature>,
    declaredCallbacks: Map<TypeId, SourceCallbackSignature>,
    universe: Long
) {
    private val specifications = linkedMapOf<String, SourceCallbackSignature>()
    private val keys = linkedMapOf<String, TypeKey>()
    private val declaredKeys = declaredCallbacks.keys.map {
        sourceKeys[it]
            ?: throw IllegalArgumentException("Callback source type is outside the complete catalog: $it")
    }.toSet()
    private val redirects = hashMapOf<TypeKey, TypeKey>()
    val signatures: Map<TypeKey, FrozenInlineSignatureRecord>
    val stableIds: Map<TypeKey, String>
    val lookup: Map<SourceCallbackKey, TypeKey>

    private fun canonical(key: TypeKey): TypeKey {
        var result = key
        while (redirects[result] != null) result = redirects.getValue(result)
        return result
    }
    private val sourceKeys = immutableMap(sourceKeys)
    private fun type(value: SourceCallbackType): TypeKey = when (value) {
        is SourceCallbackType.Declared -> sourceKeys[value.id]
            ?: throw IllegalArgumentException("Callback references a type outside the complete catalog: ${value.id}")
        is SourceCallbackType.Callback -> canonical(keys.getValue(value.signature.shape()))
    }
    private fun signature(value: SourceCallbackSignature) = SourceCallbackKey(
        immutableList(value.parameters.map { type(it.type) to it.mode }),
        type(value.returnType)
    )

    init {
        fun collect(value: SourceCallbackSignature) {
            if (specifications.putIfAbsent(value.shape(), value) != null) return
            (value.parameters.map { it.type } + value.returnType).forEach {
                if (it is SourceCallbackType.Callback) collect(it.signature)
            }
        }
        callbacks.forEach(::collect)
        declaredCallbacks.values.forEach(::collect)
        declaredCallbacks.forEach { (id, value) ->
            val previous = keys.put(value.shape(), sourceKeys.getValue(id))
            require(previous == null || previous == sourceKeys.getValue(id)) {
                "Distinct declared callback identities describe the same structural type"
            }
        }
        var next = sourceKeys.size.toLong() + 1
        specifications.keys.sorted().forEach { keys.putIfAbsent(it, TypeKey(universe, next++)) }
        // A nested callback may alias a declared callback. Coalesce the outer signatures too.
        var changed: Boolean
        do {
            changed = false
            specifications.entries.groupBy { signature(it.value) }.values.forEach { equivalent ->
                val candidates = equivalent.map { canonical(keys.getValue(it.key)) }.distinct()
                val declared = candidates.filter { it in declaredKeys }
                require(declared.size <= 1) { "Distinct declared callback identities describe the same structural type" }
                val winner = declared.singleOrNull() ?: candidates.minBy { it.id }
                candidates.filter { it != winner }.forEach {
                    redirects[it] = winner
                    changed = true
                }
            }
        } while (changed)
        val records = linkedMapOf<TypeKey, FrozenInlineSignatureRecord>()
        val ids = linkedMapOf<TypeKey, String>()
        val queries = linkedMapOf<SourceCallbackKey, TypeKey>()
        specifications.toSortedMap().forEach { (shape, value) ->
            val key = canonical(keys.getValue(shape))
            val descriptor = signature(value)
            require(descriptor.parameters.none { it.first == sourceKeys[MCFPPPrivateType.Void.typeId] }) {
                "Callback parameters cannot have type void"
            }
            require(descriptor.parameters.all { it.second != ParamMode.INLINE || it.first in keys.values.map(::canonical) }) {
                "INLINE callback parameters require a prepared callback type"
            }
            records.putIfAbsent(
                key,
                FrozenInlineSignatureRecord(
                    descriptor.parameters.mapIndexed { index, parameter ->
                        FrozenParameterRecord("p$index", parameter.first, parameter.second)
                    },
                    descriptor.result
                )
            )
            ids.putIfAbsent(key, "callback:$shape")
            queries[descriptor] = key
        }
        signatures = immutableMap(records)
        stableIds = immutableMap(ids)
        lookup = immutableMap(queries)
    }
}

/** Canonical immutable type projection for one complete declaration snapshot. */
internal class SourceTypeCatalog private constructor(
    private val universe: Long,
    sourceTypes: List<MCFPPType>,
    fieldDeclarations: Collection<SourceFieldDeclaration> = emptyList(),
    fieldViews: Collection<SourceFieldView> = emptyList(),
    constantSchemas: Map<TypeId, SourceConstantSchema> = emptyMap(),
    val declarationsPrepared: Boolean = false,
    callbacks: Collection<SourceCallbackSignature> = emptyList(),
    callbackTypes: Map<TypeId, SourceCallbackSignature> = emptyMap()
) : MacroTypeResolver {
    val graph: FrozenTypeGraph
    private val sourceById: Map<TypeId, MCFPPType> = immutableMap(sourceTypes.associateBy { it.typeId })
    private val refById: Map<TypeId, ImmutableTypeRef<*>>
    private val sourceByRef: Map<TypeKey, MCFPPType>
    private val callbackRefs: Map<SourceCallbackKey, ImmutableTypeRef<*>>
    private val names: Map<String, List<MCFPPType>>
    private val namedRefs: Map<String, TypeRef<*>>
    private val factsByRef: Map<TypeKey, SourceTypeFacts>
    private val reinterpretationPairs: Set<Pair<TypeKey, TypeKey>>
    private val fieldsById: Map<SourceFieldId, FieldRef<*>>
    private val sourceFields: Map<Pair<TypeKey, String>, SourceField>

    init {
        require(sourceById.size == sourceTypes.size) { "A type snapshot contains duplicate identities" }
        val ordered = sourceTypes.sortedBy { it.typeId.toString() }
        val keys = ordered.mapIndexed { index, type -> type.typeId to TypeKey(universe, index.toLong() + 1) }.toMap()
        val callbackDomain = SourceCallbackDomain(keys, callbacks, callbackTypes, universe)
        fun kind(type: MCFPPType): TypeKind = when (type) {
            MCFPPBaseType.Int -> TypeKind.INT
            MCFPPBaseType.Bool -> TypeKind.BOOL
            MCFPPBaseType.Float -> TypeKind.FLOAT
            MCFPPBaseType.String -> TypeKind.STRING
            MCFPPPrivateType.Void -> TypeKind.VOID
            else -> TypeKind.OTHER
        }
        fun key(id: TypeId): TypeKey = keys[id]
            ?: throw IllegalArgumentException("Referenced type is outside the complete source catalog: $id")
        val declarations = fieldDeclarations.associateBy { it.declaration }
        require(declarations.size == fieldDeclarations.size) { "Duplicate source field declaration identity" }
        val fieldKeys = fieldDeclarations.sortedWith(compareBy({ it.owner.toString() }, { it.declaration.declarationKey }))
            .mapIndexed { index, field -> field.declaration to FieldKey(key(field.owner), index.toLong() + 1) }.toMap()
        val views = fieldViews.toList()
        require(views.distinct().size == views.size) { "Duplicate source field view" }
        views.forEach { view ->
            key(view.receiver)
            require(view.declaration in declarations) { "Source field view refers to an unknown declaration" }
            require(TypeRelations.isSubtype(sourceById.getValue(view.receiver), sourceById.getValue(view.declaration.owner))) {
                "Source field view receiver does not inherit the declaring owner"
            }
        }
        val visible = views.groupBy { it.receiver }
        factsByRef = immutableMap(
            ordered.associate { type ->
                val element = when (type) {
                    is MCFPPListType -> type.generic.singleOrNull()?.typeId
                    is MCFPPImmutableListType -> type.generic.singleOrNull()?.typeId
                    else -> TypeRelations.arrayElementType(type.typeId)?.typeId
                }
                keys.getValue(type.typeId) to SourceTypeFacts(type.typeId, element, type !is MCFPPImmutableListType,
                    top.mcfpp.analysis.lambda.LambdaCaptureRules.contractFor(type))
            }
        )
        require(constantSchemas.keys.all { it in keys }) { "Constant schema type is outside the source catalog" }
        fun constantSchema(type: MCFPPType): ConstantSchema? {
            val prepared = constantSchemas[type.typeId]
            if (prepared != null) return when (prepared) {
                is SourceConstantSchema.Scalar -> ConstantSchema.Scalar(prepared.shape)
                is SourceConstantSchema.Sequence -> ConstantSchema.Sequence(key(prepared.element))
                is SourceConstantSchema.Record -> ConstantSchema.Record(prepared.fields.mapValues { key(it.value) })
            }
            val scalar = when (type) {
                MCFPPBaseType.Int -> ConstantShape.INT32
                MCFPPBaseType.Bool -> ConstantShape.BOOL
                MCFPPBaseType.Float -> ConstantShape.FLOAT32
                MCFPPNBTType.Double -> ConstantShape.FLOAT64
                MCFPPBaseType.String -> ConstantShape.STRING
                MCFPPNBTType.NBT -> ConstantShape.NBT
                MCFPPConcreteType.Type -> ConstantShape.TYPE
                MCFPPPrivateType.Null -> ConstantShape.NULL
                else -> null
            }
            return scalar?.let { ConstantSchema.Scalar(it) }
                ?: factsByRef.getValue(key(type.typeId)).elementType?.let { ConstantSchema.Sequence(key(it)) }
        }
        val conversions = ordered.flatMap { source ->
            ordered.mapNotNull { target ->
                TypeRelations.resolveImplicitConversion(source, target)?.let {
                    FrozenConversionRecord(key(source.typeId), key(target.typeId), ConversionKind.IMPLICIT)
                }
            }
        }
        reinterpretationPairs = immutableSet(
            ordered.flatMap { source ->
                ordered.mapNotNull { target ->
                    if (ReinterpretationCompatibility.check(source, target) is ReinterpretationCompatibility.Result.Compatible)
                        keys.getValue(source.typeId) to keys.getValue(target.typeId) else null
                }
            }
        )
        graph = FrozenTypeGraph.freeze(
            ordered.map { type ->
                val facts = factsByRef.getValue(key(type.typeId))
                FrozenTypeRecord(
                    key(type.typeId), type.typeName, type.typeId.toString(), kind(type),
                    acceptedSources = ordered.filter { TypeRelations.isSubtype(it, type) }.map { key(it.typeId) }.toSet(),
                    fields = visible[type.typeId].orEmpty().map { fieldKeys.getValue(it.declaration) },
                    index = facts.elementType?.let { IndexSchema(key(it), facts.indicesWritable) }, constant = constantSchema(type),
                    inlineSignature = callbackDomain.signatures[key(type.typeId)]
                )
            } + callbackDomain.signatures.filterKeys { it !in keys.values }.map { (callbackKey, signature) ->
                val identity = callbackDomain.stableIds.getValue(callbackKey)
                FrozenTypeRecord(callbackKey, identity, identity, TypeKind.OTHER, inlineSignature = signature)
            },
            declarations.values.map { field ->
                FrozenFieldRecord(fieldKeys.getValue(field.declaration), field.name, key(field.valueType), field.writable, field.source)
            },
            conversions + reinterpretationPairs.map { (from, to) -> FrozenConversionRecord(from, to, ConversionKind.EXPLICIT) } +
                conversions.map { it.copy(kind = ConversionKind.EXPLICIT) }
        )
        refById = immutableMap(keys.mapValues { graph.type(it.value) })
        callbackRefs = immutableMap(callbackDomain.lookup.mapValues { graph.type(it.value) })
        sourceByRef = immutableMap(keys.entries.associate { (id, key) -> key to sourceById.getValue(id) })
        names = immutableMap(
            sourceTypes.flatMap { type -> listOf(type.typeName, type.simpleName).distinct().map { it to type } }
                .groupBy({ it.first }, { it.second }).mapValues { (_, matches) -> matches.distinctBy { it.typeId } }
        )
        namedRefs = immutableMap(names.mapNotNull { (name, matches) -> matches.singleOrNull()?.let { name to refById.getValue(it.typeId) } }.toMap())
        fieldsById = immutableMap(fieldKeys.mapValues { graph.field(it.value) })
        sourceFields = immutableMap(
            views.associate { view ->
                val field = declarations.getValue(view.declaration)
                val receiver = refById.getValue(view.receiver)
                (key(view.receiver) to field.name) to SourceField(
                    refById.getValue(field.owner),
                    field.name,
                    refById.getValue(field.valueType),
                    field.writable,
                    field.source,
                    field.declaration,
                    fieldsById.getValue(field.declaration),
                    receiver
                )
            }
        )
    }

    fun field(id: SourceFieldId): FieldRef<*> = fieldsById[id]
        ?: throw IllegalArgumentException("Field identity is outside the immutable source catalog")
    fun field(owner: TypeRef<*>, name: String): FieldRef<*>? = sourceField(owner, name)?.canonical
    fun sourceField(receiver: TypeRef<*>, name: String): SourceField? {
        require(owns(receiver)) { "Field receiver is outside the canonical source catalog" }
        return sourceFields[(receiver as ImmutableTypeRef<*>).key to name]
    }
    fun indexSchema(type: TypeRef<*>): IndexSchema? = ordinaryKey(type)?.let(graph::index)
    fun constantSchema(type: TypeRef<*>): ConstantSchema? = ordinaryKey(type)?.let(graph::constantSchema)
    fun permits(source: TypeRef<*>, target: TypeRef<*>, kind: ConversionKind): Boolean {
        if (!owns(source) || !owns(target)) return false
        val from = (source as ImmutableTypeRef<*>).key
        val to = (target as ImmutableTypeRef<*>).key
        return graph.permits(from, to, kind)
    }
    private fun ordinaryKey(type: TypeRef<*>): TypeKey? {
        require(owns(type)) { "Type reference is outside the canonical source catalog" }
        return (type as ImmutableTypeRef<*>).key.takeIf { graph.owns(type) }
    }

    fun ref(type: MCFPPType): TypeRef<*> = refById[type.typeId]
        ?: throw IllegalArgumentException("Type '${type.typeName}' is outside the immutable binding snapshot")
    /** Compiler bridge only. Expression binding must use facts(), which survives descriptor mutation. */
    fun source(type: TypeRef<*>): MCFPPType {
        require(owns(type)) { "Type reference is outside the immutable binding snapshot" }
        val source = sourceByRef[(type as ImmutableTypeRef<*>).key]
            ?: throw IllegalArgumentException("Callback types have no compiler descriptor")
        require(source.typeId == facts(type).id) { "Compiler type changed since the declaration snapshot" }
        return source
    }
    fun ref(id: TypeId): TypeRef<*> = refById[id]
        ?: throw IllegalArgumentException("Type identity is outside the immutable binding snapshot")
    fun facts(type: TypeRef<*>): SourceTypeFacts {
        require(owns(type)) { "Type reference is outside the immutable binding snapshot" }
        return factsByRef[(type as ImmutableTypeRef<*>).key]
            ?: throw IllegalArgumentException("Callback types have no ordinary source type facts")
    }
    fun owns(type: TypeRef<*>): Boolean = graph.owns(type)
    fun owns(id: TypeId): Boolean = sourceById.containsKey(id)
    fun resolve(id: TypeId): MCFPPType? = sourceById[id]
    fun resolveName(name: String): MCFPPType? = names[name]?.singleOrNull()

    override fun resolve(typeName: String): TypeRef<*>? = namedRefs[typeName]

    /** Read-only lookup. A new callback signature requires a new complete declaration preparation. */
    override fun inlineType(signature: InlineSignature<*>): TypeRef<*>? {
        val visiting = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<InlineSignature<*>, Boolean>())
        fun describe(value: InlineSignature<*>): SourceCallbackKey? {
            if (!owns(value.returnType())) return null
            val parameters = value.parameters().map { parameter ->
                if (!owns(parameter.type())) return null
                (parameter.type() as ImmutableTypeRef<*>).key to parameter.mode()
            }
            return SourceCallbackKey(parameters, (value.returnType() as ImmutableTypeRef<*>).key)
        }
        fun valid(value: InlineSignature<*>): Boolean {
            if (!visiting.add(value)) return true
            if (describe(value) == null) return false
            return value.parameters().all { parameter ->
                val canonical = parameter.type().inlineSignature()
                val explicit = parameter.inlineSignature()
                (parameter.mode() != ParamMode.INLINE || canonical != null) &&
                    (explicit == null || canonical != null && describe(explicit) == describe(canonical) && valid(explicit))
            }
        }
        return if (valid(signature)) callbackRefs[describe(signature)] else null
    }

    fun isSubtype(source: TypeRef<*>, target: TypeRef<*>): Boolean = (source as? ImmutableTypeRef<*>)?.let { from ->
        (target as? ImmutableTypeRef<*>)?.let { to ->
            if (!owns(from) || !owns(to)) false
            else target.isAssignableFrom(source)
        }
    } ?: false

    @Synchronized fun conversionRank(source: TypeRef<*>, target: TypeRef<*>): Int? {
        val fromRef = source as? ImmutableTypeRef<*> ?: return null
        val toRef = target as? ImmutableTypeRef<*> ?: return null
        if (!owns(fromRef) || !owns(toRef)) return null
        if (fromRef.key == toRef.key) return TypeRelations.Conversion.EXACT.rank
        if (!graph.permits(fromRef.key, toRef.key, ConversionKind.IMPLICIT)) return null
        val from = factsByRef[fromRef.key]?.id ?: return null
        val to = factsByRef[toRef.key]?.id ?: return null
        return when {
            to == MCFPPBaseType.Object.typeId -> TypeRelations.Conversion.OBJECT.rank
            to == MCFPPBaseType.Any.typeId -> TypeRelations.Conversion.ANY.rank
            from == MCFPPBaseType.Int.typeId && to == MCFPPBaseType.Float.typeId -> TypeRelations.Conversion.INT_TO_FLOAT.rank
            toRef.isAssignableFrom(fromRef) -> TypeRelations.Conversion.NOMINAL.rank
            else -> null
        }
    }

    fun canExplicitlyConvert(source: TypeRef<*>, target: TypeRef<*>): Boolean {
        if (!owns(source) || !owns(target)) return false
        return permits(source, target, ConversionKind.EXPLICIT)
    }

    companion object {
        private val nextUniverse = AtomicLong(0)
        fun snapshot(types: Collection<MCFPPType>, callbacks: Collection<SourceCallbackSignature> = emptyList()): SourceTypeCatalog = SourceTypeCatalog(nextUniverse.incrementAndGet(), types.toList(), callbacks = callbacks)
        fun snapshot(
            types: Collection<MCFPPType>,
            fields: Collection<SourceFieldDeclaration>,
            fieldViews: Collection<SourceFieldView>,
            constantSchemas: Map<TypeId, SourceConstantSchema> = emptyMap(),
            callbacks: Collection<SourceCallbackSignature> = emptyList(),
            callbackTypes: Map<TypeId, SourceCallbackSignature> = emptyMap()
        ): SourceTypeCatalog = SourceTypeCatalog(
            nextUniverse.incrementAndGet(),
            preparedDomain(types),
            fields.toList(),
            fieldViews.toList(),
            constantSchemas.toMap(),
            declarationsPrepared = true,
            callbacks = callbacks.toList(),
            callbackTypes = callbackTypes.toMap()
        )

        /** Read only prepared parent facts; never resolve a declaration or query its members. */
        fun preparedDomain(types: Collection<MCFPPType>): List<MCFPPType> {
            val originals = types.toList()
            val collected = originals.associateByTo(linkedMapOf()) { it.typeId }
            require(collected.size == originals.size) { "A type snapshot contains duplicate identities" }
            val pending = java.util.ArrayDeque(originals)
            val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MCFPPType, Boolean>())
            while (pending.isNotEmpty()) {
                val type = pending.removeFirst()
                if (!seen.add(type)) continue
                type.parentType.forEach { parent ->
                    collected.putIfAbsent(parent.typeId, parent)
                    pending.addLast(parent)
                }
            }
            return collected.values.toList()
        }
    }
}
