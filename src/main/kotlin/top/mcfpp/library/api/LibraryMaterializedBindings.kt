package top.mcfpp.library.api

import top.mcfpp.analysis.StructuredNameBinding
import top.mcfpp.analysis.StructuredSessionBindings
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.model.annotation.Annotation
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.library.compiler.*
import top.mcfpp.library.format.*
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import top.mcfpp.model.compound.*
import top.mcfpp.model.Member
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.type.*
import top.mcfpp.util.NBTUtil.toJava
import java.util.IdentityHashMap

internal class MaterializedBindings(
    private val importUnit: ImportedUnit,
    val owner: DeclarationId,
    val target: CompiledGenericDataTemplate,
) :
    StructuredSessionBindings by importUnit, StatementProjectionBindings by importUnit, StructuredFunctionSignatures, StructuredTemplateMemberState {
    val members = linkedMapOf<DeclarationId, Any>()
    private val formals = linkedMapOf<DeclarationId, FunctionParam>()
    private var memberProjection: ProjectedSyntax? = null
    private var recipesScheduled = false
    private var pendingMemberBindings = 0
    init { target.structuredMemberState = this }
    private val record get() = importUnit.model.declarations.declaration(owner) as CompoundDeclaration
    private var copiedAnnotations: Map<AnnotationId, Annotation>? = null
    private val copies: Map<AnnotationId, Annotation> get() = copiedAnnotations ?: run {
        val originals = importUnit.model.annotations.indices.map { importUnit.restoredAnnotations.annotation(AnnotationId(it + 1L)) }
        val copied = importUnit.annotationCloner.clone(originals)
        copied.annotations.mapIndexed { index, value ->
            importUnit.annotationPhases[value] = importUnit.annotationCloner.phase(value)
            AnnotationId(index + 1L) to value
        }.toMap().also { copiedAnnotations = it }
    }
    override fun preparationFacts(): RawPreparationFact = RawPreparationFact.row(
        RawPreparationFact.scalar(pendingMemberBindings), RawPreparationFact.scalar(recipesScheduled), RawPreparationFact.identity(memberProjection),
        RawPreparationFact.row(*members.map { (id, value) -> RawPreparationFact.row(RawPreparationFact.scalar(id.value), RawPreparationFact.identity(value)) }.toTypedArray())
    )
    override fun checkpoint(): () -> Unit {
        val savedMembers = LinkedHashMap(members); val savedFormals = LinkedHashMap(formals)
        val savedProjection = memberProjection; val savedRecipes = recipesScheduled; val savedPending = pendingMemberBindings
        val savedCopies = copiedAnnotations
        val admission = top.mcfpp.model.annotation.AnnotationAdmission()
        val annotationStates = savedCopies?.values?.map { it.checkpointDeclarationState(admission) }.orEmpty()
        val phases = IdentityHashMap<Annotation, AnnotationPhase?>().apply { savedCopies?.values?.forEach { put(it, importUnit.annotationPhases[it]) } }
        return {
            members.clear(); members.putAll(savedMembers); formals.clear(); formals.putAll(savedFormals)
            memberProjection = savedProjection; recipesScheduled = savedRecipes; pendingMemberBindings = savedPending
            copiedAnnotations?.values?.forEach { importUnit.annotationPhases.remove(it) }
            copiedAnnotations = savedCopies
            phases.forEach { (annotation, phase) -> if (phase != null) importUnit.annotationPhases[annotation] = phase }
            annotationStates.forEach { it.restore() }
        }
    }
    private fun afterField(name: String, bind: (Var<*>) -> Unit) {
        pendingMemberBindings++
        target.whenDeclaredFieldReady(name) { field ->
            importUnit.session.repository.requireOpen()
            bind(field)
            pendingMemberBindings--
            scheduleRecipes()
        }
    }
    fun facts(): Map<DeclarationId, ClosedReadonlyBinding> = record.readonly.associateWith { id ->
        importUnit.closed(requireNotNull(target.scope.getVar(importUnit.name(id))))
    }
    fun copyAnnotations(recorded: List<Annotation>): TemplateAnnotationClone {
        val values = recorded.map { copies.getValue(importUnit.annotationIds.getValue(it)) }
        return TemplateAnnotationClone(values, values.filter { importUnit.annotationCloner.phase(it) == AnnotationPhase.PENDING })
    }
    override fun name(use: NameUse, role: NameRole): ProjectedName {
        val targetReference = when (use) { is NameUse.Local -> DeclarationReference.Local(use.target); is NameUse.Declaration -> use.target; else -> null }
        if (targetReference != null) {
            val (unit, id) = importUnit.session.resolve(importUnit, targetReference)
            if (unit === importUnit && (id in members || id in record.readonly || id == owner))
                return ProjectedName(importUnit.name(id), binding = declaration(targetReference))
        }
        if (use is NameUse.Lookup && use.candidates.isNotEmpty()) {
            val values = use.candidates.map(::declaration)
            if (values.all { it is StructuredNameBinding.Functions }) return ProjectedName(use.name, use.namespace,
                StructuredNameBinding.Functions(values.flatMap { (it as StructuredNameBinding.Functions).candidates }))
        }
        return importUnit.name(use, role)
    }
    override fun declaration(reference: DeclarationReference): StructuredNameBinding {
        if (reference is DeclarationReference.Local) {
            val id = reference.target
            if (id == owner) return StructuredNameBinding.Type(target.getType())
            val value = members[id]
            if (value is Function) return StructuredNameBinding.Functions(listOf(value))
            if (value is Var<*>) return StructuredNameBinding.Value { frame ->
                if (frame.accessorField == value.identifier) frame.scope.getVar("field")
                else (frame.scope.getVar("this") as? DataTemplateObject)?.getMemberVar(value.identifier, Member.AccessModifier.PRIVATE)?.candidate
                    ?: value
            }
        }
        return importUnit.declaration(reference)
    }
    override fun local(declaration: DeclarationId, frame: Function): Var<*>? =
        if (declaration in record.readonly) target.scope.getVar(importUnit.name(declaration))
        else formals[declaration]?.let { frame.scope.getVar(it.identifier) } ?: importUnit.local(declaration, frame)
    override fun formal(declaration: DeclarationId): FunctionParam? = importUnit.activeFormal(declaration) ?: formals[declaration] ?: importUnit.formal(declaration)
    override fun type(reference: TypeRef): Any = try { importUnit.resolveType(reference, null, facts()) } catch (_: DeclarationBinding.Failure) { importUnit.types.type(reference) }
    override fun boundType(reference: TypeRef, frame: Function) = importUnit.resolveType(reference, frame, facts())
    override fun dependentType(syntax: TypeSyntax, frame: Function) = importUnit.resolveTypeNode(syntax, frame, facts())
    override fun dependentType(type: MCFPPType, frame: Function): MCFPPType? = importUnit.dependentTypes[type.typeId]?.let { importUnit.resolveTypeNode(importUnit.model.syntax.node(it.syntax) as TypeSyntax, frame, facts()) }
    override fun declaredType(type: MCFPPType, function: Function, readonly: Map<String, ClosedReadonlyBinding>): MCFPPType? {
        val all = facts() + formals.filterValues { it.function === function }.mapNotNull { (id, formal) -> readonly[formal.identifier]?.let { id to it } }.toMap()
        importUnit.dependentTypes[type.typeId]?.let { return importUnit.resolveTypeNode(importUnit.model.syntax.node(it.syntax) as TypeSyntax, function, all) }
        val id = importUnit.parameterViews.entries.firstOrNull { it.value.typeId == type.typeId }?.key ?: return null
        val value = all[id] ?: return function.scope.getType(importUnit.name(id))?.takeUnless { it is MCFPPGenericParamType }
        val payload = if (value.value is CompilerValue.Typed) value.value.payload else value.value
        val actual = (payload as? CompilerValue.TypeValue)?.id ?: return null
        return value.descriptors[actual] ?: MCFPPType.resolveTypeId(actual)
    }

    private fun attach(id: DeclarationId, value: Any) {
        val declaration = importUnit.model.declarations.declaration(id)
        importUnit.applyMetadata(declaration, value)
        if (value is Function) value.structuredSignatureBindings = importUnit.guardedSignatures(this@MaterializedBindings)
        when (value) {
            is Function -> { importUnit.session.rememberType(value.returnType); value.normalParams.forEach { importUnit.session.rememberType(it.type) } }
            is Var<*> -> importUnit.session.rememberType(value.type)
        }
        if (!importUnit.annotationsReady) return
        val annotations = declaration.common.annotations.map { copies.getValue(it) }
        when (value) {
            is Function -> { value.annotations.clear(); value.annotations.addAll(annotations) }
            is Var<*> -> { value.annotations.clear(); value.annotations.addAll(annotations) }
        }
        annotations.filter { importUnit.annotationCloner.phase(it) == AnnotationPhase.PENDING }.forEach { annotation ->
            val apply = {
                when (value) { is Function -> annotation.on(value); is Var<*> -> annotation.on(value) }
                importUnit.completeAnnotation(annotation)
            }
            if (importUnit.session.state == LibraryImportState.COMMITTED) apply() else importUnit.pendingAnnotations.add(apply)
        }
    }
    fun attachAnnotations() {
        members.toMap().forEach { (id, value) -> attach(id, value) }
        scheduleRecipes()
    }
    private fun scheduleRecipes() {
        if (!importUnit.annotationsReady || memberProjection == null || recipesScheduled || pendingMemberBindings != 0) return
        recipesScheduled = true
        val apply = {
            val root = importUnit.model.syntax.nodes.filterIsInstance<TemplateBody>().single { importUnit.model.syntax.scope(it.scope).owner == owner }
            root.members.filterIsInstance<TemplateMember.AnnotationConstruction>().forEach { recipe ->
                val (providerUnit, providerId) = importUnit.session.resolve(importUnit, recipe.provider)
                val binding = (providerUnit.model.declarations.declaration(providerId) as AnnotationProviderDeclaration).binding
                val provider = NativeDeclarations.restoreAnnotationProvider(binding, importUnit.session.managed)
                val arguments = recipe.arguments.map { expression -> requireNotNull(importUnit.evaluate(expression, null, facts()).constant) { "Annotation recipe arguments must be importUnit.closed" } }
                val values = ArrayList(arguments.map { requireNotNull(annotationValue(it)) { "Unsupported annotation constructor argument" } })
                val annotation = requireNotNull(Annotation.build(provider, values)) { "Cannot construct annotation recipe ${binding.ownerClass}" }
                annotation.recordCompilerArguments(arguments)
                recipe.targets.forEach { id ->
                    when (val value = members[id] ?: if (id == owner) target else error("Annotation recipe target is not materialized: $id")) {
                        is Function -> { value.annotations.add(annotation); annotation.on(value) }
                        is Var<*> -> { value.annotations.add(annotation); annotation.on(value) }
                        is DataTemplate -> { value.annotations.add(annotation); annotation.on(value) }
                        is FunctionParam -> requireNotNull(value.function.scope.getVar(value.identifier)).let { it.annotations.add(annotation); annotation.on(it) }
                        else -> error("Unsupported annotation recipe target: $id")
                    }
                }
                importUnit.completeAnnotation(annotation)
            }
        }
        if (importUnit.session.state == LibraryImportState.COMMITTED) apply() else importUnit.pendingAnnotations.add(apply)
    }
    private fun annotationValue(value: CompilerValue): Any? = when (value) {
        is CompilerValue.Typed -> when (val payload = value.payload) {
            is CompilerValue.Integral -> when (value.type) {
                MCFPPNBTType.Byte.typeId -> payload.value.toByte(); MCFPPNBTType.Short.typeId -> payload.value.toShort()
                MCFPPBaseType.Int.typeId -> payload.value.toInt(); else -> payload.value
            }
            else -> annotationValue(payload)
        }
        is CompilerValue.Text -> value.value; is CompilerValue.Bool -> value.value
        is CompilerValue.Integral -> value.value; is CompilerValue.FloatBits -> Float.fromBits(value.bits)
        is CompilerValue.DoubleBits -> Double.fromBits(value.bits)
        is CompilerValue.Nbt -> top.mcfpp.nbt.tags.Tag.toNBT(value.snbt).toJava()
        is CompilerValue.Sequence -> value.elements.map { annotationValue(it) }
        is CompilerValue.Record -> value.fields.mapValues { annotationValue(it.value) }
        else -> null
    }

    private fun bindFunction(id: DeclarationId, function: Function, projection: ProjectedSyntax) {
        val declaration = importUnit.model.declarations.declaration(id)
        members[id] = function
        val ids = when (declaration) { is FunctionDeclaration -> declaration.readonly + declaration.normal + declaration.contexts; is ConstructorDeclaration -> declaration.normal; else -> error("Not a callable") }
        val actual = (function as? top.mcfpp.model.Generic<*>)?.readOnlyParams.orEmpty() + (function as? NativeFunction)?.readOnlyParams.orEmpty() + function.normalParams + function.contextParams
        require(ids.size == actual.size) { "Materialized signature differs from D$id" }
        ids.zip(actual).forEach { (parameterId, parameter) ->
            val value = importUnit.model.declarations.declaration(parameterId) as ValueDeclaration
            parameter.type = importUnit.resolveType(requireNotNull(value.type), function, facts())
            parameter.defaultBodyHandle = value.defaultBody?.let { importUnit.session.repository.handle(projection.handle.library, it) }
            formals[parameterId] = parameter; members[parameterId] = parameter
            if (value.role == ValueRole.READONLY_PARAMETER && parameter.type == MCFPPConcreteType.Type)
                function.scope.putType(parameter.identifier, importUnit.parameterViews.getValue(parameterId), true)
            attach(parameterId, parameter)
        }
        function.ast = null
        val body = when (declaration) { is FunctionDeclaration -> declaration.body; is ConstructorDeclaration -> declaration.body; else -> null }
        function.bodyHandle = body?.let { importUnit.session.repository.handle(projection.handle.library, it) }
        if (declaration is FunctionDeclaration) {
            function.returnType = if (function is TemplateFactory) function.template.getType()
                else declaration.result?.let { importUnit.resolveType(it, function, facts()) } ?: MCFPPPrivateType.Void
            function.typePredicate = declaration.typePredicate?.let {
                FunctionTypePredicate(it.parameter, importUnit.resolveType(it.target, function, facts()))
            }
        }
        attach(id, function)
    }

    private fun restoreFunction(id: DeclarationId, projection: ProjectedSyntax): Function {
        val declaration = importUnit.model.declarations.declaration(id) as FunctionDeclaration
        val head = FunctionDeclarations.restoreHead(id, declaration.copy(common = declaration.common.copy(annotations = emptyList())),
            { importUnit.model.declarations.declaration(it) as ValueDeclaration }, object : FunctionRestoreBindings {
                override fun type(reference: TypeRef) = importUnit.resolveType(reference, null, facts())
                override fun constant(reference: ConstantRef) = importUnit.restoredConstant(reference)
                override fun environment(reference: EnvironmentId) = importUnit.files.getValue(reference)
                override fun owner(reference: DeclarationId): CompoundData? = target
                override fun nativeMethod(binding: NativeBinding) = importUnit.nativeMethod(binding)
            })
        bindFunction(id, head.function, projection)
        return head.function
    }

    fun bindMembers(projection: ProjectedSyntax) {
        importUnit.session.rememberType(target.getType())
        memberProjection = projection
        val root = projection.context as top.mcfpp.antlr.mcfppParser.TemplateBodyContext
        root.templateMemberDeclaration().forEach { site ->
            val id = projection.declaration(site) ?: return@forEach
            val declaration = importUnit.model.declarations.declaration(id)
            when (declaration) {
                is ValueDeclaration -> {
                    val field = target.scope.getVar(declaration.common.name)
                    if (field != null) { members[id] = field; attach(id, field) }
                    else {
                        require(declaration.common.name in target.deferredFields) { "A materialized field has neither a real slot nor a deferred declaration" }
                        afterField(declaration.common.name) { actual -> members[id] = actual; attach(id, actual) }
                    }
                }
                is FunctionDeclaration -> {
                    val body = site.templateMember().templateFunctionDeclaration()?.curlBlock()
                        ?: site.templateMember().templateFactoryDeclaration()?.curlBlock()
                    val placeholders = target.scope.functions.values.flatten().filter { it.ast === body }
                    if (declaration.native != null) {
                        placeholders.forEach { placeholder -> target.scope.functions.values.forEach { it.removeAll { candidate -> candidate === placeholder } } }
                        target.scope.addFunction(restoreFunction(id, projection), true)
                    } else bindFunction(id, placeholders.single(), projection)
                }
                is ConstructorDeclaration -> {
                    val body = site.templateMember().templateConstructorDeclaration()?.curlBlock()
                    bindFunction(id, target.constructors.single { it.ast === body }, projection)
                }
                else -> Unit
            }
        }
        record.members.forEach { id -> when (val declaration = importUnit.model.declarations.declaration(id)) {
            is PropertyDeclaration -> {
                fun bindProperty() {
                val property = requireNotNull(target.scope.getProperty(declaration.common.name))
                members[id] = property
                fun bindAccessor(accessor: LibraryAccessor, actual: Function?): Function? {
                    val reference = when (accessor) { is LibraryAccessor.Function -> accessor.target; is LibraryAccessor.Native -> accessor.target; else -> null }
                    if (reference is DeclarationReference.Local) {
                        val function = if (accessor is LibraryAccessor.Native) restoreFunction(reference.target, projection) else actual ?: restoreFunction(reference.target, projection)
                        bindFunction(reference.target, function, projection)
                        function.accessorField = declaration.common.name
                        return function
                    }
                    return actual
                }
                val getter = bindAccessor(declaration.getter, (property.accessor as? top.mcfpp.model.property.FunctionAccessor)?.function ?: (property.accessor as? top.mcfpp.model.property.NativeAccessor)?.function)
                val setter = bindAccessor(declaration.setter, (property.mutator as? top.mcfpp.model.property.FunctionMutator)?.function ?: (property.mutator as? top.mcfpp.model.property.NativeMutator)?.function)
                if (declaration.getter is LibraryAccessor.Native || declaration.setter is LibraryAccessor.Native) {
                    val replacement = property.copy(
                        accessor = if (declaration.getter is LibraryAccessor.Native) top.mcfpp.model.property.NativeAccessor(getter as NativeFunction) else property.accessor,
                        mutator = if (declaration.setter is LibraryAccessor.Native) top.mcfpp.model.property.NativeMutator(setter as NativeFunction) else property.mutator)
                    replacement.declaredParentTemplate = target; replacement.accessModifier = property.accessModifier
                    replacement.isFinal = property.isFinal; replacement.isStatic = property.isStatic; replacement.isInherited = property.isInherited
                    target.scope.putProperty(declaration.common.name, replacement, true); members[id] = replacement
                }
                }
                if (target.scope.getProperty(declaration.common.name) != null) bindProperty()
                else {
                    require(declaration.common.name in target.deferredFields) { "A materialized property has no deferred declaration" }
                    afterField(declaration.common.name) { bindProperty() }
                }
            }
            is FunctionDeclaration -> if (id !in members) {
                val function = restoreFunction(id, projection)
                target.scope.addFunction(function, true)
            }
            else -> Unit
        } }
        if (record.members.none { importUnit.model.declarations.declaration(it) is OperatorDeclaration }) scheduleRecipes()
    }
    fun bindOperators(projection: ProjectedSyntax) {
        record.members.forEach { id -> (importUnit.model.declarations.declaration(id) as? OperatorDeclaration)?.let { declaration ->
            val reference = declaration.implementation as? DeclarationReference.Local
                ?: error("A materialized operator requires an owned implementation")
            val function = members[reference.target] as? Function ?: restoreFunction(reference.target, projection)
            target.scope.addOperator(declaration.operator, declaration.operand?.let { importUnit.resolveType(it, null, facts()) }, function, true)
            members[id] = function
        } }
        scheduleRecipes()
    }
}
