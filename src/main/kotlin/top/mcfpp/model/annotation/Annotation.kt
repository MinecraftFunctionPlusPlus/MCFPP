package top.mcfpp.model.annotation

import top.mcfpp.core.lang.Var
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.util.LogProcessor
import java.util.Collections
import java.util.IdentityHashMap
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.type.TypeId
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.compound.RawPreparationFact
import top.mcfpp.model.property.Property
import top.mcfpp.type.MCFPPType
import kotlin.reflect.KProperty0
import top.mcfpp.compiler.listRestoration
import top.mcfpp.compiler.mapRestoration
import top.mcfpp.compiler.setRestoration


/** A source annotation performs declaration-time actions and declares its copyable provider state. */
abstract class Annotation protected constructor(
    val identifier: String,
    val namespace: String,
    parameters: List<String> = emptyList(),
) {

    /** Return every provider-owned backing property. Stateless providers inherit the empty schema. */
    protected open fun stateFields(): List<AnnotationStateField> = emptyList()

    protected fun state(vararg fields: KProperty0<*>): List<AnnotationStateField> = fields.map(::AnnotationStateField)

    /** Keep closed compiler values as compiler facts when the annotation is written to a library. */
    protected fun compilerState(vararg fields: KProperty0<CompilerValue>): List<AnnotationStateField> =
        fields.map { AnnotationStateField(it, compilerFact = true) }

    /** Allocate an empty, same-provider instance for field and specialization copies. */
    protected open fun stateShell(): Annotation =
        throw AnnotationCopyException("Annotation provider ${javaClass.name} has no state shell factory")

    internal fun allocateCopyShell(): Annotation = stateShell()

    internal fun declaredStateFields(): List<AnnotationStateField> = stateFields().also { fields ->
        require(fields.map { it.name }.distinct().size == fields.size) { "Duplicate annotation state field" }
    }

    var params = ArrayList(parameters)
        private set

    var parents = ArrayList<Annotation>()
        private set

    /** Portable restoration supplies the shared arena cells before filling their contents. */
    internal fun restorePortableContainers(parameters: ArrayList<String>, inherited: ArrayList<Annotation>) {
        params = parameters
        parents = inherited
    }

    /** The original closed compiler arguments, also used by annotation copies. */
    private var argumentFacts: List<CompilerValue> = emptyList()

    /** Records the pure declaration-reader facts exactly once for this source annotation. */
    internal fun recordCompilerArguments(arguments: List<CompilerValue>) {
        require((arguments as List<*>).all { it is CompilerValue }) { "Annotation arguments must be closed compiler values" }
        argumentFacts = Collections.unmodifiableList(ArrayList(arguments))
    }

    internal fun compilerArguments(): List<CompilerValue> = argumentFacts

    internal fun on(function: Function){
        forFunction(function)
        parents.forEach { it.on(function) }
    }

    abstract fun forFunction(function: Function)

    internal fun on(data: DataTemplate){
        forDataTemplate(data)
        parents.forEach { it.on(data) }
    }

    abstract fun forDataTemplate(data: DataTemplate)

    internal fun on(field: Var<*>){
        forField(field)
        parents.forEach { it.on(field) }
    }

    abstract fun forField(field: Var<*>)

    @JvmName("extends_")
    fun extends(annotation: Annotation){
        parents.add(annotation)
    }

    /** Captures the explicitly declared state without running annotation actions. */
    internal fun preparationFacts(admission: AnnotationAdmission = AnnotationAdmission()): RawPreparationFact =
        checkpointDeclarationState(admission).facts

    internal fun checkpointDeclarationState(admission: AnnotationAdmission = AnnotationAdmission()): DeclarationStateCheckpoint {
        check(hasDeclarationStateSupport(admission)) { "Unsupported unregistered annotation ${javaClass.name}" }
        return captureDeclarationState(emptyList())
    }

    /** Shared admission gate for pure preparation and deep transactional consumers. */
    internal fun hasDeclarationStateSupport(admission: AnnotationAdmission = AnnotationAdmission()): Boolean =
        admission.contains(javaClass)

    internal class DeclarationStateCheckpoint internal constructor(
        private val owner: Annotation,
        private val retained: List<PayloadRoot>,
        private val restores: List<() -> Unit>,
        val facts: RawPreparationFact,
        val elements: List<Any>
    ) {
        fun restore() { restores.forEach { it() } }
        fun captureCurrent(): DeclarationStateCheckpoint = owner.captureDeclarationState(retained)
    }

    internal class PayloadRoot internal constructor(val value: Any, val roles: List<Int>)

    /* Supported extension state is deliberately finite: primitive/String values, sealed
       compiler facts, compiler declaration references and exact standard containers of
       these values. Static state and arbitrary closure/host graphs are outside this hook. */
    private fun captureDeclarationState(previous: List<PayloadRoot>): DeclarationStateCheckpoint {
        val closedFacts = top.mcfpp.model.compound.ClosedFactCapture()
        val retained = ArrayList<PayloadRoot>()
        val elements = ArrayList<Any>()
        val rows = ArrayList<RawPreparationFact>()
        val restores = ArrayList<() -> Unit>()
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val pending = ArrayDeque<Any>()
        val roles = IdentityHashMap<Any, MutableSet<Int>>()
        rows.add(RawPreparationFact.row(RawPreparationFact.identity(this), RawPreparationFact.identity(javaClass)))
        fun scalar(value: Any?): RawPreparationFact? = when (value) {
            null, is String, is Boolean, is Int, is Long -> RawPreparationFact.scalar(value)
            is Byte -> RawPreparationFact.row(RawPreparationFact.scalar("byte"), RawPreparationFact.scalar(value.toInt()))
            is Short -> RawPreparationFact.row(RawPreparationFact.scalar("short"), RawPreparationFact.scalar(value.toInt()))
            is Char -> RawPreparationFact.row(RawPreparationFact.scalar("char"), RawPreparationFact.scalar(value.code))
            is Float -> RawPreparationFact.row(RawPreparationFact.scalar("float"), RawPreparationFact.scalar(value.toRawBits()))
            is Double -> RawPreparationFact.row(RawPreparationFact.scalar("double"), RawPreparationFact.scalar(value.toRawBits()))
            else -> null
        }
        fun fact(value: Any?, role: Int = 0): RawPreparationFact {
            scalar(value)?.let { return it }
            check(value != null)
            roles.getOrPut(value) { hashSetOf() }.add(role)
            when (value) {
                is CompilerValue, is TypeId -> {
                    val closed = closedFacts.closed(value)
                    pending.addLast(value)
                    return closed
                }
                is Annotation, is CompoundData, is MCFPPType, is Var<*>, is Function, is Property, is top.mcfpp.model.Namespace -> pending.addLast(value)
                is List<*> -> { check(value.javaClass in annotationLists) { "Unsupported annotation list shape ${value.javaClass.name}" }; pending.addLast(value) }
                is Map<*, *> -> { check(value.javaClass in annotationMaps) { "Unsupported annotation map shape ${value.javaClass.name}" }; pending.addLast(value) }
                is Set<*> -> { check(value.javaClass in annotationSets) { "Unsupported annotation set shape ${value.javaClass.name}" }; pending.addLast(value) }
                else -> error("Unsupported annotation payload ${value.javaClass.name}")
            }
            return RawPreparationFact.identity(value)
        }
        fun captureFields(owner: Class<*>, fields: List<AnnotationStateField>) {
            for (field in fields.sortedBy { it.name }) {
                val value = field.read()
                val role = if (owner == Annotation::class.java) when (field.name) {
                    "params" -> 1
                    "parents" -> 2
                    else -> 0
                } else 0
                val captured = if (owner == Annotation::class.java && field.name == "argumentFacts")
                    RawPreparationFact.sequence(argumentFacts.map(closedFacts::closed)) else fact(value, role)
                rows.add(RawPreparationFact.row(RawPreparationFact.identity(owner),
                    RawPreparationFact.scalar(field.name), captured))
                if (field.isMutable) restores.add { field.restore(value) }
            }
        }
        captureFields(Annotation::class.java, state(::identifier, ::namespace, ::params, ::parents, ::argumentFacts))
        captureFields(javaClass, declaredStateFields())
        previous.forEach { root -> root.roles.forEach { fact(root.value, it) } }
        while (pending.isNotEmpty()) {
            val value = pending.removeFirst()
            if (!seen.add(value)) continue
            retained.add(PayloadRoot(value, roles[value]!!.toList()))
            when (value) {
                is List<*> -> {
                    val items = value.toList()
                    if (1 in roles[value]!!) check(items.all { it is String }) { "Invalid annotation parameter" }
                    if (2 in roles[value]!!) check(items.all { it is Annotation }) { "Invalid annotation parent" }
                    val facts = items.map { fact(it) }
                    rows.add(RawPreparationFact.row(RawPreparationFact.identity(value), RawPreparationFact.sequence(facts)))
                    when (value.javaClass) {
                        ArrayList::class.java, java.util.LinkedList::class.java -> restores.add(listRestoration(value, items))
                        annotationFixedList -> restores.add(listRestoration(value, items, fixedSize = true))
                    }
                }
                is Map<*, *> -> {
                    // Reading entries performs no rehash. Keys must have compiler-independent hashing.
                    val entries = value.entries.map { it.key to it.value }
                    val facts = entries.map { (key, item) ->
                        val keyFact = scalar(key) ?: error("Unsupported annotation map key")
                        RawPreparationFact.row(keyFact, fact(item))
                    }
                    rows.add(RawPreparationFact.row(RawPreparationFact.identity(value), RawPreparationFact.unordered(facts)))
                    if (value.javaClass == HashMap::class.java || value.javaClass == LinkedHashMap::class.java)
                        restores.add(mapRestoration(value, entries))
                }
                is Set<*> -> {
                    val items = value.toList()
                    val facts = items.map { scalar(it) ?: error("Unsupported annotation set element") }
                    rows.add(RawPreparationFact.row(RawPreparationFact.identity(value), RawPreparationFact.unordered(facts)))
                    if (value.javaClass == HashSet::class.java || value.javaClass == LinkedHashSet::class.java)
                        restores.add(setRestoration(value, items))
                }
                else -> elements.add(value)
            }
        }
        return DeclarationStateCheckpoint(this, Collections.unmodifiableList(retained), restores,
            RawPreparationFact.sequence(rows), Collections.unmodifiableList(elements))
    }

    companion object {
        private val annotationFixedList = top.mcfpp.compiler.CompilerCollectionShapes.fixedList
        private val annotationLists = top.mcfpp.compiler.CompilerCollectionShapes.lists
        private val annotationMaps = top.mcfpp.compiler.CompilerCollectionShapes.maps
        private val annotationSets = top.mcfpp.compiler.CompilerCollectionShapes.sets
        fun build(clazz: Class<out Annotation>, args: ArrayList<Any>): Annotation? {
            //比对参数
            try {
                val varType = Array(args.size) { i -> args[i]::class.java }
                val constructor = try {
                    clazz.getDeclaredConstructor(*varType)
                } catch (missing: NoSuchMethodException) {
                    val candidates = clazz.declaredConstructors.filter { candidate ->
                        candidate.parameterCount == args.size && candidate.parameterTypes.zip(args).all { (type, value) ->
                            type.kotlin.javaObjectType.isInstance(value)
                        }
                    }
                    if (candidates.size > 1) {
                        LogProcessor.error("Ambiguous constructor for annotation ${clazz.name}")
                        return null
                    }
                    candidates.singleOrNull() ?: throw missing
                }
                constructor.isAccessible = true
                return clazz.cast(constructor.newInstance(*args.toArray()))
            }catch (e: NoSuchMethodException){
                LogProcessor.error("Cannot find constructor for annotation ${clazz.name} with param ${args.joinToString(",")}")
                return null
            }catch (e: Exception){
                LogProcessor.error("Cannot create instance for annotation ${clazz.name}")
                return null
            }
        }
    }
}

