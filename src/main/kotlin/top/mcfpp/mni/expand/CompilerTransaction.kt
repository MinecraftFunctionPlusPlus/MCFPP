package top.mcfpp.mni.expand

import top.mcfpp.mni.api.*

internal data class StagedHelper(
    val function: FunctionRef<*>,
    private val stagedCode: PrevalidatedCode?,
    val finalCode: ValidatedCode? = null,
    val detachedSymbols: List<SymbolId>? = null
) {
    val code get() = requireNotNull(stagedCode)
    fun symbols(): List<SymbolId> = detachedSymbols ?: requireNotNull(finalCode).environment.externalBindings.map {
        when (it) {
            is ImmutableRef<*> -> it.location.root
            is ImmutableLocal<*> -> it.location.root
            is ImmutableMinecraftScoreRef -> error("Compiler helper captures cannot use a score reference")
        }
    }
    fun detach(): StagedHelper = StagedHelper(function, null, detachedSymbols = immutableList(symbols()))
}
internal data class StagedResource(val kind: ResourceKind, val name: String, val data: ResourceData, val source: SourceSpan)
internal data class StagedName(val logicalKey: String, val name: String)

/** The bridge must stage all of these domains, including mutations made by legacy MNI. */
internal enum class CompilerDomain { COMMANDS, FUNCTIONS, SCOPES, RESOURCES, CALL_GRAPH, NAMES, FLOW, DECLARATIONS, DIAGNOSTICS }

internal class CompilerChanges internal constructor(
    helpers: List<StagedHelper>,
    resources: List<StagedResource>,
    names: List<StagedName>,
    warnings: List<ExpansionDiagnostic>
) {
    val helpers = immutableList(helpers)
    val resources = immutableList(resources)
    val names = immutableList(names)
    val warnings = immutableList(warnings)
}

/** prepare must not publish. rollback must also undo a partially failed apply. */
internal interface PreparedCompilerCommit {
    fun apply()
    fun rollback()
}

/** No default backend silently publishes only part of a compiler transaction. */
internal fun interface CompilerTransactionBackend {
    fun prepare(changes: CompilerChanges): PreparedCompilerCommit
}

/**
 * A production backend can own the one outer journal for every enlisted domain. It receives the
 * participants in the same order in which a non-composing transaction would prepare them, so a
 * helper/resource generation and the root plan emission are captured cumulatively instead of
 * overwriting each other with independent before/after snapshots.
 */
internal interface CompilerCumulativeBackend : CompilerTransactionBackend {
    fun prepare(changes: CompilerChanges, participants: List<CompilerJournalParticipant>): PreparedCompilerCommit
}

/** Writes may join an explicit outer savepoint instead of preparing another full snapshot. */
internal interface CompilerEnclosedBackend : CompilerCumulativeBackend {
    /** Return false without writes when no enclosing savepoint is available. */
    fun commitEnclosed(changes: CompilerChanges, participants: List<CompilerJournalParticipant>, requireOpen: () -> Unit): Boolean
}

/** Journal participants are compiler-owned; the macro API cannot enlist arbitrary callbacks. */
internal interface CompilerJournalParticipant {
    val domains: Set<CompilerDomain>
    fun prepare(): PreparedCompilerCommit

    /**
     * The exact, proof-checked compiler writes this participant contributes to a cumulative
     * transaction. It is executed once while the single outer journal is open. Null means the
     * participant only knows how to prepare an independent snapshot.
     */
    fun generation(): (() -> Unit)? = null
}

internal class CompilerTransaction private constructor(
    private val backend: CompilerTransactionBackend,
    private val parent: CompilerTransaction?
) : AutoCloseable {
    constructor(backend: CompilerTransactionBackend) : this(backend, null)
    private enum class Status { OPEN, MERGED, COMMITTED, DISCARDED }
    private var status = Status.OPEN
    private val helpers = linkedMapOf<FunctionKey, StagedHelper>()
    private val resources = linkedMapOf<Pair<ResourceKind, String>, StagedResource>()
    private val names = linkedMapOf<String, StagedName>()
    private val warnings = arrayListOf<ExpansionDiagnostic>()
    private val participants = arrayListOf<CompilerJournalParticipant>()
    private val children = arrayListOf<CompilerTransaction>()
    val isOpen: Boolean get() = status == Status.OPEN
    private fun open() {
        check(isOpen) { "Compiler transaction is closed" }
    }

    fun snapshot(): CompilerChanges {
        open()
        return CompilerChanges(helpers.values.toList(), resources.values.toList(), names.values.toList(), warnings)
    }

    fun child(): CompilerTransaction {
        open()
        return CompilerTransaction(backend, this).also { children += it }
    }

    fun stage(helper: StagedHelper) {
        open()
        val key = (helper.function as ImmutableFunctionRef<*>).key
        require(!containsHelper(key)) { "Duplicate staged helper" }
        helpers[key] = helper
    }

    fun stage(resource: StagedResource) {
        open()
        val key = resource.kind to resource.name
        require(!containsResource(key)) { "Duplicate staged resource" }
        resources[key] = resource
    }

    fun stage(name: StagedName) {
        open()
        require(name.name !in names) { "Duplicate staged name" }
        names[name.name] = name
    }
    fun warning(diagnostic: ExpansionDiagnostic) {
        open()
        warnings += diagnostic
    }
    fun enlist(participant: CompilerJournalParticipant) {
        open()
        require(participant.domains.isNotEmpty()) { "A journal participant must declare its mutation domains" }
        participants += participant
    }

    fun allHelpers(): List<StagedHelper> {
        open()
        return immutableList((parent?.allHelpers() ?: emptyList()) + helpers.values)
    }
    private fun containsHelper(key: FunctionKey): Boolean =
        key in helpers || parent?.containsHelper(key) == true

    private fun containsResource(key: Pair<ResourceKind, String>): Boolean =
        key in resources || parent?.containsResource(key) == true

    fun finalizeHelper(function: FunctionRef<*>, code: ValidatedCode) {
        open()
        val key = (function as ImmutableFunctionRef<*>).key
        val previous = requireNotNull(helpers[key]) { "Helper does not belong to this transaction savepoint" }
        require(code.code is Block) { "A helper body must remain a block" }
        val original = previous.code.environment
        require(code.environment.arena === original.arena && code.environment.resultRegion == original.resultRegion) { "Helper validation owner or result region changed" }
        require(
            code.environment.externalBindings.size == original.externalBindings.size &&
                code.environment.externalBindings.zip(original.externalBindings).all { (left, right) -> left === right }
        ) { "Helper parameter or capture capabilities changed" }
        helpers[key] = previous.copy(finalCode = code)
    }

    /** A nested savepoint becomes detached state owned by its parent, without publishing. */
    fun merge() {
        open()
        val destination = requireNotNull(parent) { "Only a child transaction can merge" }
        destination.open()
        check(children.none { it.isOpen }) { "A child savepoint is still open" }
        require(helpers.keys.none(destination::containsHelper)) { "Duplicate helper at savepoint merge" }
        require(resources.keys.none(destination::containsResource)) { "Duplicate resource at savepoint merge" }
        require(names.keys.none { it in destination.names }) { "Duplicate generated name at savepoint merge" }
        destination.helpers.putAll(helpers)
        destination.resources.putAll(resources)
        destination.names.putAll(names)
        destination.warnings += warnings
        destination.participants += participants
        status = Status.MERGED
    }

    /** Compiler pipeline only: call after complete expansion, final validation and lowering. */
    fun commit() {
        open()
        check(parent == null) { "A child transaction cannot publish independently" }
        check(children.none { it.isOpen }) { "A child savepoint is still open" }
        check(helpers.values.all { it.finalCode != null }) { "A staged helper has not passed final validation" }
        val prepared = arrayListOf<PreparedCompilerCommit>()
        val attempted = arrayListOf<PreparedCompilerCommit>()
        try {
            val changes = snapshot()
            if (backend is CompilerEnclosedBackend && backend.commitEnclosed(changes, participants, ::open)) {
                status = Status.COMMITTED
                return
            }
            // The cumulative backend owns a single outer journal including command, helper,
            // resource, name, diagnostic and participant domains. It must not be combined with
            // independently prepared participant snapshots, which would overwrite earlier writes.
            if (backend is CompilerCumulativeBackend) {
                prepared += backend.prepare(changes, participants)
            } else {
                prepared += backend.prepare(changes)
                open() // prepare may reenter compiler lifecycle hooks and revoke this transaction.
                participants.forEach {
                    open()
                    prepared += it.prepare()
                    open()
                }
            }
            prepared.forEach { mutation ->
                open()
                attempted += mutation // Register rollback before an apply that may throw halfway through.
                mutation.apply()
                open() // A callback that discarded and returned cannot make the commit succeed.
            }
            status = Status.COMMITTED
        } catch (failure: Throwable) {
            attempted.asReversed().forEach { mutation ->
                try {
                    mutation.rollback()
                } catch (rollbackFailure: Throwable) {
                    failure.addSuppressed(rollbackFailure)
                }
            }
            discard()
            throw failure
        }
    }

    fun discard() {
        if (!isOpen) return
        children.asReversed().forEach { it.discard() }
        helpers.clear()
        resources.clear()
        names.clear()
        warnings.clear()
        participants.clear()
        status = Status.DISCARDED
    }

    override fun close() {
        discard()
    }
}
