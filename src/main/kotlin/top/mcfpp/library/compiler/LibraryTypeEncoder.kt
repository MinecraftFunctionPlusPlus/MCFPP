package top.mcfpp.library.compiler

import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.analysis.CompilerValue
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
import top.mcfpp.library.compiler.LibraryCaptureState.CapturedSourceType

internal fun LibraryCaptureState.entryKey(entry: SourceCompoundIndex.Entry): DeclarationKey = if (entry.value is Function) functionKey(entry.value) else
    DeclarationKey(entry.namespace, compounds.path(entry).map { DeclarationPathPart(it.kind, compoundName(it.value, it.name)) }, entry.kind, compoundName(entry.value, entry.name),
        (entry.value as? CompoundDeclarations.OperatorSlot)?.let { slot ->
            compounds.implementation(slot)?.let { functionKey(it).signature }
                ?: DeclarationSignature(emptyList(), listOfNotNull(slot.operand).map { keyType(it.typeId) })
        })

internal fun LibraryCaptureState.readonlyKey(name: String, function: Function): KeyType.Parameter? {
    readonly(function).indexOfFirst { it.identifier == name }.takeIf { it >= 0 }?.let {
        return KeyType.Parameter(0, ParameterRole.READONLY, it.toLong())
    }
    val owners = (listOfNotNull(function.owner) + compounds.lexicalOwners(function).asReversed()).distinct()
    owners.forEachIndexed { depth, owner ->
        val parameters = when (owner) { is GenericDataTemplate -> owner.readOnlyParams.map { it.identifier }; is Function -> readonly(owner).map { it.identifier }; else -> emptyList() }
        parameters.indexOf(name).takeIf { it >= 0 }?.let { return KeyType.Parameter(depth + 1L, ParameterRole.READONLY, it.toLong()) }
    }
    return null
}

internal fun LibraryCaptureState.dependsOnReadonly(tree: ParseTree, function: Function): Boolean =
    if (tree.childCount == 0) readonlyKey(tree.text, function) != null
    else (0 until tree.childCount).any { dependsOnReadonly(tree.getChild(it), function) }

/** Derive ABI keys before D/T allocation, using source operations and owner/index parameters. */

internal fun LibraryCaptureState.signatureType(site: Parser.TypeContext?, actual: MCFPPType, function: Function): KeyType {
    if (actual is MCFPPGenericParamType) readonlyKey(actual.identifier, function)?.let { return it }
    if (site == null || !dependsOnReadonly(site, function)) {
        val parameters = linkedMapOf<TypeId, KeyType.Parameter>()
        fun collect(type: MCFPPType) {
            if (type is MCFPPGenericParamType) readonlyKey(type.identifier, function)?.let { parameters[type.typeId] = it }
            (type as? MCFPPTypeWithGeneric)?.generic?.forEach(::collect)
        }
        collect(actual)
        if (function is NativeFunction) {
            val names = nativeTypeNames(function)
            fun native(type: MCFPPType) {
                if (type is MCFPPGenericParamType && type.typeId !in parameters) names.indexOf(type.identifier).takeIf { it >= 0 }?.let {
                    parameters[type.typeId] = KeyType.Parameter(0, ParameterRole.NATIVE_TYPE, it.toLong())
                }
                (type as? MCFPPTypeWithGeneric)?.generic?.forEach(::native)
            }
            native(actual)
        }
        val previous = signatureParameters
        return try { signatureParameters = previous + parameters; keyType(actual.typeId) } finally { signatureParameters = previous }
    }
    val names = linkedMapOf<String, DeclarationId>()
    val keys = linkedMapOf<DeclarationId, KeyType>()
    val values = arrayListOf<ConstantValue>()
    val boundKeys = linkedMapOf<TypeRef, KeyType>()
    val capture = ExpressionBridge(object : ExpressionCaptureBindings {
        override fun scope(site: ParserRuleContext) = ScopeId(1)
        override fun name(name: String, namespace: String?, role: NameRole, site: ParserRuleContext): NameUse {
            val token = "${namespace.orEmpty()}:$name"
            val id = names.getOrPut(token) {
                DeclarationId(names.size + 1L).also { id ->
                    keys[id] = if (namespace == null) readonlyKey(name, function) ?: namedKey(name, namespace, role, function)
                        else namedKey(name, namespace, role, function)
                }
            }
            return NameUse.Local(id)
        }
        override fun builtinType(key: String, site: ParserRuleContext): TypeRef = bindKey(builtin(key).typeId)
        private fun bindKey(type: TypeId): TypeRef = TypeRef(boundKeys.size + 1L).also {
            boundKeys[it] = keyType(type)
        }
        override fun internConstant(value: ConstantValue, site: ParserRuleContext): ConstantRef =
            ConstantRef(values.size + 1L).also { values.add(value) }

        override fun namedLiteralType(site: Parser.TypeBodyContext): TypeSyntax.Literal? {
            val scoped = site.parent as? Parser.TypeContext ?: return null
            val type = file(function).withDeclarationContext { MCFPPType.parseFromContext(scoped, function.scope, function) }
                as? MCFPPLiteralType ?: return null
            if (type.primitive !is MCFPPEnumType) return null
            val value = (type.value as CompilerValue.Text).value
            return TypeSyntax.Literal(scope(site), bindKey(type.primitive.typeId), internConstant(ConstantValue.Text(value), site))
        }
        override fun readonlyTypeArgument(site: Parser.TypeBodyContext, argument: Parser.ExpressionContext, index: Int): Parser.TypeContext? =
            readonlyLiteralArgument(function, site, argument, index)
    })
    val tree = capture.type(site)
    fun key(type: TypeSyntax): KeyType = when (type) {
        is TypeSyntax.Name -> type.resolved?.let(boundKeys::getValue) ?: keys.getValue((type.use as NameUse.Local).target)
        is TypeSyntax.Container -> KeyType.Applied(KeyType.Builtin(when (type.kind) {
            ContainerKind.LIST -> "list"; ContainerKind.IMMUTABLE_LIST -> "ImmutableList"; ContainerKind.MAP -> "map"; ContainerKind.DICT -> "dict"
        }), listOf(key(type.argument)))
        is TypeSyntax.Vector -> KeyType.Builtin(vectorKey(type))
        is TypeSyntax.Union -> KeyType.Union(type.alternatives.map(::key))
        is TypeSyntax.Function -> KeyType.Function(type.execution, type.parameters.map(::key), key(type.result), type.contexts.map(::key))
        is TypeSyntax.Void -> KeyType.Builtin("void")
        else -> KeyType.Dependent(inlineTree(type, { keys.getValue((it as NameUse.Local).target) }, { values[(it.value - 1).toInt()] },
            { boundKeys.getValue(it) }).toList())
    }
    return key(tree)
}

internal fun LibraryCaptureState.namedKey(name: String, namespace: String?, role: NameRole, function: Function): KeyType {
    if (role == NameRole.TYPE) {
        val value = declaredType(function, name, namespace)
        if (value != null) return keyType(value.typeId)
        return keyType(builtin(name).typeId)
    }
    val type = declaredType(function, name, namespace)
    if (type != null) return keyType(type.typeId)
    val callables = candidates(function, name, namespace)
    if (callables.isNotEmpty()) return KeyType.Dependent(LibraryBinaryWriter().apply {
        u16(0x0102)
        list(callables) { callable ->
            val dependency = selection.ownership.functionReference(callable)
            val library = dependency?.let { selection.dependencies[(it.dependencyIndex - 1).toInt()] }
            TypeTableCodec.writePackage(this, library?.library ?: selection.identity.library)
            string(library?.classifier ?: selection.identity.classifier)
            TypeTableCodec.writeDeclarationKey(this, dependency?.key ?: functionKey(callable))
        }
    }.toByteArray().toList())
    unsupported("A dependent signature may reference only its readonly parameters and author-bound types: $name")
}

/** Inline the same neutral N/C fields as v1, expanding references and omitting session scope IDs. */

internal fun LibraryCaptureState.inlineTree(tree: SemanticNode, name: (NameUse) -> KeyType, constant: (ConstantRef) -> ConstantValue,
                       type: (TypeRef) -> KeyType): ByteArray {
    fun LibraryBinaryWriter.c(value: ConstantValue) {
        when (value) {
            ConstantValue.Null -> tagged(1) {}
            is ConstantValue.Integral -> tagged(2) { i64(value.value) }
            is ConstantValue.FloatBits -> tagged(3) { u32(value.bits.toLong() and 0xffff_ffffL) }
            is ConstantValue.DoubleBits -> tagged(4) { u64(value.bits.toULong()) }
            is ConstantValue.Bool -> tagged(5) { bool(value.value) }
            is ConstantValue.Text -> tagged(6) { string(value.value) }
            is ConstantValue.TypeValue -> tagged(7) { TypeTableCodec.writeKeyType(this, type(value.value)) }
            is ConstantValue.Nbt -> tagged(8) { string(value.snbt) }
            is ConstantValue.Sequence -> tagged(9) { list(value.elements) { c(constant(it)) } }
            is ConstantValue.Record -> tagged(10) { list(value.fields) { string(it.name); c(constant(it.value)) } }
            is ConstantValue.Typed -> tagged(11) { TypeTableCodec.writeKeyType(this, type(value.type)); c(constant(value.value)) }
            is ConstantValue.FunctionValue -> unsupported("Function constants cannot form a dependent signature")
        }
    }
    fun LibraryBinaryWriter.n(value: SemanticNode) {
        tagged(value.tag) {
            fun n(child: SemanticNode) = this.n(child)
            fun ns(children: List<SemanticNode>) = list(children) { n(it) }
            fun hint(value: TypeRef?) = optional(value) { TypeTableCodec.writeKeyType(this, type(it)) }
            when (value) {
                is TypeSyntax.Name -> { TypeTableCodec.writeKeyType(this, name(value.use)); hint(value.resolved) }
                is TypeSyntax.Literal -> { TypeTableCodec.writeKeyType(this, type(value.primitive)); c(constant(value.constant)) }
                is TypeSyntax.Apply -> { n(value.base); ns(value.readonly); hint(value.resolved) }
                is TypeSyntax.Container -> { u8(value.kind.wireValue); n(value.argument) }
                is TypeSyntax.Vector -> u32(value.dimensions)
                is TypeSyntax.Union -> ns(value.alternatives)
                is TypeSyntax.Intersection -> ns(value.components)
                is TypeSyntax.Object -> list(value.fields) { string(it.name); n(it.type) }
                is TypeSyntax.Function -> { ns(value.parameters); n(value.result); u8(value.execution.wireValue); ns(value.contexts) }
                is TypeSyntax.Void -> Unit
                is TypeSyntax.Inferred -> n(value.expression)
                is Expression.Name -> TypeTableCodec.writeKeyType(this, name(value.use))
                is Expression.TypeValue -> n(value.type)
                is Expression.Literal -> c(constant(value.constant))
                is Expression.Group -> optional(value.value) { n(it) }
                is Expression.EarlyReturn -> optional(value.value) { n(it) }
                is Expression.Unary -> { string(value.operator); n(value.operand) }
                is Expression.Binary -> { string(value.operator); n(value.left); n(value.right) }
                is Expression.Cast -> { n(value.value); n(value.target) }
                is Expression.Member -> { n(value.receiver); string(value.name); u8(value.keyword.wireValue); if (value.safe) bool(true) }
                is Expression.Index -> { n(value.receiver); optional(value.index) { n(it) } }
                is Expression.Call -> {
                    n(value.callee); ns(value.readonly); list(value.normal) { n(it.expression) }; optional(value.trailingLambda) { n(it) }
                    if (value.normal.any { it.name != null }) { u8(1); list(value.normal) { optional(it.name) { string(it) } } }
                }
                is Expression.PropertyFilter -> { n(value.receiver); list(value.entries) { string(it.name); n(it.value) } }
                is Expression.Range -> { optional(value.lower) { n(it) }; optional(value.upper) { n(it) } }
                is Expression.ListValue -> ns(value.elements)
                is Expression.Compound -> list(value.entries) { string(it.key); n(it.value) }
                is Expression.NbtArray -> { u8(value.element.wireValue); list(value.values) { c(constant(it)) } }
                is Expression.Coordinate -> list(value.dimensions) { u8(it.mode.wireValue); optional(it.value) { c(constant(it)) } }
                is Expression.Selector -> u8(value.kind.wireValue)
                is Expression.InterpolatedString -> list(value.parts) { part -> when (part) {
                    is TextPart.Text -> { u8(1); string(part.value) }
                    is TextPart.Interpolation -> { u8(2); n(part.expression) }
                } }
                else -> unsupported("Dependent signature operation ${value.tag} is not supported")
            }
        }
    }
    return LibraryBinaryWriter().apply { n(tree) }.toByteArray()
}

internal fun LibraryCaptureState.syntaxDependsOnReadonly(node: SemanticNode): Boolean {
    val use = when (node) {
        is TypeSyntax.Name -> node.use
        is Expression.Name -> node.use
        else -> null
    }
    return (use is NameUse.Local && use.target in readonlySlots) ||
        semanticChildren(node).any(::syntaxDependsOnReadonly)
}

internal fun LibraryCaptureState.semanticChildren(node: SemanticNode): List<SemanticNode> = when (node) {
    is TypeSyntax.Apply -> listOf(node.base) + node.readonly
    is TypeSyntax.Container -> listOf(node.argument)
    is TypeSyntax.Union -> node.alternatives
    is TypeSyntax.Intersection -> node.components
    is TypeSyntax.Object -> node.fields.map { it.type }
    is TypeSyntax.Function -> node.contexts + node.parameters + node.result
    is TypeSyntax.Inferred -> listOf(node.expression)
    is Expression.TypeValue -> listOf(node.type)
    is Expression.Group -> listOfNotNull(node.value)
    is Expression.EarlyReturn -> listOfNotNull(node.value)
    is Expression.Unary -> listOf(node.operand)
    is Expression.Binary -> listOf(node.left, node.right)
    is Expression.Cast -> listOf(node.value, node.target)
    is Expression.Member -> listOf(node.receiver)
    is Expression.Index -> listOfNotNull(node.receiver, node.index)
    is Expression.Call -> listOf(node.callee) + node.readonly + node.normal.map { it.expression } + listOfNotNull(node.trailingLambda)
    is Expression.ListValue -> node.elements
    is Expression.Compound -> node.entries.map { it.value }
    else -> emptyList()
}

internal fun LibraryCaptureState.intersectionKey(value: UnionDataTemplate): KeyType = KeyType.Dependent(LibraryBinaryWriter().apply {
    string("mcfpp.intersection/1")
    list(value.parent.filterIsInstance<DataTemplate>()) { bytes(TypeTableCodec.keyBytes(keyType(it.inheritanceIdentity))) }
}.toByteArray().toList())

internal fun LibraryCaptureState.keyType(identity: TypeId): KeyType = signatureParameters[identity]
    ?: compositionKey(identity)
    ?: LibraryBuiltinTypes.protocolKey(identity)?.let { KeyType.Builtin(it) }
    ?: (compounds.types[identity] as? UnionDataTemplate)?.let(::intersectionKey) ?: when (identity) {
    is TypeId.Builtin -> KeyType.Builtin(LibraryBuiltinTypes.protocolKey(identity) ?: unsupported("Unsupported builtin signature ${identity.key}"))
    is TypeId.Applied -> when ((identity.constructor as? TypeId.Builtin)?.key) {
        TypeId.FUNCTION_CONSTRUCTOR -> {
            val execution = when ((identity.arguments[0] as TypeId.Builtin).key) {
                "func.execution:normal" -> FunctionExecution.NORMAL
                "func.execution:paused" -> FunctionExecution.PAUSED
                "func.execution:generator" -> FunctionExecution.GENERATOR
                else -> unsupported("Unsupported callback execution signature")
            }
            KeyType.Function(execution, (identity.arguments[1] as TypeId.Applied).arguments.map(::keyType), keyType(identity.arguments[2]),
                (identity.arguments.getOrNull(3) as? TypeId.Applied)?.arguments.orEmpty().map(::keyType))
        }
        else -> KeyType.Applied(keyType(identity.constructor), identity.arguments.map(::keyType))
    }
    is TypeId.Union -> KeyType.Union(identity.alternatives.map(::keyType))
    is TypeId.Specialized -> KeyType.Specialized(keyType(identity.constructor), identity.arguments.map { compilerConstantKey(it).toList() })
    is TypeId.Declaration, is TypeId.Opaque -> {
        val local = compounds.types[identity]?.let(compounds::entry)
        if (local?.origin != null) KeyType.Anonymous(selection.identity.library, selection.identity.classifier, local.origin)
        else if (local != null) KeyType.Nominal(selection.identity.library, selection.identity.classifier, local.namespace,
            compounds.path(local).map { compoundName(it.value, it.name) } + compoundName(local.value, local.name))
        else {
            val reference = selection.ownership.typeReference(identity) ?: unsupported("Nominal signature needs an explicit dependency type binding")
            val dependency = selection.dependencies.getOrNull((reference.dependencyIndex - 1).toInt()) ?: unsupported("Missing type dependency")
            KeyType.Nominal(dependency.library, dependency.classifier, reference.key.namespace,
                reference.key.ownerPath.map { it.name } + reference.key.name)
        }
    }
    else -> unsupported("Readonly/dependent/opaque signatures require the complete exporter")
}

internal fun LibraryCaptureState.compositionKey(identity: TypeId): KeyType? {
    if (!TypeCompositions.isCompositionIdentity(identity) || identity == MCFPPNeverType.typeId) return null
    return KeyType.Dependent(LibraryBinaryWriter().apply {
        when (identity) {
            is TypeId.Applied -> {
                val constructor = (identity.constructor as TypeId.Builtin).key
                string(constructor)
                if (constructor == TypeCompositions.OBJECT) list(identity.arguments) { field ->
                    val arguments = (field as TypeId.Applied).arguments
                    string((arguments[0] as TypeId.Builtin).key)
                    bytes(TypeTableCodec.keyBytes(keyType(arguments[1])))
                    bool(arguments[2] == TypeId.Builtin(TypeCompositions.OPTIONAL))
                } else list(identity.arguments) { bytes(TypeTableCodec.keyBytes(keyType(it))) }
            }
            is TypeId.Specialized -> {
                string(TypeCompositions.LITERAL)
                list(identity.arguments) { bytes(compilerConstantKey(it)) }
            }
            else -> error("Unsupported composition signature")
        }
    }.toByteArray().toList())
}

internal fun LibraryCaptureState.compilerConstantKey(value: CompilerValue): ByteArray = LibraryBinaryWriter().apply {
    fun LibraryBinaryWriter.c(value: CompilerValue) {
        when (value) {
            CompilerValue.NullValue -> tagged(1) {}
            is CompilerValue.Integral -> tagged(2) { i64(value.value) }
            is CompilerValue.FloatBits -> tagged(3) { u32(value.bits.toLong() and 0xffff_ffffL) }
            is CompilerValue.DoubleBits -> tagged(4) { u64(value.bits.toULong()) }
            is CompilerValue.Bool -> tagged(5) { bool(value.value) }
            is CompilerValue.Text -> tagged(6) { string(value.value) }
            is CompilerValue.TypeValue -> tagged(7) { TypeTableCodec.writeKeyType(this, keyType(value.id)) }
            is CompilerValue.Nbt -> tagged(8) { string(top.mcfpp.backend.NbtEncoding.snbt(top.mcfpp.backend.NbtEncoding.parse(value.snbt))) }
            is CompilerValue.Sequence -> tagged(9) { list(value.elements) { c(it) } }
            is CompilerValue.Record -> tagged(10) { list(value.fields.entries.sortedWith { a, b -> compareUtf8(a.key, b.key) }) { string(it.key); c(it.value) } }
            is CompilerValue.Typed -> tagged(11) { TypeTableCodec.writeKeyType(this, keyType(value.type)); c(value.payload) }
        }
    }
    c(referenceProjectionOrNull()?.project(value) ?: value)
}.toByteArray()

internal fun LibraryCaptureState.builtin(spelling: String): MCFPPType = LibraryBuiltinTypes.restore(if (spelling == "type") "Type" else spelling)

internal fun LibraryCaptureState.captureBuiltinType(key: String, site: ParserRuleContext): TypeRef = type(builtin(key), currentOwner, null)

internal fun LibraryCaptureState.resolveSourceType(site: ParserRuleContext): MCFPPType? {
    val context = site as? Parser.TypeContext ?: site.parent as? Parser.TypeContext
        ?: return null
    compounds.sourceType(context)?.let { return it }
    if (dependsOnReadonly(context, current)) return null
    return file(current).withDeclarationContext {
        MCFPPType.parseFromContext(context, current.scope, current)
            ?: unsupported("Cannot bind the author's declared type")
    }
}

internal fun LibraryCaptureState.captureResolvedType(site: ParserRuleContext): TypeRef? {
    val source = resolveSourceType(site) ?: return null
    val actual = if (source is MCFPPTypeAliasType) requireNotNull(source.cachedTarget) else source
    // This callback supplies an optional identity hint while the same N type tree is being
    // built. Dependent types remain in that tree; capturing their declared syntax here would
    // recursively enter this callback for the identical author context.
    if (actual is UnresolvedType) return null
    return typeIdentity(actual.typeId).also { actualTypes[it] = actual }
}

internal fun LibraryCaptureState.captureType(value: MCFPPType, owner: DeclarationId, declaredSyntax: NodeRef?): TypeRef {
    val inferred = inferredType(value)
    val actual = inferred ?: if (value is MCFPPTypeAliasType) requireNotNull(value.cachedTarget) else value
    if (inferred != null) valueTypes.entries.filter { it.value === value }.forEach { it.setValue(actual) }
    if (actual is CapturedSourceType) return typeIds.getOrPut(actual.typeId) { sourceTypeReference(actual.syntax, actual.owner, actual.environment) }.also { actualTypes[it] = actual }
    val declared = declaredSyntax ?: compounds.declaredType(actual)?.let { storeNode(owner, StatementBridge(bindings).type(it)) }
    val syntax = declared?.let(storedNodes::getValue)
    val slot = (syntax as? TypeSyntax.Name)?.use?.let { (it as? NameUse.Local)?.target }?.let(readonlySlots::get)
        ?: parameterTypes[actual.typeId]
    val reference = if (slot != null) internType(LibraryType.Parameter(DeclarationReference.Local(slot.owner), ParameterRole.READONLY, slot.index.toLong()))
        else if (nativeTypes.containsKey(actual.typeId)) nativeTypes.getValue(actual.typeId).let { internType(LibraryType.Parameter(DeclarationReference.Local(it.owner), ParameterRole.NATIVE_TYPE, it.index.toLong())) }
        else if (actual is UnresolvedType || (syntax != null && syntaxDependsOnReadonly(syntax)))
            dependentType(owner, declared ?: unsupported("A dependent type requires its source type tree"))
        else captureStructuralDescriptor(actual, { type(it, owner, null) }, ::typeIdentity) { constant(it, emptyMap()) }
            ?.let(::internType)?.also { typeIds.putIfAbsent(actual.typeId, it) }
            ?: typeIdentity(actual.typeId)
    actualTypes[reference] = actual
    return reference
}

internal fun LibraryCaptureState.typeIdentity(identity: TypeId): TypeRef {
    capturedSourceTypes[identity]?.let { return sourceTypeReference(it.syntax, it.owner, it.environment) }
    typeIds[identity]?.let { return it }
    val record = captureCompositionIdentity(identity, ::typeIdentity) { constant(it, emptyMap()) }
        ?: LibraryBuiltinTypes.protocolKey(identity)?.let { LibraryType.Builtin(it) } ?: when (identity) {
        in parameterTypes -> parameterTypes.getValue(identity).let { LibraryType.Parameter(DeclarationReference.Local(it.owner), ParameterRole.READONLY, it.index.toLong()) }
        in nativeTypes -> nativeTypes.getValue(identity).let { LibraryType.Parameter(DeclarationReference.Local(it.owner), ParameterRole.NATIVE_TYPE, it.index.toLong()) }
        is TypeId.Builtin -> LibraryType.Builtin(LibraryBuiltinTypes.protocolKey(identity) ?: unsupported("Unsupported builtin type"))
        is TypeId.Applied -> when ((identity.constructor as? TypeId.Builtin)?.key) {
            "NBTRef" -> LibraryType.NbtRef(typeIdentity(identity.arguments.single()))
            TypeId.FUNCTION_CONSTRUCTOR -> {
                val key = keyType(identity) as KeyType.Function
                LibraryType.Function(key.execution, (identity.arguments[1] as TypeId.Applied).arguments.map(::typeIdentity), typeIdentity(identity.arguments[2]),
                    (identity.arguments.getOrNull(3) as? TypeId.Applied)?.arguments.orEmpty().map(::typeIdentity))
            }
            else -> LibraryType.Applied(typeIdentity(identity.constructor), identity.arguments.map(::typeIdentity))
        }
        is TypeId.Union -> LibraryType.Union(identity.alternatives.map(::typeIdentity))
        is TypeId.Specialized -> LibraryType.Specialized(typeIdentity(identity.constructor), identity.arguments.map { constant(it, emptyMap()) })
        is TypeId.Declaration, is TypeId.Opaque -> (compounds.types[identity] as? UnionDataTemplate)?.let { intersection ->
            LibraryType.Intersection(intersection.parent.filterIsInstance<DataTemplate>().map { typeIdentity(it.inheritanceIdentity) },
                (reference(intersection) as DeclarationReference.Local).target)
        } ?: LibraryType.Declaration(compounds.types[identity]?.let(::reference)
            ?: selection.ownership.typeReference(identity) ?: unsupported("Nominal type ownership binding is missing"))
        else -> unsupported("Dependent/opaque/specialized types require the complete exporter")
    }
    return TypeRef(types.size + 1L).also { types.add(record); typeIds[identity] = it }
}

internal fun LibraryCaptureState.internType(value: LibraryType): TypeRef {
    val existing = types.indexOf(value)
    return if (existing >= 0) TypeRef(existing + 1L) else TypeRef(types.size + 1L).also { types.add(value) }
}
/** Only explicit pending parent metadata can carry an unresolved nominal identity. */

internal fun LibraryCaptureState.pendingParentIdentity(identity: TypeId): TypeRef = pendingTypeIds.getOrPut(identity) {
    if (LibraryBuiltinTypes.protocolKey(identity) != null || compounds.types.containsKey(identity) ||
        selection.ownership.typeReference(identity) != null || identity in parameterTypes || identity in nativeTypes) typeIdentity(identity)
    else when (identity) {
        is TypeId.Declaration -> internType(LibraryType.UnresolvedNominal(identity.kind, identity.namespace, identity.name))
        is TypeId.Specialized -> internType(LibraryType.Specialized(pendingParentIdentity(identity.constructor), identity.arguments.map(::pendingParentConstant)))
        is TypeId.Applied -> if ((identity.constructor as? TypeId.Builtin)?.key in setOf("vector", TypeId.FUNCTION_CONSTRUCTOR)) typeIdentity(identity)
            else internType(LibraryType.Applied(pendingParentIdentity(identity.constructor), identity.arguments.map(::pendingParentIdentity)))
        is TypeId.Union -> internType(LibraryType.Union(identity.alternatives.map(::pendingParentIdentity)))
        else -> typeIdentity(identity)
    }
}

internal fun LibraryCaptureState.pendingParentConstant(original: CompilerValue): ConstantRef {
    val value = referenceProjection.project(original)
    return intern(when (value) {
    CompilerValue.NullValue -> ConstantValue.Null
    is CompilerValue.Integral -> ConstantValue.Integral(value.value)
    is CompilerValue.FloatBits -> ConstantValue.FloatBits(value.bits)
    is CompilerValue.DoubleBits -> ConstantValue.DoubleBits(value.bits)
    is CompilerValue.Bool -> ConstantValue.Bool(value.value)
    is CompilerValue.Text -> ConstantValue.Text(value.value)
    is CompilerValue.TypeValue -> ConstantValue.TypeValue(pendingParentIdentity(value.id))
    is CompilerValue.Nbt -> ConstantValue.Nbt(top.mcfpp.backend.NbtEncoding.snbt(top.mcfpp.backend.NbtEncoding.parse(value.snbt)))
    is CompilerValue.Sequence -> ConstantValue.Sequence(value.elements.map(::pendingParentConstant))
    is CompilerValue.Record -> ConstantValue.Record(value.fields.entries.sortedWith { left, right -> compareUtf8(left.key, right.key) }
        .map { ConstantField(it.key, pendingParentConstant(it.value)) })
    is CompilerValue.Typed -> ConstantValue.Typed(pendingParentIdentity(value.type), pendingParentConstant(value.payload))
    })
}

internal fun LibraryCaptureState.inferredType(value: MCFPPType): MCFPPType? {
    val source = compounds.inferredType(value) ?: return null
    require(inferring.add(value)) { "Cyclic inferred source field type" }
    return try {
        val owner = objects.entries.firstOrNull { (it.key as? Var<*>)?.type === value }?.value
        val prepared = bodySources.filterNotNull().firstOrNull { it.owner == owner && it.role == BodyRole.INITIALIZER }?.root as? Expression
        inferredSourceTypes.getOrPut(value) { inferredExpressionType(requireNotNull(prepared) { "An inferred source field must retain its captured initializer before capturing its type" }) }
    } finally { inferring.remove(value) }
}

internal fun LibraryCaptureState.captureInternConstant(value: ConstantValue, site: ParserRuleContext): ConstantRef = intern(value)

internal fun LibraryCaptureState.intern(value: ConstantValue): ConstantRef {
    val index = constants.indexOf(value)
    if (index >= 0) return ConstantRef(index + 1L)
    return ConstantRef(constants.size + 1L).also { constants.add(value) }
}

internal fun LibraryCaptureState.captureConstant(original: CompilerValue, types: Map<TypeId, MCFPPType>): ConstantRef {
    val value = referenceProjection.project(original)
    return intern(when (value) {
    CompilerValue.NullValue -> ConstantValue.Null
    is CompilerValue.Integral -> ConstantValue.Integral(value.value)
    is CompilerValue.FloatBits -> ConstantValue.FloatBits(value.bits)
    is CompilerValue.DoubleBits -> ConstantValue.DoubleBits(value.bits)
    is CompilerValue.Bool -> ConstantValue.Bool(value.value)
    is CompilerValue.Text -> ConstantValue.Text(value.value)
    is CompilerValue.TypeValue -> ConstantValue.TypeValue(typeIdentity(value.id))
    is CompilerValue.Nbt -> ConstantValue.Nbt(top.mcfpp.backend.NbtEncoding.snbt(top.mcfpp.backend.NbtEncoding.parse(value.snbt)))
    is CompilerValue.Sequence -> ConstantValue.Sequence(value.elements.map { constant(it, types) })
    is CompilerValue.Record -> ConstantValue.Record(value.fields.entries.sortedWith { a, b -> compareUtf8(a.key, b.key) }.map { ConstantField(it.key, constant(it.value, types)) })
    is CompilerValue.Typed -> ConstantValue.Typed(typeIdentity(value.type), constant(value.payload, types))
    })
}

internal fun LibraryCaptureState.actualType(type: TypeSyntax): MCFPPType = when (type) {
    is TypeSyntax.Name -> (type.use as? NameUse.Local)?.target?.let { id ->
        readonlySlots[id]?.let { slot ->
            MCFPPGenericParamType(declarations.getOrNull((id.value - 1).toInt())?.common?.name ?: "parameter", arrayListOf()).also {
                parameterTypes[it.typeId] = slot
            }
        }
    } ?: type.resolved?.let { actualTypes[it] ?: LibraryBuiltinTypes.restore((types[(it.value - 1).toInt()] as LibraryType.Builtin).key) }
        ?: unsupported("Unbound declared type")
    is TypeSyntax.Literal -> MCFPPLiteralType(
        actualTypes[type.primitive] ?: LibraryBuiltinTypes.restore((types[(type.primitive.value - 1).toInt()] as LibraryType.Builtin).key),
        constants[(type.constant.value - 1).toInt()].compilerLiteralValue())
    is TypeSyntax.Container -> when (type.kind) {
        ContainerKind.LIST -> MCFPPListType(actualType(type.argument)); ContainerKind.IMMUTABLE_LIST -> MCFPPImmutableListType(actualType(type.argument))
        ContainerKind.MAP -> MCFPPMapType(actualType(type.argument)); ContainerKind.DICT -> MCFPPDictType(actualType(type.argument))
    }
    is TypeSyntax.Apply -> type.resolved?.let { actualTypes[it] } ?: capturedType(type)
    is TypeSyntax.AnonymousData -> (objectById[type.declaration] as? DataTemplate)?.getType() ?: unsupported("Anonymous type has no owned declaration")
    is TypeSyntax.Vector -> LibraryBuiltinTypes.restore(vectorKey(type))
    is TypeSyntax.Union -> MCFPPUnionType(*type.alternatives.map(::actualType).toTypedArray())
    is TypeSyntax.Object -> MCFPPObjectType(type.fields.map { ObjectFieldContract(it.name, actualType(it.type)) })
    is TypeSyntax.Intersection -> TypeCompositions.intersection(*type.components.map(::actualType).toTypedArray())
    is TypeSyntax.Function -> MCFPPFunctionType(type.parameters.map(::actualType), actualType(type.result), contexts = type.contexts.map(::actualType))
    is TypeSyntax.Void -> MCFPPPrivateType.Void
    is TypeSyntax.Inferred -> capturedType(type)
    else -> unsupported("This declared type requires the complete exporter")
}

internal fun LibraryCaptureState.capturedType(node: TypeSyntax): CapturedSourceType = CapturedSourceType(node,
    scopes[(node.scope.value - 1).toInt()].owner, currentEnvironment).also { capturedSourceTypes[it.typeId] = it }

internal fun LibraryCaptureState.inferredExpressionType(expression: Expression): CapturedSourceType = capturedType(TypeSyntax.Inferred(expression.scope, expression))

internal fun LibraryCaptureState.sourceTypeReference(node: TypeSyntax, owner: DeclarationId, environment: EnvironmentId): TypeRef {
    fun dependent() = internType(LibraryType.Dependent(storeNode(owner, node), environment, owner))
    fun type(value: TypeSyntax) = sourceTypeReference(value, owner, environment)
    return when (node) {
        is TypeSyntax.Name -> {
            val parameter = (node.use as? NameUse.Local)?.target?.let(readonlySlots::get)
            if (parameter != null) internType(LibraryType.Parameter(DeclarationReference.Local(parameter.owner), ParameterRole.READONLY, parameter.index.toLong()))
            else node.resolved ?: (node.use as? NameUse.Declaration)?.target?.let { internType(LibraryType.Declaration(it)) } ?: dependent()
        }
        is TypeSyntax.Literal -> internType(LibraryType.Literal(node.primitive, node.constant))
        is TypeSyntax.Container -> internType(LibraryType.Applied(typeIdentity(TypeId.Builtin(when (node.kind) {
            ContainerKind.LIST -> "list"; ContainerKind.IMMUTABLE_LIST -> "ImmutableList"; ContainerKind.MAP -> "map"; ContainerKind.DICT -> "dict"
        })), listOf(type(node.argument))))
        is TypeSyntax.Apply -> {
            if (syntaxDependsOnReadonly(node)) dependent() else {
                val values = node.readonly.map { argument -> when (argument) {
                    is Expression.Literal -> argument.constant
                    is Expression.TypeValue -> intern(ConstantValue.TypeValue(type(argument.type)))
                    is Expression.Name -> (argument.use as? NameUse.Declaration)?.target?.let { intern(ConstantValue.TypeValue(internType(LibraryType.Declaration(it)))) }
                    else -> null
                } }
                if (values.any { it == null }) dependent() else internType(LibraryType.Specialized(type(node.base), values.filterNotNull()))
            }
        }
        is TypeSyntax.Vector -> internType(LibraryType.Builtin(vectorKey(node)))
        is TypeSyntax.Union -> internType(LibraryType.Union(node.alternatives.map(::type)))
        is TypeSyntax.Intersection -> internType(LibraryType.Intersection(node.components.map(::type), null))
        is TypeSyntax.Object -> internType(LibraryType.Object(node.fields.map { LibraryObjectField(it.name, type(it.type)) }.sortedWith { a, b -> compareUtf8(a.name, b.name) }))
        is TypeSyntax.AnonymousData -> internType(LibraryType.Declaration(DeclarationReference.Local(node.declaration)))
        is TypeSyntax.Function -> internType(LibraryType.Function(node.execution, node.parameters.map(::type), type(node.result), node.contexts.map(::type)))
        is TypeSyntax.Void -> typeIdentity(MCFPPPrivateType.Void.typeId)
        is TypeSyntax.Inferred -> dependent()
    }
}

private fun vectorKey(type: TypeSyntax.Vector) = (if (type.floating) "fvec" else "vec") + type.dimensions
