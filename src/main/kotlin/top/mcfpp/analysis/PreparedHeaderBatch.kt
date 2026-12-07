package top.mcfpp.analysis

import top.mcfpp.compiler.CompilerState
import top.mcfpp.compiler.CompilerSavepoint
import top.mcfpp.compiler.PreparedDomainCheckpoint
import top.mcfpp.mni.api.SourceSpan

internal class PreparedHeaderBatch internal constructor(
    declarations: List<CallableDeclarationId>,
    requests: List<DeclarationCompletionRequest>,
    headers: List<PreparedTemplateReservation> = emptyList(),
    localHeaders: Map<PreparedTemplateReservation, PreparedTemplateHeader> = emptyMap(),
    domains: List<DeclarationDomainStamp> = emptyList(),
    internal val productionOptions: GenerationOptions? = null
) {
    val declarations = signatureList(declarations)
    val requests = signatureList(requests)
    val headers = signatureList(headers)
    private val localHeaders = signatureMap(localHeaders)
    private val domains = signatureList((domains + requests.map { checkNotNull(it.stamp.domain) }).distinct())
    var consumed: Boolean = false
        private set
    var discarded: Boolean = false
        private set
    fun requireOpen() {
        check(!discarded) { "Signature preparation batch was discarded" }
        check(!consumed) { "Signature preparation batch was already consumed" }
    }
    /** No namespace registration or complete-cache publication is performed here. */
    internal fun publishHeaders() {
        requireOpen()
        // Preflight the entire batch before reserving any names or mutating any prototype.
        headers.forEach { it.prototype.checkHeaderPublication(it) }
        localHeaders.forEach { (owner, record) ->
            check(owner in headers && (owner.localHeader == null || owner.localHeader!!.hasSameFacts(record))) {
                "A published header changed; prepare a fresh declaration domain"
            }
        }
        headers.forEach { it.prototype.publishPreparedHeader(it) }
        localHeaders.forEach { (owner, record) -> if (owner.localHeader == null) owner.recordLocalHeader(record) }
    }
    /** The external declaration phase takes ownership once, after every domain and conflict check.
     * No annotation, compiler visitor, body or completion barrier runs during this transfer.
     */
    internal fun adoptForCompletion(): AdoptedCompletionBatch {
        requireAdoptionOptions()
        DeclarationDomainStamp.validateBatch(domains)
        return publishAdoption()
    }

    /** Validate the original domains once, capture their state, then install the header batch. */
    internal fun beginCompletion(owner: CompilerState): PreparedCompletion {
        requireAdoptionOptions()
        check(domains.isNotEmpty()) { "Declaration completion requires its original declaration domains" }
        val checkpoint = CompilerSavepoint.capturePreparedDomains(owner, domains, headers.flatMap { listOf(it.prototype, it.model) })
        val reservations = headers.map { it.checkpoint() }
        return try {
            PreparedCompletion(checkpoint, publishAdoption(), reservations)
        } catch (failure: Throwable) {
            try {
                checkpoint.journal.restore()
            } catch (rollback: Throwable) {
                failure.addSuppressed(rollback)
            } finally {
                reservations.forEach { it() }
            }
            throw failure
        }
    }

    private fun requireAdoptionOptions() {
        requireOpen()
        if (productionOptions != null &&
            productionOptions != GenerationOptions(
                top.mcfpp.Project.config.version,
                top.mcfpp.CompileSettings.maxWhileInline,
                top.mcfpp.CompileSettings.foldIRConstants
            )
        )
            throw PreparationFactFailure(
                PreparationFactCode.UNPREPARED_TYPE,
                requests.firstOrNull()?.source ?: headers.firstOrNull()?.source ?: SourceSpan.unknown(),
                "Generation options changed; prepare a fresh completion batch"
            )
    }

    private fun publishAdoption(): AdoptedCompletionBatch {
        // publishHeaders preflights all entries before its first mutation; its admitted operations
        // only install canonical relations/names and cannot invoke an external callback.
        publishHeaders()
        consumed = true
        return AdoptedCompletionBatch(declarations, requests, headers)
    }
    internal fun domainStamps(): List<DeclarationDomainStamp> = domains
    internal fun discard() {
        discarded = true
    }
}

internal class PreparedCompletion(
    val checkpoint: PreparedDomainCheckpoint,
    val adopted: AdoptedCompletionBatch,
    private val reservations: List<() -> Unit>
) {
    fun rollback() {
        try {
            checkpoint.journal.restore()
        } finally {
            reservations.forEach { it() }
        }
    }
}

internal class AdoptedCompletionBatch internal constructor(
    declarations: List<CallableDeclarationId>,
    requests: List<DeclarationCompletionRequest>,
    headers: List<PreparedTemplateReservation>
) {
    val declarations = signatureList(declarations)
    val requests = signatureList(requests)
    val headers = signatureList(headers)
}

