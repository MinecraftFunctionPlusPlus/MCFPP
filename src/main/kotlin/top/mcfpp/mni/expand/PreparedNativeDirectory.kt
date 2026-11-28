package top.mcfpp.mni.expand

import top.mcfpp.compiler.CompilationSession
import top.mcfpp.compiler.CompilerState
import top.mcfpp.analysis.PreparedCompilerSignature
import top.mcfpp.backend.ReferenceAccessHelpers
import top.mcfpp.backend.ReferenceHelperRecipe
import top.mcfpp.io.info.MacroLoadingSnapshot
import top.mcfpp.io.info.NamespaceMacroSnapshot
import top.mcfpp.library.compiler.*
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.TypeRef
import top.mcfpp.mni.api.ParamMode
import top.mcfpp.mni.api.immutableList
import top.mcfpp.mni.api.immutableMap
import top.mcfpp.model.annotation.Annotation
import top.mcfpp.type.MCFPPType
import java.lang.reflect.Method

/** Exact managed classes admitted for the lifetime of an explicitly activated library directory. */
internal object ManagedAnnotationAdmission {
    fun contains(type: Class<out Annotation>): Boolean = PreparedNativeDirectory.current()?.admits(type) == true
}

/**
 * Link after allocating and binding the complete declaration/type directory. Provider codecs are
 * registered explicitly by their managed plugin before preparation; no namespace scan discovers them.
 */
data class NativeLibraryUnit(
    val declarations: LibraryDeclarations,
    val types: CompilerTypeTableRestore,
    val managed: ManagedNativeBindings,
) {
    internal var importPlan: BuiltinImportPlan? = null
}

class PreparedNativeDirectory private constructor(
    private val units: List<NativeLibraryUnit>,
    private val codecs: PortableAnnotationCodecs
) : AutoCloseable {
    private var closed = false
    private var activation: CompilerState? = null
    private val methods = java.util.IdentityHashMap<NativeLibraryUnit, MutableMap<NativeBinding, Method>>()
    private val macros = units.flatMap { unit ->
        (unit.importPlan?.macroDeclarations?.map { unit.declarations.declarations[it - 1] as MacroDeclaration }
            ?: unit.declarations.declarations.filterIsInstance<MacroDeclaration>()).map { unit to it }
    }
    private val providers = units.flatMap { unit ->
        (unit.importPlan?.annotationProviders?.map { unit.declarations.declarations[it - 1] as AnnotationProviderDeclaration }
            ?: unit.declarations.declarations.filterIsInstance<AnnotationProviderDeclaration>()).map { unit to it.binding }
    }
    private val providerClasses: List<Class<out Annotation>>
    private val helpers: List<ReferenceHelperRecipe> by lazy {
        requireOpen()
        units.flatMap { unit -> unit.declarations.declarations.filterIsInstance<ReferenceHelperDeclaration>()
            .map { NativeDeclarations.restoreReference(it, unit.types) } }.also(ReferenceAccessHelpers::validateRecipes)
    }
    private data class Metadata(val types: List<MCFPPType>, val callbacks: List<SourceCallbackSignature>)
    private val metadata by lazy { describeTypes() }
    internal val sourceTypes: List<MCFPPType> get() { requireOpen(); return metadata.types }
    internal val callbacks: List<SourceCallbackSignature> get() { requireOpen(); return metadata.callbacks }

    init {
        val registered = codecs.bindings().toSet()
        require(providers.all { it.second in registered }) { "Every D13 provider requires an explicitly registered portable codec" }
        providerClasses = providers.map { (unit, provider) -> NativeDeclarations.restoreAnnotationProvider(provider, unit.managed) }.distinct()
        units.forEach { unit ->
            val bindings = unit.importPlan?.nativeBindings
                ?: unit.declarations.declarations.filterIsInstance<FunctionDeclaration>().mapNotNull { it.native }
            bindings.forEach { link(unit, it) }
        }
        macros.forEach { (unit, macro) -> link(unit, macro.binding.native) }
    }
    private fun describeTypes(): Metadata {
        requireOpen()
        val callbackShapes = arrayListOf<SourceCallbackSignature>()
        fun parameterMode(mode: MacroParameterMode): ParamMode = when (mode) {
            MacroParameterMode.VALUE -> ParamMode.VALUE; MacroParameterMode.REF -> ParamMode.REF
            MacroParameterMode.CONST -> ParamMode.CONST; MacroParameterMode.INLINE -> ParamMode.INLINE
        }
        fun describe(unit: NativeLibraryUnit, type: MacroType): SourceCallbackType = when (type) {
            is MacroType.Source -> {
                SourceCallbackType.Declared(unit.types.type(type.type).typeId)
            }
            is MacroType.Callback -> SourceCallbackType.Callback(SourceCallbackSignature(type.parameters.map {
                SourceCallbackParameter(describe(unit, it.type), parameterMode(it.mode))
            }, describe(unit, type.result)).also { callbackShapes += it })
        }
        macros.forEach { (unit, macro) -> macro.binding.parameters.forEach { describe(unit, it.type) }; describe(unit, macro.binding.result) }
        val callbackTypes = units.flatMap { unit ->
            val local = linkedSetOf<TypeRef>()
            fun collect(type: MacroType) { when (type) {
                is MacroType.Source -> local.add(type.type)
                is MacroType.Callback -> { type.parameters.forEach { collect(it.type) }; collect(type.result) }
            } }
            unit.declarations.declarations.filterIsInstance<MacroDeclaration>().forEach { macro ->
                macro.binding.receiverType?.let(local::add)
                macro.binding.genericParameters.forEach { local.add(it.type) }
                macro.binding.parameters.forEach { collect(it.type) }; collect(macro.binding.result)
            }
            unit.declarations.declarations.filterIsInstance<FunctionDeclaration>().filter { it.native != null }.forEach {
                it.receiver?.let(local::add); it.result?.let(local::add); it.native?.caller?.let(local::add)
            }
            local.map(unit.types::type)
        }
        return Metadata(immutableList((callbackTypes + helpers.flatMap { it.operandTypes.values }).distinctBy { it.typeId }), immutableList(callbackShapes))
    }

    private fun link(unit: NativeLibraryUnit, binding: NativeBinding) { methods.getOrPut(unit) { linkedMapOf() }.getOrPut(binding) { NativeDeclarations.resolveMethod(binding, unit.managed) } }
    internal fun requireOpen() { check(!closed) { "Prepared native directory is closed" } }
    internal fun admits(type: Class<out Annotation>): Boolean = providerClasses.any { it === type }

    /** Standard MNI preparation uses this directory for the active compiler context. */
    fun activate(): PreparedNativeDirectory {
        requireOpen()
        val owner = CompilationSession.currentState
        check(owner.nativeDirectory == null && activation == null) { "A native directory is already active on this thread" }
        activation = owner
        owner.nativeDirectory = this
        return this
    }

    fun nativeMethod(binding: NativeBinding): Method {
        requireOpen()
        return methods.values.mapNotNull { it[binding] }.distinct().singleOrNull()
            ?: error("Native method is absent or ambiguous without its owning unit")
    }
    fun nativeMethod(unit: NativeLibraryUnit, binding: NativeBinding): Method {
        requireOpen()
        return methods[unit]?.get(binding) ?: error("Native method is outside its prepared unit")
    }

    internal fun linkedMethods(): List<Method> {
        requireOpen()
        return methods.values.flatMap { it.values }.distinct().sortedWith(compareBy(Method::toGenericString))
    }

    fun restoreAnnotations(records: List<AnnotationRecord>, cells: List<StateCell>, bindings: AnnotationRestoreBindings): RestoredAnnotations {
        requireOpen()
        return codecs.restore(records, cells, admittedAnnotations(bindings))
    }

    internal fun restoreAnnotationsLazily(records: List<AnnotationRecord>, cells: List<StateCell>,
                                          bindings: AnnotationRestoreBindings, hints: Map<Int, AnnotationCellHint>): RestoredAnnotations {
        requireOpen()
        return codecs.restoreLazily(records, cells, admittedAnnotations(bindings), hints)
    }

    private fun admittedAnnotations(bindings: AnnotationRestoreBindings) = object : AnnotationRestoreBindings by bindings {
            override fun provider(reference: top.mcfpp.library.syntax.DeclarationReference): AnnotationProviderBinding {
                val binding = bindings.provider(reference)
                val matches = providers.filter { it.second == binding }
                require(matches.isNotEmpty()) { "Annotation provider is outside the prepared D13 directory" }
                require(matches.map { NativeDeclarations.restoreAnnotationProvider(binding, it.first.managed) }.distinct().size == 1)
                return binding
            }
        }

    fun installReferenceHelpers() { requireOpen(); ReferenceAccessHelpers.restoreRecipes(helpers) }
    fun installReferenceHelpersOwned(): AutoCloseable { requireOpen(); return ReferenceAccessHelpers.installOwned(helpers) }

    internal fun hasMacro(namespace: String, identifier: String, includeMembers: Boolean = false): Boolean {
        requireOpen()
        return macros.any { (unit, macro) -> unit.declarations.environment(macro.common.environment).namespace == namespace &&
            (includeMembers || macro.binding.receiverType == null) && macro.binding.sourceName == identifier }
    }

    private val memberDeclarations by lazy {
        macros.mapNotNull { (unit, macro) ->
            val binding = macro.binding
            val receiver = binding.receiverType?.let { unit.types.type(it) } ?: return@mapNotNull null
            val method = nativeMethod(unit, binding.native)
            val descriptor = requireNotNull(top.mcfpp.io.info.MacroFunctionInfo.fromMember(method,
                macroReceiverSpelling(receiver), binding.genericParameters.map { it.name }))
                .declaredAs(binding.sourceName, binding.parameters.map { it.name },
                    resourceKinds = binding.parameters.map { it.resourceKind })
            unit.declarations.environment(macro.common.environment).namespace to descriptor
        }.groupBy({ it.first }, { it.second })
    }

    internal fun memberMacros(namespace: String): List<top.mcfpp.io.info.MacroFunctionInfo> {
        requireOpen()
        return memberDeclarations[namespace].orEmpty()
    }

    internal fun bindMacros(catalog: SourceTypeCatalog): Map<String, List<MacroFunction>> {
        requireOpen()
        return macros.groupBy { (unit, macro) -> unit.declarations.environment(macro.common.environment).namespace }.mapValues { (namespace, records) ->
            records.map { (unit, macro) -> NativeDeclarations.restoreMacro(namespace, macro, unit.types, catalog, unit.managed) }
        }
    }

    /** Frozen B candidates retain the owning arena; D/T numbers are never merged across units. */
    internal fun bindMacros(unit: NativeLibraryUnit, declarations: List<top.mcfpp.library.syntax.DeclarationId>, catalog: SourceTypeCatalog): List<MacroFunction> {
        requireOpen()
        require(units.any { it === unit }) { "Macro unit is outside this prepared directory" }
        return declarations.map { id ->
            val record = unit.declarations.declaration(id) as? MacroDeclaration
                ?: error("Frozen macro candidate is not D11: $id")
            val namespace = unit.declarations.environment(record.common.environment).namespace
            NativeDeclarations.restoreMacro(namespace, record, unit.types, catalog, unit.managed)
        }
    }

    internal fun validateOrdinary(signatures: Collection<PreparedCompilerSignature>, catalog: SourceTypeCatalog, bound: Collection<MacroFunction>) {
        requireOpen()
        bound.forEach { macro ->
            require(signatures.none { signature ->
                val function = signature.function
                function.owner == null && function.namespace == macro.namespace && function.identifier == macro.identifier && signature.readonly.isEmpty() &&
                    signature.normal.size == macro.parameters.size && signature.normal.zip(macro.parameters).all { (normal, parameter) ->
                        catalog.ref(normal.type).sameType(parameter.type())
                    }
            }) { "Imported macro conflicts with an ordinary declaration: ${macro.qualifiedName}" }
        }
    }

    override fun close() {
        if (closed) return
        activation?.let { owner ->
            check(CompilationSession.currentState === owner && owner.nativeDirectory === this) {
                "Close the native directory in its activation context"
            }
            owner.nativeDirectory = null
            activation = null
        }
        closed = true
    }

    companion object {
        internal fun current(): PreparedNativeDirectory? =
            CompilationSession.currentState.nativeDirectory?.also { it.requireOpen() }
        fun prepare(declarations: LibraryDeclarations, types: CompilerTypeTableRestore,
                    managed: ManagedNativeBindings, codecs: PortableAnnotationCodecs): PreparedNativeDirectory =
            prepareAll(listOf(NativeLibraryUnit(declarations, types, managed)), codecs)
        fun prepareAll(units: List<NativeLibraryUnit>, codecs: PortableAnnotationCodecs): PreparedNativeDirectory {
            require(units.isNotEmpty()) { "A native directory requires at least one unit" }
            return PreparedNativeDirectory(units.toList(), codecs)
        }
    }
}

internal fun macroReceiverSpelling(type: MCFPPType): String {
    val constructor = (type.typeId as? top.mcfpp.type.TypeId.Applied)?.constructor as? top.mcfpp.type.TypeId.Builtin
    return if (constructor != null && type is top.mcfpp.type.MCFPPTypeWithGeneric)
        type.generic.joinToString(", ", constructor.key + "<", ">", transform = ::macroReceiverSpelling)
    else type.typeName
}

/** All macros in this view share the exact source catalog and canonical references of one round. */
internal class PreparedMacroCatalog(snapshot: MacroLoadingSnapshot, private val directory: PreparedNativeDirectory? = null,
                                    memberFunctions: List<MacroFunction> = emptyList()) {
    val sourceSnapshot = snapshot
    val types = snapshot.types
    val diagnostics = snapshot.diagnostics
    val memberFunctions: List<MacroFunction> = immutableList(memberFunctions)
    val namespaces: Map<String, NamespaceMacroSnapshot>
    init {
        val imported = directory?.bindMacros(types).orEmpty()
        namespaces = immutableMap((snapshot.namespaces.keys + imported.keys).associateWith { namespace ->
            val functions = snapshot.namespaces[namespace]?.functions.orEmpty() + imported[namespace].orEmpty()
            val previous = hashMapOf<String, MutableList<MacroFunction>>()
            functions.forEach { function ->
                require(previous[function.identifier].orEmpty().none { other ->
                    sameMacroSignature(other, function)
                }) { "Duplicate prepared macro signature: ${function.qualifiedName}" }
                previous.getOrPut(function.identifier) { arrayListOf() }.add(function)
            }
            NamespaceMacroSnapshot(namespace, types, functions)
        })
    }
    fun requireCurrent() { directory?.requireOpen() }

    private fun sameMacroSignature(left: MacroFunction, right: MacroFunction): Boolean =
        (left.receiverType == null) == (right.receiverType == null) &&
            (left.receiverType == null || left.receiverType!!.sameType(right.receiverType!!)) &&
            left.parameters.size == right.parameters.size && left.parameters.zip(right.parameters).all { (a, b) ->
                a.type().sameType(b.type())
            }
}
