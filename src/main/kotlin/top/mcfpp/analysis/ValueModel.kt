package top.mcfpp.analysis

import kotlinx.collections.immutable.toPersistentMap
import kotlinx.collections.immutable.PersistentMap
import top.mcfpp.type.TypeId
import top.mcfpp.model.function.Function
import java.util.concurrent.atomic.AtomicLong
import java.util.Collections
import java.util.IdentityHashMap

@JvmInline value class SymbolId(val value: Long) {
    companion object {
        private val next = AtomicLong()
        fun fresh() = SymbolId(next.incrementAndGet())
    }
}

data class Symbol(
    val id: SymbolId,
    val name: String,
    val declaredType: TypeId,
    val mutable: Boolean,
    val forceRuntime: Boolean = false,
    val isLiteral: Boolean = false,
    val readonly: Boolean = false,
    /** Name retained through member projections for precise capture-write diagnostics. */
    val lambdaCaptureName: String? = null,
    /** A backend-local slot whose value is still available to closed-call evaluation. */
    val compilerTemporary: Boolean = false,
    /** Declaration lifetime is fixed before a lazy backend storage allocation. */
    @Transient val contextScope: top.mcfpp.core.lang.context.ContextScope? = top.mcfpp.core.lang.context.ContextBorrowing.currentScope,
    /** A snapshot retained for code generation after reading a mutable value. */
    val foldedRuntimeValue: Boolean = false
)

sealed interface PathSegment {
    data class Field(val name: String) : PathSegment
    data class Index(val index: Int) : PathSegment
    object UnknownIndex : PathSegment
}

/** Identity of data, independent of its representation or any typed view. */
class Place(val root: SymbolId, path: List<PathSegment> = emptyList()) {
    val path: List<PathSegment> = Collections.unmodifiableList(ArrayList(path))
    fun field(name: String) = Place(root, path + PathSegment.Field(name))
    fun index(index: Int) = Place(root, path + PathSegment.Index(index))
    fun unknownIndex() = Place(root, path + PathSegment.UnknownIndex)
    fun overlaps(other: Place): Boolean = root == other.root && path.zip(other.path).all { (a, b) ->
        a == b || a == PathSegment.UnknownIndex || b == PathSegment.UnknownIndex
    }
    override fun equals(other: Any?) = other is Place && root == other.root && path == other.path
    override fun hashCode() = 31 * root.hashCode() + path.hashCode()
    override fun toString() = "Place(root=$root, path=$path)"
}

/** A logical access range plus captured sequence indices and string-key predicates. */
class Location(val place: Place, indices: Map<Int, Int> = emptyMap(), keys: Map<Int, ValueRef> = emptyMap(),
               val frameOffset: Int = 0, captured: Map<Int, ValueRef> = emptyMap(), predicates: Set<Int> = emptySet(),
               capturedLocations: Map<Int, Location> = emptyMap()) {
    val indices: Map<Int, Int> = Collections.unmodifiableMap(LinkedHashMap(indices))
    val keys: Map<Int, ValueRef> = Collections.unmodifiableMap(LinkedHashMap(keys))
    val captured: Map<Int, ValueRef> = Collections.unmodifiableMap(LinkedHashMap(captured))
    val predicates: Set<Int> = Collections.unmodifiableSet(LinkedHashSet(predicates))
    val capturedLocations: Map<Int, Location> = Collections.unmodifiableMap(LinkedHashMap(capturedLocations))
    init { require(indices.keys.all { place.path.getOrNull(it) == PathSegment.UnknownIndex }) }
    fun child(segment: PathSegment, capturedIndex: Int? = null, key: ValueRef? = null) = Location(Place(place.root, place.path + segment),
        if (capturedIndex == null) indices else indices + (place.path.size to capturedIndex),
        if (key == null) keys else keys + (place.path.size to key), frameOffset, captured, predicates, capturedLocations)
    fun inFrame(offset: Int) = Location(place, indices, keys, frameOffset + offset, captured, predicates, capturedLocations)
    override fun equals(other: Any?) = other is Location && place == other.place && indices == other.indices && keys == other.keys &&
        frameOffset == other.frameOffset && captured == other.captured && predicates == other.predicates && capturedLocations == other.capturedLocations
    override fun hashCode() = listOf(place, indices, keys, frameOffset, captured, predicates, capturedLocations).hashCode()
}

sealed interface TypeKnowledge {
    data class Exact(val type: TypeId) : TypeKnowledge
    class Candidates(types: Set<TypeId>) : TypeKnowledge {
        val types: Set<TypeId> = Collections.unmodifiableSet(LinkedHashSet(types))
        override fun equals(other: Any?) = other is Candidates && types == other.types
        override fun hashCode() = types.hashCode()
    }
    object Unknown : TypeKnowledge

    fun join(other: TypeKnowledge): TypeKnowledge {
        if (this == Unknown || other == Unknown) return Unknown
        val a = when (this) { is Exact -> setOf(type); is Candidates -> types; Unknown -> emptySet() }
        val b = when (other) { is Exact -> setOf(other.type); is Candidates -> other.types; Unknown -> emptySet() }
        val types = a + b
        return if (types.size == 1) Exact(types.single()) else Candidates(types)
    }
}

sealed interface ValueKnowledge {
    data class Constant(val value: CompilerValue) : ValueKnowledge
    data class Program(val expression: top.mcfpp.lib.SelectorExpression) : ValueKnowledge
    data class Borrow(val payload: top.mcfpp.core.lang.context.ContextBorrowPayload) : ValueKnowledge
    class Partial(parts: Map<PathSegment, ValueKnowledge>) : ValueKnowledge {
        val parts: Map<PathSegment, ValueKnowledge> = Collections.unmodifiableMap(LinkedHashMap(parts))
        override fun equals(other: Any?) = other is Partial && parts == other.parts
        override fun hashCode() = parts.hashCode()
    }
    object Unknown : ValueKnowledge

    fun join(other: ValueKnowledge): ValueKnowledge {
        if (this == other) return this
        if (this is Partial && other is Partial) {
            val shared = parts.keys.intersect(other.parts.keys).associateWith { parts.getValue(it).join(other.parts.getValue(it)) }
                .filterValues { it != Unknown }
            return if (shared.isEmpty()) Unknown else Partial(shared)
        }
        return Unknown
    }
}

enum class ValueState { INITIALIZED, UNINITIALIZED, MAYBE_INITIALIZED, ERROR }
enum class Presence { Present, Absent, Unknown }
/** readableLayout proves the runtime fields guaranteed by a DTO or union, not a complete value snapshot. */
data class ValueFacts(val type: TypeKnowledge, val value: ValueKnowledge, val state: ValueState = ValueState.INITIALIZED,
                      val readableLayout: TypeId? = null,
                      val reference: top.mcfpp.core.lang.ref.ReferenceMetadata? = null,
                      val presence: Presence = Presence.Unknown) {
    fun join(other: ValueFacts): ValueFacts {
        val joinedType = type.join(other.type)
        val joinedState = when {
            state == ValueState.ERROR || other.state == ValueState.ERROR -> ValueState.ERROR
            state == other.state -> state
            else -> ValueState.MAYBE_INITIALIZED
        }
        return ValueFacts(joinedType, value.join(other.value), joinedState,
            readableLayout?.takeIf { it == other.readableLayout && state == ValueState.INITIALIZED &&
                other.state == ValueState.INITIALIZED && (joinedType as? TypeKnowledge.Exact)?.type == it },
            when {
                reference != null && other.reference != null -> reference.join(other.reference)
                reference != null -> reference.invalidated()
                else -> other.reference?.invalidated()
            }, if (presence == other.presence) presence else Presence.Unknown)
    }
}

sealed interface ValueRef {
    val type: TypeId
    data class Constant(override val type: TypeId, val value: CompilerValue) : ValueRef
    data class Read(override val type: TypeId, val place: Place) : ValueRef
    data class Result(override val type: TypeId, val instruction: Int) : ValueRef
    data class TypedView(override val type: TypeId, val source: ValueRef, val location: Location) : ValueRef {
        val place get() = location.place
    }
}

/** Reachability is separate from the facts of an initialized, uninitialized, or erroneous value. */
class FlowFacts private constructor(private var facts: PersistentMap.Builder<Place, ValueFacts>, var reachable: Boolean,
                                    private var lengths: PersistentMap.Builder<Place, Int>) {
    private constructor(facts: Map<Place, ValueFacts>, reachable: Boolean, lengths: Map<Place, Int>) :
        this(facts.toPersistentMap().builder(), reachable, lengths.toPersistentMap().builder())

    constructor() : this(emptyMap(), true, emptyMap())
    // build() publishes a persistent root. Subsequent builder writes detach only modified paths;
    // old before-write snapshots stay immutable without copying every fact at every instruction.
    fun fork() = FlowFacts(facts.build().builder(), reachable, lengths.build().builder())
    fun entries(): Map<Place, ValueFacts> = facts.build()
    fun replaceWith(source: FlowFacts) {
        facts = source.facts.build().builder()
        lengths = source.lengths.build().builder()
        reachable = source.reachable
    }
    /** Calls may transfer type and shape evidence, but never specialize on ordinary argument values. */
    fun withoutValues(initializedOnly: Boolean = false, preserveShape: Boolean = true) = FlowFacts(facts.filterValues {
        !initializedOnly || it.state == ValueState.INITIALIZED
    }.mapValuesTo(linkedMapOf()) { (_, fact) -> fact.copy(value = ValueKnowledge.Unknown,
        type = if (fact.state == ValueState.INITIALIZED) fact.type else TypeKnowledge.Unknown,
        presence = if (preserveShape) fact.presence else Presence.Unknown,
        readableLayout = fact.readableLayout?.takeIf { fact.state == ValueState.INITIALIZED &&
            (fact.type as? TypeKnowledge.Exact)?.type == it }) },
        reachable, if (preserveShape) lengths.build() else emptyMap())
    private fun alternatives(place: Place): List<Place>? {
        var locations = listOf(Place(place.root))
        for (segment in place.path) locations = if (segment == PathSegment.UnknownIndex) {
            locations.flatMap { parent ->
                val size = lengths[parent] ?: return null
                (0 until size).map(parent::index)
            }
        } else locations.map { Place(it.root, it.path + segment) }
        return locations
    }
    fun read(place: Place): ValueFacts? {
        if (PathSegment.UnknownIndex !in place.path) {
            facts[place]?.let { return it }
            val ranges = facts.entries.filter { (range, _) ->
                range.root == place.root && range.path.size == place.path.size &&
                    range.path.zip(place.path).all { (left, right) -> left == right || left == PathSegment.UnknownIndex }
            }
            return ranges.map { it.value }.reduceOrNull(ValueFacts::join)?.let {
                it.copy(value = ValueKnowledge.Unknown, type = if (it.state == ValueState.INITIALIZED) it.type else TypeKnowledge.Unknown,
                    readableLayout = it.readableLayout?.takeIf { id -> it.state == ValueState.INITIALIZED &&
                        (it.type as? TypeKnowledge.Exact)?.type == id })
            }
        }
        val candidates = alternatives(place) ?: return facts[place]
        if (candidates.isEmpty()) return null
        val values = candidates.map { facts[it] ?: return null }
        val joined = values.reduce(ValueFacts::join)
        return joined.copy(value = ValueKnowledge.Unknown,
            type = if (joined.state == ValueState.INITIALIZED) joined.type else TypeKnowledge.Unknown,
            readableLayout = joined.readableLayout?.takeIf { joined.state == ValueState.INITIALIZED &&
                (joined.type as? TypeKnowledge.Exact)?.type == it })
    }
    /** A runtime collection access can consume aggregate element typing without proving a slot exists. */
    fun readAccess(place: Place, declarations: Map<Place, Symbol> = emptyMap(),
                   types: Map<TypeId, top.mcfpp.type.MCFPPType> = emptyMap()): ValueFacts? {
        val exact = read(place)
        if (exact?.state == ValueState.ERROR) return exact
        // Field access capabilities cannot override an explicitly unavailable key or DTO field.
        if (place.path.lastOrNull() is PathSegment.Field && exact?.state != ValueState.INITIALIZED &&
            facts[place] != null) return exact
        fun descriptor(id: TypeId): top.mcfpp.type.MCFPPType? {
            types[id]?.let { return it }
            val seen = hashSetOf<TypeId>()
            fun find(type: top.mcfpp.type.MCFPPType): top.mcfpp.type.MCFPPType? {
                if (type.typeId == id) return type
                if (!seen.add(type.typeId)) return null
                val children = when (type) {
                    is top.mcfpp.type.MCFPPCompoundType -> type.generic
                    is top.mcfpp.type.MCFPPDataTemplateType -> type.instanceFields.map { it.type }
                    is top.mcfpp.type.MCFPPUnionType -> type.types.toList()
                    else -> emptyList()
                }
                return children.firstNotNullOfOrNull(::find)
            }
            return types.values.firstNotNullOfOrNull(::find)
                ?: (id as? TypeId.Builtin)?.let { top.mcfpp.type.MCFPPType.resolveTypeId(it) }
        }
        if (place.path.lastOrNull() is PathSegment.Field && exact?.state != ValueState.ERROR && exact?.state != ValueState.INITIALIZED) {
            val parentPlace = Place(place.root, place.path.dropLast(1))
            val parent = readAccess(parentPlace, declarations, types)
            val dictionary = ((parent?.type as? TypeKnowledge.Exact)?.type
                ?: declarations[parentPlace]?.declaredType) as? TypeId.Applied
            val element = dictionary?.takeIf { it.constructor == TypeId.Builtin("dict") }?.arguments?.singleOrNull()
            if (parent?.state == ValueState.INITIALIZED && element != null &&
                element != top.mcfpp.type.MCFPPBaseType.Any.typeId && element != top.mcfpp.type.MCFPPBaseType.Object.typeId &&
                descriptor(element)?.hasRuntimeRepresentation == true) {
                return ValueFacts(TypeKnowledge.Exact(element), ValueKnowledge.Unknown,
                    readableLayout = descriptor(element)?.let(RuntimeObjectLayouts::identity))
            }
            val parentType = (parent?.type as? TypeKnowledge.Exact)?.type
            if (exact == null && parent?.state == ValueState.INITIALIZED &&
                (read(parentPlace)?.state != ValueState.INITIALIZED ||
                    parentType != null && parent.readableLayout == parentType)) {
                val owner = (parent.type as? TypeKnowledge.Exact)?.type?.let(::descriptor)
                val field = owner?.takeIf { RuntimeObjectLayouts.identity(it) != null }
                    ?.let { RuntimeObjectLayouts.field(it, (place.path.last() as PathSegment.Field).name) }
                    ?.takeIf { owner !is top.mcfpp.type.MCFPPUnionType || !it.optional && it.readable }
                val fieldType = field?.type?.let { descriptor(it.typeId) ?: it }
                if (fieldType?.hasRuntimeRepresentation == true) {
                    val id = fieldType.typeId
                    return ValueFacts(if (id == top.mcfpp.type.MCFPPBaseType.Any.typeId ||
                        id == top.mcfpp.type.MCFPPBaseType.Object.typeId) TypeKnowledge.Unknown
                        else TypeKnowledge.Exact(id), ValueKnowledge.Unknown,
                        readableLayout = RuntimeObjectLayouts.identity(fieldType))
                }
            }
        }
        val segment = place.path.lastOrNull()
        if (exact?.state != ValueState.MAYBE_INITIALIZED || segment !is PathSegment.Index && segment != PathSegment.UnknownIndex)
            return exact
        val parent = Place(place.root, place.path.dropLast(1))
        val container = readAccess(parent, declarations, types)
        if (container?.state != ValueState.INITIALIZED) return exact
        facts[parent.unknownIndex()]?.takeIf { it.state == ValueState.INITIALIZED }?.let {
            return it.copy(value = ValueKnowledge.Unknown)
        }
        // A runtime list may have different lengths on incoming branches. Its declared element
        // type still describes reads from the positions that exist.
        val list = ((container.type as? TypeKnowledge.Exact)?.type ?: declarations[parent]?.declaredType) as? TypeId.Applied
        val element = list?.takeIf {
            val name = (it.constructor as? TypeId.Builtin)?.key
            name == "list" || name == "ImmutableList"
        }?.arguments?.singleOrNull()
        if (element == null || element == top.mcfpp.type.MCFPPBaseType.Any.typeId ||
            element == top.mcfpp.type.MCFPPBaseType.Object.typeId || descriptor(element)?.hasRuntimeRepresentation != true) return exact
        return exact.copy(type = TypeKnowledge.Exact(element), value = ValueKnowledge.Unknown, state = ValueState.INITIALIZED)
    }
    fun length(place: Place): Int? {
        if (PathSegment.UnknownIndex !in place.path) return lengths[place]
        val candidates = alternatives(place) ?: return lengths[place]
        return candidates.map { lengths[it] ?: return null }.distinct().singleOrNull()
    }
    fun setLength(place: Place, length: Int) { require(length >= 0); lengths[place] = length }
    fun retainLengthsAgreedWith(other: FlowFacts) {
        lengths.keys.removeAll { lengths[it] != other.length(it) }
    }
    fun knownLengths(): Map<Place, Int> = lengths.toMap()
    fun knownTypes(): Map<Place, TypeKnowledge> = facts.mapValues { (_, fact) ->
        if (fact.state == ValueState.INITIALIZED) fact.type else TypeKnowledge.Unknown
    }
    fun refineTypes(source: FlowFacts) {
        source.facts.build().forEach { (place, fact) -> facts[place]?.let { current ->
            facts[place] = current.copy(type = fact.type, readableLayout = current.readableLayout?.takeIf {
                current.state == ValueState.INITIALIZED && (fact.type as? TypeKnowledge.Exact)?.type == it
            })
        } }
    }
    /** Refine evidence after an effect or after seeding a constructed shape, without another logical write. */
    fun refine(place: Place, value: ValueFacts) { facts[place] = value }
    fun initialize(place: Place, value: ValueFacts) {
        check(place !in facts) { "Place is already initialized: $place" }
        facts[place] = value
    }
    fun write(place: Place, value: ValueFacts) {
        val unknownRange = PathSegment.UnknownIndex in place.path
        val previous = if (unknownRange) read(place) else facts[place]
        invalidate(place, preserveAncestorLayout = !unknownRange && value.state == ValueState.INITIALIZED &&
            value.type is TypeKnowledge.Exact && (previous == null || previous.type == value.type))
        facts.build().forEach { (key, fact) ->
            if (!key.overlaps(place) || key == place) return@forEach
            val type = when {
                key.path.size > place.path.size -> TypeKnowledge.Unknown
                key.path.size == place.path.size && (unknownRange || PathSegment.UnknownIndex in key.path) -> fact.type.join(value.type)
                else -> fact.type
            }
            facts[key] = fact.copy(type = type, readableLayout = fact.readableLayout?.takeIf {
                fact.state == ValueState.INITIALIZED && (type as? TypeKnowledge.Exact)?.type == it
            })
        }
        facts[place] = if (unknownRange) {
            val joined = previous?.join(value)
            value.copy(type = joined?.type ?: TypeKnowledge.Unknown, value = ValueKnowledge.Unknown,
                readableLayout = joined?.readableLayout,
                reference = joined?.reference ?: value.reference?.invalidated())
        } else value.copy(readableLayout = value.readableLayout?.takeIf {
            value.state == ValueState.INITIALIZED && (value.type as? TypeKnowledge.Exact)?.type == it
        })
    }

    /** A static write updates complete ancestor snapshots while invalidating overlapping read caches. */
    fun writeConstant(place: Place, value: ValueFacts) {
        val constant = (value.value as? ValueKnowledge.Constant)?.value
        val ancestors = if (constant == null || PathSegment.UnknownIndex in place.path) emptyMap() else facts.filterKeys {
            it.root == place.root && it.path.size < place.path.size && place.path.take(it.path.size) == it.path
        }.mapNotNull { (key, fact) ->
            val old = (fact.value as? ValueKnowledge.Constant)?.value ?: return@mapNotNull null
            old.replacing(place.path.drop(key.path.size), constant)?.let { key to fact.copy(value = ValueKnowledge.Constant(it)) }
        }.toMap()
        write(place, value)
        ancestors.forEach { (key, fact) -> facts[key] = fact.copy(readableLayout = facts[key]?.readableLayout) }
    }
    fun children(place: Place): Map<Place, ValueFacts> = facts.filterKeys {
        it.root == place.root && it.path.size == place.path.size + 1 && it.path.take(place.path.size) == place.path
    }
    /** A collection edit replaces its indexed shape; old descendants must not survive at obsolete indices. */
    fun forgetDescendants(place: Place) {
        facts.keys.removeAll { it.overlaps(place) && it.path.size > place.path.size }
        lengths.keys.removeAll { it.overlaps(place) && it.path.size > place.path.size }
    }
    fun copyFrom(source: FlowFacts, from: Place, to: Place, includeRoot: Boolean = true) {
        // A write through one unknown index does not replace every member of the range.
        if (PathSegment.UnknownIndex in to.path) return
        if (PathSegment.UnknownIndex in from.path) {
            val alternatives = source.alternatives(from)
            if (alternatives != null) {
                val copies = alternatives.map { part -> FlowFacts().apply { copyFrom(source, part, to, includeRoot) } }
                val joined = copies.reduceOrNull { a, b -> a.join(b) } ?: return
                facts.putAll(joined.facts.mapValues { it.value.copy(value = ValueKnowledge.Unknown) })
                lengths.putAll(joined.lengths)
                return
            }
        }
        val copied = source.facts.filterKeys {
            it.root == from.root && (if (includeRoot) it.path.size >= from.path.size else it.path.size > from.path.size) && it.path.take(from.path.size) == from.path
        }.mapKeys { (key, _) -> Place(to.root, to.path + key.path.drop(from.path.size)) }
        facts.putAll(copied)
        val shapes = source.lengths.filterKeys { it.root == from.root && it.path.size >= from.path.size && it.path.take(from.path.size) == from.path }
            .mapKeys { (key, _) -> Place(to.root, to.path + key.path.drop(from.path.size)) }
        lengths.putAll(shapes)
    }
    fun invalidate(place: Place, protected: Set<Place> = emptySet(), preserveAncestorLayout: Boolean = false) {
        fun writable(key: Place) = protected.none { it.root == key.root && key.path.take(it.path.size) == it.path }
        lengths.keys.removeAll { it.overlaps(place) && it.path.size >= place.path.size && writable(it) }
        facts.build().forEach { (key, value) ->
            if (key.overlaps(place) && writable(key)) facts[key] = value.copy(value = ValueKnowledge.Unknown,
                presence = if (key.path.size >= place.path.size) Presence.Unknown else value.presence,
                reference = value.reference?.invalidated(),
                state = if (value.state == ValueState.UNINITIALIZED) ValueState.MAYBE_INITIALIZED else value.state,
                readableLayout = value.readableLayout?.takeIf { preserveAncestorLayout &&
                    PathSegment.UnknownIndex !in place.path && key.path.size < place.path.size &&
                    place.path.take(key.path.size) == key.path && value.state == ValueState.INITIALIZED &&
                    (value.type as? TypeKnowledge.Exact)?.type == it })
        }
    }
    fun barrier(protected: Set<Place> = emptySet()) {
        lengths.keys.removeAll { place -> protected.none { it.root == place.root && place.path.take(it.path.size) == it.path } }
        facts.build().forEach { (key, value) ->
            if (protected.none { it.root == key.root && key.path.take(it.path.size) == it.path }) {
                facts[key] = value.copy(value = ValueKnowledge.Unknown, type = TypeKnowledge.Unknown, readableLayout = null,
                    presence = Presence.Unknown,
                    reference = value.reference?.invalidated(),
                    state = if (value.state == ValueState.UNINITIALIZED) ValueState.MAYBE_INITIALIZED else value.state)
            }
        }
    }
    fun join(other: FlowFacts): FlowFacts {
        if (!reachable) return other.fork()
        if (!other.reachable) return fork()
        if (facts.build() === other.facts.build() && lengths.build() === other.lengths.build() && facts.values.all { fact ->
                fact.readableLayout == null || fact.state == ValueState.INITIALIZED &&
                    (fact.type as? TypeKnowledge.Exact)?.type == fact.readableLayout
            }) return fork()
        val joined = linkedMapOf<Place, ValueFacts>()
        for (place in facts.keys + other.facts.keys) {
            val a = facts[place]
            val b = other.facts[place]
            joined[place] = when {
                a == null -> b!!.copy(value = ValueKnowledge.Unknown,
                    presence = Presence.Unknown,
                    state = ValueState.MAYBE_INITIALIZED, readableLayout = null)
                b == null -> a.copy(value = ValueKnowledge.Unknown,
                    presence = Presence.Unknown,
                    state = ValueState.MAYBE_INITIALIZED, readableLayout = null)
                else -> a.join(b)
            }
        }
        // Different lengths discard exact shape, but every existing element may still share one type.
        for (place in lengths.keys + other.lengths.keys) {
            if (lengths[place] == other.lengths[place]) continue
            val range = place.unknownIndex()
            val left = read(range)
            val right = other.read(range)
            val common = when {
                lengths[place] == 0 -> right
                other.lengths[place] == 0 -> left
                left != null && right != null -> left.join(right)
                else -> null
            }
            if (common != null) joined[range] = common.copy(value = ValueKnowledge.Unknown)
        }
        return FlowFacts(joined, true, lengths.filter { (place, size) -> other.lengths[place] == size }.toMutableMap())
    }
    override fun equals(other: Any?) = other is FlowFacts && reachable == other.reachable && facts == other.facts && lengths == other.lengths
    override fun hashCode() = 31 * (31 * facts.hashCode() + lengths.hashCode()) + reachable.hashCode()
}

sealed interface StorageLayout {
    data class Scoreboard(val player: String, val objective: String) : StorageLayout
    data class Nbt(val source: String, val path: String) : StorageLayout
    data class LegacyFloat(val components: List<Scoreboard>) : StorageLayout
    object Constant : StorageLayout
    object CompilerOnly : StorageLayout
}

/** Layouts are values; detach the one collection-bearing variant from caller-owned lists. */
internal fun StorageLayout.checkpointCopy(): StorageLayout = when (this) {
    is StorageLayout.LegacyFloat -> StorageLayout.LegacyFloat(Collections.unmodifiableList(ArrayList(components)))
    else -> this
}

internal fun StorageLayout.usesScoreObjective(objective: String): Boolean = when (this) {
    is StorageLayout.Scoreboard -> this.objective == objective
    is StorageLayout.LegacyFloat -> components.any { it.objective == objective }
    else -> false
}

/** Layout caches are versioned by writes; materialization itself is not a write to the value. */
class StorageVersions {
    private var nextWrite = 0L
    private val writes = mutableMapOf<Place, Long>()
    private val materialized = mutableMapOf<Pair<Location, StorageLayout>, Long>()
    private val ownedMaterialized = IdentityHashMap<Function, MutableMap<Pair<Location, StorageLayout>, Long>>()

    /** Restores cache ownership and the write clock exactly, without recording another write. */
    internal fun checkpoint(): () -> Unit {
        val savedNext = nextWrite
        val savedWrites = LinkedHashMap(writes)
        fun copyCache(source: Map<Pair<Location, StorageLayout>, Long>) = source.entries.associateTo(linkedMapOf()) {
            (key, version) -> (key.first to key.second.checkpointCopy()) to version
        }
        val savedMaterialized = copyCache(materialized)
        val savedOwned = IdentityHashMap<Function, Map<Pair<Location, StorageLayout>, Long>>()
        ownedMaterialized.forEach { (owner, cache) -> savedOwned[owner] = copyCache(cache) }
        return {
            nextWrite = savedNext
            writes.clear()
            writes.putAll(savedWrites)
            materialized.clear()
            materialized.putAll(savedMaterialized)
            ownedMaterialized.clear()
            savedOwned.forEach { (owner, cache) -> ownedMaterialized[owner] = LinkedHashMap(cache) }
        }
    }
    fun version(place: Place) = writes.filterKeys { it.overlaps(place) }.values.maxOrNull() ?: 0L
    internal fun usesScoreObjective(objective: String): Boolean =
        materialized.keys.any { it.second.usesScoreObjective(objective) } ||
            ownedMaterialized.values.any { cache -> cache.keys.any { it.second.usesScoreObjective(objective) } }
    fun invalidate(place: Place) { writes[place] = ++nextWrite }
    fun isMaterialized(place: Place, layout: StorageLayout, owner: Function? = null, location: Location = Location(place)) =
        (if (owner == null) materialized else ownedMaterialized[owner])?.get(location to layout) == version(place)
    fun materialize(place: Place, layout: StorageLayout, owner: Function? = null, location: Location = Location(place)) {
        val cache = if (owner == null) materialized else ownedMaterialized.getOrPut(owner) { mutableMapOf() }
        cache[location to layout] = version(place)
    }
}
