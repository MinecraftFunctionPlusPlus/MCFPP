package top.mcfpp.library.api

import top.mcfpp.analysis.StructuredNameBinding
import top.mcfpp.analysis.StructuredSessionBindings
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.core.lang.Var
import top.mcfpp.library.compiler.*
import top.mcfpp.library.format.*
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import top.mcfpp.model.compound.*
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.type.*

internal fun ImportedUnit.unresolved(reference: TypeRef): Boolean = unresolvedTypeClosure.getOrPut(reference) { when (val type = model.tables.type(reference)) {
    is LibraryType.UnresolvedNominal -> true
    is LibraryType.Applied -> unresolved(type.constructor) || type.arguments.any(::unresolved)
    is LibraryType.Specialized -> unresolved(type.constructor) || type.arguments.any(::unresolved)
    is LibraryType.Union -> type.alternatives.any(::unresolved)
    is LibraryType.Intersection -> type.components.any(::unresolved)
    is LibraryType.Function -> type.contexts.any(::unresolved) || type.parameters.any(::unresolved) || unresolved(type.result)
    is LibraryType.NbtRef -> unresolved(type.value)
    is LibraryType.Object -> type.fields.any { unresolved(it.type) }
    is LibraryType.Literal -> unresolved(type.primitive) || unresolved(type.value)
    else -> false
} }

internal fun ImportedUnit.unresolved(reference: ConstantRef): Boolean = unresolvedConstantClosure.getOrPut(reference) { when (val value = model.tables.constant(reference)) {
    is ConstantValue.TypeValue -> unresolved(value.value)
    is ConstantValue.Typed -> unresolved(value.type) || unresolved(value.value)
    is ConstantValue.Sequence -> value.elements.any(::unresolved)
    is ConstantValue.Record -> value.fields.any { unresolved(it.value) }
    is ConstantValue.FunctionValue -> unresolved(value.type) || value.captures.any { unresolved(it.value) }
    else -> false
} }

internal fun ImportedUnit.descriptors(): Map<TypeId, MCFPPType> {
    descriptorCache?.takeIf { descriptorVersion == session.typeDirectoryVersion }?.let { return it }
    val result = model.tables.types.indices.asSequence().map { TypeRef(it + 1L) }
        .filterNot(::unresolved).associate { reference -> types.type(reference).let { it.typeId to it } }
    // This directory is session-owned. Keep the concrete map supported by the raw
    // declaration journal; RestoredDefault retains and checkpoints this same identity.
    descriptorCache = result
    descriptorVersion = session.typeDirectoryVersion
    return descriptorCache!!
}

internal fun ImportedUnit.closed(value: Var<*>): ClosedReadonlyBinding = ClosedReadonlyBinding(value.type,
    requireNotNull(StorageAccess.snapshot(value)) { "Readonly value has no complete snapshot" }, StorageAccess.boundTypes(value))

internal fun ImportedUnit.specializeType(constructor: MCFPPType, arguments: List<CompilerValue>): MCFPPType {
    val prototype = (constructor as MCFPPDataTemplateType).template as GenericDataTemplate
    val identity = TypeId.Specialized(prototype.nominalIdentity, arguments)
    return MCFPPGenericDataTemplateType(prototype, arrayListOf(), identity,
        sessionResolver = {
            session.repository.requireOpen()
            val directory = descriptors()
            val vars = arrayListOf<Var<*>>()
            arguments.forEachIndexed { index, value ->
                val type = prototype.structuredSession!!.readonlyType(prototype, index, vars)
                vars.add(StorageAccess.literal(type, value, types = directory))
            }
            prototype.compile(vars)
        }, sessionGuard = session.repository::requireOpen)
}

internal fun ImportedUnit.resolveType(reference: TypeRef, frame: Function?, facts: Map<DeclarationId, ClosedReadonlyBinding>): MCFPPType { return when (val type = model.tables.type(reference)) {
    is LibraryType.Parameter -> {
        val (unit, owner) = session.resolve(this, type.owner)
        if (type.role == ParameterRole.NATIVE_TYPE) return unit.nativeParameter(owner, type.index)
        val ownerRecord = unit.model.declarations.declaration(owner)
        if (ownerRecord is MacroDeclaration) {
            require(type.role == ParameterRole.READONLY)
            return unit.macroParameter(owner, type.index)
        }
        val ids = when (ownerRecord) { is FunctionDeclaration -> if (type.role == ParameterRole.LAMBDA_TYPE) ownerRecord.normal else ownerRecord.readonly; is CompoundDeclaration -> ownerRecord.readonly; else -> error("Invalid parameter owner") }
        val id = ids[type.index.toInt()]
        val lambdaType = if (type.role == ParameterRole.LAMBDA_TYPE && unit === this && frame != null && frame.bodyHandle?.repository === session.repository &&
            model.syntax.bodies.getOrNull((frame.bodyHandle!!.body.value - 1).toInt())?.owner == owner)
            frame.normalParams[type.index.toInt()].type else null
        val value = if (unit === this) facts[id] else null
        val payload = value?.value.let { if (it is CompilerValue.Typed) it.payload else it }
        val actualId = (payload as? CompilerValue.TypeValue)?.id
        if (lambdaType != null) lambdaType
        else if (actualId != null) requireNotNull(value).descriptors[actualId] ?: MCFPPType.resolveTypeId(actualId) ?: error("Readonly type is unbound")
        else if (unit === this) frame?.scope?.getType(unit.name(id))?.takeUnless { it is MCFPPGenericParamType } ?: unit.parameterViews.getValue(id)
        else unit.parameterViews.getValue(id)
    }
    is LibraryType.Dependent -> resolveTypeNode(model.syntax.node(type.syntax) as TypeSyntax, frame, facts)
    is LibraryType.Applied -> when (val constructor = (model.tables.type(type.constructor) as? LibraryType.Builtin)?.key?.removePrefix("constructor:")) {
        "list" -> MCFPPListType(resolveType(type.arguments.single(), frame, facts))
        "ImmutableList" -> MCFPPImmutableListType(resolveType(type.arguments.single(), frame, facts))
        "dict" -> MCFPPDictType(resolveType(type.arguments.single(), frame, facts))
        "map" -> MCFPPMapType(resolveType(type.arguments.single(), frame, facts))
        "NBTRef" -> MCFPPNBTRefType(resolveType(type.arguments.single(), frame, facts))
        "EntityRef" -> MCFPPEntityRefType(resolveType(type.arguments.single(), frame, facts))
        else -> (resolveType(type.constructor, frame, facts) as MCFPPNotCompiledGenericType).compile(*type.arguments.map { resolveType(it, frame, facts) }.toTypedArray())
    }
    is LibraryType.Union -> type.alternatives.map { resolveType(it, frame, facts) }.let { alternatives ->
        if (top.mcfpp.Project.shouldDeferTypeCompositions) TypeCompositions.deferUnion(alternatives)
        else TypeCompositions.union(alternatives)
    }
    is LibraryType.Object -> MCFPPObjectType(type.fields.map { ObjectFieldContract(it.name, resolveType(it.type, frame, facts), it.optional,
        readable = it.readable, writable = it.writable) })
    is LibraryType.Literal -> MCFPPLiteralType(resolveType(type.primitive, frame, facts), types.constant(type.value))
    is LibraryType.Intersection -> if (type.declaration == null) type.components.map { resolveType(it, frame, facts) }.let { components ->
        if (top.mcfpp.Project.shouldDeferTypeCompositions) TypeCompositions.deferIntersection(components)
        else TypeCompositions.intersection(components)
    } else types.type(reference)
    is LibraryType.Function -> MCFPPFunctionType(type.parameters.map { resolveType(it, frame, facts) }, resolveType(type.result, frame, facts), when (type.execution) {
        FunctionExecution.NORMAL -> MCFPPFunctionType.ExecutionCategory.NORMAL
        FunctionExecution.PAUSED -> MCFPPFunctionType.ExecutionCategory.PAUSED
        FunctionExecution.GENERATOR -> MCFPPFunctionType.ExecutionCategory.GENERATOR
    }, type.contexts.map { resolveType(it, frame, facts) })
    is LibraryType.NbtRef -> MCFPPNBTRefType(resolveType(type.value, frame, facts))
    else -> types.type(reference)
} }

internal fun ImportedUnit.resolveTypeNode(node: TypeSyntax, frame: Function?, facts: Map<DeclarationId, ClosedReadonlyBinding>): MCFPPType = when (node) {
    is TypeSyntax.Name -> {
        val id = (node.use as? NameUse.Local)?.target
        if (id != null) {
            val fact = facts[id] ?: frame?.scope?.getVar(name(id))?.let { value -> StorageAccess.snapshot(value)?.let {
                ClosedReadonlyBinding(value.type, it, StorageAccess.boundTypes(value))
            } }
            val payload = fact?.value.let { if (it is CompilerValue.Typed) it.payload else it }
            val typeId = (payload as? CompilerValue.TypeValue)?.id
            if (typeId != null) requireNotNull(fact).descriptors[typeId] ?: MCFPPType.resolveTypeId(typeId) ?: error("Type value has no descriptor")
            else node.resolved?.let { resolveType(it, frame, facts) } ?: parameterViews.getValue(id)
        } else node.resolved?.takeUnless { model.tables.type(it) is LibraryType.Dependent }?.let { resolveType(it, frame, facts) }
            ?: (node.use as? NameUse.Declaration)?.target?.let { target -> val (unit, declaration) = session.resolve(this, target); unit.compounds.type(declaration) }
            ?: (node.use as? NameUse.Lookup)?.let { LibraryBuiltinTypes.restore(if (it.name == "type") "Type" else it.name) }
            ?: error("Type name lacks an author binding")
    }
    is TypeSyntax.Apply -> {
        val constructor = resolveTypeNode(node.base, frame, facts)
        val arguments = node.readonly.map { expression -> evaluate(expression, frame, facts) }
        if (arguments.any { argument ->
            val payload = (argument.constant as? CompilerValue.Typed)?.payload ?: argument.constant
            val descriptor = (payload as? CompilerValue.TypeValue)?.id?.let { argument.descriptors[it] ?: MCFPPType.resolveTypeId(it) }
            argument.constant == null || descriptor is MCFPPGenericParamType || descriptor is UnresolvedType
        }) openType(node)
        else if (constructor is MCFPPNotCompiledGenericType) constructor.compile(*arguments.map { argument ->
            val payload = (argument.constant as? CompilerValue.Typed)?.payload ?: argument.constant
            val id = (payload as CompilerValue.TypeValue).id
            argument.descriptors[id] ?: MCFPPType.resolveTypeId(id) ?: error("Type argument is unbound")
        }.toTypedArray()) else {
            val prototype = (constructor as MCFPPDataTemplateType).template as GenericDataTemplate
            requireNotNull(prototype.compile(arguments.map { argument -> StorageAccess.literal(argument.type,
                requireNotNull(argument.constant), types = argument.descriptors) })).getType()
        }
    }
    is TypeSyntax.Container -> when (node.kind) {
        ContainerKind.LIST -> MCFPPListType(resolveTypeNode(node.argument, frame, facts))
        ContainerKind.IMMUTABLE_LIST -> MCFPPImmutableListType(resolveTypeNode(node.argument, frame, facts))
        ContainerKind.MAP -> MCFPPMapType(resolveTypeNode(node.argument, frame, facts))
        ContainerKind.DICT -> MCFPPDictType(resolveTypeNode(node.argument, frame, facts))
    }
    is TypeSyntax.Union -> node.alternatives.map { resolveTypeNode(it, frame, facts) }.let { alternatives ->
        if (top.mcfpp.Project.shouldDeferTypeCompositions) TypeCompositions.deferUnion(alternatives)
        else TypeCompositions.union(alternatives)
    }
    is TypeSyntax.Object -> MCFPPObjectType(node.fields.map { ObjectFieldContract(it.name, resolveTypeNode(it.type, frame, facts)) })
    is TypeSyntax.Intersection -> node.components.map { resolveTypeNode(it, frame, facts) }.let { components ->
        if (components.any { it is MCFPPGenericParamType || it is UnresolvedType }) openType(node)
        else if (top.mcfpp.Project.shouldDeferTypeCompositions) TypeCompositions.deferIntersection(components)
        else TypeCompositions.intersection(components)
    }
    is TypeSyntax.Vector -> MCFPPVectorType(node.dimensions.toInt())
    is TypeSyntax.Entity -> MCFPPEntityType(node.limit?.let { reference ->
        val value = types.constant(reference).let { if (it is CompilerValue.Typed) it.payload else it }
        (value as CompilerValue.Integral).value.toInt()
    }, node.names)
    is TypeSyntax.Function -> MCFPPFunctionType(node.parameters.map { resolveTypeNode(it, frame, facts) }, resolveTypeNode(node.result, frame, facts), when (node.execution) {
        FunctionExecution.NORMAL -> MCFPPFunctionType.ExecutionCategory.NORMAL
        FunctionExecution.PAUSED -> MCFPPFunctionType.ExecutionCategory.PAUSED
        FunctionExecution.GENERATOR -> MCFPPFunctionType.ExecutionCategory.GENERATOR
    }, node.contexts.map { resolveTypeNode(it, frame, facts) })
    is TypeSyntax.AnonymousData -> compounds.type(node.declaration)
    is TypeSyntax.Void -> MCFPPPrivateType.Void
    is TypeSyntax.Inferred -> evaluate(node.expression, frame, facts).type
}

internal fun ImportedUnit.openType(node: TypeSyntax): MCFPPType = openSyntaxTypes.getOrPut(node) {
    val reference = model.syntax.reference(node)
    val owner = model.syntax.scope(node.scope).owner
    val deferred = LibraryType.Dependent(reference, model.declarations.declaration(owner).common.environment, owner)
    UnresolvedType("<retained-library-type>", session.identities.localType(identity, TypeRef(model.tables.types.size + reference.value))).also {
        dependentTypes[it.typeId] = deferred
    }
}

internal fun ImportedUnit.evaluate(expression: Expression, frame: Function?, facts: Map<DeclarationId, ClosedReadonlyBinding>): DeclarationBinding.Bound {
    val environment = model.declarations.declaration(model.syntax.scope(expression.scope).owner).common.environment
    val file = files.getValue(environment)
    val evaluator = frame ?: Function("__library_type_evaluation", file.namespace.identifier, null).apply { declarationFile = file }
    val provider = factBindings(facts)
    val transientBody = BodyId(model.syntax.bodies.size + model.declarations.declarations.size + 1L)
    val declarations = object : StatementProjectionBindings by this { override fun body(reference: BodyId): SemanticNode = if (reference == transientBody) expression else this@evaluate.body(reference) }
    val registeredProjection = CurrentSyntaxProjection(provider, declarations)
    val registeredContext = registeredProjection.expression(expression)
    val id = session.repository.register(provider, declarations)
    session.repository.registerProjection(session.repository.handle(id, transientBody), registeredProjection, registeredContext)
    return DeclarationBinding(evaluator, emptyMap()).expression(registeredContext)
}

internal fun ImportedUnit.factBindings(facts: Map<DeclarationId, ClosedReadonlyBinding>): StructuredSessionBindings = object : StructuredSessionBindings by this {
    override fun name(use: NameUse, role: NameRole): ProjectedName = if (use is NameUse.Local && use.target in facts)
        ProjectedName(this@factBindings.name(use.target), binding = StructuredNameBinding.Frame(use.target, this@factBindings.name(use.target))) else this@factBindings.name(use, role)
    override fun local(declaration: DeclarationId, frame: Function): Var<*>? = facts[declaration]?.let {
        StorageAccess.literal(it.type, it.value, this@factBindings.name(declaration), it.descriptors)
    } ?: this@factBindings.local(declaration, frame)
    override fun boundType(reference: TypeRef, frame: Function) = resolveType(reference, frame, facts)
    override fun dependentType(syntax: TypeSyntax, frame: Function) = resolveTypeNode(syntax, frame, facts)
    override fun closedConstant(reference: ConstantRef) = boundConstant(reference, null, facts)
    override fun closedConstant(reference: ConstantRef, frame: Function) = boundConstant(reference, frame, facts)
}

internal fun ImportedUnit.boundConstant(reference: ConstantRef, frame: Function?, facts: Map<DeclarationId, ClosedReadonlyBinding>): DeclarationBinding.Bound {
    val descriptors = linkedMapOf<TypeId, MCFPPType>()
    val active = hashSetOf<ConstantRef>()
    fun restore(reference: ConstantRef): Pair<MCFPPType, CompilerValue> {
        check(active.add(reference)) { "Cyclic constant" }
        val result = when (val value = model.tables.constant(reference)) {
            ConstantValue.Null -> MCFPPPrivateType.Null to CompilerValue.NullValue
            is ConstantValue.Integral -> (if (value.value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) MCFPPBaseType.Int else MCFPPNBTType.Long) to CompilerValue.Integral(value.value)
            is ConstantValue.FloatBits -> MCFPPBaseType.Float to CompilerValue.FloatBits(value.bits)
            is ConstantValue.DoubleBits -> MCFPPNBTType.Double to CompilerValue.DoubleBits(value.bits)
            is ConstantValue.Bool -> MCFPPBaseType.Bool to CompilerValue.Bool(value.value)
            is ConstantValue.Text -> MCFPPBaseType.String to CompilerValue.Text(value.value)
            is ConstantValue.TypeValue -> {
                val type = resolveType(value.value, frame, facts); descriptors[type.typeId] = type
                MCFPPConcreteType.Type to CompilerValue.TypeValue(type.typeId)
            }
            is ConstantValue.Nbt -> MCFPPNBTType.NBT to CompilerValue.Nbt(value.snbt)
            is ConstantValue.Sequence -> MCFPPListType(MCFPPBaseType.Any) to CompilerValue.Sequence(value.elements.map { restore(it).second })
            is ConstantValue.Record -> MCFPPDictType(MCFPPBaseType.Any) to CompilerValue.Record(value.fields.associate { it.name to restore(it.value).second })
            is ConstantValue.Typed -> resolveType(value.type, frame, facts).let { type ->
                type to CompilerValue.Typed(type.typeId, restore(value.value).second.let { if (it is CompilerValue.Typed) it.payload else it })
            }
            is ConstantValue.FunctionValue -> resolveType(value.type, frame, facts) to restoreFunctionConstant(value, { restore(it).second }, frame, facts)
        }
        active.remove(reference); descriptors[result.first.typeId] = result.first
        return result
    }
    val (type, value) = restore(reference)
    return DeclarationBinding.Bound(type, if (value is CompilerValue.Typed) value else CompilerValue.Typed(type.typeId, value), descriptors = descriptors)
}

internal fun ImportedUnit.restoreClosedConstant(reference: ConstantRef) = boundConstant(reference, null, emptyMap())

internal fun ImportedUnit.restoreClosedConstant(reference: ConstantRef, frame: Function) = boundConstant(reference, frame, emptyMap())

internal fun ImportedUnit.restoreFunctionConstant(value: ConstantValue.FunctionValue, restore: (ConstantRef) -> CompilerValue,
                                    frame: Function? = null, readonly: Map<DeclarationId, ClosedReadonlyBinding> = emptyMap()): CompilerValue {
    if (frame == null && readonly.isEmpty()) functionConstantCache[value]?.let { return it }
    val (codeUnit, codeId) = session.resolve(this, value.target)
    val record = codeUnit.model.declarations.declaration(codeId) as FunctionDeclaration
    val signature = resolveType(value.type, frame, readonly) as MCFPPFunctionType
    val captured = value.captures.associate { capture -> capture.declaration to restore(capture.value) }
    if (captured.isEmpty() && codeId !in codeUnit.lambdaNodes) {
        val target = codeUnit.heads.getValue(codeId).function
        return CompilerValue.Record(mapOf("target" to CompilerValue.Text(target.namespaceID.toString()), "environment" to CompilerValue.Record(emptyMap())))
    }
    require(codeUnit === this) { "A foreign implementation must be restored by its owning library" }
    val function = Function("__library_${privatePrefix}_${codeId.value}_constant_${constantFunctions.size}",
        files.getValue(record.common.environment).namespace.identifier, null).apply {
        declarationFile = files.getValue(record.common.environment)
        scope.parent.add(declarationFile!!.field)
        returnType = signature.result
    }
    require(record.normal.size == signature.parameters.size)
    val formals = record.normal.zip(signature.parameters).associate { (id, type) ->
        val parameter = FunctionParam(type, name(id), function)
        function.normalParams.add(parameter); function.scope.putVar(parameter.identifier, parameter.buildVar())
        id to parameter
    }
    val capturedTypes = model.tables.types.indices.map { TypeRef(it + 1L) }.mapNotNull { reference ->
        runCatching { resolveType(reference, frame, readonly) }.getOrNull()
    }.associateBy { it.typeId }
    val captures = captured.mapValues { (reference, snapshot) ->
        val (unit, id) = session.resolve(this, reference)
        val typeId = (snapshot as? CompilerValue.Typed)?.type
        val type = typeId?.let { capturedTypes[it] ?: MCFPPType.resolveTypeId(it) }
            ?: (unit.model.declarations.declaration(id) as? ValueDeclaration)?.type?.let { unit.types.type(it) }
            ?: error("Closed capture lacks a declared type")
        ClosedReadonlyBinding(type, snapshot, capturedTypes)
    }
    captures.forEach { (reference, fact) ->
        val (_, id) = session.resolve(this, reference)
        if (name(id) == "this") function.scope.putVar("this", StorageAccess.literal(fact.type, fact.value, "this", fact.descriptors))
    }
    val facts = readonly + captures.mapNotNull { (reference, fact) -> (reference as? DeclarationReference.Local)?.target?.let { it to fact } }.toMap()
    val lambda = lambdaNodes[codeId]
    val bodyId = requireNotNull(record.body)
    val original = body(bodyId) as Statement.Block
    val root = original.copy(statements = original.statements + listOfNotNull(lambda?.tail?.let {
        if (signature.result == MCFPPPrivateType.Void) Statement.Evaluate(original.scope, it) else Statement.Return(original.scope, it)
    }))
    val provider = object : StructuredSessionBindings by this, StatementProjectionBindings by this, StructuredFunctionSignatures {
        override fun body(reference: BodyId): SemanticNode = if (reference == bodyId) root else this@restoreFunctionConstant.body(reference)
        override fun local(declaration: DeclarationId, frame: Function): Var<*>? = formals[declaration]?.let { frame.scope.getVar(it.identifier) }
            ?: captures[DeclarationReference.Local(declaration)]?.let { StorageAccess.literal(it.type, it.value, this@restoreFunctionConstant.name(declaration), it.descriptors) }
            ?: this@restoreFunctionConstant.local(declaration, frame)
        override fun formal(declaration: DeclarationId) = formals[declaration] ?: this@restoreFunctionConstant.formal(declaration)
        override fun declaration(reference: DeclarationReference): StructuredNameBinding = captures[reference]?.let { fact ->
            StructuredNameBinding.Value { StorageAccess.literal(fact.type, fact.value, types = fact.descriptors) }
        } ?: this@restoreFunctionConstant.declaration(reference)
        override fun boundType(reference: TypeRef, frame: Function) = resolveType(reference, frame, facts)
        override fun dependentType(syntax: TypeSyntax, frame: Function) = resolveTypeNode(syntax, frame, facts)
        override fun dependentType(type: MCFPPType, frame: Function): MCFPPType? = dependentTypes[type.typeId]?.let { resolveTypeNode(model.syntax.node(it.syntax) as TypeSyntax, frame, facts) }
        override fun declaredType(type: MCFPPType, function: Function, readonly: Map<String, ClosedReadonlyBinding>): MCFPPType? =
            dependentTypes[type.typeId]?.let { resolveTypeNode(model.syntax.node(it.syntax) as TypeSyntax, function, facts) }
    }
    val library = session.repository.register(provider, provider)
    function.bodyHandle = session.repository.handle(library, bodyId)
    constantFunctions.add(function)
    return CompilerValue.Record(mapOf("target" to CompilerValue.Text(function.namespaceID.toString()), "environment" to CompilerValue.Record(emptyMap()))).also {
        if (frame == null && readonly.isEmpty()) functionConstantCache[value] = it
    }
}

internal fun ImportedUnit.restoreBoundType(reference: TypeRef, frame: Function): MCFPPType? {
    val type = model.tables.type(reference)
    if (type is LibraryType.Parameter && type.role == ParameterRole.LAMBDA_TYPE) {
        val (unit, owner) = session.resolve(this, type.owner)
        if (unit !== this || frame.bodyHandle?.repository !== session.repository ||
            model.syntax.bodies.getOrNull((frame.bodyHandle!!.body.value - 1).toInt())?.owner != owner) return null
    }
    return resolveType(reference, frame, emptyMap())
}

internal fun ImportedUnit.restoreDependentType(syntax: TypeSyntax, frame: Function): MCFPPType = resolveTypeNode(syntax, frame, emptyMap())

internal fun ImportedUnit.restoreDependentType(type: MCFPPType, frame: Function): MCFPPType? = dependentTypes[type.typeId]?.let { resolveTypeNode(model.syntax.node(it.syntax) as TypeSyntax, frame, emptyMap()) }

internal fun ImportedUnit.restoreDeclaredType(type: MCFPPType, function: Function, readonly: Map<String, ClosedReadonlyBinding>): MCFPPType? {
    val facts = parameters.filterValues { it.function === function }.mapNotNull { (id, parameter) -> readonly[parameter.identifier]?.let { id to it } }.toMap()
    dependentTypes[type.typeId]?.let { return resolveTypeNode(model.syntax.node(it.syntax) as TypeSyntax, function, facts) }
    val parameter = parameterViews.entries.firstOrNull { it.value.typeId == type.typeId }
    if (parameter != null) {
        val value = facts[parameter.key] ?: readonly[name(parameter.key)] ?: return function.scope.getType(name(parameter.key))?.takeUnless { it is MCFPPGenericParamType }
        val payload = if (value.value is CompilerValue.Typed) value.value.payload else value.value
        val actual = (payload as? CompilerValue.TypeValue)?.id ?: return null
        return value.descriptors[actual] ?: MCFPPType.resolveTypeId(actual)
    }
    return null
}
