package top.mcfpp.library.api

import top.mcfpp.analysis.StructuredSessionBindings
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.model.annotation.Annotation
import top.mcfpp.core.lang.Var
import top.mcfpp.library.compiler.*
import top.mcfpp.library.format.*
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import top.mcfpp.model.compound.*
import top.mcfpp.model.compound.Enum as CompilerEnum
import top.mcfpp.model.Member
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.type.*

internal fun ImportedUnit.createCompounds(): CompoundImporter = CompoundImporter(model, object : ImportCompoundBindings {
    override fun declaration(reference: DeclarationId) = model.declarations.declaration(reference)
    override fun shell(reference: DeclarationId) = compounds.shell(reference)
    override fun reference(reference: DeclarationReference): Any {
        val (unit, id) = session.resolve(this@createCompounds, reference)
        return unit.boundValue(id)
    }
    override fun type(reference: TypeRef) = types.type(reference)
    override fun constant(reference: ConstantRef) = restoredConstant(reference)
    override fun callableResolver(reference: ConstantRef): top.mcfpp.core.lang.FunctionTargetResolver? {
        val typed = model.tables.constant(reference) as? ConstantValue.Typed ?: return null
        return session.functionTargets.takeIf { model.tables.constant(typed.value) is ConstantValue.FunctionValue }
    }
    override fun environment(reference: EnvironmentId) = files.getValue(reference)
    override fun annotation(reference: AnnotationId): Annotation = restoredAnnotations.annotation(reference)
    override fun template(owner: DeclarationId): top.mcfpp.antlr.mcfppParser.TemplateBodyContext =
        projectTemplate(owner, null).context as top.mcfpp.antlr.mcfppParser.TemplateBodyContext
    override fun bindGeneric(shell: CompoundShell) = bindGenericPrototype(shell)
    override fun prepareParents(shell: CompoundShell) {
        val record = shell.declaration as? CompoundDeclaration ?: return
        if (shell.id.value.toInt() in deferredCompounds) {
            // The build plan admits only closed nominal parents here. Publish the
            // stable inheritance header without asking a parent to build its members.
            val template = shell.value as DataTemplate
            template.parent.clear(); template.scope.parent.clear()
            record.parents.forEach { parent ->
                val type = types.type(requireNotNull(parent.type)) as MCFPPDataTemplateType
                template.extends(type.rawTemplateDeclaration())
            }
            if (record.parents.isEmpty()) template.extends(DataTemplate.baseDataTemplate)
            template.scope.parent.add(files.getValue(record.common.environment).field)
            return
        }
        if (record.parents.isEmpty()) return
        // Raw generic expression parents are resolved with each materialization's readonly facts.
        if (record.readonly.isNotEmpty() && record.parents.any { it.type == null }) return
        val template = shell.value as DataTemplate
        val identities = record.parents.mapNotNull { it.type?.let(types::identity) }
        template.restoreStructuredParents(identities, session.repository::requireOpen, resolve = {
            record.parents.map { parent ->
                val type = parent.type?.let(types::type)
                    ?: resolveTypeNode(model.syntax.node(requireNotNull(parent.expression)) as TypeSyntax, null, emptyMap())
                type as? MCFPPDataTemplateType ?: error("Retained parent is not a data template")
            }
        }, onResolved = { session.refreshNominalViews(template) })
    }
    override fun expression(body: BodyId): top.mcfpp.antlr.mcfppParser.ExpressionContext {
        val projection = CurrentSyntaxProjection(this@createCompounds, this@createCompounds)
        val context = projection.expression(this@createCompounds.body(body) as Expression)
        session.repository.registerProjection(session.repository.handle(library, body), projection, context)
        return context
    }
    override fun defaultValue(body: BodyId): org.antlr.v4.runtime.ParserRuleContext = projectDefault(body)
    override fun allocated(shell: CompoundShell) {
        restoreDocument(shell)
        shell.value?.let { bindIdentity(shell.id, it) }
    }
    override fun bound(shell: CompoundShell) {
        restoreDocument(shell)
        shell.value?.let { applyMetadata(model.declarations.declaration(shell.id), it) }
        shell.value?.let { bindIdentity(shell.id, it) }
        if (shell.declaration is CompoundDeclaration && shell.value is DataTemplate) {
            val target = shell.value as DataTemplate
            shell.declaration.inherited.forEach { effect -> effect.property?.let { propertyId ->
                val property = model.declarations.declaration(propertyId) as PropertyDeclaration
                fun reference(accessor: LibraryAccessor): DeclarationReference? = when (accessor) {
                    is LibraryAccessor.Function -> accessor.target; is LibraryAccessor.Native -> accessor.target; else -> null
                }
                val choices = listOf(reference(property.getter) to effect.getterOwner, reference(property.setter) to effect.setterOwner)
                    .mapNotNull { (reference, owner) -> reference?.let { it to owner } }
                if (choices.isNotEmpty()) target.restoreInheritedAccessorBinding(model.declarations.declaration(effect.field).common.name) { source ->
                    session.repository.requireOpen()
                    val matches = choices.filter { (reference, _) ->
                        val (unit, id) = session.resolve(this@createCompounds, reference)
                        unit.callable(id) === source
                    }
                    val (reference, owner) = matches.singleOrNull() ?: error("Inherited accessor has no exact declaration binding")
                    if (owner == null) source else {
                        val type = types.type(owner) as MCFPPDataTemplateType
                        type.tryResolve()
                        val receiver = type.template
                        val (unit, id) = session.resolve(this@createCompounds, reference)
                        val actual = (receiver as? CompiledGenericDataTemplate)?.let { unit.materialized[it]?.members?.get(id) as? Function }
                            ?: unit.callable(id)
                        require(actual.owner?.inheritanceIdentity == receiver.inheritanceIdentity) { "Inherited accessor is not bound to its typed receiver" }
                        actual
                    }
                }
            } }
        }
        (shell.value as? DataTemplateConstructor)?.let { constructor ->
            constructor.ast = null
            (shell.declaration as ConstructorDeclaration).body?.let { constructor.bodyHandle = session.repository.handle(library, it) }
            val record = shell.declaration as ConstructorDeclaration
            record.parentCall?.let { reference -> constructor.restoredParentCall = {
                val projection = CurrentSyntaxProjection(this@createCompounds, this@createCompounds)
                val root = projection.expression(model.syntax.node(reference) as Expression)
                session.repository.registerProjection(session.repository.handle(library, requireNotNull(record.body)), projection, root)
                fun find(node: org.antlr.v4.runtime.tree.ParseTree): top.mcfpp.antlr.mcfppParser.FunctionCallContext? {
                    if (node is top.mcfpp.antlr.mcfppParser.FunctionCallContext) return node
                    for (index in 0 until node.childCount) find(node.getChild(index))?.let { return it }
                    return null
                }
                requireNotNull(find(root)) { "Entity parent constructor must be a call" }
            } }
            record.normal.forEach { parameterId ->
                val parameterShell = compounds.shell(parameterId)
                val parameter = parameterShell.value as FunctionParam
                parameters[parameterId] = parameter
                parameter.defaultBodyHandle = defaultHandle(parameterId)
                parameterShell.isBound = true
                bindIdentity(parameterId, parameter)
            }
        }
        if (annotationsReady) shell.value?.takeUnless { (it as? DataTemplate)?.hasDeferredLibraryMembers == true }
            ?.let { attachAnnotations(shell.id, it) }
    }
})

internal fun ImportedUnit.templateRoot(owner: DeclarationId): TemplateBody = model.syntax.nodes.filterIsInstance<TemplateBody>()
    .single { model.syntax.scope(it.scope).owner == owner }

internal fun ImportedUnit.projectTemplate(owner: DeclarationId, target: CompiledGenericDataTemplate?): ProjectedSyntax {
    val root = templateRoot(owner)
    val context = target?.let { materialized.getOrPut(it) { MaterializedBindings(this, owner, it) } }
    val bindings = context ?: object : StructuredSessionBindings by this, StructuredFunctionSignatures by this {
        // A declaration header can mention its own nominal shell before allocation finishes.
        override fun name(use: NameUse, role: NameRole) = displayName(use)
        override fun type(reference: TypeRef): Any = reference
    }
    val rootId = BodyId(model.syntax.bodies.size + model.declarations.declarations.size + 1L)
    val declarations = object : StatementProjectionBindings by (context ?: this) {
        override fun body(reference: BodyId): SemanticNode = if (reference == rootId) root else this@projectTemplate.body(reference)
    }
    val projectedLibrary = session.repository.register(bindings, declarations)
    val projection = CurrentSyntaxProjection(bindings, declarations)
    return session.repository.registerProjection(session.repository.handle(projectedLibrary, rootId), projection, projection.template(root))
}

internal fun ImportedUnit.bindGenericPrototype(shell: CompoundShell): GenericDataTemplate {
    val record = model.declarations.declaration(shell.id) as CompoundDeclaration
    val prototype = shell.value as GenericDataTemplate
    prototype.declarationFile = files.getValue(record.common.environment)
    prototype.scope.parent.clear(); prototype.scope.parent.add(prototype.declarationFile!!.field)
    prototype.isAbstract = record.common.flags and DeclarationFlags.ABSTRACT != 0L
    prototype.isEntityTemplate = record.common.flags and DeclarationFlags.ENTITY != 0L
    prototype.isFinal = record.common.flags and DeclarationFlags.FINAL != 0L
    record.readonly.forEach { id ->
        val value = model.declarations.declaration(id) as ValueDeclaration
        val parameter = DataTemplateParam(value.common.name, value.common.name, value.type?.let(types::type), when (value.variance) {
            Variance.IN -> DeclarationVariance.IN; Variance.OUT -> DeclarationVariance.OUT; Variance.INVARIANT -> DeclarationVariance.INVARIANT
        })
        prototype.readOnlyParams.add(parameter)
        compounds.install(id, parameter)
    }
    prototype.structuredSession = object : GenericTemplateSession {
        override fun requireOpen() = session.repository.requireOpen()
        override fun readonlyType(prototype: GenericDataTemplate, index: Int): MCFPPType =
            types.type(requireNotNull((model.declarations.declaration(record.readonly[index]) as ValueDeclaration).type))
        override fun readonlyType(prototype: GenericDataTemplate, index: Int, converted: List<Var<*>>): MCFPPType {
            val facts = record.readonly.take(converted.size).zip(converted).associate { (id, value) -> id to closed(value) }
            return resolveType(requireNotNull((model.declarations.declaration(record.readonly[index]) as ValueDeclaration).type), null, facts)
        }
        override fun completeReadonlyArguments(prototype: GenericDataTemplate, supplied: List<Var<*>>): List<Var<*>> {
            require(supplied.size <= record.readonly.size) { "Too many readonly template arguments" }
            val result = arrayListOf<Var<*>>()
            val facts = linkedMapOf<DeclarationId, ClosedReadonlyBinding>()
            record.readonly.forEachIndexed { index, id ->
                val parameter = model.declarations.declaration(id) as ValueDeclaration
                val expected = resolveType(requireNotNull(parameter.type), null, facts)
                val value = supplied.getOrNull(index) ?: parameter.defaultBody?.let {
                    val default = evaluate(body(it) as Expression, null, facts)
                    StorageAccess.literal(default.type, requireNotNull(default.constant), types = default.descriptors)
                } ?: parameter.frozen?.let { reference ->
                    val default = boundConstant(reference, null, facts)
                    StorageAccess.literal(default.type, requireNotNull(default.constant), types = default.descriptors)
                } ?: error("Readonly template argument '${parameter.common.name}' is required")
                val converted = value.implicitCast(expected)
                require(!converted.isError)
                facts[id] = closed(converted); result.add(converted)
            }
            return result
        }
        override fun validateHeader(prototype: GenericDataTemplate) { validateVariance(shell.id) }
        override fun validateInferredTypes(prototype: GenericDataTemplate, target: CompiledGenericDataTemplate?, types: Map<String, MCFPPType>) {
            validateVariance(shell.id, types)
        }
        override fun parentTypes(prototype: GenericDataTemplate, target: CompiledGenericDataTemplate?): List<MCFPPDataTemplateType> = record.parents.map { parent ->
            if (target == null && parent.type == null) {
                val expression = model.syntax.node(requireNotNull(parent.expression)) as TypeSyntax
                val base = (expression as? TypeSyntax.Apply)?.base ?: expression
                resolveTypeNode(base, null, emptyMap()) as MCFPPDataTemplateType
            } else {
                val context = target?.let { materialized.getOrPut(it) { MaterializedBindings(this@bindGenericPrototype, shell.id, it) } }
                parent.type?.let { resolveType(it, null, context?.facts().orEmpty()) }
                    ?: resolveTypeNode(model.syntax.node(requireNotNull(parent.expression)) as TypeSyntax, null, context?.facts().orEmpty())
            } as MCFPPDataTemplateType
        }
        override fun project(prototype: GenericDataTemplate, target: CompiledGenericDataTemplate) = projectTemplate(shell.id, target)
        override fun cloneAnnotations(recorded: List<Annotation>): TemplateAnnotationClone = error("A materialized annotation arena requires its target")
        override fun cloneAnnotations(prototype: GenericDataTemplate, target: CompiledGenericDataTemplate, recorded: List<Annotation>) =
            materialized.getValue(target).copyAnnotations(recorded)
        override fun bindMembers(prototype: GenericDataTemplate, target: CompiledGenericDataTemplate, projection: ProjectedSyntax) {
            materialized.getValue(target).bindMembers(projection)
        }
        override val materializesOperators: Boolean get() = true
        override fun bindOperators(prototype: GenericDataTemplate, target: CompiledGenericDataTemplate, projection: ProjectedSyntax) {
            materialized.getValue(target).bindOperators(projection)
        }
    }
    return prototype
}

internal fun ImportedUnit.prepareGenericHeaders() {
    model.declarations.declarations.forEachIndexed { index, record -> if (record is CompoundDeclaration && record.readonly.isNotEmpty())
        compounds.bind(DeclarationId(index + 1L)) }
}

/** Checks variance against bound declaration, type, and syntax identities. */
internal fun ImportedUnit.validateVariance(owner: DeclarationId, inferred: Map<String, MCFPPType>? = null) {
    val record = model.declarations.declaration(owner) as CompoundDeclaration
    val formals = record.readonly.associateWith { model.declarations.declaration(it) as ValueDeclaration }
    if (formals.values.all { it.variance == Variance.INVARIANT }) return
    fun occurrence(id: DeclarationId, position: Int) {
        val formal = formals[id] ?: return
        require(formal.variance == Variance.INVARIANT || formal.variance == Variance.OUT && position == 1 || formal.variance == Variance.IN && position == -1) {
            "${formal.variance} parameter '${formal.common.name}' occurs in an incompatible member type position"
        }
    }
    lateinit var syntax: (TypeSyntax, Int) -> Unit
    lateinit var expression: (Expression, Int) -> Unit
    lateinit var table: (TypeRef, Int, MutableSet<TypeRef>) -> Unit
    fun reference(reference: DeclarationReference, position: Int) {
        val (unit, id) = session.resolve(this, reference)
        if (unit === this) occurrence(id, position)
    }
    expression = { node, position -> when (node) {
        is Expression.Name -> when (val use = node.use) { is NameUse.Local -> occurrence(use.target, position); is NameUse.Declaration -> reference(use.target, position); else -> Unit }
        is Expression.TypeValue -> syntax(node.type, position)
        is Expression.Group -> node.value?.let { expression(it, position) }
        is Expression.EarlyReturn -> node.value?.let { expression(it, position) }
        is Expression.Unary -> expression(node.operand, position)
        is Expression.Binary -> { expression(node.left, position); expression(node.right, position) }
        is Expression.Cast -> { expression(node.value, position); syntax(node.target, position) }
        is Expression.Call -> { expression(node.callee, position); node.readonly.forEach { expression(it, position) }; node.normal.forEach { expression(it.expression, position) } }
        is Expression.Member -> expression(node.receiver, position)
        is Expression.Index -> { expression(node.receiver, position); node.index?.let { expression(it, position) } }
        is Expression.ListValue -> node.elements.forEach { expression(it, position) }
        is Expression.Compound -> node.entries.forEach { expression(it.value, position) }
        else -> Unit
    }; Unit }
    fun argumentVariance(base: TypeSyntax): List<Variance> {
        val use = (base as? TypeSyntax.Name)?.use
        val ref = when (use) { is NameUse.Declaration -> use.target; is NameUse.Local -> DeclarationReference.Local(use.target); else -> null } ?: return emptyList()
        val (unit, id) = session.resolve(this, ref)
        return (unit.model.declarations.declaration(id) as? CompoundDeclaration)?.readonly.orEmpty().map {
            (unit.model.declarations.declaration(it) as ValueDeclaration).variance
        }
    }
    syntax = { node, position -> when (node) {
        is TypeSyntax.Name -> when (val use = node.use) { is NameUse.Local -> occurrence(use.target, position); is NameUse.Declaration -> reference(use.target, position); else -> node.resolved?.let { table(it, position, hashSetOf()) } }
        is TypeSyntax.Apply -> {
            val variances = argumentVariance(node.base)
            node.readonly.forEachIndexed { index, arg -> expression(arg, when (variances.getOrNull(index)) { Variance.OUT -> position; Variance.IN -> -position; else -> 0 }) }
        }
        is TypeSyntax.Container -> syntax(node.argument, 0)
        is TypeSyntax.Union -> node.alternatives.forEach { syntax(it, position) }
        is TypeSyntax.Intersection -> node.components.forEach { syntax(it, position) }
        is TypeSyntax.Object -> node.fields.forEach { syntax(it.type, 0) }
        is TypeSyntax.Function -> { node.contexts.forEach { syntax(it, 0) }; node.parameters.forEach { syntax(it, -position) }; syntax(node.result, position) }
        else -> Unit
    }; Unit }
    table = { ref, position, visiting -> if (visiting.add(ref)) { when (val type = model.tables.type(ref)) {
        is LibraryType.Parameter -> if (type.role == ParameterRole.READONLY) {
            val (unit, declaration) = session.resolve(this, type.owner)
            if (unit === this && declaration == owner) occurrence(record.readonly[type.index.toInt()], position)
        }
        is LibraryType.Dependent -> syntax(model.syntax.node(type.syntax) as TypeSyntax, position)
        is LibraryType.Applied -> type.arguments.forEach { table(it, 0, visiting) }
        is LibraryType.NbtRef -> table(type.value, 0, visiting)
        is LibraryType.Union -> type.alternatives.forEach { table(it, position, visiting) }
        is LibraryType.Intersection -> type.components.forEach { table(it, position, visiting) }
        is LibraryType.Object -> type.fields.forEach { table(it.type, 0, visiting) }
        is LibraryType.Literal -> table(type.primitive, position, visiting)
        is LibraryType.Function -> { type.contexts.forEach { table(it, 0, visiting) }; type.parameters.forEach { table(it, -position, visiting) }; table(type.result, position, visiting) }
        else -> Unit
    }; visiting.remove(ref) }; Unit }
    fun fieldPosition(field: ValueDeclaration): Int {
        val property = record.members.map(model.declarations::declaration).filterIsInstance<PropertyDeclaration>().firstOrNull { (it.backing as? DeclarationReference.Local)?.target?.let(model.declarations::declaration) === field }
        return if (field.storage == ValueStorage.CONST || property != null && property.setter == LibraryAccessor.Absent) 1
            else if (property != null && property.getter == LibraryAccessor.Absent) -1 else 0
    }
    fun actual(type: MCFPPType, position: Int) {
        parameterViews.forEach { (id, view) -> if (type.typeId == view.typeId) occurrence(id, position) }
        if (type is MCFPPFunctionType) {
            type.parameters.forEach { actual(it, -position) }; actual(type.result, position)
        } else if (type is MCFPPDataTemplateType && type.template is CompiledGenericDataTemplate) {
            val target = type.template as CompiledGenericDataTemplate
            target.args.zip(target.originTemplate.readOnlyParams).forEach { (argument, parameter) ->
                val value = StorageAccess.snapshot(argument)
                val payload = if (value is CompilerValue.Typed) value.payload else value
                (payload as? CompilerValue.TypeValue)?.id?.let { id ->
                    (StorageAccess.boundTypes(argument)[id] ?: MCFPPType.resolveTypeId(id))?.let { descriptor -> actual(descriptor,
                        when (parameter.variance) { DeclarationVariance.OUT -> position; DeclarationVariance.IN -> -position; else -> 0 }) }
                }
            }
        } else (type as? MCFPPTypeWithGeneric)?.generic?.forEach { actual(it, 0) }
    }
    if (inferred != null) record.members.map(model.declarations::declaration).filterIsInstance<ValueDeclaration>().filter { it.declaredType == null }.forEach { field ->
        inferred[field.common.name]?.let { actual(it, fieldPosition(field)) }
    } else {
        formals.values.filter { it.variance != Variance.INVARIANT }.forEach { require(it.type?.let(types::type) == MCFPPConcreteType.Type) { "Variance requires a type parameter" } }
        record.parents.forEach { parent -> parent.expression?.let { syntax(model.syntax.node(it) as TypeSyntax, 1) } ?: parent.type?.let { table(it, 1, hashSetOf()) } }
        record.members.map(model.declarations::declaration).forEach { member -> when (member) {
            is ValueDeclaration -> member.declaredType?.let { syntax(model.syntax.node(it) as TypeSyntax, fieldPosition(member)) }
            is FunctionDeclaration -> { (member.readonly + member.normal).forEach { id -> (model.declarations.declaration(id) as ValueDeclaration).type?.let { table(it, -1, hashSetOf()) } }; member.result?.let { table(it, 1, hashSetOf()) } }
            else -> Unit
        } }
    }
}

internal fun ImportedUnit.finishCompounds() {
    val errors = top.mcfpp.Project.errorCount
    compounds.bindAll(deferredCompounds)
    model.declarations.declarations.forEachIndexed { index, record -> if (record is ValueDeclaration && record.role == ValueRole.GLOBAL) {
        val id = DeclarationId(index + 1L)
        val type = types.type(requireNotNull(record.type))
        val value = record.frozen?.let { constant -> restoredConstant(constant).let { restored ->
            requireNotNull(StorageAccess.restore(type, restored.value, record.common.name, restored.types))
        } } ?: type.buildUnConcrete(record.common.name)
        if (type is MCFPPGenericDataTemplateType && value is top.mcfpp.core.lang.obj.DataTemplateObject) {
            // Generic templates resolve after import. Preserve the specialization while allocating the slot.
            value.type = type
        }
        applyMetadata(record, value)
        value.isStatic = true
        value.nbtPath = top.mcfpp.lib.NBTPath(top.mcfpp.lib.StorageSource("mcfpp:system"))
            .memberIndex("library_$privatePrefix").memberIndex("global_${id.value}")
        if (record.frozen != null) {
            StorageAccess.bindStaticField(value)
        } else {
            value.bindDeclaration()
            StorageAccess.publishNbt(value)
        }
        globals[id] = value
        compounds.install(id, value)
        files.getValue(record.common.environment).field.vars[record.common.name] = value
    } }
    if (top.mcfpp.Project.errorCount != errors) problem("LIB_DECL_CONFLICT", "Compound binding emitted declaration/layout errors")
    model.declarations.declarations.forEachIndexed { index, record ->
        if (record.common.access != DeclarationAccess.PUBLIC || record.common.key == null) return@forEachIndexed
        val id = DeclarationId(index + 1L)
        val namespace = session.namespaces.getValue(files.getValue(record.common.environment).namespace.identifier)
        when (record) {
            is CompoundDeclaration -> {
                val value = compounds.value(id) as DataTemplate
                val added = if (value is ObjectCompoundData) namespace.scope.addObject(value.identifier, value, false)
                    else namespace.scope.addTemplate(value.identifier, value, false)
                if (!added) problem("LIB_DECL_CONFLICT", "Duplicate staged compound ${value.namespaceID}")
            }
            is EnumDeclaration -> if (!namespace.scope.addEnum(record.common.name, compounds.value(id) as CompilerEnum, false))
                problem("LIB_DECL_CONFLICT", "Duplicate staged enum ${record.common.name}")
            is TypeAliasDeclaration -> if (!namespace.scope.putResolvedAlias(record.common.name, compounds.value(id) as MCFPPType, false))
                problem("LIB_DECL_CONFLICT", "Duplicate staged alias ${record.common.name}")
            is ValueDeclaration -> if (record.role == ValueRole.GLOBAL && namespace.scope.vars.putIfAbsent(record.common.name, globals.getValue(id)) != null)
                problem("LIB_DECL_CONFLICT", "Duplicate staged global ${record.common.name}")
            is AnnotationProviderDeclaration -> {
                val provider = NativeDeclarations.restoreAnnotationProvider(record.binding, session.managed)
                val previous = namespace.scope.annotations.putIfAbsent(record.common.name, provider)
                if (previous != null && previous !== provider) problem("LIB_DECL_CONFLICT", "Duplicate staged provider ${record.common.name}")
            }
        }
    }
}

internal fun ImportedUnit.enums(): List<CompilerEnum> = model.declarations.declarations.mapIndexedNotNull { index, record ->
    if (record is EnumDeclaration) compounds.value(DeclarationId(index + 1L)) as CompilerEnum else null
}
