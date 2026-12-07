package top.mcfpp.mni.expand

import top.mcfpp.analysis.*
import top.mcfpp.lib.SelectorExpression
import top.mcfpp.type.TypeId
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** An identity token is safe even when the wrapped compiler class has effectful equals/toString. */
internal class PreparationIdentity(private val value: Any) {
    override fun equals(other: Any?): Boolean = other is PreparationIdentity && value === other.value
    override fun hashCode(): Int = System.identityHashCode(value)
    fun text(): String = "${value.javaClass.name}:${System.identityHashCode(value)}"
}
internal fun compilerFactIdentity(value: Any?): Any? = value?.let(::PreparationIdentity)

/** Encode only closed compiler facts. No arbitrary compiler getter, equals or command renderer. */
internal fun freezeCompilerFact(value: Any?): Any? = when (value) {
    null, is String, is Number, is Boolean -> value
    is Enum<*> -> listOf(value.javaClass.name, value.name)
    is TypeId.Builtin -> listOf("builtin", value.key)
    is TypeId.Declaration -> listOf("declaration", value.kind, value.namespace, value.name)
    is TypeId.Applied -> listOf("applied", freezeCompilerFact(value.constructor), value.arguments.map(::freezeCompilerFact))
    is TypeId.Specialized -> listOf("specialized", freezeCompilerFact(value.constructor), value.arguments.map(::freezeCompilerFact))
    is TypeId.Union -> listOf("union", value.alternatives.map(::freezeCompilerFact))
    is TypeId.Opaque -> listOf("opaque", value.declaration)
    is CompilerValue -> when (value) {
        CompilerValue.NullValue -> listOf("null")
        is CompilerValue.Integral -> listOf("int", value.value)
        is CompilerValue.FloatBits -> listOf("float", value.bits)
        is CompilerValue.DoubleBits -> listOf("double", value.bits)
        is CompilerValue.Bool -> listOf("bool", value.value)
        is CompilerValue.Text -> listOf("text", value.value)
        is CompilerValue.TypeValue -> listOf("type-value", freezeCompilerFact(value.id))
        is CompilerValue.Nbt -> listOf("nbt", value.snbt)
        is CompilerValue.Sequence -> listOf("sequence", value.elements.map(::freezeCompilerFact))
        is CompilerValue.Record -> listOf("record", value.fields.entries.map { listOf(it.key, freezeCompilerFact(it.value)) })
        is CompilerValue.Typed -> listOf("typed", freezeCompilerFact(value.type), freezeCompilerFact(value.payload))
    }
    is Place -> listOf(value.root.value, value.path.map(::freezeCompilerFact))
    is PathSegment.Field -> listOf("field", value.name)
    is PathSegment.Index -> listOf("index", value.index)
    PathSegment.UnknownIndex -> listOf("unknown-index")
    is Location -> listOf(
        freezeCompilerFact(value.place),
        value.frameOffset,
        freezeCompilerFact(value.indices),
        freezeCompilerFact(value.keys),
        freezeCompilerFact(value.captured),
        value.predicates.sorted(),
        freezeCompilerFact(value.capturedLocations)
    )
    is ValueRef.Constant -> listOf("constant", freezeCompilerFact(value.type), freezeCompilerFact(value.value))
    is ValueRef.Read -> listOf("read", freezeCompilerFact(value.type), freezeCompilerFact(value.place))
    is ValueRef.Result -> listOf("result", freezeCompilerFact(value.type), value.instruction)
    is ValueRef.TypedView -> listOf("view", freezeCompilerFact(value.type), freezeCompilerFact(value.source), freezeCompilerFact(value.place), freezeCompilerFact(value.location))
    is Symbol -> listOf(value.id.value, value.name, freezeCompilerFact(value.declaredType), value.mutable, value.forceRuntime, value.isLiteral, value.readonly,
        value.contextScope?.let { listOf(it.session.id, it.id, it.isActive) })
    is StorageLayout.Scoreboard -> listOf("score", value.player, value.objective)
    is StorageLayout.Nbt -> listOf("nbt", value.source, value.path)
    is StorageLayout.LegacyFloat -> listOf("legacy-float", value.components.map(::freezeCompilerFact))
    StorageLayout.Constant -> listOf("constant-layout")
    StorageLayout.CompilerOnly -> listOf("compiler-layout")
    is ValueFacts -> listOf(freezeCompilerFact(value.type), freezeCompilerFact(value.value), freezeCompilerFact(value.state), freezeCompilerFact(value.readableLayout), freezeCompilerFact(value.reference))
    is top.mcfpp.core.lang.ref.ReferenceMetadata -> listOf("reference", value.descriptors.map(::freezeCompilerFact),
        value.borrows.map { freezeCompilerFact(it.identity) }, freezeCompilerFact(value.targetFacts))
    is top.mcfpp.core.lang.ref.ReferenceDescriptor -> listOf(freezeCompilerFact(value.kind), freezeCompilerFact(value.fields), freezeCompilerFact(value.targetShape), value.complete,
        value.pathShape.map { part -> when (part) {
            is top.mcfpp.core.lang.ref.ReferencePathShape.Field -> listOf("field", part.name)
            top.mcfpp.core.lang.ref.ReferencePathShape.Index -> listOf("index")
        } })
    is top.mcfpp.lib.EntityFacts -> listOf(value.upperBound, value.playersOnly, value.knownKinds?.sorted())
    is top.mcfpp.core.lang.ref.ReferenceTargetShape.Selector -> listOf("selector-shape", freezeCompilerFact(value.kind), value.filters.map {
        listOf(it.name, it.reverse, freezeCompilerFact(it.type))
    })
    top.mcfpp.core.lang.ref.ReferenceTargetShape.PlayerName -> "player-name-shape"
    top.mcfpp.core.lang.ref.ReferenceTargetShape.UUIDText -> "uuid-shape"
    top.mcfpp.core.lang.ref.ReferenceTargetShape.UUIDValue -> "uuid-value-shape"
    top.mcfpp.core.lang.ref.ReferenceTargetShape.BoundExecutor -> "bound-executor-shape"
    top.mcfpp.core.lang.ref.ReferenceTargetShape.BoundPosition -> "bound-position-shape"
    is TypeKnowledge.Exact -> listOf("exact", freezeCompilerFact(value.type))
    is TypeKnowledge.Candidates -> listOf("candidates", value.types.map(::freezeCompilerFact))
    TypeKnowledge.Unknown -> listOf("unknown-type")
    is ValueKnowledge.Constant -> listOf("known", freezeCompilerFact(value.value))
    is ValueKnowledge.Program -> freezeCompilerFact(value.expression)
    is ValueKnowledge.Borrow -> listOf("scoped-borrow", freezeCompilerFact(value.payload.identity))
    is ValueKnowledge.Partial -> listOf("partial", freezeCompilerFact(value.parts))
    ValueKnowledge.Unknown -> listOf("unknown-value")
    is SelectorExpression -> listOf(
        "selector",
        value.selectorKind?.name,
        value.ownerFrame,
        value.predicates.map {
            listOf(it.identifier, it.reverse, freezeCompilerFact(it.operand.reference), freezeCompilerFact(it.operand.location))
        },
        value.directTarget?.let { listOf(it.kind.name, freezeCompilerFact(it.operand.reference), freezeCompilerFact(it.operand.location)) }
    )
    is Map<*, *> -> value.entries.map { listOf(freezeCompilerFact(it.key), freezeCompilerFact(it.value)) }
    else -> throw IllegalArgumentException("Unsupported frozen compiler fact '${value.javaClass.name}'")
}
internal fun compilerFactFingerprint(facts: List<Any?>): String {
    val encoded = buildString {
        fun appendFact(value: Any?) {
            when (value) {
                null -> append('n')
                is List<*> -> {
                    append('l').append(value.size).append(':')
                    value.forEach(::appendFact)
                }
                is PreparationIdentity -> appendFact(value.text())
                is String -> append('s').append(value.length).append(':').append(value)
                is Boolean -> append(if (value) 't' else 'f')
                is Number -> append(value.javaClass.simpleName).append(':').append(value).append(';')
                else -> error("Nonclosed compiler fingerprint")
            }
        }
        appendFact(facts)
    }
    return MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}
