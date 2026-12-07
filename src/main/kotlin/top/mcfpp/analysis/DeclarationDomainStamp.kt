package top.mcfpp.analysis

import top.mcfpp.mni.api.SourceSpan
import top.mcfpp.model.compound.RawPreparationFact
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.*
import top.mcfpp.type.*
import java.util.Collections

/** A comparable version of the original reachable declaration domain, not a rollback action.
 * Only admitted compiler shapes are read. Selected JVM backing slots avoid resolving/open getters.
 * Raw private records supply relationships that cannot be reconstructed from public value views.
 */
internal class DeclarationDomainStamp private constructor(
    private val roots: List<Any>,
    val source: SourceSpan,
    private val facts: java.util.IdentityHashMap<Any, RawPreparationFact>,
    private val hasOpaqueAnnotation: Boolean
) {
    /** Ownership of the complete original input domain, including already ready candidates.
     * Enrollment checks the original version; refresh deliberately captures the same roots after
     * controlled completion. Neither operation reconstructs a domain from incomplete requests.
     */
    class CompletionCapability private constructor(private val original: DeclarationDomainStamp) {
        fun requireCurrent() = original.requireCurrent()

        fun refresh(): DeclarationDomainStamp = captureOwnedRoots(original.roots, original.source)

        companion object {
            internal fun checked(stamp: DeclarationDomainStamp): CompletionCapability {
                stamp.requireCurrent()
                return CompletionCapability(stamp)
            }

            internal fun enrollAll(capabilities: List<CompletionCapability>, accept: (Any) -> Unit) {
                val stamps = capabilities.map { it.original }
                validateBatch(stamps)
                stamps.forEach { it.roots.forEach(accept) }
            }

            internal fun enrollStamps(stamps: List<DeclarationDomainStamp>, accept: (Any) -> Unit): List<CompletionCapability> {
                validateBatch(stamps)
                stamps.forEach { it.roots.forEach(accept) }
                return stamps.map(::CompletionCapability)
            }
        }
    }

    fun forCompletion(): CompletionCapability = CompletionCapability.checked(this)

    fun requireCurrent() = validateBatch(listOf(this))

    private fun changed(difference: String): Nothing = throw PreparationFactFailure(
        PreparationFactCode.UNPREPARED_TYPE, source,
        "Declaration domain changed; prepare a fresh completion batch ($difference)")

    companion object {
        /** A batch shares one capture of intersecting domains, including the common namespace graph. */
        internal fun validateBatch(stamps: List<DeclarationDomainStamp>) {
            if (stamps.isEmpty()) return
            val budget = (65536L * stamps.size).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val capture = DeclarationDomainCapture(stamps.first().source, budget)
            val expected = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
            var current: Map<Any, RawPreparationFact> = emptyMap()
            for (stamp in stamps) checked(stamp.source) {
                if (stamp.hasOpaqueAnnotation) throw PreparationFactFailure(PreparationFactCode.UNSUPPORTED_EXPRESSION,
                    stamp.source, "Register declaration annotations before adopting a completion batch")
                current = capture.capture(stamp.roots, stamp.source)
                if (capture.hasOpaqueAnnotation) stamp.changed("annotation admission changed")
                val changed = stamp.facts.entries.firstOrNull { (owner, before) -> current[owner] != before }
                if (changed != null) stamp.changed(changed.key.javaClass.name + ": " + factDifference(changed.value, current[changed.key]))
                expected.addAll(stamp.facts.keys)
            }
            // Every captured fact contains its outgoing identities. A new reachable identity must
            // either change one of those facts or appear outside the union of the original domains.
            if (expected.size != current.size) stamps.first().changed(
                "reachable fact count changed from ${expected.size} to ${current.size}; added " +
                    current.keys.firstOrNull { it !in expected }?.javaClass?.name)
        }

        /** Describe only our sealed facts. Never format or hash their compiler identity leaves. */
        private fun factDifference(before: RawPreparationFact, after: RawPreparationFact?, path: String = "fact"): String {
            if (after == null) return "$path is no longer reachable"
            fun label(value: RawPreparationFact): String = when (value) {
                is RawPreparationFact.Scalar -> when (val scalar = value.value) {
                    is String -> scalar.take(120)
                    else -> scalar.toString() // Scalar admits only null/String/Boolean/Long/Int.
                }
                is RawPreparationFact.Identity -> value.value?.javaClass?.name ?: "null"
                is RawPreparationFact.Sequence -> "row"
                is RawPreparationFact.Unordered -> "unordered"
                is RawPreparationFact.Buffer -> "input buffer"
            }
            return when {
                before is RawPreparationFact.Scalar && after is RawPreparationFact.Scalar ->
                    "$path scalar '${label(before)}' -> '${label(after)}'"
                before is RawPreparationFact.Identity && after is RawPreparationFact.Identity ->
                    "$path identity ${label(before)} -> ${label(after)}"
                before is RawPreparationFact.Buffer && after is RawPreparationFact.Buffer ->
                    "$path input buffer changed"
                before is RawPreparationFact.Sequence && after is RawPreparationFact.Sequence -> {
                    val index = before.values.indices.firstOrNull { it >= after.values.size || before.values[it] != after.values[it] }
                    if (index == null) "$path length ${before.values.size} -> ${after.values.size}"
                    else factDifference(before.values[index], after.values.getOrNull(index), "$path[$index]")
                }
                before is RawPreparationFact.Unordered && after is RawPreparationFact.Unordered -> {
                    val unmatched = after.values.toMutableList()
                    val missing = before.values.filter { item ->
                        val index = unmatched.indexOf(item)
                        if (index < 0) true else {
                            unmatched.removeAt(index)
                            false
                        }
                    }
                    val first = missing.firstOrNull()
                    if (first == null) "$path added ${unmatched.size} entries"
                    else {
                        val key = (first as? RawPreparationFact.Sequence)?.values?.firstOrNull()
                        val matching = if (key == null) null else unmatched.firstOrNull {
                            it is RawPreparationFact.Sequence && it.values.firstOrNull() == key
                        }
                        factDifference(first, matching ?: unmatched.firstOrNull(), "$path{${key?.let(::label) ?: "entry"}}")
                    }
                }
                else -> "$path shape ${before.javaClass.simpleName} -> ${after.javaClass.simpleName}"
            }
        }

        fun capture(
            lexical: DeclarationLexicalSnapshot,
            function: Function,
            source: SourceSpan,
            additional: List<Any> = emptyList()
        ): DeclarationDomainStamp = captureRoots(lexical.domainRoots + function + additional, source)
        fun captureRoots(input: List<Any>, source: SourceSpan): DeclarationDomainStamp = checked(source) {
            val roots = Collections.unmodifiableList(ArrayList(input + GlobalScope))
            captureOwnedRoots(roots, source)
        }
        private fun captureOwnedRoots(roots: List<Any>, source: SourceSpan): DeclarationDomainStamp = checked(source) {
            val capture = DeclarationDomainCapture(source)
            val facts = capture.capture(roots)
            DeclarationDomainStamp(roots, source, facts, capture.hasOpaqueAnnotation)
        }
        /** Only expected shape and admission failures become input diagnostics. */
        private fun <T> checked(source: SourceSpan, action: () -> T): T = try {
            action()
        } catch (failure: IllegalStateException) {
            throw invalid(source, failure)
        } catch (failure: IllegalArgumentException) {
            throw invalid(source, failure)
        } catch (failure: SecurityException) {
            throw invalid(source, failure)
        }
        private fun invalid(source: SourceSpan, cause: Exception) = PreparationFactFailure(
            PreparationFactCode.UNSUPPORTED_EXPRESSION,
            source,
            cause.message ?: "Unsupported raw declaration shape"
        ).also {
            it.initCause(cause)
        }
    }
}
