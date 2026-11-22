package top.mcfpp.library.compiler

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.io.MCFPPFile
import top.mcfpp.library.api.SourceCompoundIndex
import top.mcfpp.library.format.*
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.compound.*
import top.mcfpp.core.lang.Var
import top.mcfpp.type.*
import java.util.IdentityHashMap
import top.mcfpp.model.annotation.Annotation

/** Owns the symbol tables and lexical state for one capture. */
internal class LibraryCaptureState(val selection: OwnedLibrarySelection, val bindings: CompoundCaptureBindings) :
    CompoundCaptureBindings by bindings {
    val compounds = SourceCompoundIndex(selection)
    val objects = IdentityHashMap<Any, DeclarationId>()
    val builtinValueUses = IdentityHashMap<NameUse, TypeRef>()
    val objectById = HashMap<DeclarationId, Any>()
    val functions = IdentityHashMap<Function, DeclarationId>()
    val foreignFunctions = LinkedHashMap<DeclarationReference, Function>()
    val environments = ArrayList<EnvironmentRecord>()
    val environmentIds = IdentityHashMap<MCFPPFile, EnvironmentId>()
    val metadataEnvironmentIds = linkedMapOf<String, EnvironmentId>()
    val namespaces = LinkedHashMap<String, DeclarationId>()
    val declarations = ArrayList<LibraryDeclaration?>()
    val scopes = ArrayList<ScopeRecord>()
    data class Frame(val id: ScopeId, val owner: DeclarationId, val names: LinkedHashMap<String, DeclarationId> = linkedMapOf())
    val frames = ArrayList<Frame>()
    val bodySources = ArrayList<SyntaxBodySource?>()
    val roots = ArrayList<SyntaxRoot>()
    val storedNodes = LinkedHashMap<NodeRef, TypeSyntax>()
    val storedExpressions = LinkedHashMap<NodeRef, Expression>()
    val storedNodeReferences = IdentityHashMap<TypeSyntax, NodeRef>()
    val rootCounts = HashMap<DeclarationId, Long>()
    val types = ArrayList<LibraryType>()
    val constants = ArrayList<ConstantValue>()
    val typeIds = HashMap<TypeId, TypeRef>()
    val pendingTypeIds = HashMap<TypeId, TypeRef>()
    val actualTypes = HashMap<TypeRef, MCFPPType>()
    val valueTypes = HashMap<DeclarationId, MCFPPType>()
    val sourceLocals = HashMap<DeclarationId, Parser.FieldDeclarationContext>()
    val parameterIds = HashMap<Triple<DeclarationId, Boolean, Int>, DeclarationId>()
    val capturedFunctions = IdentityHashMap<Function, Any>()
    val localOrdinals = HashMap<DeclarationId, Long>()
    val privateOrdinals = HashMap<DeclarationId, Long>()
    data class ReadonlySlot(val owner: DeclarationId, val index: Int)
    data class NativeSlot(val owner: DeclarationId, val index: Int)
    val readonlySlots = HashMap<DeclarationId, ReadonlySlot>()
    val parameterTypes = HashMap<TypeId, ReadonlySlot>()
    var signatureParameters: Map<TypeId, KeyType.Parameter> = emptyMap()
    val nativeTypes = HashMap<TypeId, NativeSlot>()
    val builtinTargets = linkedMapOf<String, NativeFunction>()
    val builtinNames = IdentityHashMap<Function, String>()
    val builtinIdentityKeys = IdentityHashMap<Function, String>()
    val builtinTargetFunctions = java.util.Collections.newSetFromMap(IdentityHashMap<Function, Boolean>())
    val receiverDeclarations = linkedMapOf<DeclarationId, DeclarationId>()
    class CapturedSourceType(val syntax: TypeSyntax, val owner: DeclarationId, val environment: EnvironmentId) : MCFPPType()
    val capturedSourceTypes = HashMap<TypeId, CapturedSourceType>()
    val inferredSourceTypes = IdentityHashMap<MCFPPType, CapturedSourceType>()
    data class LambdaHead(val owner: DeclarationId, val environment: EnvironmentId)
    val lambdaHeads = HashMap<DeclarationId, LambdaHead>()
    val inferring = java.util.Collections.newSetFromMap(IdentityHashMap<MCFPPType, Boolean>())
    var allFunctions = emptyList<Function>()
    val annotationDeclarationRoots = arrayListOf<Any>()
    val globalSites = IdentityHashMap<Parser.FieldDeclarationContext, DeclarationId>()
    val globalVariables = IdentityHashMap<Var<*>, DeclarationId>()
    val receivers = IdentityHashMap<Function, MCFPPType>()
    var ownedCodecs: PortableAnnotationCodecs? = null
    val annotationCodecs by lazy { selection.services?.annotations ?: PortableAnnotationCodecs.builtins().also { ownedCodecs = it } }
    val services by lazy { selection.services ?: ExportSourceServices.create(selection.copy(functions = allFunctions), codecs = annotationCodecs) }
    val providerIds = linkedMapOf<AnnotationProviderBinding, DeclarationId>()
    val runtimeRecords = arrayListOf<RuntimeRecord>()
    lateinit var referenceProjection: ReferenceConstantProjection
    val metadata by lazy { ExportMetadataCapture(object : ExportMetadataBindings {
        override val types = object : CompilerTypeCapture {
            override fun type(value: MCFPPType) = this@LibraryCaptureState.type(value, currentOwner, null)
            override fun identity(id: TypeId) = typeIdentity(id)
            override fun constant(value: CompilerValue) = this@LibraryCaptureState.constant(value, emptyMap())
            override fun snapshot() = LibraryTables(this@LibraryCaptureState.types, constants)
        }
        override val identities get() = canonicalIdentities()
        override val managed get() = services.native
        override val annotations get() = annotationCodecs
        override fun sourceProvider(ownerClass: String) = services.sourceProvider(ownerClass)
        override fun sourceType(namespace: String, expression: String) = services.sourceType(namespace, expression)
        override fun provider(binding: AnnotationProviderBinding) = providerReference(binding)
        override fun declaration(value: Any) = reference(value)
        override fun phase(value: Annotation) = compounds.phase(value)
    }) }
    var currentCompound: DataTemplate? = null
    lateinit var current: Function
    var currentOwner = DeclarationId(1)
    var currentEnvironment = EnvironmentId(1)
    val namespaceNames get() = namespaces.keys

    fun currentOrNull(): Function? = if (::current.isInitialized) current else null

    // Keep callable lookup distinct from the general declaration binding callback.
    fun reference(function: Function): DeclarationReference = functionReference(function)

    fun referenceProjectionOrNull(): ReferenceConstantProjection? =
        if (::referenceProjection.isInitialized) referenceProjection else null
}
