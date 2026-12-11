package top.mcfpp.library.compiler

import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.library.api.SourceCompoundIndex
import top.mcfpp.library.format.*
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import top.mcfpp.model.Member
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.compound.*
import top.mcfpp.core.lang.Var
import top.mcfpp.type.*
import java.security.MessageDigest
import top.mcfpp.library.compiler.LibraryCaptureState.ReadonlySlot
import top.mcfpp.library.compiler.LibraryCaptureState.CapturedSourceType
import top.mcfpp.library.compiler.LibraryCaptureState.LambdaHead
import top.mcfpp.library.compiler.LibraryCaptureState.Frame

internal fun LibraryCaptureState.capturePreparedBody(function: Function): Statement.Block? {
    if (selection.initializers.any { it === function }) {
        val top = compounds.unit(file(function)).topStatement() ?: return null
        return withScope(top, null) { scope -> Statement.Block(scope, top.statement().map(StatementBridge(bindings)::statement)) }
    }
    return compounds.accessorExpression(function)?.let { accessor ->
    withScope(accessor.expression, null) { scope ->
        val expression = (accessor.expression as? Parser.JavaReferContext)?.let { reference ->
            val parts = reference.Identifier().map { it.canonicalName }
            val root = when (parts.first()) {
                "this" -> Expression.This(scope, owner(reference))
                "super" -> Expression.Super(scope, owner(reference))
                else -> Expression.Name(scope, name(parts.first(), null, NameRole.VALUE, reference))
            }
            parts.drop(1).fold<String, Expression>(root) { receiver, member ->
                Expression.Member(scope, receiver, member, candidates = memberCandidates(receiver, member, reference))
            }
        } ?: StatementBridge(bindings).expression(accessor.expression)
        Statement.Block(scope, listOf(if (accessor.getter) Statement.Return(scope, expression)
            else Statement.Assign(scope, Expression.Name(scope, name("field", null, NameRole.VALUE, accessor.expression)), "=", expression)))
    }
    }
}

internal fun LibraryCaptureState.captureReserveParameter(owner: DeclarationId, parameter: FunctionParam, readonly: Boolean, index: Int): DeclarationId =
    parameterIds.getOrPut(Triple(owner, readonly, index)) { reserve().also {
        register(parameter, it)
        valueTypes[it] = parameter.type
        if (parameter.type is UnresolvedType) source(parameter.function)?.parameters?.let { syntax ->
            val declared = if (readonly) syntax.readOnlyParams()?.readOnlyParameterList()?.readOnlyParameter()?.getOrNull(index)?.type()
                else syntax.normalParams().parameterList()?.parameter()?.getOrNull(index)?.type()
            declared?.let { compounds.rememberDeclaredType(parameter.type, it) }
        }
        if (readonly) {
            val slot = ReadonlySlot(owner, index); readonlySlots[it] = slot
            if (parameter.type == MCFPPConcreteType.Type) parameter.function.scope.getType(parameter.identifier)?.let { view -> parameterTypes[view.typeId] = slot }
        }
    } }

internal fun LibraryCaptureState.capturePublishParameter(id: DeclarationId, parameter: FunctionParam, readonly: Boolean, index: Int) = publish(id, parameter.identifier)

internal fun <T> LibraryCaptureState.captureInFunction(function: Function, owner: DeclarationId, environment: EnvironmentId, action: () -> T): T {
    @Suppress("UNCHECKED_CAST")
    capturedFunctions[function]?.let { return it as T }
    val previous = currentOrNull()
    val previousOwner = currentOwner; val previousEnvironment = currentEnvironment; val previousCompound = currentCompound
    current = function; currentOwner = owner; currentEnvironment = environment
    currentCompound = function.owner as? DataTemplate
    if (function is NativeFunction) registerNativeTypes(function, owner)
    return try { withScope(function.ast ?: ParserRuleContext(), owner) { action() }.also { result ->
        if (result != null) capturedFunctions[function] = result as Any
    } } finally {
        if (previous != null) current = previous
        currentOwner = previousOwner; currentEnvironment = previousEnvironment; currentCompound = previousCompound
    }
}

internal fun LibraryCaptureState.captureScope(site: ParserRuleContext): ScopeId = frames.last().id

internal fun <T> LibraryCaptureState.captureWithScope(site: ParserRuleContext, owner: DeclarationId?, action: (ScopeId) -> T): T {
    val id = ScopeId(scopes.size + 1L); val declaration = owner ?: currentOwner
    scopes.add(ScopeRecord(declaration, frames.lastOrNull()?.id, emptyList()))
    frames.add(Frame(id, declaration))
    return try { action(id) } finally { frames.removeAt(frames.lastIndex) }
}

internal fun LibraryCaptureState.publish(id: DeclarationId, name: String) {
    val frame = frames.last()
    require(frame.names.putIfAbsent(name, id) == null) { "Duplicate local name $name" }
    val index = (frame.id.value - 1).toInt()
    scopes[index] = scopes[index].copy(bindings = scopes[index].bindings + id)
}

internal fun LibraryCaptureState.capturePublishLocal(declaration: DeclarationId, name: String, site: ParserRuleContext) = publish(declaration, name)

internal fun LibraryCaptureState.captureReserveLocal(site: Parser.FieldDeclarationContext): DeclarationId = (globalSites[site] ?: reserve()).also {
    sourceLocals[it] = site
    ordinal(it, frames.last().owner)
}

internal fun LibraryCaptureState.captureCompleteLocal(declaration: DeclarationId, facts: LocalDeclarationFacts) {
    val global = sourceLocals[declaration]?.let(globalSites::get) == declaration
    // Import allocates globals before replaying their initializer bodies.
    val actual = if (global) valueTypes.getValue(declaration) else
        facts.declaredType?.let(::actualType) ?: facts.initializer?.let(::inferredExpressionType)
            ?: unsupported("Cannot infer local ${facts.name}; supply an explicit supported type")
    valueTypes[declaration] = actual
    val node = facts.declaredType?.let { storeNode(declaration, it) }
    val owner = frames.last().owner
    val flags = (if (facts.storage == LocalStorage.CONST) DeclarationFlags.CONST else 0) or
        (if (facts.nullable) DeclarationFlags.NULLABLE else 0)
    put(declaration, ValueDeclaration(DeclCommon(null, null, facts.name, owner, currentEnvironment,
        DeclarationAccess.PRIVATE, flags),
        if (global) ValueRole.GLOBAL else ValueRole.LOCAL, when (facts.storage) {
            LocalStorage.VAR -> ValueStorage.VAR; LocalStorage.CONST -> ValueStorage.CONST
            LocalStorage.EXTERNAL -> ValueStorage.EXTERNAL; LocalStorage.IMPORT_VAR -> ValueStorage.IMPORT_VAR
        }, type(actual, owner, node), node, null, null))
}

internal fun LibraryCaptureState.captureName(name: String, namespace: String?, role: NameRole, site: ParserRuleContext): NameUse {
    if (site is Parser.NamespaceIDContext && site.VecType() != null)
        return NameUse.Lookup(name, null, currentEnvironment, emptyList())
    if (role == NameRole.TYPE && namespace == null && site is Parser.TypeBodyContext &&
        name in setOf("NBTRef", "NBTView", "EntityRef", "ScoreRef", "BlockRef")) {
        // Capture the reserved head even when an open type argument prevents resolution of the application.
        return NameUse.Lookup(name, null, currentEnvironment, emptyList())
    }
    if (role == NameRole.TYPE && namespace == null &&
        site is Parser.TypeBodyContext && site.normalType()?.text == name) {
        // Reserved primitive syntax keeps its declared type even when the field's
        // prepared descriptor has been narrowed to a compile-time literal.
        val key = requireNotNull(LibraryBuiltinTypes.protocolKey(builtin(name).typeId))
        return NameUse.Lookup(key, null, currentEnvironment, emptyList())
    }
    if (role == NameRole.VALUE && namespace == null && top.mcfpp.core.lang.context.ContextCallbacks.recognizesGlobal(name))
        return NameUse.Lookup(name, null, currentEnvironment, emptyList())
    if (namespace == null) frames.asReversed().firstNotNullOfOrNull { it.names[name] }?.let { id ->
        if (role == NameRole.VALUE || id in readonlySlots) return NameUse.Local(id)
    }
    if (role == NameRole.VALUE && namespace == null) file(current).field.vars[name]?.let { value ->
        globalVariables[value]?.let { return NameUse.Declaration(DeclarationReference.Local(it)) }
    }
    if (role == NameRole.TYPE) {
        // The name denotes the application's base declaration. A surrounding Child<T>
        // context can carry an unresolved type for the whole application, not for Child.
        val actual = declaredType(current, name, namespace) ?: resolveSourceType(site)
            ?: unsupported("Type name $name has no author binding")
        val alias = compounds.entries.firstOrNull { it.kind == 10 && it.name == name && (namespace ?: file(current).namespace.identifier) == it.namespace }
        val local = alias ?: compounds.types[actual.typeId]?.let(compounds::entry)
        if (local != null) return NameUse.Declaration(DeclarationReference.Local(objects.getValue(local.value)))
        LibraryBuiltinTypes.protocolKey(actual.typeId)?.let { key ->
            return NameUse.Lookup(key, null, currentEnvironment, emptyList())
        }
        if (actual.typeId is TypeId.Applied)
            return NameUse.Lookup(name, namespace, currentEnvironment, emptyList())
        val reference = selection.ownership.typeReference(actual.typeId)
            ?: unsupported("Type name $name needs an explicit dependency declaration binding")
        return NameUse.Declaration(reference)
    }
    if (namespace == null) frames.asReversed().firstNotNullOfOrNull { it.names[name] }?.let { return NameUse.Local(it) }
    val template = current.owner as? DataTemplate ?: currentCompound
    if (namespace == null && template != null) {
        val fieldName = if (name == "field") current.accessorField ?: name else name
        template.scope.getVar(fieldName)?.let { field ->
            val declared = field.declaredParentTemplate?.scope?.getVar(field.identifier) ?: field
            if (compounds.entry(declared) != null || selection.ownership.declarationReference(declared) != null)
                return NameUse.Declaration(reference(declared))
        }
    }
    val candidates = candidates(current, name, namespace)
    if (candidates.isEmpty()) {
        val source = file(current)
        val localMacros = selection.macros.filter { macro ->
            val identifier = macro.descriptor.identifier.ifEmpty { macro.descriptor.methodName }
            if (namespace != null) macro.namespace == namespace && identifier == name else {
                macro.namespace == source.namespace.identifier && identifier == name || compounds.unit(source).importDeclaration().any { declaration ->
                    val target = declaration.importType()
                    val identifiers = declaration.Identifier()
                    val alias = if (declaration.AS() != null) identifiers.first().canonicalName else null
                    declaration.FROM() == null && target.namespacePath().text == macro.namespace &&
                        ((target.Identifier()?.canonicalName ?: target.MAP()?.text)
                            ?.let { it == identifier && (alias ?: identifier) == name } ?: (identifier == name))
                }
            }
        }.map { DeclarationReference.Local(objects.getValue(it.descriptor)) }
        val macros = localMacros + selection.ownership.macroReferences(namespace, name, source)
        if (macros.isNotEmpty()) return NameUse.Lookup(name, namespace, currentEnvironment, macros)
        val type = declaredType(current, name, namespace) ?: unsupported("Unbound author-environment value $name")
        compounds.entries.firstOrNull { it.kind == 10 && it.name == name &&
            (namespace ?: source.namespace.identifier) == it.namespace }?.let { alias ->
            return NameUse.Declaration(DeclarationReference.Local(objects.getValue(alias.value)))
        }
        if (LibraryBuiltinTypes.protocolKey(type.typeId) != null) {
            val use = NameUse.Lookup(name, namespace, currentEnvironment, emptyList())
            builtinValueUses[use] = this.type(type, currentOwner, null)
            return use
        }
        val local = compounds.types[type.typeId]
        return NameUse.Declaration(if (local != null) reference(local) else selection.ownership.typeReference(type.typeId)
            ?: unsupported("Type value $name needs a package binding"))
    }
    return NameUse.Lookup(name, namespace, currentEnvironment, candidates.map(::reference))
}

internal fun LibraryCaptureState.captureDestination(name: String, site: Parser.TryStoreStatementContext) = this.name(name, null, NameRole.VALUE, site)

internal fun LibraryCaptureState.knownType(expression: Expression): MCFPPType? = when (expression) {
    is Expression.Name -> when (val use = expression.use) {
        is NameUse.Local -> valueTypes[use.target]
        is NameUse.Declaration -> (use.target as? DeclarationReference.Local)?.target?.let { valueTypes[it] ?: when (val value = objectById[it]) {
            is Var<*> -> value.type; is CompoundData -> value.getType(); is MCFPPTypeAliasType -> value.cachedTarget; is MCFPPType -> value; else -> null
        } }
        is NameUse.Lookup -> builtinValueUses[use]?.let(actualTypes::get)
    }
    is Expression.This -> lexicalReceiver()
    is Expression.Super -> lexicalReceiver()?.parentType?.firstOrNull()
    is Expression.TypeValue -> actualType(expression.type)
    is Expression.Group -> expression.value?.let(::knownType)
    is Expression.Cast -> actualType(expression.target)
    is Expression.Literal -> (constants[(expression.constant.value - 1).toInt()] as? ConstantValue.Typed)?.type?.let(actualTypes::get)
    is Expression.Unary -> knownType(expression.operand)
    is Expression.Binary -> if (expression.operator == "?:" && expression.right !is Expression.EarlyReturn) {
        val left = knownType(expression.left)
        val right = knownType(expression.right)
        if (left != null && right != null) top.mcfpp.analysis.OptionalExpressions.resultType(left, right) else null
    } else knownType(expression.left)
    is Expression.Index -> knownType(expression.receiver)?.let { type ->
        if (top.mcfpp.core.lang.ref.NbtSchemaResolver.isAddress(type))
            top.mcfpp.core.lang.ref.NbtSchemaResolver.index(type)?.let { MCFPPNBTRefType(it.valueType) }
        else (type as? MCFPPVectorType)?.componentType ?: (type as? MCFPPTypeWithGeneric)?.generic?.singleOrNull()
    }
    is Expression.ListValue -> expression.elements.firstOrNull()?.let(::knownType)?.let(::MCFPPListType)
    is Expression.Member -> knownType(expression.receiver)?.let { type ->
        if (top.mcfpp.core.lang.ref.NbtSchemaResolver.isAddress(type))
            top.mcfpp.core.lang.ref.NbtSchemaResolver.field(type, expression.name)?.let { MCFPPNBTRefType(it.type) }
        else type.instanceData.scope.getVar(expression.name)?.type
    }
    is Expression.Call -> {
        val refs = when (val callee = expression.callee) {
            is Expression.Name -> when (val use = callee.use) { is NameUse.Declaration -> listOf(use.target); is NameUse.Lookup -> use.candidates; else -> emptyList() }
            is Expression.Member -> callee.candidates.orEmpty()
            else -> emptyList()
        }
        refs.mapNotNull { (it as? DeclarationReference.Local)?.target?.let(objectById::get) as? Function }
            .map { it.returnType }.distinctBy { it.typeId }.singleOrNull()
    }
    else -> null
}?.let { actual ->
    val inferred = if (actual is CapturedSourceType) actual else inferredSourceTypes[actual]
    when {
        inferred?.syntax is TypeSyntax.Inferred -> knownType((inferred.syntax as TypeSyntax.Inferred).expression)
        compounds.inferredType(actual) != null -> null
        else -> actual
    }
}

internal fun LibraryCaptureState.captureMemberCandidates(receiver: Expression, name: String, site: ParserRuleContext): List<DeclarationReference>? {
    val actual = knownType(receiver) ?: return null
    // Address projections are rebound from their explicit type argument in the importing body.
    // Freezing a native candidate here would give later calls the open return type NBTRef<U>.
    if (top.mcfpp.core.lang.ref.NbtSchemaResolver.isAddress(actual) && name in setOf("path", "view")) return null
    if (actual is UnresolvedType || actual is CapturedSourceType || actual is MCFPPGenericParamType || actual == MCFPPBaseType.Any) return null
    val static = receiver is Expression.TypeValue || (receiver as? Expression.Name)?.use.let { use ->
        builtinValueUses.containsKey(use) || ((use as? NameUse.Declaration)?.target as? DeclarationReference.Local)?.target?.let { objectById[it] is CompoundData || objectById[it] is MCFPPType } == true
    }
    val scope = (if (static) actual.objectData else actual.instanceData).scope
    val candidates = scope.getFunctionCandidates(name, current).filter { !it.actualCallBody }
    // Intrinsic members are recreated from the nominal entity template on import.
    // Leave their calls as member lookups instead of references to source declarations.
    if (candidates.any { it is top.mcfpp.core.lang.entity.EntityTemplates.SummonFunction }) return null
    // Imported generic templates recreate native methods when their concrete receiver is bound.
    val specialization = (actual as? MCFPPDataTemplateType)?.template as? CompiledGenericDataTemplate
    if (specialization != null && selection.ownership.isDependencyDeclaration(specialization.originTemplate) &&
        candidates.any { it is NativeFunction && coreNative(it) && selection.ownership.functionReference(it) == null }) return null
    return identityDistinct(candidates).map { function ->
        if (functions.containsKey(function) || function.ast != null && functions.keys.any { it.ast === function.ast && it.identifier == function.identifier }) reference(function)
        else selection.ownership.functionReference(function) ?: selection.ownership.declarationReference(function) ?: when {
            function is NativeFunction && function.javaMethod.declaringClass.classLoader === MCFPPType::class.java.classLoader &&
                (function.javaMethod.declaringClass.name.startsWith("top.mcfpp.mni.") || function.javaMethod.declaringClass.name.startsWith("top.mcfpp.core.")) -> builtinTarget(function, actual)
            else -> foreign(function)
        }
    }.distinct()
}

internal fun LibraryCaptureState.builtinTarget(original: NativeFunction, receiver: MCFPPType): DeclarationReference {
    val source = currentOrNull()?.let(::file) ?: selection.ownedSources.firstOrNull() ?: allFunctions.firstOrNull()?.let(::file)
        ?: unsupported("A native linkage needs an owned author environment")
    val substitutions = nativeTypeNames(original).associateWith { MCFPPGenericParamType(it, arrayListOf(MCFPPBaseType.Any)) as MCFPPType }.toMutableMap()
    if (receiver is MCFPPTypeWithGeneric && receiver.generic.size == 1 && "E" in substitutions) substitutions["E"] = receiver.generic.single()
    fun replace(type: MCFPPType): MCFPPType = (type as? MCFPPTypeWithGeneric)?.replaceGenericParam(substitutions) ?: type
    val wrapper = NativeFunction(original.identifier, source.namespace.identifier, original.javaMethod).apply {
        declarationFile = source; accessModifier = Member.AccessModifier.PRIVATE
        caller = receiver; returnType = replace(original.returnType); returnsConstWhenArgsConst = original.returnsConstWhenArgsConst
    }
    fun parameter(source: FunctionParam, readonly: Boolean) = FunctionParam(replace(source.type), source.identifier, wrapper, source.hasDefault, readonly, source.nullable).also {
        it.defaultValue = source.defaultValue; it.defaultTypes = source.defaultTypes; it.defaultContext = source.defaultContext; it.defaultBodyHandle = source.defaultBodyHandle
    }
    original.readOnlyParams.forEach { wrapper.readOnlyParams.add(parameter(it, true)) }
    original.normalParams.forEach { wrapper.normalParams.add(parameter(it, false)) }
    val key = LibraryBinaryWriter().apply {
        string(original.javaMethod.declaringClass.name); string(original.javaMethod.name)
        list(original.javaMethod.parameterTypes.toList()) { string(it.name) }; string(original.javaMethod.returnType.name)
        TypeTableCodec.writeDeclarationKey(this, DeclarationKey(wrapper.namespace, emptyList(), 2, original.identifier,
            DeclarationSignature(wrapper.readOnlyParams.map { signatureType(null, it.type, wrapper) }, wrapper.normalParams.map { signatureType(null, it.type, wrapper) }, signatureType(null, receiver, wrapper))))
    }.toByteArray()
    val stable = MessageDigest.getInstance("SHA-256").digest(key).joinToString("") { "%02x".format(it.toInt() and 255) }
    builtinTargets[stable]?.let { return reference(it) }
    builtinTargets[stable] = wrapper; builtinTargetFunctions.add(wrapper); builtinNames[wrapper] = original.identifier; builtinIdentityKeys[wrapper] = stable
    val id = reserve(); register(wrapper, id)
    wrapper.readOnlyParams.forEachIndexed { index, p -> reserveParameter(id, p, true, index) }
    wrapper.normalParams.forEachIndexed { index, p -> reserveParameter(id, p, false, index) }
    registerNativeTypes(wrapper, id)
    FunctionDeclarations.capture(wrapper, id, bindings).also { captured -> captured.parameters.forEach { (parameter, value) -> put(parameter, value) }; put(id, captured.declaration) }
    return DeclarationReference.Local(id)
}

internal fun LibraryCaptureState.coreNative(function: NativeFunction): Boolean = function.javaMethod.declaringClass.let {
    it.classLoader === MCFPPType::class.java.classLoader && (it.name.startsWith("top.mcfpp.mni.") || it.name.startsWith("top.mcfpp.core."))
}

internal fun LibraryCaptureState.captureStoreNode(owner: DeclarationId, node: TypeSyntax): NodeRef = storedNodeReferences.getOrPut(node) { NodeRef(storedNodes.size + storedExpressions.size + 1L).also { reference ->
    storedNodes[reference] = node
    val index = rootCounts.getOrDefault(owner, 0); rootCounts[owner] = index + 1
    roots.add(SyntaxRoot(owner, listOf(index), node))
} }

internal fun LibraryCaptureState.captureStoreBody(body: SyntaxBodySource): BodyId = BodyId(bodySources.size + 1L).also { bodySources.add(body) }

internal fun LibraryCaptureState.captureStoreExpressionNode(owner: DeclarationId, node: Expression): NodeRef =
    NodeRef(storedNodes.size + storedExpressions.size + 1L).also { reference ->
        storedExpressions[reference] = node
        val index = rootCounts.getOrDefault(owner, 0); rootCounts[owner] = index + 1
        roots.add(SyntaxRoot(owner, listOf(index), node))
    }

internal fun LibraryCaptureState.captureReserveIterationVariable(site: Parser.ForeachStatementContext, iterable: Expression): DeclarationId {
    return reserve().also { id ->
        val element = inferredExpressionType(Expression.Index(iterable.scope, iterable, Expression.Literal(iterable.scope,
            intern(ConstantValue.Typed(typeIdentity(MCFPPBaseType.Int.typeId), intern(ConstantValue.Integral(0)))))))
        valueTypes[id] = element
        val owner = frames.last().owner
        ordinal(id, owner)
        put(id, ValueDeclaration(DeclCommon(null, null, site.Identifier().canonicalName, owner, currentEnvironment,
            DeclarationAccess.PRIVATE, 0), ValueRole.LOCAL, ValueStorage.VAR, this.type(element, owner, null), null, null, null))
    }
}

internal fun LibraryCaptureState.captureExecutePathPart(site: Parser.VarContext, capture: StatementBridge): Expression =
    ExpressionBridge(object : ExpressionCaptureBindings by bindings {
        override fun name(name: String, namespace: String?, role: NameRole, site: ParserRuleContext): NameUse =
            NameUse.Lookup(name, namespace, currentEnvironment, emptyList())
    }).expression(site)

internal fun LibraryCaptureState.captureReserveLambda(site: Parser.InlineLambdaContext): LambdaAllocation {
    val owner = frames.last().owner
    val declaration = reserve().also { ordinal(it, owner) }
    lambdaHeads[declaration] = LambdaHead(owner, currentEnvironment)
    val body = BodyId(bodySources.size + 1L).also { bodySources.add(null) }
    fun usesIt(tree: ParseTree): Boolean = when {
        tree is Parser.InlineLambdaContext -> false
        tree is Parser.VarWithSuffixContext && tree.Identifier().canonicalName == "it" -> true
        else -> (0 until tree.childCount).any { usesIt(tree.getChild(it)) }
    }
    val names = site.lambdaParameterList()?.lambdaParameter()?.map { it.Identifier().canonicalName } ?: if (usesIt(site.lambdaBody())) listOf("it") else emptyList()
    return LambdaAllocation(declaration, body, names.map { LambdaParameterSlot(reserve(), it) })
}

internal fun LibraryCaptureState.captureCompleteLambdaParameters(allocation: LambdaAllocation, parameters: List<LambdaParameterSyntax>, explicit: Boolean) {
    parameters.forEachIndexed { index, parameter ->
        val declared = parameter.declaredType?.let { storeNode(parameter.declaration, it) }
        val actual = parameter.declaredType?.let(::actualType)
        actual?.let { valueTypes[parameter.declaration] = it }
        put(parameter.declaration, ValueDeclaration(DeclCommon(null, null, parameter.name, allocation.declaration,
            currentEnvironment, DeclarationAccess.PRIVATE, 0), ValueRole.LAMBDA_PARAMETER, ValueStorage.PARAMETER,
            actual?.let { type(it, allocation.declaration, declared) }, declared, null, null, parameterIndex = index.toLong()))
    }
}

internal fun LibraryCaptureState.captureCompleteLambda(allocation: LambdaAllocation, body: LambdaBodyCapture) {
    val head = lambdaHeads.getValue(allocation.declaration)
    bodySources[(allocation.body.value - 1).toInt()] = SyntaxBodySource(allocation.declaration, head.environment, BodyRole.LAMBDA, body.root, body.captures)
    put(allocation.declaration, FunctionDeclaration(DeclCommon(null, null, "lambda", head.owner, head.environment,
        DeclarationAccess.PRIVATE, 0), FunctionExecutionKind.ORDINARY, null, emptyList(), allocation.parameters.map { it.declaration }, null, allocation.body, null))
}

internal fun LibraryCaptureState.lexicalReceiver(): MCFPPType? {
    val owner = current.owner ?: currentCompound
    if (owner is ObjectDataTemplate || owner is GenericObjectDataTemplate || current.isStatic && current !is ExtensionFunction) return null
    return receiver(current) ?: owner?.getType()
}

internal fun LibraryCaptureState.captureReceiverCapture(owner: DeclarationReference): DeclarationReference? {
    val actual = lexicalReceiver() ?: return null
    val frame = frames.takeWhile { it.owner !in lambdaHeads }.lastOrNull() ?: return null
    val id = receiverDeclarations.getOrPut(frame.owner) {
        reserve().also { declaration ->
            ordinal(declaration, frame.owner)
            valueTypes[declaration] = actual
            put(declaration, ValueDeclaration(DeclCommon(null, null, "this", frame.owner, currentEnvironment,
                DeclarationAccess.PRIVATE, 0), ValueRole.LOCAL, ValueStorage.PARAMETER, type(actual, frame.owner, null), null, null, null))
            frame.names["this"] = declaration
            val index = (frame.id.value - 1).toInt()
            scopes[index] = scopes[index].copy(bindings = scopes[index].bindings + declaration)
        }
    }
    return DeclarationReference.Local(id)
}

internal fun LibraryCaptureState.captureDeclarationCapture(reference: DeclarationReference): DeclarationReference? {
    val target = (reference as? DeclarationReference.Local)?.target?.let(objectById::get) ?: foreignFunctions[reference]
        ?: (current.owner as? DataTemplate ?: currentCompound)?.scope?.allVars?.firstOrNull { selection.ownership.declarationReference(it) == reference }
        ?: return null
    val member = target as? Member ?: return null
    if (member.isStatic) return null
    val owner = when (target) { is Function -> target.owner; is Var<*> -> target.parentTemplate(); else -> null }
    val receiver = lexicalReceiver() ?: return null
    if (owner == null || !receiver.instanceData.isSubOf(owner)) return null
    return receiverCapture(reference)
}

internal fun LibraryCaptureState.captureAnonymousType(site: Parser.AnonymousTemplateTypeContext, capture: ExpressionBridge): DeclarationId =
    id(compounds.anonymous(site, file(current), current), frames.last().owner)

internal fun LibraryCaptureState.ordinal(id: DeclarationId, owner: DeclarationId) {
    privateOrdinals[id] = localOrdinals.getOrDefault(owner, 0L)
    localOrdinals[owner] = privateOrdinals.getValue(id) + 1
}

internal fun LibraryCaptureState.captureTemplateMember(site: Parser.TemplateMemberDeclarationContext, capture: StatementBridge): TemplateMember =
    site.templateMember().annotation()?.let { TemplateMember.AnnotationApplication(scope(site), metadata.annotation(compounds.annotation(it)),
        compounds.annotationTargets(site).map { target -> objects.getValue(target.value) }) }
        ?: TemplateMember.Declaration(scope(site), objects.getValue(compounds.member(site).value))

internal fun LibraryCaptureState.captureAnnotationConstruction(site: Parser.AnnotationContext, capture: StatementBridge): TemplateMember.AnnotationConstruction? {
    val provider = compounds.annotationConstruction(site) ?: return null
    val member = site.parent as? Parser.TemplateMemberContext
    val declaration = member?.parent as? Parser.TemplateMemberDeclarationContext ?: unsupported("Deferred annotation has no source member")
    return TemplateMember.AnnotationConstruction(scope(site), providerReference(annotationCodecs.captureBinding(provider)),
        site.annotationArgs()?.expressionList()?.expression().orEmpty().map(capture::expression), compounds.annotationTargets(declaration).map { objects.getValue(it.value) })
}

internal fun <T> LibraryCaptureState.captureInCompound(value: DataTemplate, owner: DeclarationId, action: () -> T): T {
    fun parentScope(index: Int, parents: List<Any>): T {
        if (index == parents.size) return inSourceOwner(requireNotNull(compounds.entry(value)), owner, value) {
        (value as? GenericDataTemplate)?.readOnlyParams?.forEachIndexed { index, parameter ->
            val id = id(parameter, owner); val slot = ReadonlySlot(owner, index); readonlySlots[id] = slot
            value.scope.getType(parameter.identifier)?.let { parameterTypes[it.typeId] = slot }
            valueTypes[id] = parameter.type ?: MCFPPConcreteType.Type
        }
        action()
        }
        val parent = parents[index]
        val parentId = objects.getValue(parent)
        return withScope(ParserRuleContext(), parentId) {
            when (parent) {
                is GenericDataTemplate -> parent.readOnlyParams.forEachIndexed { ordinal, parameter ->
                    val id = id(parameter, parentId); readonlySlots[id] = ReadonlySlot(parentId, ordinal)
                    valueTypes[id] = parameter.type ?: MCFPPConcreteType.Type
                    publish(id, parameter.identifier)
                }
                is Function -> readonly(parent).forEachIndexed { ordinal, parameter ->
                    val id = reserveParameter(parentId, parameter, true, ordinal); publish(id, parameter.identifier)
                }
            }
            parentScope(index + 1, parents)
        }
    }
    return parentScope(0, compounds.lexicalOwners(value))
}

internal fun <T> LibraryCaptureState.inAlias(value: MCFPPTypeAliasType, action: () -> T): T =
    inSourceOwner(requireNotNull(compounds.entry(value)), objects.getValue(value), null, action)

internal fun <T> LibraryCaptureState.inSourceOwner(entry: SourceCompoundIndex.Entry, owner: DeclarationId, template: DataTemplate?, action: () -> T): T {
    val previous = currentOrNull()
    val oldOwner = currentOwner; val oldEnvironment = currentEnvironment; val oldCompound = currentCompound
    current = (if (template != null) Function("__capture__", template, null) else Function("__capture__", entry.namespace, null)).apply {
        declarationFile = entry.source; entry.source?.let { scope.parent.add(it.field) }
    }
    currentOwner = owner; currentEnvironment = if (template != null) compoundEnvironment(template) else environment(entry.source, entry.namespace); currentCompound = template
    return try { withScope(entry.context ?: ParserRuleContext(), owner) { action() } } finally {
        if (previous != null) current = previous
        currentOwner = oldOwner; currentEnvironment = oldEnvironment; currentCompound = oldCompound
    }
}

internal fun LibraryCaptureState.captureStoreTemplate(owner: DeclarationId, node: TemplateBody) {
    val index = rootCounts.getOrDefault(owner, 0); rootCounts[owner] = index + 1
    roots.add(SyntaxRoot(owner, listOf(index), node))
}

internal fun LibraryCaptureState.captureOwner(site: ParserRuleContext): DeclarationReference = if (current is ExtensionFunction) reference(current) else
    reference(current.owner ?: currentCompound ?: unsupported("This/super has no source owner"))
