package top.mcfpp.library.api

import top.mcfpp.library.compiler.*
import top.mcfpp.library.format.*
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import top.mcfpp.model.compound.*
import top.mcfpp.model.function.*
import top.mcfpp.type.*
import java.lang.reflect.Method

internal fun ImportedUnit.nativeMethod(binding: NativeBinding): Method = session.nativeDirectory?.nativeMethod(nativeUnit, binding)
    ?: NativeDeclarations.resolveMethod(binding, session.managed)

internal fun ImportedUnit.nativeParameter(owner: DeclarationId, index: Long): MCFPPGenericParamType = nativeParameterViews.getOrPut(owner to index) {
    val record = model.declarations.declaration(owner) as? FunctionDeclaration ?: error("Native parameter owner is not D2")
    val method = nativeMethod(requireNotNull(record.native) { "Native parameter owner has no binding" })
    val names = requireNotNull(method.getAnnotation(top.mcfpp.annotations.MNIFunction::class.java)).genericType
    require(index >= 0 && index < names.size.toLong()) { "Native generic parameter index is out of bounds" }
    MCFPPGenericParamType(names[index.toInt()], arrayListOf(),
        session.identities.parameter(identity, DeclarationReference.Local(owner), ParameterRole.NATIVE_TYPE, index))
        .also { view -> heads[owner]?.function?.scope?.putType(names[index.toInt()], view, true) }
}

internal fun ImportedUnit.macroParameter(owner: DeclarationId, index: Long): MCFPPGenericParamType {
    val record = model.declarations.declaration(owner) as? MacroDeclaration ?: error("Macro parameter owner is not D11")
    val parameter = record.binding.genericParameters.getOrNull(index.toInt())
        ?: error("Macro generic parameter index is out of bounds")
    return nativeParameterViews.getOrPut(owner to index) {
        MCFPPGenericParamType(parameter.name, arrayListOf(),
            session.identities.parameter(identity, DeclarationReference.Local(owner), ParameterRole.READONLY, index))
    }
}

internal fun LibraryStagingIndex.configureNative(managed: ManagedNativeBindings, codecs: PortableAnnotationCodecs, sourceProviders: Map<String, PackageKey?> = emptyMap()) {
    check(state == LibraryImportState.OPEN && units.isEmpty()) { "Configure providers before staging" }
    if (this.codecs !== codecs) this.codecs.close()
    this.managed = managed
    this.codecs = codecs
    this.sourceProviders.putAll(sourceProviders)
}

internal fun LibraryStagingIndex.nativeBindings(): ManagedNativeBindings { requireUsable(); return managedView }
/** Returns the annotation codecs owned by this usable session. */

internal fun LibraryStagingIndex.annotationCodecs(): PortableAnnotationCodecs { requireUsable(); return codecs }

internal fun LibraryStagingIndex.providerPackages(ownerClass: String): List<PackageKey?> = buildList {
    units.values.forEach { unit -> unit.model.declarations.declarations.forEach { record -> when (record) {
        is FunctionDeclaration -> record.native?.takeIf { it.ownerClass == ownerClass }?.let { add(it.providerPackage) }
        is MacroDeclaration -> record.binding.native.takeIf { it.ownerClass == ownerClass }?.let { add(it.providerPackage) }
        is AnnotationProviderDeclaration -> record.binding.takeIf { it.ownerClass == ownerClass }?.let { add(it.providerPackage) }
    } } }
}.distinct()

internal fun LibraryStagingIndex.isCoreProvider(ownerClass: String): Boolean {
    if (!ownerClass.startsWith("top.mcfpp.mni.") && !ownerClass.startsWith("top.mcfpp.core.")) return false
    val loader = NativeDeclarations::class.java.classLoader
    return try { Class.forName(ownerClass, false, loader).classLoader === loader } catch (_: ClassNotFoundException) { false }
}
/** Tests whether the bound session can identify the JVM provider class named by [ownerClass]. */

internal fun LibraryStagingIndex.hasSourceProvider(ownerClass: String): Boolean {
    requireBound()
    return providerPackages(ownerClass).isNotEmpty() || sourceProviders.containsKey(ownerClass) || isCoreProvider(ownerClass)
}
/** Resolves the package providing [ownerClass]. Null identifies a compiler-provided class. */

internal fun LibraryStagingIndex.sourceProvider(ownerClass: String): PackageKey? {
    requireBound()
    val bindings = providerPackages(ownerClass)
    val provider = when {
        bindings.size == 1 -> bindings.single()
        bindings.isEmpty() && sourceProviders.containsKey(ownerClass) -> sourceProviders[ownerClass]
        bindings.isEmpty() && isCoreProvider(ownerClass) -> null
        bindings.isEmpty() -> problem("LIB_NATIVE_PROVIDER_UNREGISTERED", "Native owner is not registered: $ownerClass")
        else -> problem("LIB_NATIVE_PROVIDER_IDENTITY", "Native owner has ambiguous providers: $ownerClass")
    }
    val owner = Class.forName(ownerClass, false, managed.loader(provider))
    require(managed.provider(owner) == provider)
    return provider
}
