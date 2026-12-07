package top.mcfpp.compiler

import top.mcfpp.analysis.DeclarationDomainStamp
import top.mcfpp.io.MCFPPFile
import top.mcfpp.mni.expand.CompilerEnclosingPreparation
import top.mcfpp.mni.expand.PreparedCompilerCommit
import top.mcfpp.model.Namespace
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.model.scope.NamespaceSavepoint
import top.mcfpp.model.scope.SimpleLibScope
import top.mcfpp.util.LogProcessor
import java.util.Collections
import java.util.IdentityHashMap

/**
 * A compiler savepoint, including detached roots from earlier generations. Input AST/Info,
 * class loaders and host closures retain their input identities; their arbitrary internals
 * are outside the compiler journals. No native body is executed by capture or restoration.
 */
internal class CompilerSavepoint private constructor(
    private val owner: CompilerState,
    private val project: ProjectSavepoint,
    private val namespaces: NamespaceSavepoint,
    private val declarations: DeclarationSavepoint,
    private val files: List<FileState>,
    private val ambient: Ambient
) {
    /** Restore hash dependencies before rebuilding namespace and file registration maps. */
    fun restore() {
        owner.requireActive()
        try {
            declarations.restore()
            namespaces.restore()
            files.forEach { it.restore() }
            project.restore()
        } finally {
            ambient.restore(owner)
        }
    }

    fun captureCurrent(): CompilerSavepoint = capture(owner, this)

    /** Enclosed generation joins this savepoint; a failed child revokes the whole preparation. */
    fun prepareCumulative(action: (CompilerEnclosingPreparation) -> Unit): PreparedCompilerCommit =
        prepare { runEnclosed(action) }

    /** Commit the live state and roll back if either generation or log publication fails. */
    fun commitCumulative(action: (CompilerEnclosingPreparation) -> Unit) {
        owner.requireActive()
        try {
            val publication = LogProcessor.beginDiagnosticCapture().use { diagnostic ->
                runEnclosed(action)
                diagnostic.seal()
            }
            publication.publishLogs()
        } catch (failure: Throwable) {
            try {
                restore()
            } catch (rollback: Throwable) {
                failure.addSuppressed(rollback)
            }
            throw failure
        }
    }

    private fun runEnclosed(action: (CompilerEnclosingPreparation) -> Unit) {
        val enclosing = CompilerEnclosingPreparation()
        try {
            action(enclosing)
            enclosing.requireSuccessful()
        } finally {
            enclosing.close()
        }
    }

    /**
     * Execute once. Compiler diagnostics remain visible to the action and the after snapshot;
     * only logger publication is detached. Applying a nested commit joins its parent's capture.
     * Repeated apply/rollback restores state, but an applied publication is never emitted twice.
     */
    fun prepare(action: () -> Unit): PreparedCompilerCommit {
        return prepareCheckpoint(owner, ::restore) {
            val (after, publication) = LogProcessor.beginDiagnosticCapture().use { diagnostic ->
                action()
                captureCurrent() to diagnostic.seal()
            }
            var published = false
            val applyAfter: () -> Unit = {
                after.restore()
                if (!published) {
                    // Mark first: an external logger failure must not cause duplicate delivery.
                    published = true
                    publication.publishLogs()
                }
            }
            applyAfter
        }
    }

    private class Ambient(owner: CompilerState) {
        val function = owner.functions.currFunction
        val nullFunction = owner.functions.nullFunction
        val extraFunction = owner.functions.extraFunction
        val forced = owner.functions.forcedField
        val template = owner.currentTemplate
        private val narrowing = owner.branchNarrowing
        private val narrowingFacts = narrowing?.facts.orEmpty()
        private val conditionWrites = narrowing?.conditionWrites
        private val savedWrites = conditionWrites?.toSet().orEmpty()
        private val predicates = narrowing?.predicates
        private val savedPredicates = predicates?.toMap().orEmpty()
        private val settings = owner.settings.copy()
        private val entityPools = owner.entityPoolLayouts.toMap()
        private val logger = owner.diagnostics.logger
        private val level = owner.diagnostics.level

        fun restore(owner: CompilerState) {
            owner.functions.nullFunction = nullFunction
            owner.functions.extraFunction = extraFunction
            owner.functions.currFunction = function
            owner.functions.forcedField = forced
            owner.currentTemplate = template
            owner.branchNarrowing = narrowing
            narrowing?.facts = narrowingFacts
            narrowing?.conditionWrites = conditionWrites
            conditionWrites?.apply { clear(); addAll(savedWrites) }
            narrowing?.predicates = predicates
            predicates?.apply { clear(); putAll(savedPredicates) }
            owner.settings = settings.copy()
            owner.entityPoolLayouts.clear()
            owner.entityPoolLayouts.putAll(entityPools)
            owner.diagnostics.logger = logger
            owner.diagnostics.level = level
        }
    }

    private class FileState(val file: MCFPPFile) {
        val namespace: Namespace
        private val syntax: Boolean
        private val restoreImports: () -> Unit
        init {
            check(file.javaClass == MCFPPFile::class.java) { "Compiler journal requires a compiler source file" }
            namespace = file.namespace
            check(namespace.javaClass == Namespace::class.java)
            syntax = file.syntaxError
            val table: Map<*, *> = file.unsolvedImports
            check(table.javaClass == HashMap::class.java) { "Compiler journal cannot capture import map ${table.javaClass.name}" }
            val values = table.entries.map { it.key to it.value }
            check(values.all { it.first is String && it.second is String }) { "Compiler journal requires string import names" }
            restoreImports = mapRestoration(table, values)
        }
        fun restore() {
            file.namespace = namespace
            file.syntaxError = syntax
            restoreImports()
        }
    }

    companion object {
        /** Declaration preparation may own canonical models not yet published in any scope.
         * Enroll them through the same deep preflight and file discovery as global declarations.
         * Their declaration snapshots retain these roots, including detached later generations.
         */
        private fun checkedDeclarations(additionalRoots: List<Any>): List<Any> {
            check(additionalRoots.javaClass in CompilerCollectionShapes.lists) { "Compiler journal requires an owned declaration root list" }
            return (additionalRoots as List<*>).map {
                check(it is Function || it is DataTemplate) { "Compiler journal additional roots must be declarations" }
                it
            }
        }

        /** Whole prepared domains are a separate capability from arbitrary additional roots. */
        fun capture(
            owner: CompilerState,
            domains: List<DeclarationDomainStamp.CompletionCapability>,
            additionalRoots: List<Any>
        ): CompilerSavepoint {
            owner.requireActive()
            check(domains.javaClass in CompilerCollectionShapes.lists) { "Compiler journal requires an owned completion domain list" }
            val checked = (domains as List<*>).map {
                check(it is DeclarationDomainStamp.CompletionCapability) { "Compiler journal requires completion domain capabilities" }
                it
            }
            val declarations = checkedDeclarations(additionalRoots)
            // Enrolling each domain validates its revision before any compiler savepoint is taken.
            val roots = arrayListOf<Any>()
            val seen = identities<Any>()
            DeclarationDomainStamp.CompletionCapability.enrollAll(checked) { if (seen.add(it)) roots.add(it) }
            return capture(owner, null, declarations, roots)
        }

        fun capture(owner: CompilerState, additionalRoots: List<Any>): CompilerSavepoint =
            capture(owner, null, checkedDeclarations(additionalRoots))

        /** Enrollment and validation share a single synchronous operation for a prepared batch. */
        fun capturePreparedDomains(owner: CompilerState, domains: List<DeclarationDomainStamp>,
                                   additionalRoots: List<Any>): PreparedDomainCheckpoint {
            owner.requireActive()
            val roots = arrayListOf<Any>()
            val seen = identities<Any>()
            val capabilities = DeclarationDomainStamp.CompletionCapability.enrollStamps(domains) { if (seen.add(it)) roots.add(it) }
            return PreparedDomainCheckpoint(capture(owner, null, checkedDeclarations(additionalRoots), roots), capabilities)
        }

        private fun <T : Any> identities(): MutableSet<T> = Collections.newSetFromMap(IdentityHashMap<T, Boolean>())

        private fun capture(
            owner: CompilerState,
            previous: CompilerSavepoint?,
            additionalRoots: List<Any> = emptyList(),
            domainRoots: List<Any> = emptyList()
        ): CompilerSavepoint {
            owner.requireActive()
            // Validate complete declaration graphs before reading any declarationFile slot.
            // Files and library scopes use the existing FileState/namespace fixed point. All
            // other original roots (including independent types and formals) enter deep capture.
            val deepRoots = additionalRoots + domainRoots.filter {
                it !== GlobalScope && it !is MCFPPFile && it !is SimpleLibScope
            }
            val declarations = DeclarationSavepoint.Capture(owner, previous?.declarations)
            deepRoots.forEach(declarations::enqueue)
            val ambient = Ambient(owner)
            val project = previous?.project?.captureCurrent() ?: ProjectSavepoint.checkpoint(owner)
            val namespaces = NamespaceSavepoint.Capture(owner, previous?.namespaces)
            val files = arrayListOf<FileState>()
            val inspected = identities<Any>()
            val pending = ArrayDeque<Any>()
            fun enqueue(value: Any?) {
                if (value != null && inspected.add(value)) pending.addLast(value)
            }
            project.elements.forEach(::enqueue)
            previous?.files?.forEach { enqueue(it.file) }
            enqueue(owner.currentFile)
            enqueue(ambient.function)
            enqueue(ambient.forced)
            enqueue(ambient.template)
            enqueue(ambient.nullFunction)
            enqueue(ambient.extraFunction)
            domainRoots.forEach { if (it !== GlobalScope) enqueue(it) }
            fun enrollDeclarationFiles() {
                declarations.visitNewRoots { value ->
                    // Only read a raw file slot after checking the declaration's exact shape.
                    if (value is Function) enqueue(value.declarationFile)
                    if (value is DataTemplate) enqueue(value.declarationFile)
                    enqueue(value)
                }
            }
            namespaces.visitNewRoots(::enqueue)
            enrollDeclarationFiles()

            // Discover file scopes and declaration files to a fixed point. Deep preflight always
            // precedes reading a declaration's raw file slot, including retained detached roots.
            while (pending.isNotEmpty()) {
                while (pending.isNotEmpty()) {
                    val value = pending.removeFirst()
                    when (value) {
                        is MCFPPFile -> {
                            val state = FileState(value)
                            files.add(state)
                            namespaces.enroll(state.namespace)
                            enqueue(value.field)
                            enqueue(value.topFunction)
                        }
                        is SimpleLibScope -> {
                            namespaces.enroll(value)
                            declarations.enqueue(value)
                        }
                        else -> declarations.enqueue(value)
                    }
                }
                namespaces.visitNewRoots(::enqueue)
                enrollDeclarationFiles()
            }
            return CompilerSavepoint(owner, project, namespaces.finish(),
                declarations.finish(), files.toList(), ambient)
        }
    }
}

internal class PreparedDomainCheckpoint(val journal: CompilerSavepoint,
                                        val capabilities: List<DeclarationDomainStamp.CompletionCapability>)
