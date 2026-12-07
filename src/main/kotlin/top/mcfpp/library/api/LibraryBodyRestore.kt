package top.mcfpp.library.api

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StructuredBindings
import top.mcfpp.model.annotation.Annotation
import top.mcfpp.core.lang.Var
import top.mcfpp.library.compiler.*
import top.mcfpp.library.format.*
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import top.mcfpp.model.compound.*
import top.mcfpp.model.Member
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.type.*
import java.util.IdentityHashMap

internal fun ImportedUnit.sourceSignature(function: Function): FunctionSourceSignature? {
    val key = ownedReference(function) ?: return null
    val id = publicKeys[TypeTableCodec.declarationKeyBytes(key).toList()] ?: return null
    if (model.declarations.declaration(id) !is FunctionDeclaration) return null
    val scope = model.syntax.scopes.indexOfFirst { it.owner == id }.let { ScopeId(if (it >= 0) it + 1L else 1L) }
    val root = TemplateBody(scope, listOf(TemplateMember.Declaration(scope, id)))
    val bodyId = BodyId(model.syntax.bodies.size + model.declarations.declarations.size + 1L)
    val declarations = object : StatementProjectionBindings by this {
        override fun body(reference: BodyId): SemanticNode = if (reference == bodyId) root else this@sourceSignature.body(reference)
        override fun templateDeclaration(declaration: DeclarationId): ProjectionTemplateDeclaration {
            val header = this@sourceSignature.templateDeclaration(declaration) as ProjectionTemplateDeclaration.Function
            return header.copy(body = null, isAbstract = true)
        }
    }
    val projection = CurrentSyntaxProjection(this, declarations)
    val context = projection.template(root)
    val registered = session.repository.register(this, declarations)
    session.repository.registerProjection(session.repository.handle(registered, bodyId), projection, context)
    val part = context.templateMemberDeclaration().single().templateMember().templateFunctionDeclaration().functionDeclarationPart()
    val record = model.declarations.declaration(id) as FunctionDeclaration
    val receiver = record.receiver?.let { reference ->
        projection.type(typeSyntax(reference, record.common.environment, scope)).also {
            session.repository.registerProjection(session.repository.handle(registered, bodyId), projection, it)
        }
    }
    return FunctionSourceSignature(part.functionParams(), part.functionReturnType(), receiver)
}

internal fun ImportedUnit.typeReference(identity: TypeId): DeclarationKey? = compounds.boundValues().entries.firstOrNull {
    (it.value as? CompoundData)?.getType()?.typeId == identity
}?.key?.let { model.declarations.declaration(it).common.key }

internal fun ImportedUnit.displayName(use: NameUse): ProjectedName = when (use) {
    is NameUse.Local -> ProjectedName(name(use.target))
    is NameUse.Lookup -> ProjectedName(use.name, use.namespace)
    is NameUse.Declaration -> {
        val (unit, id) = session.resolve(this, use.target)
        val record = unit.model.declarations.declaration(id)
        ProjectedName(record.common.name, record.common.key?.namespace.takeIf { record is CompoundDeclaration || record is EnumDeclaration || record is TypeAliasDeclaration })
    }
}

internal fun ImportedUnit.restoreLocal(declaration: DeclarationId, frame: Function): Var<*>? = frames[frame]?.get(declaration)
    ?: parameters[declaration]?.let { parameter -> frame.scope.getVar(parameter.identifier) }

internal fun ImportedUnit.activeFormal(declaration: DeclarationId): FunctionParam? {
    val frame = StructuredBindings.frame(Function.currFunction)
    val handle = frame.bodyHandle ?: return null
    if (handle.repository !== session.repository) return null
    val owner = model.syntax.bodies.getOrNull((handle.body.value - 1).toInt())?.owner ?: return null
    val record = model.declarations.declaration(owner)
    val normal = when (record) { is FunctionDeclaration -> record.normal; is ConstructorDeclaration -> record.normal; else -> return null }
    normal.indexOf(declaration).takeIf { it >= 0 }?.let { return frame.normalParams.getOrNull(it) }
    val readonly = (record as? FunctionDeclaration)?.readonly.orEmpty()
    val actual = (frame as? top.mcfpp.model.Generic<*>)?.readOnlyParams ?: (frame as? NativeFunction)?.readOnlyParams.orEmpty()
    return readonly.indexOf(declaration).takeIf { it >= 0 }?.let(actual::getOrNull)
}

internal fun ImportedUnit.restoreFormal(declaration: DeclarationId): FunctionParam? = activeFormal(declaration) ?: parameters[declaration]

internal fun ImportedUnit.restoreMemberFunctions(candidates: List<DeclarationReference>, receiver: Var<*>, frame: Function): List<Function> {
    val staticType = (receiver as? top.mcfpp.core.lang.obj.StaticMemberView)?.declaration as? MCFPPType
    (staticType?.objectData as? DataTemplate)?.let(top.mcfpp.Project::prepareObjectInitializer)
    return frozenMembers(candidates, staticType ?: StorageAccess.actualType(receiver), frame, staticType != null)
}

internal fun ImportedUnit.restoreMemberFunctions(candidates: List<DeclarationReference>, receiverType: MCFPPType, frame: Function): List<Function> =
    frozenMembers(candidates, receiverType, frame, false)

internal fun ImportedUnit.restoreStaticMemberFunctions(candidates: List<DeclarationReference>, owner: DataTemplate, frame: Function): List<Function> =
    frozenMembers(candidates, owner.getType(), frame, true, owner)

internal fun ImportedUnit.frozenMembers(candidates: List<DeclarationReference>, receiverType: MCFPPType, frame: Function,
                          static: Boolean, exactOwner: CompoundData? = null): List<Function> {
    session.repository.requireOpen()
    val receiverOwner = exactOwner ?: if (static) receiverType.objectData else receiverType.instanceData
    return candidates.map { reference ->
        val (unit, id) = session.resolve(this, reference)
        val record = unit.model.declarations.declaration(id) as? FunctionDeclaration ?: error("Frozen member candidate is not D2")
        val seen = java.util.Collections.newSetFromMap(IdentityHashMap<CompoundData, Boolean>())
        val pending = java.util.ArrayDeque<CompoundData>().apply { add(receiverOwner) }
        var materializedFunction: Function? = null
        while (pending.isNotEmpty() && materializedFunction == null) {
            val current = pending.removeFirst()
            if (!seen.add(current)) continue
            materializedFunction = (current as? CompiledGenericDataTemplate)?.let { target -> unit.materialized[target]?.members?.get(id) as? Function }
            current.parent.forEach(pending::addLast)
        }
        val bound = materializedFunction ?: unit.callable(id)
        if (bound is NativeFunction) {
            val names = bound.javaMethod?.getAnnotation(top.mcfpp.annotations.MNIFunction::class.java)?.genericType.orEmpty()
            val arguments = (receiverType as? MCFPPTypeWithGeneric)?.generic.orEmpty()
            if (names.isNotEmpty() && names.size == arguments.size) bound.replaceGenericParams(names.zip(arguments).toMap()) else bound
        } else if (record.receiver != null || bound.accessModifier == Member.AccessModifier.PRIVATE || bound.owner == null) bound
        else receiverOwner.scope.getFunctionCandidates(bound.identifier, frame).singleOrNull { actual ->
            actual.owner != null && ParameterMatcher.sameSignature(actual, bound) &&
                (actual.owner === bound.owner || (actual.owner as? DataTemplate)?.isSubOf(bound.owner as? DataTemplate ?: return@singleOrNull false) == true)
        } ?: bound
    }.distinctBy { it.declarationId }
}

internal fun ImportedUnit.restorePublishLocal(declaration: DeclarationId, frame: Function, value: Var<*>) {
    val record = model.declarations.declaration(declaration) as? ValueDeclaration
        ?: problem("LIB_SYMBOL_UNRESOLVED", "Local D is not a value")
    require(record.role == ValueRole.LOCAL || record.role == ValueRole.GLOBAL)
    val stored = if (record.role == ValueRole.GLOBAL) globals.getValue(declaration).also { global ->
        val binding = StorageAccess.ensure(global)
        val symbol = global.symbol
        val prior = binding.data.declarations[binding.place]
        val constant = global.isConst
        try {
            global.isConst = false; global.symbol = symbol?.copy(mutable = true)
            prior?.let { binding.data.declarations[binding.place] = it.copy(mutable = true) }
            StorageAccess.write(global, value)
        } finally {
            global.isConst = constant; global.symbol = symbol
            if (prior != null) binding.data.declarations[binding.place] = prior
        }
        frame.scope.putVar(record.common.name, global, true)
    } else value
    frames.getOrPut(frame) { linkedMapOf() }[declaration] = stored
}

internal fun ImportedUnit.restoreConstant(reference: ConstantRef) = model.tables.constant(reference)

internal fun ImportedUnit.restoreAnnotationProvider(reference: DeclarationReference): String {
    session.repository.requireOpen()
    val (unit, id) = session.resolve(this, reference)
    val binding = (unit.model.declarations.declaration(id) as? AnnotationProviderDeclaration)?.binding ?: error("Annotation recipe provider is not D13")
    val provider = NativeDeclarations.restoreAnnotationProvider(binding, session.managed)
    val alias = "__library_provider_${unit.privatePrefix}_${id.value}"
    environmentScopes.values.forEach { scope ->
        val previous = scope.annotations.putIfAbsent(alias, provider)
        require(previous == null || previous === provider)
    }
    return alias
}

internal fun ImportedUnit.restoreType(reference: TypeRef): Any = types.type(reference)

internal fun ImportedUnit.restoreBuiltinKey(reference: TypeRef): String? = (model.tables.type(reference) as? LibraryType.Builtin)?.key

internal fun ImportedUnit.restoreBody(reference: BodyId): SemanticNode = frozenBodies.entries.firstOrNull { it.value == reference }?.let { (id, _) ->
    Expression.Literal(ScopeId(1), requireNotNull((model.declarations.declaration(id) as ValueDeclaration).frozen))
} ?: model.syntax.node(model.syntax.body(reference).root)

internal fun ImportedUnit.restoreName(declaration: DeclarationId) = model.declarations.declaration(declaration).common.name

internal fun ImportedUnit.restoreLocal(declaration: DeclarationId): LocalDeclarationFacts {
    val record = model.declarations.declaration(declaration) as ValueDeclaration
    val statement = localSites[declaration]
    return LocalDeclarationFacts(record.common.name, when (record.storage) {
        ValueStorage.VAR -> LocalStorage.VAR; ValueStorage.CONST -> LocalStorage.CONST
        ValueStorage.EXTERNAL -> LocalStorage.EXTERNAL; ValueStorage.IMPORT_VAR -> LocalStorage.IMPORT_VAR
        else -> problem("LIB_BODY_UNSUPPORTED", "Parameter cannot be projected as a local statement")
    }, record.declaredType?.let { model.syntax.node(it) as TypeSyntax }, statement?.initializer,
        record.common.flags and DeclarationFlags.NULLABLE != 0L)
}

internal fun ImportedUnit.restoreLambdaParameter(declaration: DeclarationId): LambdaParameterSyntax {
    val record = model.declarations.declaration(declaration) as ValueDeclaration
    require(record.role == ValueRole.LAMBDA_PARAMETER)
    return LambdaParameterSyntax(declaration, record.common.name, record.declaredType?.let { model.syntax.node(it) as TypeSyntax })
}

internal fun ImportedUnit.typeSyntax(reference: TypeRef, environment: EnvironmentId, scope: ScopeId = ScopeId(1)): TypeSyntax = when (val type = model.tables.type(reference)) {
    is LibraryType.UnresolvedNominal -> problem("LIB_SYMBOL_UNRESOLVED", "An explicit unresolved parent has no executable type syntax")
    is LibraryType.Builtin -> if (type.key == "void") TypeSyntax.Void(scope) else TypeSyntax.Name(scope,
        NameUse.Lookup(if (type.key == "Type") "type" else type.key.removePrefix("constructor:"), null, environment, emptyList()), reference)
    is LibraryType.Declaration -> TypeSyntax.Name(scope, NameUse.Declaration(type.target), reference)
    is LibraryType.Parameter -> {
        val (unit, owner) = session.resolve(this, type.owner)
        if (type.role == ParameterRole.NATIVE_TYPE) TypeSyntax.Name(scope,
            NameUse.Lookup(unit.nativeParameter(owner, type.index).typeName, null, environment, emptyList()), reference)
        else {
        val record = unit.model.declarations.declaration(owner)
        val ids = when (record) { is FunctionDeclaration -> if (type.role == ParameterRole.LAMBDA_TYPE) record.normal else record.readonly; is CompoundDeclaration -> record.readonly; else -> error("Invalid parameter owner") }
        require(unit === this) { "A foreign open type parameter requires its owner's signature context" }
        TypeSyntax.Name(scope, NameUse.Local(ids[type.index.toInt()]), reference)
        }
    }
    is LibraryType.Dependent -> model.syntax.node(type.syntax) as TypeSyntax
    is LibraryType.Literal -> TypeSyntax.Literal(scope, type.primitive, type.value)
    is LibraryType.Object -> TypeSyntax.Name(scope,
        NameUse.Lookup("__structural_type__", null, environment, emptyList()), reference)
    is LibraryType.Specialized -> TypeSyntax.Apply(scope, typeSyntax(type.constructor, environment, scope), type.arguments.map { Expression.Literal(scope, it) }, reference)
    is LibraryType.Union -> TypeSyntax.Union(scope, type.alternatives.map { typeSyntax(it, environment, scope) })
    is LibraryType.Intersection -> TypeSyntax.Intersection(scope, type.components.map { typeSyntax(it, environment, scope) })
    is LibraryType.Function -> TypeSyntax.Function(scope, type.parameters.map { typeSyntax(it, environment, scope) }, typeSyntax(type.result, environment, scope), type.execution, type.contexts.map { typeSyntax(it, environment, scope) })
    is LibraryType.Applied -> {
        val constructor = (model.tables.type(type.constructor) as? LibraryType.Builtin)?.key?.removePrefix("constructor:")
        val kind = when (constructor) { "list" -> ContainerKind.LIST; "ImmutableList" -> ContainerKind.IMMUTABLE_LIST; "map" -> ContainerKind.MAP; "dict" -> ContainerKind.DICT; else -> null }
        if (kind != null) TypeSyntax.Container(scope, kind, typeSyntax(type.arguments.single(), environment, scope))
        else TypeSyntax.Apply(scope, typeSyntax(type.constructor, environment, scope), type.arguments.map { Expression.TypeValue(scope, typeSyntax(it, environment, scope)) }, reference)
    }
    is LibraryType.NbtRef -> TypeSyntax.Apply(scope, TypeSyntax.Name(scope, NameUse.Lookup("NBTRef", null, environment, emptyList())),
        listOf(Expression.TypeValue(scope, typeSyntax(type.value, environment, scope))), reference)
}

internal fun ImportedUnit.restoreTemplateDeclaration(declaration: DeclarationId): ProjectionTemplateDeclaration {
    val record = model.declarations.declaration(declaration)
    val access = when (record.common.access) {
        DeclarationAccess.PUBLIC -> ProjectionAccess.PUBLIC
        DeclarationAccess.PROTECTED -> ProjectionAccess.PROTECTED
        DeclarationAccess.PRIVATE -> ProjectionAccess.PRIVATE
    }
    fun boundType(reference: TypeRef): TypeSyntax {
        val scope = ScopeId(1)
        return when (val type = model.tables.type(reference)) {
            is LibraryType.UnresolvedNominal -> problem("LIB_SYMBOL_UNRESOLVED", "An explicit unresolved parent has no executable type syntax")
            is LibraryType.Builtin -> if (type.key == "void") TypeSyntax.Void(scope) else TypeSyntax.Name(scope,
                NameUse.Lookup(name = if (type.key == "Type") "type" else type.key.removePrefix("constructor:"), namespace = null,
                    environment = record.common.environment, candidates = emptyList()), reference)
            is LibraryType.Declaration -> TypeSyntax.Name(scope, NameUse.Declaration(type.target), reference)
            is LibraryType.Parameter -> {
                val (unit, owner) = session.resolve(this, type.owner)
                if (type.role == ParameterRole.NATIVE_TYPE) TypeSyntax.Name(scope,
                    NameUse.Lookup(unit.nativeParameter(owner, type.index).typeName, null, record.common.environment, emptyList()), reference)
                else {
                val declaration = unit.model.declarations.declaration(owner)
                val parameters = when (declaration) { is FunctionDeclaration -> if (type.role == ParameterRole.LAMBDA_TYPE) declaration.normal else declaration.readonly; is CompoundDeclaration -> declaration.readonly; else -> error("Parameter owner is not generic") }
                require(unit === this) { "An open foreign parameter needs its owner's type context" }
                TypeSyntax.Name(scope, NameUse.Local(parameters[type.index.toInt()]), reference)
                }
            }
            is LibraryType.Dependent -> model.syntax.node(type.syntax) as TypeSyntax
            is LibraryType.Literal -> TypeSyntax.Literal(scope, type.primitive, type.value)
            is LibraryType.Object -> TypeSyntax.Name(scope,
                NameUse.Lookup("__structural_type__", null, record.common.environment, emptyList()), reference)
            is LibraryType.Specialized -> TypeSyntax.Apply(scope, boundType(type.constructor), type.arguments.map { Expression.Literal(scope, it) }, reference)
            is LibraryType.Union -> TypeSyntax.Union(scope, type.alternatives.map(::boundType))
            is LibraryType.Intersection -> TypeSyntax.Intersection(scope, type.components.map(::boundType))
            is LibraryType.Function -> TypeSyntax.Function(scope, type.parameters.map(::boundType), boundType(type.result), type.execution, type.contexts.map(::boundType))
            is LibraryType.Applied -> {
                val constructor = model.tables.type(type.constructor) as? LibraryType.Builtin
                val kind = when (constructor?.key?.removePrefix("constructor:")) {
                    "list" -> ContainerKind.LIST; "ImmutableList" -> ContainerKind.IMMUTABLE_LIST
                    "map" -> ContainerKind.MAP; "dict" -> ContainerKind.DICT; else -> null
                }
                if (kind != null) TypeSyntax.Container(scope, kind, boundType(type.arguments.single()))
                else TypeSyntax.Apply(scope, boundType(type.constructor), type.arguments.map { Expression.TypeValue(scope, boundType(it)) }, reference)
            }
            is LibraryType.NbtRef -> TypeSyntax.Apply(scope,
                TypeSyntax.Name(scope, NameUse.Lookup(name = "NBTRef", namespace = null,
                    environment = record.common.environment, candidates = emptyList())),
                listOf(Expression.TypeValue(scope, boundType(type.value))), reference)
        }
    }
    fun declaredType(reference: NodeRef?, bound: TypeRef?): TypeSyntax = reference?.let { model.syntax.node(it) as TypeSyntax }
        ?: bound?.let(::boundType) ?: TypeSyntax.Void(ScopeId(1))
    fun parameter(id: DeclarationId): ProjectionParameter {
        val value = model.declarations.declaration(id) as ValueDeclaration
        return ProjectionParameter(id, value.common.name, declaredType(value.declaredType, value.type), value.defaultBody ?: frozenBodies[id], when (value.variance) {
            Variance.IN -> ProjectionVariance.IN; Variance.OUT -> ProjectionVariance.OUT; Variance.INVARIANT -> ProjectionVariance.INVARIANT
        }, value.resourceKind)
    }
    fun accessor(value: LibraryAccessor): ProjectionAccessor? = when (value) {
        LibraryAccessor.Absent -> null; LibraryAccessor.Simple -> ProjectionAccessor.Simple
        is LibraryAccessor.Function -> {
            val (unit, id) = session.resolve(this, value.target)
            require(unit === this) { "Cross-library accessor projection requires the complete importer" }
            ProjectionAccessor.Block(id, requireNotNull((model.declarations.declaration(id) as FunctionDeclaration).body))
        }
        is LibraryAccessor.Native -> {
            val (unit, id) = session.resolve(this, value.target)
            require(unit === this)
            val binding = requireNotNull((model.declarations.declaration(id) as FunctionDeclaration).native)
            ProjectionAccessor.Native(id, binding.ownerClass.split('.') + binding.method)
        }
    }
    return when (record) {
        is ValueDeclaration -> {
            val property = propertiesByBacking[declaration]
            val optional = record.common.flags and DeclarationFlags.NULLABLE != 0L
            ProjectionTemplateDeclaration.Field(record.common.name, record.storage == ValueStorage.CONST,
                record.declaredType?.let { declaredType(it, record.type) }, optional,
                record.defaultBody ?: frozenBodies[declaration],
                property?.getter?.takeUnless { optional && it == LibraryAccessor.Simple }?.let(::accessor),
                property?.setter?.takeUnless { optional && it == LibraryAccessor.Simple }?.let(::accessor), access,
                record.common.flags and DeclarationFlags.ENTITY != 0L)
        }
        is FunctionDeclaration -> ProjectionTemplateDeclaration.Function(record.common.name, record.readonly.map(::parameter), record.normal.map(::parameter),
            declaredType(null, record.result), record.body, record.common.flags and DeclarationFlags.OVERRIDE != 0L,
            record.common.flags and DeclarationFlags.ABSTRACT != 0L, access, record.contexts.map(::parameter),
            record.common.flags and DeclarationFlags.ENTITY != 0L, record.common.flags and DeclarationFlags.FACTORY != 0L,
            record.typePredicate?.let { name(record.normal[it.parameter]) to declaredType(null, it.target) })
        is ConstructorDeclaration -> ProjectionTemplateDeclaration.Constructor(record.normal.map(::parameter), requireNotNull(record.body), access)
        is OperatorDeclaration -> {
            val (unit, id) = session.resolve(this, record.implementation)
            require(unit === this)
            val implementation = model.declarations.declaration(id) as FunctionDeclaration
            ProjectionTemplateDeclaration.Operation(record.operator, implementation.readonly.map(::parameter), implementation.normal.map(::parameter),
                declaredType(null, implementation.result), implementation.body,
                implementation.native?.let { it.ownerClass.split('.') + it.method }, access)
        }
        else -> problem("LIB_BODY_UNSUPPORTED", "D$declaration is not a source template member")
    }
}
