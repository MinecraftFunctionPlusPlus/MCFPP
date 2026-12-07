package top.mcfpp.mni.expand

import top.mcfpp.Project
import top.mcfpp.analysis.*
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.lib.*
import top.mcfpp.library.syntax.isLanguageIdentifier
import top.mcfpp.mni.api.*
import top.mcfpp.mni.api.SymbolId
import top.mcfpp.model.function.Function
import top.mcfpp.type.*
import java.util.IdentityHashMap

/** A detached address operand. A captured operand retains its original data and Location. */
internal data class CompilerScoreAddress(
    val player: String,
    val objective: String,
    val type: TypeId,
    val contextBound: Boolean
)

internal class CompilerAddressOperand internal constructor(
    val constant: CompilerValue?,
    val reference: ValueRef?,
    val data: StoredData?,
    val location: Location?,
    val score: CompilerScoreAddress? = null,
    val contextBound: Boolean = score?.contextBound ?: false
)

internal sealed interface CompilerNbtSource {
    data class Storage(val storage: String) : CompilerNbtSource
    class Entity internal constructor(val operand: CompilerAddressOperand) : CompilerNbtSource
    class Block internal constructor(val operand: CompilerAddressOperand) : CompilerNbtSource
}
internal sealed interface CompilerNbtStep {
    data class Member(val value: CompilerAddressOperand) : CompilerNbtStep
    data class Index(val value: CompilerAddressOperand) : CompilerNbtStep
    data class Predicate(val value: CompilerAddressOperand) : CompilerNbtStep
    object Iterator : CompilerNbtStep
}

internal class CompilerNbtPath internal constructor(val source: CompilerNbtSource, steps: List<CompilerNbtStep>) {
    val steps: List<CompilerNbtStep> = immutableList(steps)
    val contextBound: Boolean = source !is CompilerNbtSource.Storage ||
        steps.any { step ->
            when (step) {
                is CompilerNbtStep.Member -> step.value.contextBound
                is CompilerNbtStep.Index -> step.value.contextBound
                is CompilerNbtStep.Predicate -> step.value.contextBound
                CompilerNbtStep.Iterator -> false
            }
        }
}

/** Only this compiler bridge holds live adapters. Code and plans receive fresh session symbols. */
internal class CompilerStorageLocation internal constructor(
    val data: StoredData?,
    val location: Location?,
    val layout: StorageLayout?,
    val path: CompilerNbtPath?,
    val version: Long?,
    val stackIndex: Int,
    val view: ValueRef.TypedView?,
    val trustConstants: Boolean,
    val contextBound: Boolean,
    val global: Boolean,
    val borrow: top.mcfpp.core.lang.context.ContextBorrowPayload? = null
)

/** Captured data roots are queried here after preparation, never through a live data.path getter. */
internal class CompilerStoredData internal constructor(
    val original: StoredData,
    val root: Place,
    val path: CompilerNbtPath,
    val layout: StorageLayout,
    layouts: Map<Place, StorageLayout>,
    val version: Long,
    sources: Map<top.mcfpp.analysis.SymbolId, StoredData>,
    facts: Map<Place, ValueFacts>
) {
    private val layouts = immutableMap(layouts)
    val sources = immutableMap(sources)
    val facts = immutableMap(facts)
    fun layoutAt(place: Place): StorageLayout = layouts[place] ?: layout
    fun source(place: Place): StoredData? = if (place.root == root.root) original else sources[place.root]
}

/**
 * A helper declaration bound into the same source domain as the root target.
 *
 * [parameters] are the exact physical stack slots used by the generated detached helper. The
 * canonical [function] identity is registered below before any root plan is emitted, so helper
 * calls never resolve through a display name or a live expansion handle.
 */
internal class CompilerHelperBinding internal constructor(
    val function: Function,
    val key: FunctionKey,
    val parameters: Map<SymbolId, CompilerStorageLocation>,
    val parameterOrder: List<SymbolId>,
    val refParameters: Set<SymbolId>,
    val globals: Map<SymbolId, CompilerStorageLocation>,
    val resultPath: String?
) {
    /** The detached CFG registered before the session arena closes. */
    internal var plan: LoweringPlan? = null
}

/** Enrollment is checked explicitly; canonical queries never resolve names or reread live addresses. */
internal class CompilerSourceBindings private constructor(
    private val prepared: CompilerSourceEnvironment,
    val session: ExpansionSession,
    val target: Function
) {
    val binding: BindingEnvironment = prepared.binding
    val macros = prepared.macros
    val declarations: Map<FunctionKey, BindingEnvironment> = prepared.declarationEnvironments
    val fieldCapabilities: Set<FieldKey> = prepared.fieldCapabilities
    private val originals = prepared.compilerSymbols
    private val sourceFunctions = (
        binding.functions + binding.memberFunctionDeclarations +
            declarations.values.flatMap { it.functions }
        )
        .associateBy { (it.function as ImmutableFunctionRef<*>).key }
    private val functions: Map<FunctionKey, Function>
    private val locations: Map<SymbolId, CompilerStorageLocation>
    private val sessionOriginals: Map<SymbolId, Var<*>>
    /** Helpers are compiler-owned extensions of the immutable source map, never synthetic sources. */
    private val helperFunctions = linkedMapOf<FunctionKey, CompilerHelperBinding>()
    private val specializationStack = arrayListOf<FunctionKey>()
    val roots: Map<SymbolId, Ref<*>>
    val loweringTarget: LoweringTarget
    private val storageProof: StorageProof
    private val storedData: Map<PreparationIdentity, CompilerStoredData>
    private val targetProof: List<Any?>

    init {
        prepared.requireCurrent()
        require(Function.currFunction === target) { "Source target is not the current compiler function" }
        val catalog = binding.types
        listOf(
            session.environment.types.intType(),
            session.environment.types.boolType(),
            session.environment.types.floatType(),
            session.environment.types.stringType(),
            session.environment.types.voidType()
        ).forEach {
            require(catalog.owns(it)) { "Session types must use the prepared source catalog" }
        }
        storageProof = StorageProof(originals.values.toList())
        storedData = storageProof.freezeData()
        targetProof = targetFacts(target)
        val universe = (catalog.ref(MCFPPBaseType.Int) as ImmutableTypeRef<*>).key.universe
        val targetKey = prepared.compilerFunctions.entries.firstOrNull { it.value === target }?.key
            ?: FunctionKey(universe, "compiler-target:${target.declarationId.value}")
        val declarationFunctions = sourceFunctions.values.mapNotNull { declaration ->
            prepared.compilerFunctions[(declaration.function as ImmutableFunctionRef<*>).key]?.let {
                declaration.declarationIdentity to it
            }
        }.toMap()
        functions = immutableMap(prepared.compilerFunctions + declarationFunctions + (targetKey to target))
        val refRoots = linkedMapOf<SymbolId, Ref<*>>()
        val physical = linkedMapOf<SymbolId, CompilerStorageLocation>()
        val adapters = linkedMapOf<SymbolId, Var<*>>()
        // Structural address keys contain identity wrappers, never Var/NBTSource.equals/hashCode.
        val aliases = linkedMapOf<List<Any?>, SymbolId>()
        val scoped = functions.values.flatMap { it.scope.vars.values }.toList()
        val sourceSymbols = (binding.symbols.values + declarations.values.flatMap { it.symbols.values })
            .associateBy { it.symbol }
        val positions = originals.mapValues { (_, variable) -> storageProof.location(variable, scoped.any { it === variable }) }
        originals.forEach { (sourceId, variable) ->
            val source = sourceSymbols[sourceId]
                ?: throw IllegalArgumentException("Compiler source identity has no declaration symbol")
            require(catalog.owns(source.type)) { "Source symbol belongs to another catalog" }
            val frozen = positions.getValue(sourceId)
            val context = if (frozen.contextBound) session.rootExecutionContext().id else null
            val alias = storageProof.alias(variable) + listOf((source.type as ImmutableTypeRef<*>).key.toString(), source.writable)
            val root = aliases.getOrPut(alias) { session.arena.freshSymbol() }
            val metadata = session.arena.metadata(session.arena.rootScope, session.origin, context)
            val reference = session.arena.ref(
                metadata,
                source.type,
                NodeLocation(root, executionContextId = context, writable = source.writable)
            )
            refRoots[sourceId] = reference
            physical.putIfAbsent(root, frozen)
            adapters.putIfAbsent(root, variable)
            session.registerBinding(reference, frozen.global)
        }
        roots = immutableMap(refRoots)
        locations = immutableMap(physical)
        sessionOriginals = immutableMap(adapters)
        sourceFunctions.values.forEach { session.registerFunction(it.function) }
        session.registerFieldCapabilities(fieldCapabilities) // Empty is an explicit deny-all capability.
        loweringTarget = LoweringTarget(
            targetKey,
            session.rootExecutionContext().id,
            PlanDomainStamp(setOf(universe), compilerFactFingerprint(storageProof.facts), compilerFactFingerprint(targetProof))
        )
        session.registerSourceProof(::requireCurrent)
    }

    /** Run before controlled compiler preparation. It is deliberately separate from table access. */
    fun requireCurrent() {
        prepared.requireCurrent()
        require(Function.currFunction === target && targetFacts(target) == targetProof) {
            "Compiler target changed; capture a fresh source binding domain"
        }
        storageProof.requireCurrent()
    }

    fun requireDomain(domain: PlanDomainStamp?) {
        require(domain != null && domain.complete && domain == (replay?.target ?: loweringTarget).domain) { "Lowering plan belongs to another source/layout/target domain" }
    }

    private var replay: MacroPlanBindings? = null
    private var reboundRoots = emptyMap<SymbolId, SymbolId>()
    private var reboundFunctions = emptyMap<FunctionKey, FunctionKey>()
    val planTypes get() = replay?.types ?: binding.types

    private fun sourceRoots(): Map<SymbolId, List<MacroRootBinding>> {
        val locals = binding.symbols.values.mapTo(hashSetOf()) { it.symbol }
        return (binding.symbols.values + declarations.values.flatMap { it.symbols.values }).distinctBy { it.symbol }
            .mapNotNull { source ->
                val reference = roots[source.symbol] as? ImmutableRef<*> ?: return@mapNotNull null
                val variable = originals.getValue(source.symbol)
                reference.location.root to MacroRootBinding(source.name, variable.type.typeId, variable.symbol?.id,
                    source.symbol in locals && !source.global)
            }.groupBy({ it.first }, { it.second })
    }

    private fun functionIdentity(key: FunctionKey, function: Function): MacroFunctionBinding {
        // Collection operations are recreated in each declaration snapshot.
        val operation = key.declaration.takeIf { it.startsWith("collection:") }
        return MacroFunctionBinding(function.declarationId.takeIf { operation == null },
            canonicalMacroSignature(sourceFunctions.getValue(key).function),
            readonly(key).map { it.value.compilerValue(binding.types) }, operation)
    }

    fun detach(plan: LoweringPlan, helpers: Collection<LoweringPlan>): MacroPlanBindings {
        val operations = (listOf(plan) + helpers).flatMap { it.blocks }.flatMap { it.operations }
        val calls = operations.filterIsInstance<PlanOperation.Call>().map { it.function }.distinctBy { it.key }
        return MacroPlanBindings(binding.types, loweringTarget, sourceRoots(), calls
            .filter { it.kind != PlanCallKind.HELPER }.associate { it.key to functionIdentity(it.key, function(it.key)) },
            fieldCapabilities)
    }

    fun rebind(saved: MacroPlanBindings) {
        val currentRoots = sourceRoots().flatMap { (id, bindings) -> bindings.map { it to id } }
        val exactRoots = currentRoots.toMap()
        val locals = currentRoots.filter { it.first.callerLocal }.associate { (root, id) -> (root.name to root.type) to id }
        reboundRoots = saved.roots.mapNotNull { (id, bindings) ->
            val exact = bindings.firstNotNullOfOrNull(exactRoots::get)
            val fallback = bindings.firstNotNullOfOrNull { old -> locals[old.name to old.type].takeIf { old.callerLocal } }
            (exact ?: fallback)?.let { id to it }
        }.toMap()
        val declarations = sourceFunctions.keys.mapNotNull { key ->
            functions[key]?.let { functionIdentity(key, it) to key }
        }.toMap()
        reboundFunctions = saved.functions.mapNotNull { (key, identity) ->
            declarations[identity]?.let { key to it }
        }.toMap()
        replay = saved
    }

    fun accepts(plan: LoweringPlan): Boolean = plan.target == (replay?.target ?: loweringTarget)
    fun authorizesField(key: FieldKey): Boolean = key in (replay?.fields ?: fieldCapabilities)

    fun bindHelper(helper: StagedHelper, function: Function): CompilerHelperBinding {
        val key = (helper.function as ImmutableFunctionRef<*>).key
        helperFunctions[key]?.let { existing ->
            require(existing.function === function) { "Staged helper identity was rebound to another function" }
            return existing
        }
        val signature = helper.function.parameters()
        val external = helper.symbols()
        require(external.size >= signature.size) { "Helper environment lost its parameter or capture bindings" }
        val parameterRefs = external.takeLast(signature.size)
        val globals = external.dropLast(signature.size)
        val parameterSlots = linkedMapOf<SymbolId, CompilerStorageLocation>()
        val parameterOrder = arrayListOf<SymbolId>()
        val refParameters = linkedSetOf<SymbolId>()
        signature.zip(parameterRefs).forEach { (parameter, symbol) ->
            val compilerType = compilerType(parameter.type())
            require(compilerType.hasRuntimeRepresentation) { "Helper parameter '${parameter.name()}' has no runtime representation" }
            parameterSlots[symbol] = stackParameter(parameter.name(), compilerType)
            parameterOrder += symbol
            if (parameter.mode() == ParamMode.REF) refParameters += symbol
        }
        val globalSlots = linkedMapOf<SymbolId, CompilerStorageLocation>()
        globals.forEach { symbol ->
            globalSlots[symbol] = storage(symbol)
        }
        val result = if ((helper.function.returnType() as ImmutableTypeRef<*>).kind == TypeKind.VOID) null
        else NBTPath.stack.intIndex(0).memberIndex("return").toCommandPart().analyze()
        return CompilerHelperBinding(
            function,
            key,
            immutableMap(parameterSlots),
            immutableList(parameterOrder),
            immutableSet(refParameters),
            immutableMap(globalSlots),
            result
        ).also {
            helperFunctions[key] = it
        }
    }

    fun helper(key: FunctionKey): CompilerHelperBinding? = helperFunctions[key]

    /**
     * A REF helper is emitted as a stable call-site body whose parameter symbols are replaced by
     * the caller's captured locations. Recursive specialization has no finite address mapping, so
     * it is rejected before any partial body is installed.
     */
    internal fun <T> specializing(key: FunctionKey, action: () -> T): T {
        require(key !in specializationStack) { "Recursive REF helper specialization is not representable" }
        specializationStack += key
        try {
            return action()
        } finally {
            specializationStack.removeAt(specializationStack.lastIndex)
        }
    }

    private fun stackParameter(name: String, type: MCFPPType): CompilerStorageLocation {
        require(isLanguageIdentifier(name) && name != "return") {
            "Helper parameter '$name' cannot be represented in a stack frame"
        }
        val key = StorageAccess.quotedKey(name)
        fun operand(value: CompilerValue) = CompilerAddressOperand(value, null, null, null)
        val path = CompilerNbtPath(
            CompilerNbtSource.Storage("mcfpp:system"),
            listOf(
                CompilerNbtStep.Member(operand(CompilerValue.Text("stack_frame"))),
                CompilerNbtStep.Index(operand(CompilerValue.Integral(0L))),
                CompilerNbtStep.Member(operand(CompilerValue.Text(key)))
            )
        )
        return CompilerStorageLocation(
            null, null, StorageLayout.Nbt("mcfpp:system", "stack_frame[0].$key"),
            path, null, 0, null, trustConstants = false, contextBound = false, global = true
        )
    }

    fun original(source: SymbolId): Var<*> = originals[source] ?: sessionOriginals[reboundRoots[source] ?: source]
        ?: throw IllegalArgumentException("Source identity is outside this compiler bridge")
    fun storage(symbol: SymbolId): CompilerStorageLocation = helperFunctions.values.firstNotNullOfOrNull { it.parameters[symbol] }
        ?: locations[reboundRoots[symbol] ?: symbol]
        ?: throw IllegalArgumentException("Session symbol has no enrolled compiler position")
    fun stored(data: StoredData): CompilerStoredData = storedData[PreparationIdentity(data)]
        ?: throw IllegalArgumentException("Captured data is outside this compiler bridge")
    fun function(key: FunctionKey): Function = helperFunctions[key]?.function ?: functions[reboundFunctions[key] ?: key]
        ?: throw IllegalArgumentException("Function identity is outside this compiler bridge. Helper '$key' is not bound")
    fun resourceKind(key: FunctionKey, index: Int): String? =
        functions[reboundFunctions[key] ?: key]?.normalParams?.getOrNull(index)?.resourceKind
    fun readonly(key: FunctionKey): List<TypedConstant> {
        if (key in helperFunctions) return emptyList()
        val current = reboundFunctions[key] ?: key
        require(current in sourceFunctions || current == loweringTarget.function) { "Readonly target is outside this compiler bridge" }
        return sourceFunctions[current]?.preparedReadonly?.arguments.orEmpty()
    }
    fun compilerType(type: TypeRef<*>): MCFPPType = (if (planTypes.owns(type)) planTypes else binding.types).source(type)
    fun compilerType(type: PlanType): MCFPPType {
        val canonical = planTypes.graph.type(type.key)
        require(PlanType.from(canonical) == type) { "Plan type differs from its canonical source descriptor" }
        return planTypes.source(canonical)
    }

    companion object {
        fun capture(
            prepared: CompilerSourceEnvironment,
            session: ExpansionSession,
            target: Function = Function.currFunction
        ): CompilerSourceBindings = CompilerSourceBindings(prepared, session, target)

        /** The compiler entry creates its session with exactly the catalog used by binding/macros. */
        fun expansionEnvironment(
            prepared: CompilerSourceEnvironment,
            configurationKey: String = "",
            namespace: String = "mcfpp"
        ): ExpansionEnvironment {
            prepared.requireCurrent()
            return ExpansionEnvironment(
                CompilerMacroTypes(prepared.binding),
                prepared.binding.functions.map { it.function },
                configurationKey = configurationKey,
                namespace = namespace
            )
        }
    }

}

/** Raw score carriers already name a physical register; their unused NBT path is not an address. */
private fun usesRawScores(variable: Var<*>): Boolean = when (variable) {
    is MCNumber<*> -> !variable.isDataOnly
    is ScoreBool -> !variable.isDataOnly
    else -> false
}

private fun rawScore(variable: Var<*>): CompilerScoreAddress? {
    if (!usesRawScores(variable)) return null
    val (player, objective, type) = when {
        variable is MCInt && variable.type === MCFPPBaseType.Int -> Triple(variable.name, variable.sbObject.name, MCFPPBaseType.Int.typeId)
        variable is ScoreBool && variable.type === MCFPPBaseType.Bool -> Triple(variable.name, variable.boolObject.name, MCFPPBaseType.Bool.typeId)
        else -> return null
    }
    return CompilerScoreAddress(player, objective, type, player.startsWith("@"))
}

/** Every mutable carrier reachable from an address is enrolled, including captured selector data. */
private class StorageProof(private val roots: List<Var<*>>) {
    private val enrolledData = arrayListOf<StoredData>()
    private val enrolled = java.util.Collections.newSetFromMap(IdentityHashMap<StoredData, Boolean>())
    val facts: List<Any?> = snapshot()
    fun requireCurrent() {
        require(snapshot() == facts) { "Compiler storage address, layout or write version changed; capture a fresh source binding domain" }
    }

    private fun snapshot(): List<Any?> {
        val variables = IdentityHashMap<Var<*>, Boolean>()
        val data = IdentityHashMap<StoredData, Boolean>()
        val states = arrayListOf<Any?>()
        lateinit var visit: (Var<*>) -> Unit
        lateinit var stored: (StoredData) -> Unit
        fun path(path: NBTPath?): Any? {
            if (path == null) return null
            val source = when (val source = path.source) {
                is StorageSource -> listOf("storage", source.storage)
                is EntitySource -> {
                    visit(source.entity)
                    listOf("entity", compilerFactIdentity(source.entity))
                }
                is BlockSource -> {
                    visit(source.pos)
                    listOf("block", compilerFactIdentity(source.pos))
                }
                else -> throw IllegalArgumentException("Unsupported compiler NBT address source")
            }
            val parts = path.pathList.map { step ->
                when (step) {
                    is MemberPath -> {
                        visit(step.value)
                        listOf("member", compilerFactIdentity(step.value))
                    }
                    is IntPath -> {
                        visit(step.value)
                        listOf("index", compilerFactIdentity(step.value))
                    }
                    is NBTPredicatePath -> {
                        visit(step.value)
                        listOf("predicate", compilerFactIdentity(step.value))
                    }
                    is IteratorPath -> listOf("iterator")
                    else -> throw IllegalArgumentException("Unsupported compiler NBT address step")
                }
            }
            return listOf(compilerFactIdentity(path), compilerFactIdentity(path.source), source, parts)
        }
        stored = { value ->
            if (data.put(value, true) == null) {
                if (enrolled.add(value)) enrolledData.add(value)
                val state = listOf(
                    compilerFactIdentity(value), freezeCompilerFact(value.root), path(value.path), freezeCompilerFact(value.layout),
                    value.versions.version(value.root),
                    value.childLayoutSnapshot().entries.map { listOf(freezeCompilerFact(it.key), freezeCompilerFact(it.value)) },
                    value.types.entries.map { listOf(freezeCompilerFact(it.key), compilerFactIdentity(it.value)) },
                    value.declarations.entries.map { listOf(freezeCompilerFact(it.key), freezeCompilerFact(it.value)) },
                    value.facts.entries().entries.map { listOf(freezeCompilerFact(it.key), freezeCompilerFact(it.value)) },
                    value.facts.knownLengths().entries.map { listOf(freezeCompilerFact(it.key), it.value) }, value.facts.reachable,
                    value.retainedSources().map(::compilerFactIdentity)
                )
                states.add(state)
                value.retainedSources().forEach(stored)
            }
        }
        visit = { value ->
            if (variables.put(value, true) == null) {
                require(value.javaClass in top.mcfpp.compiler.CompilerModelShapes.values || MCFPPEntityType.isOwnedScores(value)) {
                    "Unsupported compiler storage adapter ${value.javaClass.name}"
                }
                val binding = value.storageBinding
                val number = value as? MCNumber<*>
                val bool = value as? ScoreBool
                states.add(
                    listOf(
                        compilerFactIdentity(value), value.javaClass.name, value.identifier, compilerFactIdentity(value.type),
                        value.stackIndex, compilerFactIdentity(value.parent), freezeCompilerFact(value.symbol),
                        value.storageReadVersion?.let { listOf(compilerFactIdentity(it.first), it.second) },
                        compilerFactIdentity(binding), binding?.let { listOf(compilerFactIdentity(it.data), freezeCompilerFact(it.place), freezeCompilerFact(it.location), freezeCompilerFact(it.view), it.trustConstants) },
                        if (binding == null && usesRawScores(value)) null else path(value.existingNbtPath()),
                        DeclarationLexicalSnapshot.rawValue(value)?.constant?.let(::freezeCompilerFact),
                        number?.let { listOf(it.name, compilerFactIdentity(it.sbObject), it.sbObject.name, it.sbObject.criterion, compilerFactIdentity(it.holder), it.isDataOnly) },
                        bool?.let { listOf(it.name, compilerFactIdentity(it.boolObject), it.boolObject.name, it.boolObject.criterion, it.isDataOnly) },
                        top.mcfpp.core.lang.context.ContextBorrowing.payload(value)?.identity?.let(::freezeCompilerFact)
                    )
                )
                binding?.data?.let(stored)
                if (value is MCFloat) listOf(value.sign, value.int0, value.int1, value.exp).forEach(visit)
            }
        }
        roots.forEach(visit)
        return states
    }

    fun freezeData(): Map<PreparationIdentity, CompilerStoredData> = enrolledData.associate { data ->
        PreparationIdentity(data) to CompilerStoredData(
            data,
            data.root,
            freezePath(data.path),
            data.layout.checkpointCopy(),
            data.childLayoutSnapshot(),
            data.versions.version(data.root),
            data.retainedSources().associateBy { it.root.root },
            data.facts.entries()
        )
    }

    fun alias(variable: Var<*>): List<Any?> {
        val binding = variable.storageBinding
        return if (binding != null) listOf(compilerFactIdentity(binding.data), freezeCompilerFact(binding.location))
        else when (variable) {
            is MCNumber<*> -> if (!variable.isDataOnly) listOf("score", variable.name, variable.sbObject.name)
            else listOf("adapter", compilerFactIdentity(variable))
            is ScoreBool -> if (!variable.isDataOnly) listOf("score", variable.name, variable.boolObject.name)
            else listOf("adapter", compilerFactIdentity(variable))
            else -> listOf("adapter", compilerFactIdentity(variable))
        }
    }

    fun location(variable: Var<*>, scoped: Boolean): CompilerStorageLocation {
        val binding = variable.storageBinding
        val number = variable as? MCNumber<*>
        val bool = variable as? ScoreBool
        val path = binding?.data?.path ?: if (usesRawScores(variable)) null else variable.existingNbtPath()
        val layout = binding?.data?.layoutAt(binding.place)?.checkpointCopy() ?: when {
            variable is MCFloat && !variable.isDataOnly -> StorageLayout.LegacyFloat(
                immutableList(
                    listOf(variable.sign, variable.int0, variable.int1, variable.exp).map { StorageLayout.Scoreboard(it.name, it.sbObject.name) }
                )
            )
            number != null && !number.isDataOnly -> StorageLayout.Scoreboard(number.name, number.sbObject.name)
            bool != null && !bool.isDataOnly -> StorageLayout.Scoreboard(bool.name, bool.boolObject.name)
            path != null -> null // An unbound NBT adapter is represented by its complete detached path.
            else -> throw IllegalArgumentException("Source variable has no existing compiler storage position")
        }
        val frozenPath = path?.let(::freezePath)
        val context = top.mcfpp.core.lang.context.ContextBorrowing.payload(variable) != null || frozenPath?.contextBound == true ||
            (layout is StorageLayout.Scoreboard && layout.player.startsWith("@")) ||
            (layout is StorageLayout.LegacyFloat && layout.components.any { it.player.startsWith("@") })
        val stack = path?.isStackFramePath == true
        return CompilerStorageLocation(
            binding?.data, binding?.location, layout, frozenPath,
            binding?.let { it.data.versions.version(it.place) }, variable.stackIndex, binding?.view,
            binding?.trustConstants ?: false, context, !scoped && !context && !stack,
            top.mcfpp.core.lang.context.ContextBorrowing.payload(variable)
        )
    }

    private fun operand(variable: Var<*>): CompilerAddressOperand {
        val binding = variable.storageBinding
        val constant = DeclarationLexicalSnapshot.rawValue(variable)?.constant
        val reference = binding?.view ?: binding?.let { ValueRef.Read(variable.type.typeId, it.place) }
        val score = if (binding == null) rawScore(variable) else null
        require(constant != null || binding != null || score != null) { "Compiler address operand has no frozen value or original captured location" }
        return CompilerAddressOperand(
            constant,
            reference,
            binding?.data,
            binding?.location,
            score,
            constant == null && addressContext(variable)
        )
    }

    private fun addressContext(variable: Var<*>, seen: IdentityHashMap<Var<*>, Boolean> = IdentityHashMap()): Boolean {
        if (seen.put(variable, true) != null) return false
        if (top.mcfpp.core.lang.context.ContextBorrowing.payload(variable) != null) return true
        val binding = variable.storageBinding
        if (binding == null && usesRawScores(variable)) return rawScore(variable)?.contextBound == true
        val layout = binding?.data?.layoutAt(binding.place)
        if (layout is StorageLayout.Scoreboard &&
            layout.player.startsWith("@") ||
            layout is StorageLayout.LegacyFloat &&
            layout.components.any { it.player.startsWith("@") }
        ) return true
        val path = binding?.data?.path ?: variable.existingNbtPath() ?: return false
        if (path.source is EntitySource || path.source is BlockSource) return true
        return path.pathList.any { step ->
            when (step) {
                is MemberPath -> addressContext(step.value, seen)
                is IntPath -> addressContext(step.value, seen)
                is NBTPredicatePath -> addressContext(step.value, seen)
                else -> false
            }
        }
    }
    private fun freezePath(path: NBTPath): CompilerNbtPath {
        val source = when (val source = path.source) {
            is StorageSource -> CompilerNbtSource.Storage(source.storage)
            is EntitySource -> CompilerNbtSource.Entity(operand(source.entity))
            is BlockSource -> CompilerNbtSource.Block(operand(source.pos))
            else -> throw IllegalArgumentException("Unsupported compiler NBT source")
        }
        return CompilerNbtPath(
            source,
            path.pathList.map {
                when (it) {
                    is MemberPath -> CompilerNbtStep.Member(operand(it.value))
                    is IntPath -> CompilerNbtStep.Index(operand(it.value))
                    is NBTPredicatePath -> CompilerNbtStep.Predicate(operand(it.value))
                    is IteratorPath -> CompilerNbtStep.Iterator
                    else -> throw IllegalArgumentException("Unsupported compiler NBT step")
                }
            }
        )
    }
}

private fun targetFacts(target: Function): List<Any?> = listOf(
    compilerFactIdentity(target), target.declarationId.value,
    compilerFactIdentity(Project.config), Project.config.version, Project.config.rootNamespace,
    target.namespace, target.identifier, compilerFactIdentity(target.scope), compilerFactIdentity(target.returnType),
    target.scope.vars.entries.map { listOf(it.key, compilerFactIdentity(it.value)) },
    compilerFactIdentity(target.commands),
    target.commands.map { command ->
        listOf(compilerFactIdentity(command), command.preparationFacts(::compilerFactIdentity))
    },
    target.child.map(::compilerFactIdentity), target.parent.map(::compilerFactIdentity),
    target.isReturned, compilerFactIdentity(target.ast), target.bodyCompiled
)
