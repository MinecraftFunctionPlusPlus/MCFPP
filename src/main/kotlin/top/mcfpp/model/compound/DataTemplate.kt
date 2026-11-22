package top.mcfpp.model.compound

import top.mcfpp.Project
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.compiler.compilerBuiltin
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.io.MCFPPFile
import top.mcfpp.io.info.DeclarationEnvironmentInfo
import top.mcfpp.model.FieldContainer
import top.mcfpp.model.Member
import top.mcfpp.model.function.DataTemplateConstructor
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.ParameterMatcher
import top.mcfpp.model.property.Property
import top.mcfpp.model.scope.CompoundDataScope
import top.mcfpp.model.scope.FileScope
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.TypeId
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.Utils.v

/** Compiler-owned session member state participates in the declaration savepoint. */
internal interface StructuredTemplateMemberState {
    fun checkpoint(): () -> Unit
    fun preparationFacts(): RawPreparationFact
}

/**
 * 结构体是一种和类的语法极为相似的数据结构。在结构体中，只能有int类型的数据，或者说记分板的数据作为结构体的成员。
 *
 * 结构体通过记分板的命名来区分“内存”区域。
 *
 * 例如命名空间为test下的结构体foo，有成员mem，那么mcfpp就会创建一个名字为`test_struct_foo_mem`的记分板。
 * 这个结构体的实例则会根据实例变量的名字（在Minecraft中的标识符）来记分板上记录对应的值，例如`foo a`，在记分板上对应的值就是`前缀_a`
 *
 * 如果一个结构体的对象作为类的成员被引用，那么mcfpp会创建一个名字为`<namespace>_class_<classname>_<classMember>_struct_<structMember>`
 *的记分板，并让实体指针在相应的记分板上拥有值
 *
 * 除此之外，结构体是一种值类型的变量，而不是引用类型。因此在赋值的时候会把整个结构体进行一次赋值。
 */
open class DataTemplate :
    FieldContainer,
    CompoundData {

    @Transient
    var declarationFile: MCFPPFile? = MCFPPFile.currFile

    @Transient
    var declarationEnvironment: DeclarationEnvironmentInfo? = null

    internal fun restoreDeclarationEnvironment(): MCFPPFile? {
        val file = declarationFile ?: declarationEnvironment?.restore()?.also { declarationFile = it }
        if (file != null) {
            scope.parent.removeAll { it is FileScope }
            scope.parent.add(file.field)
        }
        return file
    }

    /** Ordered library identities, resolved only after the complete include/import domain is available. */
    @Transient private val pendingParentTypes = arrayListOf<TypeId>()
    @Transient private var resolvingParentTypes = false
    @Transient private var structuredParentResolver: (() -> List<MCFPPDataTemplateType>)? = null
    @Transient private var structuredParentGuard: (() -> Unit)? = null
    @Transient private var structuredParentChanged: (() -> Unit)? = null
    @Transient private var structuredParentsPending = false
    @Transient private val declaredFieldBindings = linkedMapOf<String, ArrayList<(Var<*>) -> Unit>>()
    @Transient private val inheritedAccessorBindings = linkedMapOf<String, (Function) -> Function>()
    @Transient internal var structuredMemberState: StructuredTemplateMemberState? = null

    /** An inferred field is bound only after the declaration visitor has installed both real slots. */
    internal fun whenDeclaredFieldReady(name: String, action: (Var<*>) -> Unit) {
        val field = scope.getVar(name)
        if (field != null && field.declaredParentTemplate === this && scope.getProperty(name) != null) action(field)
        else declaredFieldBindings.getOrPut(name) { arrayListOf() }.add(action)
    }

    internal fun restoreInheritedAccessorBinding(name: String, resolve: (Function) -> Function) {
        inheritedAccessorBindings[name] = resolve
    }
    @Transient internal var hasRestoredParentTypes = false
        private set

    internal val pendingParentTypeIds: List<TypeId>
        get() = java.util.Collections.unmodifiableList(ArrayList(pendingParentTypes))

    internal val hasPendingParentTypes: Boolean get() = pendingParentTypes.isNotEmpty() || structuredParentsPending
    internal val hasStructuredParentBinding: Boolean get() = structuredParentResolver != null

    /** Session descriptors retain D/T ownership; resolving never falls back to consumer names. */
    internal fun restoreStructuredParents(identities: List<TypeId>, requireOpen: () -> Unit,
                                          resolve: () -> List<MCFPPDataTemplateType>, onResolved: (() -> Unit)? = null) {
        structuredParentGuard = requireOpen
        structuredParentResolver = resolve
        structuredParentChanged = onResolved
        deferParentTypes(identities)
        structuredParentsPending = true
    }

    /** Metadata supplies identities, never generated specialization names or mutable compiler types. */
    internal fun deferParentTypes(parents: List<TypeId>) {
        Project.invalidateTemplateInheritanceHeaders()
        check((parents as List<*>).all { it is TypeId }) { "Invalid pending parent identity" }
        val copy = ArrayList(parents)
        pendingParentTypes.clear()
        pendingParentTypes.addAll(copy)
        hasRestoredParentTypes = true
        requestDeclarationCompletion()
        Project.invalidateTemplateParentBinding(this)
    }

    /** Resolve source expressions and restored identities through the same canonical parent binding. */
    internal fun resolveDeclaredParents(): Boolean {
        structuredParentGuard?.invoke()
        if (Project.compileStage == Project.CompileStage.READ_LIB) return false
        if (hasDeclarationCompletionFailure) return false
        if (resolvingParentTypes) {
            LogProcessor.error("Cyclic inheritance while resolving parents of $namespaceID")
            return false
        }
        val callerTemplate = currTemplate
        val callerFunction = Function.currFunction
        resolvingParentTypes = true
        try {
            val file = restoreDeclarationEnvironment()
            val restoredParentTypes = hasPendingParentTypes || structuredParentsPending
            val resolve = {
                bindTemplateParents(restoredParentTypes, structuredParentResolver, pendingParentTypes) {
                    pendingParentTypes.clear()
                    structuredParentsPending = false
                    structuredParentChanged?.invoke()
                }
            }
            return if (file == null) resolve() else file.withDeclarationContext(resolve)
        } finally {
            resolvingParentTypes = false
            currTemplate = callerTemplate
            Function.currFunction = callerFunction
        }
    }

    /**
     * 构造函数
     */
    var constructors: ArrayList<DataTemplateConstructor> = ArrayList()

    /** Factories belong to this declaration; data inheritance never copies them. */
    val factories: List<top.mcfpp.model.function.TemplateFactory>
        get() {
            top.mcfpp.model.function.TemplateFactories.ensureImplicit(this)
            return scope.functions["new"].orEmpty().filterIsInstance<top.mcfpp.model.function.TemplateFactory>()
        }

    fun resolveFactory(arguments: List<Var<*>>): ParameterMatcher.TypeSelection =
        ParameterMatcher.selectFactory(factories, arguments)

    private val reference: ArrayList<DataTemplate> = ArrayList()

    var alwaysDynamic: Boolean = false

    /** Entity templates keep template members and world-entity members separate. */
    var isEntityTemplate: Boolean = false

    /**
     * 调用构造函数之前对成员进行初始化的部分
     */
    val preInit = LinkedHashMap<String, mcfppParser.ExpressionContext>()

    data class DeferredFieldDeclaration(
        val context: mcfppParser.TemplateFieldDeclarationContext,
        val access: Member.AccessModifier,
        val annotations: MutableList<top.mcfpp.model.annotation.Annotation> = arrayListOf()
    )

    /** Source declarations awaiting pure type binding, or the actual object initializer. */
    @Transient
    val deferredFields = LinkedHashMap<String, DeferredFieldDeclaration>()

    @Transient
    val pendingFieldAnnotations = LinkedHashMap<String, MutableList<top.mcfpp.model.annotation.Annotation>>()

    @Transient
    val pendingDeclarationAnnotations = arrayListOf<top.mcfpp.model.annotation.Annotation>()

    /**
     * Compiler-whitelisted annotation metadata produced by declaration processors.
     *
     * These facts are deliberately kept apart from [annotations]: generated metadata is visible in
     * later read-only declaration views but is never replayed through the legacy annotation
     * protocol (and therefore never invokes a processor again). The declaration journal captures
     * this list so an atomic generated batch can roll back partially published metadata too.
     */
    @Transient
    private val generatedDeclarationMetadata = arrayListOf<top.mcfpp.mni.api.AnnotationView>()

    internal fun declarationMetadata(): List<top.mcfpp.mni.api.AnnotationView> = java.util.Collections.unmodifiableList(ArrayList(generatedDeclarationMetadata))

    /** Publication is journaled; repeatable metadata may add another fact with the same name. */
    internal fun publishGeneratedMetadata(annotation: top.mcfpp.mni.api.AnnotationView, repeatable: Boolean): Boolean {
        if (!hasCompletedDeclaration) return false
        if (!repeatable &&
            (
                annotations.any {
                    it.identifier == annotation.name() || "${it.namespace}:${it.identifier}" == annotation.name()
                } ||
                    generatedDeclarationMetadata.any { it.name() == annotation.name() }
                )
        ) return false
        generatedDeclarationMetadata.add(annotation)
        return true
    }

    /** Apply source annotations after inheritance and inferred fields have their canonical declarations. */
    internal fun applyDeclarationAnnotations() = applyTemplateAnnotations()

    var companionObject: DataTemplate? = null

    var isAbstract = false

    var isFinal = false

    /** Positive evidence belongs to this actual instance, not its presence in a specialization map. */
    internal enum class DeclarationCompletionPhase { UNREQUESTED, PENDING, COMPLETE, FAILED }
    @Transient private var declarationCompletionGeneration = 0L
    @Transient private var declarationCompletionPhase = DeclarationCompletionPhase.UNREQUESTED
    // A failed mutating stage may have consumed pending annotations already. Requeueing or
    // resetting a diagnostic counter cannot make those partially applied effects valid.
    @Transient private var declarationCompletionPoisoned = false

    internal val hasCompletedDeclaration: Boolean
        get() = declarationCompletionPhase == DeclarationCompletionPhase.COMPLETE

    internal val hasDeferredLibraryMembers: Boolean get() = scope.deferredMembers?.isDeferred == true

    internal fun deferLibraryMembers(loader: DeferredLibraryMembers) {
        check(structuredMemberState == null)
        structuredMemberState = loader
        scope.deferredMembers = loader
    }

    internal val hasDeclarationCompletionFailure: Boolean
        get() = declarationCompletionPoisoned

    /** Read the same validated raw slots as a checkpoint, without retaining its restore actions. */
    internal fun preparationFacts(): DeclarationPreparationFacts {
        check(
            javaClass in setOf(
                DataTemplate::class.java,
                TypeDataTemplate::class.java,
                UnsolvedTemplate::class.java,
                UnsolvedObjectTemplate::class.java,
                ObjectDataTemplate::class.java,
                GenericDataTemplate::class.java,
                GenericObjectDataTemplate::class.java,
                CompiledGenericDataTemplate::class.java,
                CompiledGenericObjectDataTemplate::class.java,
                UnionDataTemplate::class.java
            )
        ) {
            "Cannot read preparation facts for template shape ${javaClass.name}"
        }
        return checkpointDeclarationState().preparationFacts
    }

    /** Record only new failures of this owner's actual mutating stage, including pre-barrier work. */
    internal fun <T> declarationCompletionStage(action: () -> T): T {
        beginDeclarationCompletion()
        val errorsBefore = Project.errorCount
        var returnedNormally = false
        try {
            val result = action()
            returnedNormally = true
            return result
        } finally {
            if (!returnedNormally || Project.errorCount > errorsBefore) {
                declarationCompletionPoisoned = true
                declarationCompletionPhase = DeclarationCompletionPhase.FAILED
            }
        }
    }

    /** Every explicit request invalidates any earlier proof before it enters the pending queue. */
    internal fun requestDeclarationCompletion() {
        declarationCompletionGeneration++
        declarationCompletionPhase = DeclarationCompletionPhase.PENDING
    }

    internal fun beginDeclarationCompletion(): Long {
        if (declarationCompletionPhase != DeclarationCompletionPhase.PENDING) requestDeclarationCompletion()
        return declarationCompletionGeneration
    }

    internal fun canCompleteDeclaration(generation: Long): Boolean = generation == declarationCompletionGeneration &&
        !declarationCompletionPoisoned &&
        ((this as? CompiledGenericDataTemplate)?.originTemplate?.hasDeclarationCompletionFailure != true) &&
        pendingParentTypes.isEmpty() &&
        !structuredParentsPending &&
        declaredFieldBindings.isEmpty() &&
        deferredFields.isEmpty() &&
        pendingFieldAnnotations.isEmpty() &&
        pendingDeclarationAnnotations.isEmpty() &&
        fieldLayoutDiagnostics.isEmpty()

    /** Only the real declaration barrier calls this, after all of its stages have returned. */
    internal fun finishDeclarationCompletion(generation: Long, successful: Boolean) {
        if (generation != declarationCompletionGeneration) return
        declarationCompletionPhase = if (successful && canCompleteDeclaration(generation)) DeclarationCompletionPhase.COMPLETE
        else DeclarationCompletionPhase.FAILED
    }

    /**
     * 获取这个容器中变量应该拥有的前缀
     * @return 其中的变量将会添加的前缀
     */
    override val prefix: String
        get() = namespace + "_template_" + identifier + "_"

    @Suppress("ConvertSecondaryConstructorToPrimary")
    constructor(identifier: String, namespace: String = Project.currNamespace) {
        this.identifier = identifier
        scope = CompoundDataScope(ArrayList())
        this.namespace = namespace
    }

    /**
     * 获取这个类对于的classType
     */
    protected override val sourceNominalIdentity: TypeId
        get() = TypeId.Declaration(
            when {
                this is ObjectCompoundData -> "object"
                else -> "template"
            },
            namespace,
            identifier
        )

    override fun getType(): MCFPPDataTemplateType = buildTemplateType(buildingTypes)

    /**
     * 检查给定复合标签是否符合此数据模板
     * @param compoundTag 给定的复合标签
     * @return 返回值
     */
    fun checkCompoundStruct(compoundTag: CompoundTag) : Boolean {
        for (member in scope.allVars.filter { !it.isStatic }) {
            if (!compoundTag.containsKey(member.identifier)) return false
            if (!member.type.checkNBTType(compoundTag[member.identifier]!!)) return false
        }
        return true
    }

    fun checkDictionaryStruct(dict: Map<String, Var<*>>) : Boolean {
        for (member in scope.allVars.filter { !it.nullable && !it.isStatic }) {
            if (!dict.containsKey(member.identifier)) return false
            if (!dict[member.identifier]!!.type.isSubOf(member.type)) return false
        }
        return true
    }

    override fun isSubOf(compoundData: CompoundData): Boolean {
        if (compoundData.inheritanceIdentity == baseDataTemplate.inheritanceIdentity) return true
        return super.isSubOf(compoundData)
    }

    /**
     * 向这个类中添加一个成员
     * @param member 要添加的成员
     */
    override fun addMember(member: Member): Boolean {
        return when (member) {
            is DataTemplateConstructor -> {
                if (this.isAbstract && !isEntityTemplate) {
                    LogProcessor.error("Abstract DataTemplate Constructor")
                    return false
                }
                if (constructors.contains(member)) {
                    return false
                } else {
                    constructors.add(member)
                    return true
                }
            }
            is Function -> {
                // Retain abstract declarations so the complete obligation view can reject
                // an invalid concrete type instead of silently losing its missing slot.
                scope.addFunction(member, false)
            }
            is Var<*> -> {
                if (member is DataTemplateObject) {
                    if (ifInfinitiveReference(member.templateType)) {
                        LogProcessor.error("Infinitive reference: ${member.templateType.identifier} -> ${this.identifier}")
                        return scope.putVar(member.identifier, UnknownVar(member.identifier))
                    }
                }
                val added = scope.putVar(member.identifier, member)
                if (added) fieldLayout.validateAddedField(member)
                added
            }
            is Property -> {
                val added = scope.putProperty(member.identifier, member)
                val field = scope.getVar(member.identifier)
                if (added && field != null && field.declaredParentTemplate === this) declaredFieldBindings.remove(member.identifier)?.forEach { it(field) }
                added
            }
            else -> {
                throw IllegalArgumentException("")
            }
        }
    }

    override fun getAccess(compoundData: CompoundData): Member.AccessModifier {
        if (companionObject === compoundData || (compoundData as? DataTemplate)?.companionObject === this)
            return Member.AccessModifier.PRIVATE
        return super.getAccess(compoundData)
    }

    /** FieldInfo restores inherited members as part of the declaration's saved scope. */
    @Transient internal var restoredFlattenedFields = false

    @Transient private val fieldLayoutDiagnostics = hashSetOf<String>()
    @Transient private val fieldLayout = TemplateFieldLayout(this, fieldLayoutDiagnostics, inheritedAccessorBindings)

    /** Declaration effects only: no initializer, runtime value, or annotation invocation. */
    internal class CompletedInheritedField(
        val origin: TypeId,
        field: Var<*>,
        property: Property?
    ) {
        val field: Var<*> = field.type.buildUnConcrete(field.identifier).also {
            Property.copyFieldMetadata(field, it)
            it.declaredParentTemplate = null
        }
        val property: Property? = property?.let { copyProperty(it) }?.also {
            it.parent = null
            it.declaredParentTemplate = null
        }
        internal fun detached() = CompletedInheritedField(origin, field, property)

        companion object {
            /** Wrappers are mutable receiver metadata; only canonical declarations may be shared. */
            internal fun copyProperty(property: Property, resolve: (Function) -> Function = { it }): Property =
                copyInheritedProperty(property, resolve)
        }
    }

    /** Capture effective inherited metadata without turning its field into a local declaration. */
    internal fun completedInheritedFields(): List<CompletedInheritedField> = fieldLayout.completedInheritedFields()

    /** Register detached, already-completed effects; layout will validate their canonical slots. */
    internal fun restoreInheritedFields(fields: List<CompletedInheritedField>) = fieldLayout.restoreInheritedFields(fields)

    /** Publish field adapters only after every nominal operand has its completed declaration view. */
    internal fun normalizeDeclarationFieldTypes() = fieldLayout.normalizeDeclarationFieldTypes()

    fun flatExtends(): CompoundData = fieldLayout.flatExtends()

    @Transient private val inheritanceContractDiagnostics = hashSetOf<String>()

    /** Private completion relations only; published entities are roots for the composing deep journal. */
    internal class DeclarationStateCheckpoint internal constructor(
        elements: List<Any>,
        private val restoreState: () -> Unit,
        private val recapture: () -> DeclarationStateCheckpoint,
        val preparationFacts: DeclarationPreparationFacts
    ) {
        val elements: List<Any> = java.util.Collections.unmodifiableList(ArrayList(elements))
        fun restore() = restoreState()
        fun captureCurrent(): DeclarationStateCheckpoint = recapture()
    }

    internal open fun checkpointDeclarationState(): DeclarationStateCheckpoint = captureDeclarationState(emptyList(), emptyList(), java.util.IdentityHashMap())

    private fun captureDeclarationState(
        retained: List<(TemplatePrivateCapture) -> Unit>,
        previous: List<Any>,
        oldScopes: java.util.IdentityHashMap<CompoundDataScope, CompoundDataScope.JournalSnapshot>
    ): DeclarationStateCheckpoint {
        val graph = TemplatePrivateCapture(previous)
        val restoreIdentity = checkpointSessionIdentity()
        val savedIdentity = sessionIdentity
        val savedFile = declarationFile
        val savedEnvironment = declarationEnvironment
        val savedScope = scope
        val savedConstructors = constructors
        val savedRestored = restoredFlattenedFields
        val savedCompletionGeneration = declarationCompletionGeneration
        val savedCompletionPhase = declarationCompletionPhase
        val savedCompletionPoisoned = declarationCompletionPoisoned
        val savedResolvingParents = resolvingParentTypes
        val savedRestoredParentTypes = hasRestoredParentTypes
        val savedParentResolver = structuredParentResolver
        val savedParentGuard = structuredParentGuard
        val savedParentChanged = structuredParentChanged
        val savedStructuredPending = structuredParentsPending
        val savedDeclaredFields = declaredFieldBindings.mapValues { it.value to ArrayList(it.value) }
        val savedAccessorBindings = LinkedHashMap(inheritedAccessorBindings)
        val savedMemberState = structuredMemberState
        val restoreMemberState = savedMemberState?.checkpoint()
        val declaredFieldFacts = RawPreparationFact.row(*declaredFieldBindings.map { (name, actions) ->
            RawPreparationFact.row(RawPreparationFact.scalar(name), RawPreparationFact.row(*actions.map { RawPreparationFact.identity(it) }.toTypedArray()))
        }.toTypedArray())
        val accessorFacts = RawPreparationFact.row(*inheritedAccessorBindings.map { (name, action) ->
            RawPreparationFact.row(RawPreparationFact.scalar(name), RawPreparationFact.identity(action))
        }.toTypedArray())
        val savedGeneratedMetadata = ArrayList(generatedDeclarationMetadata)
        val scopes = java.util.IdentityHashMap<CompoundDataScope, CompoundDataScope.JournalSnapshot>().apply {
            oldScopes.forEach { (scope, snapshot) -> put(scope, snapshot.captureCurrent()) }
            if (!containsKey(savedScope)) put(savedScope, savedScope.checkpointRelations())
        }
        graph.list(pendingParentTypes, TemplatePrivateCapture.ListRole.TYPE_IDS) { g, value -> g.element(value as TypeId) }
        graph.list(reference, TemplatePrivateCapture.ListRole.REFERENCES) { g, value -> g.element(value as DataTemplate) }
        fieldLayout.capture(graph, inheritanceContractDiagnostics)
        graph.stringMap(preInit, TemplatePrivateCapture.MapRole.INITIALIZERS) { g, value ->
            check(value is mcfppParser.ExpressionContext)
            g.element(value)
        }
        graph.stringMap(deferredFields, TemplatePrivateCapture.MapRole.DEFERRED_FIELDS) { g, value ->
            val field = value as DeferredFieldDeclaration
            g.element(field)
            g.element(field.context)
            g.list(field.annotations, TemplatePrivateCapture.ListRole.ANNOTATIONS) { nested, item -> nested.element(item as top.mcfpp.model.annotation.Annotation) }
        }
        graph.stringMap(pendingFieldAnnotations, TemplatePrivateCapture.MapRole.PENDING_ANNOTATIONS) { g, value ->
            g.list(value as List<*>, TemplatePrivateCapture.ListRole.ANNOTATIONS) { nested, item -> nested.element(item as top.mcfpp.model.annotation.Annotation) }
        }
        graph.list(pendingDeclarationAnnotations, TemplatePrivateCapture.ListRole.ANNOTATIONS) { g, value -> g.element(value as top.mcfpp.model.annotation.Annotation) }
        graph.list(savedConstructors, TemplatePrivateCapture.ListRole.CONSTRUCTORS) { g, value ->
            check(value is DataTemplateConstructor) { "Template checkpoint found an invalid constructor" }
            g.element(value)
        }
        savedEnvironment?.let { environment ->
            graph.element(environment)
            graph.stringMap(environment.imports, TemplatePrivateCapture.MapRole.IMPORTS) { _, value -> check(value is String) }
        }
        savedFile?.let(graph::element)
        // Capture only the current declaration's relations. Retained, disconnected roots below
        // belong to rollback, not to the declaration domain being compared by a new request.
        val preparationFacts = DeclarationPreparationFacts(
            this,
            linkedMapOf(
                "completion.generation" to RawPreparationFact.scalar(savedCompletionGeneration),
                "nominal.session" to (savedIdentity?.let { RawPreparationFact.closed(it) } ?: RawPreparationFact.scalar(null)),
                "completion.phase" to RawPreparationFact.scalar(savedCompletionPhase.name),
                "completion.poisoned" to RawPreparationFact.scalar(savedCompletionPoisoned),
                "parents.resolving" to RawPreparationFact.scalar(savedResolvingParents),
                "parents.restored" to RawPreparationFact.scalar(savedRestoredParentTypes),
                "parents.structured" to RawPreparationFact.identity(savedParentResolver),
                "parents.guard" to RawPreparationFact.identity(savedParentGuard),
                "parents.changed" to RawPreparationFact.identity(savedParentChanged),
                "parents.structuredPending" to RawPreparationFact.scalar(savedStructuredPending),
                "fields.bindings" to declaredFieldFacts,
                "accessors.bindings" to accessorFacts,
                "members.binding" to RawPreparationFact.identity(savedMemberState),
                "members.state" to (savedMemberState?.preparationFacts() ?: RawPreparationFact.scalar(null)),
                "layout.restored" to RawPreparationFact.scalar(savedRestored),
                "scope" to RawPreparationFact.identity(savedScope),
                "file" to RawPreparationFact.identity(savedFile),
                "environment" to RawPreparationFact.identity(savedEnvironment),
                "relations" to graph.preparationRelations()
            )
        )
        for (snapshot in scopes.values) {
            val elements = snapshot.elements
            elements.variables.forEach(graph::variable)
            elements.types.forEach(graph::element)
            elements.properties.forEach(graph::property)
            elements.functions.forEach(graph::element)
            elements.parents.forEach(graph::element)
            elements.originOwners.forEach(graph::element)
        }
        retained.forEach { it(graph) }
        return DeclarationStateCheckpoint(graph.elements, {
            restoreIdentity()
            declarationFile = savedFile
            declarationEnvironment = savedEnvironment
            scope = savedScope
            constructors = savedConstructors
            restoredFlattenedFields = savedRestored
            declarationCompletionGeneration = savedCompletionGeneration
            declarationCompletionPhase = savedCompletionPhase
            declarationCompletionPoisoned = savedCompletionPoisoned
            resolvingParentTypes = savedResolvingParents
            hasRestoredParentTypes = savedRestoredParentTypes
            structuredParentResolver = savedParentResolver
            structuredParentGuard = savedParentGuard
            structuredParentChanged = savedParentChanged
            structuredParentsPending = savedStructuredPending
            declaredFieldBindings.clear()
            savedDeclaredFields.forEach { (name, saved) -> saved.first.clear(); saved.first.addAll(saved.second); declaredFieldBindings[name] = saved.first }
            inheritedAccessorBindings.clear(); inheritedAccessorBindings.putAll(savedAccessorBindings)
            structuredMemberState = savedMemberState
            generatedDeclarationMetadata.clear()
            generatedDeclarationMetadata.addAll(savedGeneratedMetadata)
            graph.restore()
            scopes.values.forEach { it.restore() }
            restoreMemberState?.invoke()
        }, {
            captureDeclarationState(graph.roots, graph.elements, scopes)
        }, preparationFacts)
    }

    /** A generated receiver function may share a signature with a different receiver's function. */
    internal fun generatedMethodSlotConflict(function: Function): Function? {
        if (function.owner !== this || function.isStatic || function.ownerType != Function.Companion.OwnerType.TEMPLATE)
            return function
        return scope.functions[function.identifier].orEmpty().firstOrNull {
            ParameterMatcher.sameSignature(it, function)
        }
    }

    /** Only a new, permitted instance-member slot may enter the completed declaration. */
    internal fun publishGeneratedMethod(function: Function): Boolean {
        if (function.owner !== this || function.isStatic || function.ownerType != Function.Companion.OwnerType.TEMPLATE)
            return false
        if (function.isAbstract || function.isOverride) return false
        if (scope.functions[function.identifier].orEmpty().any { ParameterMatcher.sameSignature(it, function) })
            return false
        return scope.addFunction(function, false)
    }

    /** Recompute after signature completion; only diagnostics are deduplicated, never validity. */
    internal fun validateInheritance(): Boolean = validateTemplateContract(inheritanceContractDiagnostics)

    internal fun canInstantiate(): Boolean = checkTemplateInstantiation(inheritanceContractDiagnostics)

    //TODO 不能正常检测循环引用
    fun ifInfinitiveReference(template: DataTemplate): Boolean {
        return template == this && reference.any { it == template || it.ifInfinitiveReference(template) }
    }

    fun resolveConstructor(arguments: List<Var<*>>): ParameterMatcher.TypeSelection = if (canInstantiate()) ParameterMatcher.selectConstructor(constructors, arguments)
    else ParameterMatcher.TypeSelection.Missing

    companion object {

        private val buildingTypes = ThreadLocal<java.util.IdentityHashMap<DataTemplate, MCFPPDataTemplateType>>()

        var currTemplate: DataTemplate?
            get() = CompilationSession.currentState.currentTemplate
            set(value) { CompilationSession.currentState.currentTemplate = value }

        val baseDataTemplate: DataTemplate get() = compilerBuiltin(this) {
            DataTemplate("DataObject","mcfpp.lang").apply {
                extends(MCFPPBaseType.Object.instanceData)
                //在GlobalField中注册和获取函数
            }
        }

        @Suppress("UNCHECKED_CAST")
        @JvmStatic
        fun <T: Var<*>> getField(obj: DataTemplateObject, identifier: String): T? {
            return obj.getMemberVar(identifier, Member.AccessModifier.PUBLIC).first as T?
        }

        @JvmStatic
        fun assignField(obj: DataTemplateObject, identifier: String, v: Var<*>) {
            val member = getField(obj, identifier)!!
            member.replacedBy(member.assignedBy(v))
        }

        @JvmStatic
        fun isInstance(obj: DataTemplateObject, template: DataTemplate): Boolean {
            return obj.templateType.isSubOf(template)
        }

        @JvmStatic
        fun isInstance(obj: DataTemplateObject, namespace: String?, templateID: String): Boolean {
            return isInstance(obj, GlobalScope.getTemplate(namespace, templateID)!!)
        }
    }
}
