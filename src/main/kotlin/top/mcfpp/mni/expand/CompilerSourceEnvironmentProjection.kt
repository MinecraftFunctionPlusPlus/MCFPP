package top.mcfpp.mni.expand

import top.mcfpp.Project
import top.mcfpp.analysis.DeclarationLexicalSnapshot
import top.mcfpp.analysis.PreparedCompilerFormal
import top.mcfpp.analysis.PreparedCompilerSignature
import top.mcfpp.core.lang.Var
import top.mcfpp.mni.api.*
import top.mcfpp.model.Namespace
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.scope.*
import top.mcfpp.type.*

internal fun CompilerSourceRound.project(signature: PreparedCompilerSignature, catalog: SourceTypeCatalog, universe: Long): SourceFunction {
    val declaration = declarationKey(signature, universe)
    // These keys identify immutable targets only within this catalog, never generated resources.
    // Full structural identity distinguishes arbitrary text payloads and owner specializations.
    val key = preparedKeys.getOrPut(signature.identity) { FunctionKey(universe, "prepared:${preparedKeys.size + 1}") }
    val reference = ImmutableFunctionRef(
        key,
        "${signature.function.namespace}:${signature.function.identifier}",
        FunctionSignature.of(
            signature.normal.map { ImmutableParameterView(it.name, catalog.ref(it.type), ParamMode.VALUE) },
            catalog.ref(signature.returnType)
        ),
        if (signature.function is NativeFunction) FunctionKind.NATIVE else FunctionKind.ORDINARY,
        readonlyParameters = signature.readonly.map { ImmutableParameterView(it.name, catalog.ref(it.type), ParamMode.CONST) }
    )
    fun formal(value: PreparedCompilerFormal) = SourceSymbol(value.name, catalog.ref(value.type), symbol(value.identity))
    fun defaults(values: List<PreparedCompilerFormal>): Map<Int, BoundExpr> = values.mapIndexedNotNull { index, value ->
        defaultFact(signature, value)?.let {
            index to SourceDefaultBinder().typedLiteral(
                it,
                catalog,
                value.defaultSyntax?.let(::preparationSpan) ?: signature.source
            )
        }
    }.toMap()
    val readonly = signature.readonlyArguments.map { fact -> SourceDefaultBinder().typedLiteral(fact.bound, catalog, fact.source) }
    val body = (signature.function.bodyHandle?.project()?.context ?: signature.function.ast)?.let {
        val structured = StructuredCallbackSyntax.capture(it)
        SourceFunctionBody(sourceSlice(it), preparationSpan(it), structured, sourceBuffer(it),
            signature.function.bodyHandle != null || structured != null)
    }
    val receiver = declaredReceiver(signature)
    return SourceFunction(
        signature.function.identifier, reference,
        readonlyParameters = signature.readonly.map { SourceParameter(catalog.ref(it.type), ParamMode.CONST) },
        readonlyDefaultExpressions = defaults(signature.readonly), normalDefaultExpressions = defaults(signature.normal),
        sourceBody = body, readonlySymbols = signature.readonly.map(::formal), normalSymbols = signature.normal.map(::formal),
        preparedReadonly = SourcePreparedReadonly(declaration, readonly.map { TypedConstant(it.type, requireNotNull(it.constant), it.source) }, source),
        preparedCallSites = callSignatures.filterValues { signature.identity in it }.keys,
        compilerDeclarationId = signature.function.declarationId.value,
        declaredReceiver = receiver?.let(catalog::ref),
        declaredEntityReceiver = receiver?.takeIf { signature.function.isEntityMember }
            ?.let { catalog.ref(MCFPPEntityRefType(it)) }
    )
}

internal fun CompilerSourceRound.declarationKey(signature: PreparedCompilerSignature, universe: Long): FunctionKey {
    val owner = signature.owner?.let { ownerKeys.getOrPut(it) { ownerKeys.size + 1 }.toString() } ?: "global"
    return FunctionKey(universe, "compiler:${signature.declaration.symbol.value}:owner:$owner")
}

internal fun CompilerSourceRound.fields(function: Function, catalog: SourceTypeCatalog): List<SourceField> = fieldViews.mapNotNull { view ->
    val (owner, access) = fieldAccess.getValue(view.declaration)
    if (!accessible(function, owner, access)) null else catalog.sourceField(
        catalog.ref(view.receiver),
        fieldDeclarations.getValue(view.declaration).name
    )
}

internal fun CompilerSourceRound.environment(
    function: Function,
    declaration: DeclarationLexicalSnapshot,
    functions: List<SourceFunction>,
    fields: List<SourceField>,
    catalog: SourceTypeCatalog,
    text: String?,
    file: String,
    values: Map<String, Var<*>> = rawValues[function].orEmpty(),
    calls: Map<SourceSpan, List<SourceFunction>>? = null,
    members: Map<Pair<TypeId, String>, List<SourceFunction>> = emptyMap()
): BindingEnvironment {
    val inferred = if (function === caller) inferenceSymbols(catalog) else emptyList()
    val symbols = values.filterKeys { name -> inferred.none { it.name == name } }.map { (name, value) ->
        val id = symbol(value.symbol ?: value)
        compilerSymbols[id] = value
        val raw = DeclarationLexicalSnapshot.rawValue(value)
        // Runtime callables and owned reference descriptions retain their physical
        // payload and metadata; a closed record is not a source constant schema.
        val constant = if (value.type is MCFPPFunctionType || referencePayload(value)) null
            else raw?.constant?.let { SourceDefaultBinder().typedLiteral(raw, catalog, source).constant }
        SourceSymbol(name, catalog.ref(valueTypes[value] ?: value.type), id,
            !value.isConst && !value.isFinal && value.symbol?.readonly != true,
            constant.takeUnless { value.isStatic && value.symbol?.readonly != true }, global = value.isStatic)
    } + inferred + lexicalTypeNames[function].orEmpty().filterKeys { name -> name !in values && inferred.none { it.name == name } }.map { (name, type) ->
        SourceSymbol(
            name,
            catalog.ref(MCFPPConcreteType.Type),
            symbol(type),
            constant = ConstantValue.TypeValue(catalog.ref(type))
        )
    }
    val names = linkedMapOf<String, List<SourceFunction>>()
    functions.forEach { function ->
        for (name in listOf(function.name, function.function.name()).distinct())
            names[name] = names[name].orEmpty() + function
    }
    return BindingEnvironment(
        catalog, symbols, functions, fields, text, sourceFile = file, functionNames = names,
        callCandidates = calls, memberDeclarations = members,
        structuredSymbols = structuredUses[function].orEmpty().mapNotNull { (use, name) ->
            symbols.firstOrNull { it.name == name }?.let { use to it }
        }.toMap() + if (function === caller) inference?.declarations.orEmpty().mapNotNull { (id, bound) ->
            val name = inference?.values?.entries?.firstOrNull { it.value === bound }?.key
            inferred.firstOrNull { it.name == name }?.let { top.mcfpp.library.syntax.NameUse.Local(id) to it }
        }.toMap() else emptyMap()
    )
}

internal fun CompilerSourceRound.inferenceSymbols(catalog: SourceTypeCatalog): List<SourceSymbol> = inference?.values.orEmpty().map { (name, value) ->
    val id = symbol(inference!!.identities.getValue(name))
    val adapter = inference.adapters[name]?.also { compilerSymbols[id] = it }
    SourceSymbol(name, catalog.ref(value.type), id, writable = adapter?.isConst == false,
        constant = value.constant?.let { SourceDefaultBinder().typedLiteral(value, catalog, source).constant })
}

internal fun CompilerSourceRound.referencePayload(value: Var<*>): Boolean {
    fun contains(type: MCFPPType, seen: Set<TypeId> = emptySet()): Boolean {
        if (type is MCFPPReferenceType) return true
        if (type.typeId in seen) return false
        val next = seen + type.typeId
        return when (type) {
            is MCFPPDataTemplateType -> type.instanceFields.any { contains(it.type, next) }
            is MCFPPTypeWithGeneric -> type.generic.any { contains(it, next) }
            is MCFPPUnionType -> type.types.any { contains(it, next) }
            else -> false
        }
    }
    if (contains(valueTypes[value] ?: value.type)) return true
    val binding = value.storageBinding ?: return false
    return binding.data.facts.entries().any { (place, fact) ->
        place.root == binding.place.root && place.path.take(binding.place.path.size) == binding.place.path &&
            fact.reference != null
    }
}

/** Read-only preview used only to discover the actual receiver type before member preparation. */
internal fun CompilerSourceRound.previewEnvironment(): BindingEnvironment {
    val catalog = SourceTypeCatalog.snapshot(types.values, fieldDeclarations.values, fieldViews, schemas)
    val symbols = callerValues.map { (name, value) ->
        SourceSymbol(
            name,
            catalog.ref(valueTypes[value] ?: value.type),
            symbol(value),
            !value.isConst && !value.isFinal && value.symbol?.readonly != true
        )
    }
    val fields = fieldViews.mapNotNull { view ->
        catalog.sourceField(catalog.ref(view.receiver), fieldDeclarations.getValue(view.declaration).name)
    }
    return BindingEnvironment(
        catalog,
        symbols.filterNot { it.name in inference?.values.orEmpty() } + inferenceSymbols(catalog),
        emptyList(),
        fields,
        sourceText = sourceBuffer(syntax),
        sourceFile = source.file
    )
}
