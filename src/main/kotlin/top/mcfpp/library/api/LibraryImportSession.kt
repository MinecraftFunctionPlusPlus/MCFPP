package top.mcfpp.library.api

import top.mcfpp.library.compiler.LibraryExportOwnership
import top.mcfpp.library.compiler.LibraryIdentity
import top.mcfpp.library.compiler.ManagedNativeBindings
import top.mcfpp.library.compiler.PortableAnnotationCodecs
import top.mcfpp.library.model.AnnotationPhase
import top.mcfpp.library.model.LibraryCompatibility
import top.mcfpp.library.model.LibraryDependency
import top.mcfpp.library.model.LibraryModel
import top.mcfpp.library.model.RuntimeRecord
import top.mcfpp.library.model.TagKey
import top.mcfpp.library.syntax.DeclarationId
import top.mcfpp.library.syntax.PackageKey
import top.mcfpp.model.annotation.Annotation
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.TypeId
import java.nio.file.Path

/** Progress of a [LibraryImportSession]. */
enum class LibraryImportState {
    /** Accepts library payloads through stage. */
    OPEN,
    /** All staged declarations and dependencies are resolved. */
    BOUND,
    /** Imported declarations are published in compiler namespaces. */
    COMMITTED,
    /** Import failed and released its body repository. */
    FAILED,
    /** Session resources and imported registrations are released. */
    CLOSED
}
/** An import failure with a machine-readable [code] and a human-readable explanation. */
class LibraryImportException(val code: String, message: String) : IllegalStateException("$code: $message")
/**
 * A function tag contribution resolved to compiler functions.
 * @property tag Target Minecraft function tag.
 * @property members Functions contributed in their declared order.
 * @property replace Whether this contribution replaces earlier tag contents.
 */
data class BoundLibraryTag(val tag: TagKey, val members: List<Function>, val replace: Boolean)

/**
 * Imports version 1 libraries into the current compiler.
 * Stage every library and dependency, call [bindAll], then call [commit] to publish the declarations.
 * Keep the session open while imported functions are in use. [close] releases their registrations and body data.
 * @param compatibility Accepted library format and semantic versions.
 */
class LibraryImportSession(compatibility: LibraryCompatibility = LibraryCompatibility()) : AutoCloseable {
    private val index = LibraryStagingIndex(compatibility)

    /** Current import phase. Methods advance this state as they complete. */
    var state: LibraryImportState
        get() = index.state
        private set(value) { index.state = value }

    /** Generic descriptors replace their unresolved shell after initial import enrollment. */
    internal fun trackResolvedTypeView(type: MCFPPDataTemplateType) = index.trackResolvedTypeView(type)
    /** Exact session directory lookup without materializing a new generic binding. */
    internal fun resolveTypeIdentity(identity: TypeId): MCFPPType? = index.resolveTypeIdentity(identity)
    /** Only the bundled, digest-checked build plan may defer completed declarations. */
    internal fun enablePreparedBuiltin() = index.enablePreparedBuiltin()

    /**
     * The prepared kernel retains this import session. Its object graph is restored by the
     * compiler journal; these private indexes must also release every request-owned object.
     * Keep this list explicit so new mutable caches have an obvious lifecycle owner.
     */
    internal fun checkpointForReuse(): () -> Unit = index.checkpointForReuse()
    internal fun retainedStateCounts(): List<Int> = index.retainedStateCounts()

    /** Configures provider loading and annotation decoding before the first library is staged. */
    fun configureNative(managed: ManagedNativeBindings, codecs: PortableAnnotationCodecs, sourceProviders: Map<String, PackageKey?> = emptyMap()) =
        index.configureNative(managed, codecs, sourceProviders)
    /** Returns the provider loader associated with this usable session. */
    fun nativeBindings(): ManagedNativeBindings = index.nativeBindings()
    /** Returns the annotation codecs owned by this usable session. */
    fun annotationCodecs(): PortableAnnotationCodecs = index.annotationCodecs()

    /** Returns bound dependencies in reproducible package order for a later library export. */
    fun exportDependencies(): List<LibraryDependency> = index.exportDependencies()
    /** Returns the bound models in reproducible package order. */
    fun documentationModels(): List<LibraryModel> = index.documentationModels()
    fun declarationDocument(identity: LibraryIdentity, declaration: DeclarationId): top.mcfpp.doc.Document =
        index.declarationDocument(identity, declaration)
    fun exportOwnership(): LibraryExportOwnership = index.exportOwnership()
    /** Tests whether the bound session can identify the JVM provider class named by [ownerClass]. */
    fun hasSourceProvider(ownerClass: String): Boolean = index.hasSourceProvider(ownerClass)
    /** Resolves the package providing [ownerClass]. Null identifies a compiler-provided class. */
    fun sourceProvider(ownerClass: String): PackageKey? = index.sourceProvider(ownerClass)

    /** Returns paths whose saved function commands yield to a retained, recompiled source body. */
    fun suppressedResourcePaths(): Set<String> = index.suppressedResourcePaths()
    /** Returns copies of bound static resource bytes, after removing paths replaced by recompiled bodies. */
    fun resources(): Map<String, ByteArray> = index.resources()
    /** Returns runtime records from all bound libraries in reproducible package order. */
    fun runtime(): List<RuntimeRecord> = index.runtime()
    /** Returns function tag contributions with each member resolved to its compiler function. */
    fun tagContributions(): List<BoundLibraryTag> = index.tagContributions()
    /** Compiles initializer and tag functions after commit and registers initialization in dependency order. */
    fun prepareInitializers(): List<Function> = index.prepareInitializers()
    /** Returns whether the imported annotation's declaration effect is pending or completed. */
    fun annotationPhase(value: Annotation): AnnotationPhase = index.annotationPhase(value)

    /** Reads and stages a library file. [expectedIdentity], when supplied, must match its manifest. */
    fun stage(path: Path, expectedIdentity: LibraryIdentity? = null): LibraryModel = index.stage(path, expectedIdentity)
    /** Decodes and stages [bytes], checks package identity, and copies resources after validating their lengths and SHA-256 digests. */
    fun stage(bytes: ByteArray, expectedIdentity: LibraryIdentity? = null, resources: Map<String, ByteArray> = emptyMap()): LibraryModel =
        index.stage(bytes, expectedIdentity, resources)
    /** Archive-owned builtin snapshots share immutable protocol nodes across sessions. */
    internal fun stage(source: top.mcfpp.io.LibBinReader.Payload): LibraryModel = index.stage(source)
    /** Resolves all staged libraries together, checks their dependencies and declarations, and advances to [LibraryImportState.BOUND]. */
    fun bindAll() = index.bindAll()
    /** Publishes bound declarations and provider registrations. A failed publication restores the earlier compiler state. */
    fun commit() = index.commit()

    /** Returns bound functions, including private functions needed to generate command output. */
    fun functions(): List<Function> = index.functions()
    /** Returns bound functions whose bodies are compiled. */
    fun compiledFunctions(): List<Function> = index.compiledFunctions()
    internal fun preparedBuiltinSignatures(): Set<Function> = index.preparedBuiltinSignatures()

    /** Releases imported registrations, body data, provider services, and annotation codecs. Repeated calls keep the session closed. */
    override fun close() = index.close()
}
