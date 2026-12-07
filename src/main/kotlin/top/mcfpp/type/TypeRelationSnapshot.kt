package top.mcfpp.type

import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

/** The snapshot contains only immutable facts and integer references to its own records. */
internal class TypeRelationSnapshot private constructor(
    private val roots: Map<TypeId, Int>,
    private val records: List<Record>,
    private val base: TypeId
) {
    private data class Record(
        val id: TypeId, val name: String, val kind: RelationKind, val value: Boolean, val nbtEncodable: Boolean, val generic: Boolean,
        val parents: List<Int>, val components: List<Int>, val intersection: Int?, val argument: Int?,
        val entityKinds: Set<String>?, val function: RelationFunction<Int>?, val specialization: RelationSpecialization<Int>?,
        val fields: Map<String, RelationField<Int>>, val alias: Int?, val representation: Representation<Int>?
    )

    private val query = TypeRelationQuery(object : TypeRelationModel<Int> {
        override val baseTemplate = base
        override fun id(type: Int) = records[type].id
        override fun name(type: Int) = records[type].name
        override fun kind(type: Int) = records[type].kind
        override fun valueType(type: Int) = records[type].value
        override fun nbtEncodable(type: Int) = records[type].nbtEncodable
        override fun generic(type: Int) = records[type].generic
        override fun parents(type: Int) = records[type].parents
        override fun components(type: Int) = records[type].components
        override fun intersectionShape(type: Int) = records[type].intersection
        override fun argument(type: Int) = records[type].argument
        override fun entityKinds(type: Int) = records[type].entityKinds
        override fun function(type: Int) = records[type].function
        override fun specialization(type: Int) = records[type].specialization
        override fun shape(type: Int) = records[type].fields
        override fun alias(type: Int) = records[type].alias
        override fun representation(type: Int) = records[type].representation
    })

    // Only queried pairs occupy memory. A nullable conversion result is represented by a record.
    private data class Implicit(val conversion: TypeRelations.Conversion?)
    private val subtypes = ConcurrentHashMap<Pair<Int, Int>, Boolean>()
    private val conversions = ConcurrentHashMap<Pair<Int, Int>, Implicit>()
    private val explicit = ConcurrentHashMap<Pair<Int, Int>, Boolean>()

    fun isSubtype(from: TypeId, to: TypeId): Boolean {
        val pair = roots.getValue(from) to roots.getValue(to)
        return subtypes.computeIfAbsent(pair) { query.isSubtype(it.first, it.second) }
    }

    fun implicit(from: TypeId, to: TypeId): TypeRelations.Conversion? {
        val pair = roots.getValue(from) to roots.getValue(to)
        return conversions.computeIfAbsent(pair) { Implicit(query.implicit(it.first, it.second)) }.conversion
    }

    fun permitsExplicit(from: TypeId, to: TypeId): Boolean {
        if (implicit(from, to) != null) return true
        val pair = roots.getValue(from) to roots.getValue(to)
        return explicit.computeIfAbsent(pair) {
            query.reinterpretation(it.first, it.second) is ReinterpretationCompatibility.Result.Compatible
        }
    }

    companion object {
        fun capture(types: Collection<MCFPPType>): TypeRelationSnapshot {
            val model = LiveTypeRelationModel
            val indices = IdentityHashMap<MCFPPType, Int>()
            val pending = arrayListOf<MCFPPType>()
            fun key(type: MCFPPType): Int = indices[type] ?: pending.size.also {
                indices[type] = it
                pending.add(type)
            }
            val roots = types.associate { it.typeId to key(it) }
            val records = arrayListOf<Record>()
            while (records.size < pending.size) {
                val type = pending[records.size]
                val kind = model.kind(type)
                val function = model.function(type)?.let {
                    RelationFunction(it.category, it.contexts.toList(), it.parameters.map(::key), key(it.result))
                }
                val specialization = model.specialization(type)?.let { value ->
                    RelationSpecialization(value.origin, value.objectOrigin, value.arguments.map {
                        RelationArgument(it.variance, it.value, it.type?.let(::key))
                    })
                }
                val representation = model.representation(type)?.let { value ->
                    Representation(value.abstract, value.fields.map {
                        RepresentationField(it.name, key(it.type), it.optional, it.public, it.constant)
                    })
                }
                val fields = if (kind == RelationKind.TEMPLATE) model.shape(type).mapValues { (_, field) ->
                    RelationField(field.name, key(field.type), field.optional)
                } else emptyMap()
                records.add(Record(
                    model.id(type), model.name(type), kind, model.valueType(type), model.nbtEncodable(type), model.generic(type),
                    model.parents(type).map(::key), model.components(type).map(::key),
                    if (kind == RelationKind.INTERSECTION) model.intersectionShape(type)?.let(::key) else null,
                    model.argument(type)?.let(::key), model.entityKinds(type)?.toSet(), function, specialization,
                    fields, model.alias(type)?.let(::key), representation
                ))
            }
            return TypeRelationSnapshot(roots, records.toList(), model.baseTemplate)
        }
    }
}
