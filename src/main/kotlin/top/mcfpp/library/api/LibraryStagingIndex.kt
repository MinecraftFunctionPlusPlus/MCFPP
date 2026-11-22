package top.mcfpp.library.api

import top.mcfpp.mni.expand.PreparedNativeDirectory
import top.mcfpp.model.annotation.Annotation
import top.mcfpp.core.lang.FunctionTargetResolver
import top.mcfpp.io.MCFPPFile
import top.mcfpp.library.compiler.*
import top.mcfpp.library.format.*
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import top.mcfpp.model.Namespace
import top.mcfpp.model.compound.*
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.IdentityHashMap

internal class LibraryStagingIndex(val compatibility: LibraryCompatibility) {
    var state = LibraryImportState.OPEN
    val units = linkedMapOf<LibraryIdentity, ImportedUnit>()
    val namespaces = linkedMapOf<String, Namespace>()
    val repository = SessionBodyRepository()
    val published = linkedMapOf<String, Namespace>()
    val publicationRegistries = linkedMapOf<String, MutableMap<String, Namespace>>()
    val publicationBefore = linkedMapOf<String, NamespaceContents>()
    val registeredAnonymous = java.util.Collections.newSetFromMap(IdentityHashMap<DataTemplate, Boolean>())
    val registeredTypes = linkedMapOf<TypeId, MCFPPType>()
    val nominalViews = IdentityHashMap<DataTemplate, MutableSet<MCFPPDataTemplateType>>()
    var typeDirectoryVersion = 0L
    val codec = LibraryModelCodec(listOf(CompoundCodec, NativeCodec))
    val identities = LibraryIdentities<Any>()
    val previousScoreboards = linkedMapOf<String, top.mcfpp.lib.SbObject?>()
    var managed: ManagedNativeBindings = object : ManagedNativeBindings {
        override fun loader(provider: PackageKey?): ClassLoader {
            require(provider == null) { "External providers require a managed loader registration" }
            return top.mcfpp.Project.classLoader
        }
        override fun provider(owner: Class<*>): PackageKey? = null
    }
    var codecs = PortableAnnotationCodecs.builtins()
    var nativeDirectory: PreparedNativeDirectory? = null
    var preparedBuiltinMode = false

    var helperLease: AutoCloseable? = null
    val functionTargets = FunctionTargetResolver { identifier ->
        repository.requireOpen()
        ownedFunctions().singleOrNull { it.namespaceID.toString() == identifier }
    }
    val sourceProviders = linkedMapOf<String, PackageKey?>()
    val managedView = object : ManagedNativeBindings {
        override fun loader(provider: PackageKey?): ClassLoader { requireUsable(); return managed.loader(provider) }
        override fun provider(owner: Class<*>): PackageKey? { requireUsable(); return managed.provider(owner) }
    }
}

internal fun problem(code: String, message: String): Nothing = throw LibraryImportException(code, message)

internal fun LibraryStagingIndex.enablePreparedBuiltin() {
    check(state == LibraryImportState.OPEN && units.isEmpty())
    preparedBuiltinMode = true
}

internal fun LibraryStagingIndex.checkpointForReuse(): () -> Unit {
    check(state == LibraryImportState.COMMITTED) { "Only a committed library can back a compiler kernel" }
    // Materialize stable provider metadata before the deep baseline captures its types.
    nativeDirectory?.sourceTypes
    val savedVersion = typeDirectoryVersion
    val snapshot = ReusableState()
    snapshot.map(registeredTypes); snapshot.map(nominalViews)
    nominalViews.values.forEach(snapshot::set)
    snapshot.add(identities.checkpointForReuse())
    snapshot.add(repository.checkpointForReuse())
    units.values.forEach { snapshot.add(it.checkpointForReuse()) }
    return {
        check(state == LibraryImportState.COMMITTED) { "The prepared library session is no longer usable" }
        snapshot.restore()
        typeDirectoryVersion = savedVersion
    }
}

/** Small, allocation-free counters used to verify that request-owned indexes reset. */

internal fun LibraryStagingIndex.retainedStateCounts(): List<Int> = listOf(
    registeredTypes.size, nominalViews.size, nominalViews.values.sumOf { it.size },
    units.values.sumOf { it.retainedRequestEntries() }
)

internal fun LibraryStagingIndex.requireUsable() { check(state != LibraryImportState.FAILED && state != LibraryImportState.CLOSED) { "Library session is not usable" } }

internal fun LibraryStagingIndex.requireBound() { check(state == LibraryImportState.BOUND || state == LibraryImportState.COMMITTED) { "Library session is not bound" } }

internal fun LibraryStagingIndex.inventory(): List<ImportedUnit> = units.values.sortedWith { a, b ->
    compareImportedNames(a.identity.library.coordinate, b.identity.library.coordinate).takeIf { it != 0 }
        ?: compareImportedNames(a.identity.library.version, b.identity.library.version).takeIf { it != 0 }
        ?: compareImportedNames(a.identity.classifier, b.identity.classifier)
}
/** Returns bound dependencies in reproducible package order for a later library export. */

internal fun LibraryStagingIndex.exportDependencies(): List<LibraryDependency> { requireBound(); return inventory().map { LibraryDependency(it.identity.library, it.identity.classifier) } }

/** Immutable library protocol snapshots, available without materializing function bodies. */

internal fun LibraryStagingIndex.documentationModels(): List<LibraryModel> { requireBound(); return inventory().map { it.model } }

/** Includes aliases, macros and other declarations without a WithDocument compiler object. */

internal fun LibraryStagingIndex.declarationDocument(identity: LibraryIdentity, declaration: DeclarationId): top.mcfpp.doc.Document {
    requireBound()
    val unit = units.getValue(identity)
    unit.model.declarations.declaration(declaration)
    return top.mcfpp.doc.Document.parseText(unit.model.debug?.documents?.firstOrNull { it.declaration == declaration }?.text.orEmpty())
}
/** Returns ownership information that lets an exporter retain references to imported declarations. */

internal fun LibraryStagingIndex.exportOwnership(): LibraryExportOwnership {
    requireBound()
    fun reference(value: Any): DeclarationReference.Dependency? {
        requireBound()
        inventory().forEachIndexed { index, unit -> unit.ownedReference(value)?.let { return DeclarationReference.Dependency(index + 1L, it) } }
        return null
    }
    return object : LibraryExportOwnership {
        override fun functionReference(function: Function) = reference(function)
        override fun typeReference(identity: TypeId): DeclarationReference.Dependency? {
            requireBound()
            inventory().forEachIndexed { index, unit -> unit.typeReference(identity)?.let { return DeclarationReference.Dependency(index + 1L, it) } }
            return null
        }
        override fun declarationReference(value: Any) = reference(value)
        override fun isDependencyDeclaration(value: Any): Boolean {
            requireBound()
            return units.values.any { it.ownsDeclaration(value) }
        }
        override fun sourceSignature(function: Function): FunctionSourceSignature? {
            requireBound()
            return inventory().firstNotNullOfOrNull { it.sourceSignature(function) }
        }
        override fun macroReferences(namespace: String?, name: String, source: MCFPPFile): List<DeclarationReference.Dependency> {
            requireBound()
            val author = units.values.firstOrNull { unit -> unit.ownsFile(source) }
            val references = author?.macroReferences(namespace, name, source) ?: run {
                val visible = if (namespace != null) setOf(namespace) else setOf(source.namespace.identifier) +
                    source.field.importedNamespaceField.values.map { it.identifier } +
                    source.unsolvedImports.filterValues { it == "*" || it == name }.keys + GlobalScope.stdNamespaces.keys
                units.values.flatMap { unit -> unit.macroDeclarations().filter { (_, record) ->
                    unit.model.declarations.environment(record.common.environment).namespace in visible && record.binding.sourceName == name
                }.map { (id, _) -> unit to id } }
            }
            val inventory = inventory()
            return references.map { (unit, id) -> DeclarationReference.Dependency(inventory.indexOf(unit) + 1L,
                requireNotNull(unit.model.declarations.declaration(id).common.key)) }
        }
        override fun namespacePackages(namespace: String): List<PackageKey> {
            requireBound()
            return inventory().filter { unit -> unit.model.declarations.environments.any { it.namespace == namespace } }.map { it.identity.library }.distinct()
        }
    }
}

internal fun LibraryStagingIndex.annotationPhase(value: Annotation): AnnotationPhase {
    requireBound()
    return units.values.firstNotNullOfOrNull { it.phase(value) } ?: error("Annotation is outside the import session")
}

internal fun LibraryStagingIndex.stage(path: Path, expectedIdentity: LibraryIdentity? = null): LibraryModel = guarded { stage(Files.readAllBytes(path), expectedIdentity) }

/** Decodes and stages [bytes], checks package identity, and copies resources after validating their lengths and SHA-256 digests. */

internal fun LibraryStagingIndex.stage(bytes: ByteArray, expectedIdentity: LibraryIdentity? = null, resources: Map<String, ByteArray> = emptyMap()): LibraryModel = guarded {
    check(state == LibraryImportState.OPEN) { "Libraries must all be staged before binding" }
    stageDecoded(codec.decode(bytes, compatibility), expectedIdentity, resources)
}

/** Archive-owned builtin snapshots share only immutable protocol nodes, never session state. */

internal fun LibraryStagingIndex.stage(source: top.mcfpp.io.LibBinReader.Payload): LibraryModel = guarded {
    check(state == LibraryImportState.OPEN) { "Libraries must all be staged before binding" }
    val cached = source.builtinSnapshot?.decode(source.binary, codec, compatibility)
    val model = cached?.model ?: codec.decode(source.binary, compatibility)
    val importPlan = cached?.plan ?: source.builtinPlan?.let { BuiltinImportPlan.decode(it, source.binary, model) }
    stageDecoded(model, source.identity, source.resources, importPlan)
}

internal fun LibraryStagingIndex.stageDecoded(
    model: LibraryModel,
    expectedIdentity: LibraryIdentity?,
    resources: Map<String, ByteArray>,
    importPlan: BuiltinImportPlan? = null,
): LibraryModel {
    check(state == LibraryImportState.OPEN) { "Libraries must all be staged before binding" }
    val identity = LibraryIdentity(model.manifest.library, model.manifest.classifier)
    if (expectedIdentity != null && identity != expectedIdentity) problem("LIB_DEPENDENCY", "Payload identity differs from the resolved package: $identity")
    if (identity in units) problem("LIB_DECL_CONFLICT", "Library has already been staged: $identity")
    if (units.keys.any { it.library.coordinate == identity.library.coordinate && it.library.version != identity.library.version })
        problem("LIB_DEPENDENCY", "Multiple versions of one package are not supported")
    validateResourceBytes(model, resources)
    val keys = importPlan?.publicKeys?.values?.toList()
        ?: model.declarations.declarations.mapNotNull { it.common.key }.map { TypeTableCodec.declarationKeyBytes(it).toList() }
    if (keys.distinct().size != keys.size) problem("LIB_DECL_CONFLICT", "Duplicate public declaration key")
    units[identity] = ImportedUnit(this, identity, model, resources.mapValues { it.value.copyOf() }, importPlan)
    return model
}

internal fun LibraryStagingIndex.validateResourceBytes(model: LibraryModel, resources: Map<String, ByteArray>) {
    require(resources.keys == model.resources.map { it.path }.toSet()) { "Resource payload inventory differs from its manifest" }
    model.resources.forEach { record ->
        val bytes = resources.getValue(record.path)
        require(bytes.size.toULong() == record.byteLength && java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toList() == record.sha256) {
            "Resource length or digest differs: ${record.path}"
        }
    }
}

/** Resolves all staged libraries together, checks their dependencies and declarations, and advances to [LibraryImportState.BOUND]. */

internal fun LibraryStagingIndex.bindAll() = guarded {
    val ambient = top.mcfpp.compiler.CompilationSession.currentState.checkpoint()
    try {
    check(state == LibraryImportState.OPEN) { "Import session is not open" }
    units.values.forEach { unit -> unit.model.manifest.dependencies.forEach { dependency ->
        if (LibraryIdentity(dependency.library, dependency.classifier) !in units)
            problem("LIB_DEPENDENCY", "Dependency has not been staged: ${dependency.library}")
    } }
    units.values.forEach { unit -> unit.model.declarations.declarations.filterIsInstance<NamespaceDeclaration>().forEach {
        namespaces.getOrPut(it.common.name) { Namespace(it.common.name) }
    } }
    units.values.forEach(ImportedUnit::allocateEnvironments)
    units.values.forEach(ImportedUnit::registerIdentities)
    units.values.forEach(ImportedUnit::prepareBindings)
    units.values.forEach(ImportedUnit::allocateCompounds)
    units.values.forEach(ImportedUnit::prepareGenericHeaders)
    if (units.isNotEmpty()) nativeDirectory = PreparedNativeDirectory.prepareAll(units.values.map { it.nativeUnit }, codecs).activate()
    units.values.forEach(ImportedUnit::allocateHeads)
    units.values.forEach(ImportedUnit::finishBodies)
    units.values.forEach(ImportedUnit::finishCompounds)
    units.values.forEach(ImportedUnit::restoreAnnotations)
    units.values.forEach(ImportedUnit::bindEnvironments)
    units.values.forEach(ImportedUnit::validateReferences)
    val resourceDirectory = linkedMapOf<String, ByteArray>()
    units.values.forEach { unit -> unit.resourceBytes.forEach { (path, bytes) ->
        val previous = resourceDirectory.putIfAbsent(path, bytes)
        require(previous == null || previous.contentEquals(bytes)) { "Conflicting library resource $path" }
    } }
    preflight()
    state = LibraryImportState.BOUND
    } finally { ambient.restore() }
}

internal fun LibraryStagingIndex.functions(): List<Function> {
    check(state == LibraryImportState.BOUND || state == LibraryImportState.COMMITTED) { "Library functions are not bound" }
    return ownedFunctions()
}
/** Returns bound functions whose bodies are compiled. */

internal fun LibraryStagingIndex.compiledFunctions(): List<Function> = functions().filter { it.bodyCompiled }

/** Bundled signatures already carry their validated declaration/type references. Do not
 * resolve every nominal parameter's member layout at each source completion barrier.
 * Dependent signatures still resolve in their invocation's readonly/receiver context. */

internal fun LibraryStagingIndex.preparedBuiltinSignatures(): Set<Function> =
    java.util.Collections.newSetFromMap(IdentityHashMap<Function, Boolean>()).apply {
        units.values.forEach { unit -> if (unit.usesPreparedBuiltin()) addAll(unit.compounds.boundFunctionHeads()) }
    }

internal fun LibraryStagingIndex.ownedFunctions(): List<Function> {
    val seen = java.util.Collections.newSetFromMap(IdentityHashMap<Function, Boolean>())
    val result = arrayListOf<Function>()
    fun include(function: Function) {
        if (!seen.add(function)) return
        result.add(function)
        function.compiledFunctions.values.forEach(::include)
    }
    (units.values.flatMap { it.heads.values.map { head -> head.function } + it.compounds.functions() + it.constantFunctions() } +
        namespaces.values.flatMap { it.scope.functions.values.flatten() } +
        (GlobalScope.localNamespaces.values + GlobalScope.libNamespaces.values + GlobalScope.stdNamespaces.values).flatMap { it.scope.functions.values.flatten() }
            .filter { it.bodyHandle?.repository === repository }).forEach(::include)
    return result
}

internal fun LibraryStagingIndex.resolve(source: ImportedUnit, reference: DeclarationReference): Pair<ImportedUnit, DeclarationId> = when (reference) {
    is DeclarationReference.Local -> source to reference.target
    is DeclarationReference.Dependency -> {
        val dependency = source.model.manifest.dependencies.getOrNull((reference.dependencyIndex - 1).toInt())
            ?: problem("LIB_DEPENDENCY", "Dependency reference is out of bounds")
        val unit = units[LibraryIdentity(dependency.library, dependency.classifier)]
            ?: problem("LIB_DEPENDENCY", "Dependency is unavailable")
        val key = TypeTableCodec.declarationKeyBytes(reference.key).toList()
        val id = unit.publicKeys[key] ?: problem("LIB_SYMBOL_UNRESOLVED", "Dependency declaration is unavailable: ${reference.key.namespace}:${reference.key.name}")
        unit to id
    }
}

internal inline fun <T> LibraryStagingIndex.guarded(action: () -> T): T = try { action() } catch (failure: Exception) {
    if (state != LibraryImportState.COMMITTED && state != LibraryImportState.CLOSED) {
        state = LibraryImportState.FAILED
        repository.close()
        functionTargets.close()
        nativeDirectory?.close(); nativeDirectory = null
    }
    throw failure
}

internal fun compareImportedNames(a: String, b: String): Int {
    val left = a.toByteArray(Charsets.UTF_8); val right = b.toByteArray(Charsets.UTF_8)
    for (index in 0 until minOf(left.size, right.size)) {
        val difference = (left[index].toInt() and 255) - (right[index].toInt() and 255)
        if (difference != 0) return difference
    }
    return left.size - right.size
}
