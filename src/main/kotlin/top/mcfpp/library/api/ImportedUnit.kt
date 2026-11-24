package top.mcfpp.library.api

import top.mcfpp.analysis.StructuredNameBinding
import top.mcfpp.analysis.StructuredSessionBindings
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.mni.expand.NativeLibraryUnit
import top.mcfpp.model.annotation.Annotation
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.FunctionTargetResolver
import top.mcfpp.io.MCFPPFile
import top.mcfpp.library.compiler.*
import top.mcfpp.library.format.*
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import top.mcfpp.model.compound.*
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.NamespaceScope
import top.mcfpp.type.*
import java.util.IdentityHashMap

internal class ImportedUnit(
    val session: LibraryStagingIndex,
    val identity: LibraryIdentity,
    val model: LibraryModel,
    val resourceBytes: Map<String, ByteArray>,
    val importPlan: BuiltinImportPlan?,
) : StructuredSessionBindings, StatementProjectionBindings, StructuredFunctionSignatures {
    // All restored declarations and projections share this unit for the session lifetime.
    // Protocol tables are immutable. Build these directories once per import, rather than
    // scanning every declaration for each source environment and every runtime for each head.
    // Keep declaration IDs and table order: overload selection and private names rely on both.
    val declarationsByNamespace = importPlan?.namespaces?.mapValues { (_, ids) ->
        ids.map { IndexedValue(it - 1, model.declarations.declarations[it - 1]) }
    } ?: model.declarations.declarations.withIndex().groupBy {
        model.declarations.environment(it.value.common.environment).namespace
    }
    val namespaceNames = model.declarations.declarations.filterIsInstance<NamespaceDeclaration>()
        .mapTo(hashSetOf()) { it.common.name }
    val runtimeByDeclaration = model.runtime.filterIsInstance<RuntimeRecord.FunctionBinding>()
        .groupBy { it.declaration }
    val propertiesByBacking = linkedMapOf<DeclarationId, PropertyDeclaration>().apply {
        model.declarations.declarations.filterIsInstance<PropertyDeclaration>().forEach { property ->
            (property.backing as? DeclarationReference.Local)?.target?.let { putIfAbsent(it, property) }
        }
    }
    val heads = linkedMapOf<DeclarationId, RestoredFunctionHead>()
    val parameterViews = linkedMapOf<DeclarationId, MCFPPGenericParamType>()
    val nativeParameterViews = linkedMapOf<Pair<DeclarationId, Long>, MCFPPGenericParamType>()
    val dependentTypes = linkedMapOf<TypeId, LibraryType.Dependent>()
    val openSyntaxTypes = IdentityHashMap<TypeSyntax, MCFPPType>()
    val lambdaNodes = model.syntax.nodes.filterIsInstance<Expression.Lambda>().associateBy { it.declaration }
    val frozenBodies = model.declarations.declarations.mapIndexedNotNull { index, record ->
        if (record is ValueDeclaration && record.defaultBody == null && record.frozen != null)
            DeclarationId(index + 1L) to BodyId(model.syntax.bodies.size + index + 1L) else null
    }.toMap()
    val constantFunctions = arrayListOf<Function>()
    lateinit var restoredAnnotations: RestoredAnnotations
    val lazyPlan = importPlan?.takeIf { session.preparedBuiltinMode && model.manifest.dependencies.isEmpty() }
    val deferredCompounds = lazyPlan?.compounds?.values?.filter { it.deferred }?.map { it.declaration }?.toSet().orEmpty()
    fun usesPreparedBuiltin(): Boolean = lazyPlan != null
    var annotationsReady = false
    val annotationPhases = IdentityHashMap<Annotation, AnnotationPhase>()
    lateinit var annotationCloner: SessionAnnotationCloner
    val publicKeys = model.declarations.declarations.mapIndexedNotNull { index, declaration ->
        declaration.common.key?.takeIf { declaration.common.access != DeclarationAccess.PRIVATE }?.let {
            (importPlan?.publicKeys?.get(index + 1) ?: TypeTableCodec.declarationKeyBytes(it).toList()) to DeclarationId(index + 1L)
        }
    }.toMap()
    val files = linkedMapOf<EnvironmentId, MCFPPFile>()
    val environmentScopes = linkedMapOf<EnvironmentId, NamespaceScope>()
    val frames = IdentityHashMap<Function, MutableMap<DeclarationId, Var<*>>>()
    val parameters = linkedMapOf<DeclarationId, FunctionParam>()
    val globals = linkedMapOf<DeclarationId, Var<*>>()
    val structuralIntersections = linkedMapOf<List<TypeId>, UnionDataTemplate>()
    val unresolvedTypeClosure = hashMapOf<TypeRef, Boolean>()
    val unresolvedConstantClosure = hashMapOf<ConstantRef, Boolean>()
    var descriptorVersion = -1L
    var descriptorCache: Map<TypeId, MCFPPType>? = null
    val types: CompilerTypeTableRestore = CompilerTypeTableRestore(model.tables, object : CompilerTypeBindings {
        override fun restoreDeclaration(reference: DeclarationReference): MCFPPType {
            val (unit, id) = session.resolve(this@ImportedUnit, reference)
            return session.rememberType(unit.compounds.type(id))
        }
        override fun intersection(components: List<MCFPPType>, declaration: DeclarationId?): MCFPPType =
            declaration?.let(compounds::type) ?: structuralIntersections.getOrPut(components.map { it.typeId }) {
                UnionDataTemplate.deferred(components.map { it.typeId }, session.repository::requireOpen) {
                    components.map { it as? MCFPPDataTemplateType ?: error("Intersection component is not a data template") }
                }
            }.getType()
        override fun restoreParameter(value: LibraryType.Parameter): MCFPPType {
            val (unit, owner) = session.resolve(this@ImportedUnit, value.owner)
            if (value.role == ParameterRole.NATIVE_TYPE) return unit.nativeParameter(owner, value.index)
            val record = unit.model.declarations.declaration(owner)
            if (record is MacroDeclaration) {
                require(value.role == ParameterRole.READONLY)
                return unit.macroParameter(owner, value.index)
            }
            val parameters = when (record) { is FunctionDeclaration -> if (value.role == ParameterRole.LAMBDA_TYPE) record.normal else record.readonly; is CompoundDeclaration -> record.readonly; else -> error("Parameter owner is not generic") }
            return unit.parameterViews.getValue(parameters[value.index.toInt()])
        }
        override fun restoreDependent(value: LibraryType.Dependent): MCFPPType {
            val reference = TypeRef(model.tables.types.indexOf(value) + 1L)
            return UnresolvedType("<retained-library-type>", session.identities.localType(identity, reference)).also { dependentTypes[it.typeId] = value }
        }
        override fun specialize(constructor: MCFPPType, arguments: List<CompilerValue>): MCFPPType = session.rememberType(specializeType(constructor, arguments))
        override fun apply(constructor: MCFPPType, arguments: List<MCFPPType>): MCFPPType =
            (constructor as MCFPPNotCompiledGenericType).compile(*arguments.toTypedArray())
        override fun functionConstant(value: ConstantValue.FunctionValue, restore: (ConstantRef) -> CompilerValue): CompilerValue = restoreFunctionConstant(value, restore)
    })
    val compounds: CompoundImporter = createCompounds()
    // Construction only creates the D directory. Callbacks run in bindAll after this assignment.
    lateinit var library: SessionLibraryId
    lateinit var nativeUnit: NativeLibraryUnit
    val localSites = model.syntax.nodes.filterIsInstance<Statement.Local>().associateBy { it.declaration }
    val privatePrefix = java.security.MessageDigest.getInstance("SHA-256").digest(LibraryBinaryWriter().apply {
        TypeTableCodec.writePackage(this, identity.library); string(identity.classifier)
    }.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
    val materialized = IdentityHashMap<CompiledGenericDataTemplate, MaterializedBindings>()
    val annotationIds = IdentityHashMap<Annotation, AnnotationId>()
    val pendingAnnotations = arrayListOf<() -> Unit>()
    val functionConstantCache = IdentityHashMap<ConstantValue.FunctionValue, CompilerValue>()

    fun checkpointForReuse(): () -> Unit {
        val snapshot = ReusableState()
        snapshot.map(heads); snapshot.map(parameterViews); snapshot.map(nativeParameterViews)
        snapshot.map(dependentTypes); snapshot.map(openSyntaxTypes)
        snapshot.list(constantFunctions); snapshot.map(annotationPhases)
        snapshot.map(files); snapshot.map(environmentScopes)
        snapshot.map(frames); frames.values.forEach(snapshot::map)
        snapshot.map(parameters); snapshot.map(globals); snapshot.map(structuralIntersections)
        snapshot.map(unresolvedTypeClosure); snapshot.map(unresolvedConstantClosure)
        snapshot.map(materialized); snapshot.map(annotationIds)
        snapshot.list(pendingAnnotations); snapshot.map(functionConstantCache)
        snapshot.add(types.checkpointForReuse())
        snapshot.add(compounds.checkpointForReuse())
        if (::annotationCloner.isInitialized) snapshot.add(annotationCloner.checkpointForReuse())
        if (::restoredAnnotations.isInitialized) snapshot.add(restoredAnnotations.checkpointForReuse())
        val savedDescriptorVersion = descriptorVersion
        val savedDescriptorCache = descriptorCache
        return {
            snapshot.restore()
            descriptorVersion = savedDescriptorVersion
            descriptorCache = savedDescriptorCache
        }
    }

    fun retainedRequestEntries(): Int = frames.size + materialized.size + constantFunctions.size +
        functionConstantCache.size + openSyntaxTypes.size + structuralIntersections.size + heads.size +
        (if (::restoredAnnotations.isInitialized) restoredAnnotations.loadedCount() else 0)

    override fun functionTargets(reference: ConstantRef): FunctionTargetResolver = session.functionTargets
    override fun closedConstant(reference: ConstantRef) = restoreClosedConstant(reference)
    override fun closedConstant(reference: ConstantRef, frame: Function) = restoreClosedConstant(reference, frame)
    override fun boundType(reference: TypeRef, frame: Function): MCFPPType? = restoreBoundType(reference, frame)
    override fun dependentType(syntax: TypeSyntax, frame: Function): MCFPPType = restoreDependentType(syntax, frame)
    override fun dependentType(type: MCFPPType, frame: Function): MCFPPType? = restoreDependentType(type, frame)
    override fun declaredType(type: MCFPPType, function: Function, readonly: Map<String, ClosedReadonlyBinding>): MCFPPType? =
        restoreDeclaredType(type, function, readonly)
    override fun declaration(reference: DeclarationReference): StructuredNameBinding = restoreDeclaration(reference)
    override fun name(use: NameUse, role: NameRole): ProjectedName = restoreName(use, role)
    override fun local(declaration: DeclarationId, frame: Function): Var<*>? = restoreLocal(declaration, frame)
    override fun formal(declaration: DeclarationId): FunctionParam? = restoreFormal(declaration)
    override fun memberFunctions(candidates: List<DeclarationReference>, receiver: Var<*>, frame: Function): List<Function> =
        restoreMemberFunctions(candidates, receiver, frame)
    override fun memberFunctions(candidates: List<DeclarationReference>, receiverType: MCFPPType, frame: Function): List<Function> =
        restoreMemberFunctions(candidates, receiverType, frame)
    override fun staticMemberFunctions(candidates: List<DeclarationReference>, owner: DataTemplate, frame: Function): List<Function> =
        restoreStaticMemberFunctions(candidates, owner, frame)
    override fun publishLocal(declaration: DeclarationId, frame: Function, value: Var<*>) =
        restorePublishLocal(declaration, frame, value)
    override fun constant(reference: ConstantRef) = restoreConstant(reference)
    override fun annotationProvider(reference: DeclarationReference): String = restoreAnnotationProvider(reference)
    override fun type(reference: TypeRef): Any = restoreType(reference)
    override fun builtinKey(reference: TypeRef): String? = restoreBuiltinKey(reference)
    override fun body(reference: BodyId): SemanticNode = restoreBody(reference)
    override fun name(declaration: DeclarationId) = restoreName(declaration)
    override fun local(declaration: DeclarationId): LocalDeclarationFacts = restoreLocal(declaration)
    override fun lambdaParameter(declaration: DeclarationId): LambdaParameterSyntax =
        restoreLambdaParameter(declaration)
    override fun templateDeclaration(declaration: DeclarationId): ProjectionTemplateDeclaration =
        restoreTemplateDeclaration(declaration)
    fun clear() {
        if (::annotationCloner.isInitialized) annotationCloner.close()
        compounds.boundValues().values.filterIsInstance<GenericDataTemplate>().forEach { it.clearStructuredMaterializations() }
        materialized.clear(); constantFunctions.clear(); functionConstantCache.clear(); pendingAnnotations.clear()
        annotationPhases.clear(); annotationIds.clear(); parameterViews.clear(); nativeParameterViews.clear(); dependentTypes.clear(); openSyntaxTypes.clear()
        unresolvedTypeClosure.clear(); unresolvedConstantClosure.clear()
        structuralIntersections.clear()
        frames.clear(); heads.clear(); parameters.clear(); globals.clear(); files.clear(); environmentScopes.clear()
    }
}
