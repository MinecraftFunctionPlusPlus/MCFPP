package top.mcfpp.analysis

import top.mcfpp.library.syntax.canonicalName
import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.Project
import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.analysis.PrimitiveTypes.any
import top.mcfpp.analysis.PrimitiveTypes.erased
import top.mcfpp.analysis.PrimitiveTypes.float
import top.mcfpp.analysis.PrimitiveTypes.int
import top.mcfpp.analysis.PrimitiveTypes.supportedType
import top.mcfpp.analysis.PrimitiveTypes.types
import top.mcfpp.analysis.lambda.LambdaCaptureScope
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.command.FloatProviders
import top.mcfpp.core.lang.Var
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.FileScope
import top.mcfpp.type.*

internal class PrimitiveLowering(
    val function: Function,
    val declarationIds: MutableMap<Int, SymbolId>,
    val preparedBodies: PrimitivePreparedBodies,
    val valueTypes: Map<Int, TypeKnowledge> = emptyMap(),
    private val valueConstants: Map<Int, CompilerValue> = emptyMap(),
    val valueLengths: Map<Int, Int> = emptyMap(),
    val exploratory: Boolean = false,
    val initializerFields: PrimitiveInitializerFields? = null,
    val instanceReceiverType: MCFPPDataTemplateType? = null,
    val callEffects: Map<SymbolId, Effect> = emptyMap()
) {
    val symbols = linkedMapOf<String, Symbol>()
    val types = PrimitiveTypes.types.toMutableMap()
    val staticTargets = linkedMapOf<SymbolId, DataTemplate>()
    val staticFieldOwners = linkedSetOf<DataTemplate>()
    fun location(symbol: Symbol) = Location(Place(symbol.id))
    fun place(symbol: Symbol) = location(symbol).place
    private val registeredTypes = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MCFPPType, Boolean>())
    fun register(type: MCFPPType): MCFPPType {
        if (types[type.typeId] === type && type in registeredTypes) return type
        registeredTypes.add(type)
        if (!supportedType(type) && type !== MCFPPPrivateType.Wildcard)
            unsupported(Fallback.UNSUPPORTED_TYPE)
        types[type.typeId] = type
        (type as? MCFPPLiteralType)?.primitive?.let(::register)
        (type as? MCFPPTypeWithGeneric)?.generic?.forEach(::register)
        (type as? MCFPPUnionType)?.types?.forEach(::register)
        (type as? MCFPPObjectType)?.fields?.forEach { register(it.type) }
        (type as? MCFPPTypeDataTemplateType)?.typeAs?.let(::register)
        return type
    }
    /** Reconstruct structural types learned from already compiled callees, without a global type cache. */
    fun register(id: TypeId): MCFPPType = types[id] ?: register(TypeCompositions.restore(id) { register(it) } ?: when (id) {
        MCFPPPrivateType.Wildcard.typeId -> MCFPPPrivateType.Wildcard
        is TypeId.Applied -> when (id.constructor) {
            TypeId.Builtin("list") -> MCFPPListType(register(id.arguments.single()))
            TypeId.Builtin("ImmutableList") -> MCFPPImmutableListType(register(id.arguments.single()))
            TypeId.Builtin("dict") -> MCFPPDictType(register(id.arguments.single()))
            TypeId.Builtin("map") -> MCFPPMapType(register(id.arguments.single()))
            TypeId.Builtin("NBTView") -> MCFPPNBTViewType(register(id.arguments.single()))
            TypeId.Builtin("NBTRef") -> MCFPPNBTRefType(register(id.arguments.single()))
            TypeId.Builtin("vector"), TypeId.Builtin("float_vector") ->
                MCFPPType.resolveTypeId(id) ?: unsupported(Fallback.UNSUPPORTED_TYPE)
            else -> unsupported(Fallback.UNSUPPORTED_TYPE)
        }
        is TypeId.Union -> MCFPPUnionType(*id.alternatives.map(::register).toTypedArray())
        else -> unsupported(Fallback.UNSUPPORTED_TYPE)
    })
    fun type(context: Parser.TypeContext): MCFPPType {
        StructuredBindings.type(context, function)?.let { return register(it) }
        val syntax = context.typeBody()
        val element = syntax.type()?.let(::type) ?: MCFPPPrivateType.Wildcard
        val result = when {
            syntax.VecType() != null -> MCFPPVectorType.fromSpelling(syntax.VecType().text)
                ?.takeIf { !it.floating || FloatProviders.enabled }
                ?: unsupported(Fallback.UNSUPPORTED_TYPE, syntax)
            syntax.LIST() != null -> MCFPPListType(element)
            syntax.DICT() != null -> MCFPPDictType(element)
            syntax.MAP() != null -> MCFPPMapType(element)
            syntax.IMMUTABLE_LIST() != null -> MCFPPImmutableListType(element)
            syntax.literalObjectType() != null || syntax.literalType() != null || syntax.unionType() != null ||
                !syntax.className()?.nestedClassName().isNullOrEmpty() ||
                (syntax.className()?.text ?: syntax.Identifier()?.canonicalName) in setOf("NBTRef", "NBTView", "ScoreRef") -> try {
                TypeSyntaxResolver.resolve(context, object : TypeSyntaxContext() {
                    override fun named(namespace: String?, identifier: String, site: Parser.TypeBodyContext): MCFPPType? {
                        fun lookup(name: String): MCFPPType? =
                            (if (namespace == null) function.scope.getType(name) else null)
                                ?: top.mcfpp.model.scope.GlobalScope.getEnum(namespace, name)?.getType()
                        return function.scope.getType(site.text) ?: lookup(identifier) ?: enumMember(site, ::lookup)
                    }

                    override fun finishNamed(type: MCFPPType, site: Parser.TypeBodyContext) =
                        type.takeIf { site.readOnlyArgs() == null }
                }) ?: unsupported(Fallback.UNSUPPORTED_TYPE, syntax)
            } catch (_: TypeSyntaxFailure) {
                unsupported(Fallback.UNSUPPORTED_TYPE, syntax)
            }
            syntax.text == "range" -> MCFPPBaseType.Range
            syntax.normalType() != null -> types.values.firstOrNull { it.typeName == syntax.text }
                ?: unsupported(Fallback.UNSUPPORTED_TYPE, syntax)
            syntax.readOnlyArgs() != null || syntax.anonymousTemplateType() != null -> unsupported(Fallback.UNSUPPORTED_TYPE, syntax)
            else -> function.scope.getType(syntax.text) ?: unsupported(Fallback.UNSUPPORTED_TYPE, syntax)
        }
        TypeUsage.ordinaryDiagnostic(result)?.let { throw PrimitiveInvalid(it, recoverDeclaration = false) }
        return register(result)
    }
    data class Block(val id: Int, val instructions: MutableList<Instruction> = mutableListOf(), var terminator: Terminator? = null)
    val blocks = mutableListOf(Block(0))
    val sourceSites = mutableMapOf<Pair<Int, Int>, SourceMark>()
    val sourceExits = mutableMapOf<Int, SourceMark>()
    var current = blocks.first()
    val instructions get() = current.instructions
    val visible = linkedMapOf<String, Symbol>()
    val closedEntityLocals = linkedMapOf<SymbolId, ValueRef.Constant>()
    val contextBorrows = arrayListOf<top.mcfpp.core.lang.context.ContextBorrowPayload>()
    val contextCallbacks = arrayListOf<top.mcfpp.core.lang.context.ContextCallbacks.Call>()
    val semanticLocals = mutableMapOf<top.mcfpp.library.syntax.DeclarationId, Symbol>()
    val declarationSites = mutableMapOf<SymbolId, Parser.FieldDeclarationContext>()
    var declaredHere = linkedSetOf<String>()
    val localNames = hashSetOf<String>()
    val exportedSymbols = mutableListOf<Symbol>()
    var depth = 0
    val loops = ArrayDeque<Pair<Int, Int>>()
    val borrowedListElements = mutableMapOf<SymbolId, Location>()
    val runtimeResults = hashSetOf<Int>()
    val runtimeSymbols = hashSetOf<SymbolId>()
    val initialFacts = FlowFacts()
    var knowledge = linkedMapOf<SymbolId, TypeKnowledge>()
    var narrowedTypes: Map<SymbolId, MCFPPType> = emptyMap()
    var typePredicateFacts: MutableMap<Parser.FunctionCallContext, ControlFlowNarrowing.Facts<SymbolId>>? = null
    var narrowingWrites: MutableSet<SymbolId> = hashSetOf()
    var comparisonOperands: MutableMap<ParserRuleContext, ValueRef>? = null

    fun invalidateNarrowing(id: SymbolId) {
        if (id in narrowedTypes) narrowedTypes = narrowedTypes - id
        narrowingWrites.add(id)
    }
    val origins = mutableMapOf<Int, Place>()
    val locations = mutableMapOf<Int, Location>()
    val sourceTypes = mutableMapOf<Int, TypeId>()
    val accessDeclarations = mutableMapOf<Int, Symbol>()
    val accessRebindings = mutableSetOf<Int>()
    val parentTypes = mutableMapOf<Int, TypeId>()
    data class MapDestination(val receiver: Location, val key: ValueRef, val type: TypeId)
    val mapDestinations = mutableMapOf<Int, MapDestination>()
    var expectedLiteral: Pair<Int, MCFPPType>? = null
    var expectedCallResult: Pair<top.mcfpp.antlr.mcfppParser.FunctionCallContext, MCFPPType>? = null
    var expectedCollectionResult: Pair<Parser.SelectorContext, MCFPPType>? = null
    fun literalToken(node: ParserRuleContext): Int? = when {
        node is Parser.NbtValueContext && (node.nbtList() != null || node.nbtCompound() != null) -> node.start.tokenIndex
        node is Parser.InlineLambdaContext && TemplateLiteralSupport.ambiguousObjectEntries(node) != null -> node.start.tokenIndex
        else -> node.children.orEmpty().filterIsInstance<ParserRuleContext>().singleOrNull()?.let(::literalToken)
    }
    val provenConstants = mutableMapOf<Int, CompilerValue>()
    var readsClosedCapture = false
        private set
    val provenResults = mutableMapOf<Int, TypeId>()
    val views = mutableSetOf<Int>()
    val warnings = mutableListOf<String>()
    val resourceArguments = linkedSetOf<ResourceArgument>()
    val macroConstants = mutableMapOf<SymbolId, CompilerValue>()
    val expandedMacros = linkedSetOf<top.mcfpp.mni.expand.CachedMacroPlan.Expanded>()
    val valueSites = mutableMapOf<Int, Pair<Int, Int>>()
    val calls = linkedMapOf<SymbolId, Function>()
    val referenceCaptures = preparedBodies.referenceCaptures(function)
    val callReceivers = linkedMapOf<SymbolId, MCFPPDataTemplateType>()
    val diagnostics = mutableListOf<String>()
    val inferredFields = linkedMapOf<String, MCFPPType>()
    val fields = linkedMapOf<String, Symbol>()
    private val fieldNames = initializerFields?.let { (it.expressions.keys + it.declared.keys).distinct() }.orEmpty()
    private val incomingReceiver = incomingTemplateReceiver(function)
    val callbacks = function.normalParams.mapNotNull { parameter ->
        boundCallback(function, parameter)?.let { parameter.identifier to it }
    }.toMap()
    val callbackSlots = mutableMapOf<String, Symbol>()
    private val captureScope = function.scope as? LambdaCaptureScope
    private val runtimeCaptures = linkedMapOf<String, LambdaCaptureScope.RuntimeScalarCapture>()
    private var newCaptureEnvironment: Symbol? = null
    private val accessorField = incomingReceiver?.let { incomingAccessorField(function, it) }
    val receiver = (incomingReceiver?.type as? MCFPPDataTemplateType ?: instanceReceiverType)?.let { type ->
        val binding = incomingReceiver?.storageBinding
        val root = binding?.place?.root ?: declarationIds.getOrPut(Int.MIN_VALUE, SymbolId::fresh)
        val symbol = Symbol(root, "this", type.typeId, mutable = true, forceRuntime = true)
        types[symbol.declaredType] = type
        symbols[symbol.name] = symbol
        runtimeSymbols.add(symbol.id)
        if (binding == null) initializeParameter(place(symbol), type)
        else initialFacts.copyFrom(binding.data.facts, binding.place, place(symbol))
        symbol
    }

    fun publishReceiver() {
        if (instanceReceiverType != null && incomingReceiver == null)
            function.runInFunction { function.bindPreparedReceiver(requireNotNull(receiver)) }
    }

    fun publishRuntimeCaptures() {
        if (runtimeCaptures.isEmpty()) return
        val scope = requireNotNull(captureScope)
        val name = newCaptureEnvironment?.name ?: requireNotNull(scope.environmentParameterName())
        function.runInFunction {
            runtimeCaptures.values.forEach { scope.bindRuntimeScalarCapture(it, name) }
        }
    }

    fun backingField(site: Parser.VarWithSuffixContext): Var<*>? {
        val field = accessorField ?: return null
        if (!StructuredBindings.isBound(site))
            return field.takeIf { site.Identifier().canonicalName == "field" && "field" !in visible }
        // A projected body carries the backing declaration, whose display name can differ from `field`.
        val binding = StructuredBindings.name(site, function) as? StructuredNameBinding.Value ?: return null
        return field.takeIf { binding.resolve(StructuredBindings.frame(function)) === it }
    }

    fun backingLocation(): Location = location(requireNotNull(receiver))
        .child(PathSegment.Field(requireNotNull(function.accessorField)))
    init {
        declaredHere.addAll(function.boundReadonlyNames)
        for ((index, parameter) in function.normalParams.withIndex()) {
            if (parameter.nullable) unsupported(Fallback.UNSUPPORTED_TYPE)
            val callback = callbacks[parameter.identifier]
            if (boundContextParameter(function, parameter.identifier) || callback?.hasEnvironment == false) {
                declaredHere.add(parameter.identifier)
                continue
            }
            val type = parameter.type
            if (callback == null) register(type) else types[type.typeId] = type
            val declaration = if (initializerFields != null)
                Symbol(declarationIds.getOrPut(Int.MIN_VALUE + index, SymbolId::fresh), parameter.identifier, type.typeId, mutable = true)
            else {
                val existing = function.scope.getVar(parameter.identifier) ?: unsupported(Fallback.PREBOUND_LOCAL)
                existing.symbol ?: Symbol(SymbolId.fresh(), parameter.identifier, type.typeId, mutable = true)
            }
            val symbol = declaration
            symbols[symbol.name] = symbol
            if (callback != null) callbackSlots[symbol.name] = symbol
            visible[symbol.name] = symbol
            declaredHere.add(symbol.name)
            exportedSymbols.add(symbol)
            runtimeSymbols.add(symbol.id)
            val actual = if (symbol.declaredType in erased) TypeKnowledge.Unknown else TypeKnowledge.Exact(symbol.declaredType)
            knowledge[symbol.id] = actual
            initializeParameter(Place(symbol.id), type)
        }
        if (initializerFields == null && function.returnType !== MCFPPPrivateType.Void) register(function.returnType)
        initializerFields?.declared?.forEach { (name, type) ->
            val symbol = field(name, register(type).typeId)
            val actual = if (symbol.declaredType in erased) TypeKnowledge.Unknown else TypeKnowledge.Exact(symbol.declaredType)
            initialFacts.write(place(symbol), ValueFacts(actual, ValueKnowledge.Unknown))
        }
    }

    private fun initializeParameter(place: Place, type: MCFPPType) {
        val actual = if (type.typeId in erased) TypeKnowledge.Unknown else TypeKnowledge.Exact(type.typeId)
        initialFacts.refine(place, ValueFacts(actual, ValueKnowledge.Unknown,
            readableLayout = RuntimeObjectLayouts.identity(type)))
        // Required fields are part of the parameter contract and survive copying the value.
        when (type) {
            is MCFPPUnionType -> {
                val alternatives = type.types.map { TypeCompositions.objectShape(it) ?: return }
                for (field in alternatives.first().fields) {
                    val required = alternatives.mapNotNull { it.fieldsByName[field.name]?.takeUnless { member -> member.optional } }
                    if (required.size == alternatives.size)
                        initializeParameter(place.field(field.name), TypeCompositions.union(required.map { it.type }))
                }
            }
            is MCFPPObjectType -> for (field in type.fields) if (!field.optional) {
                initializeParameter(place.field(field.name), field.type)
            }
            is MCFPPDataTemplateType -> for (field in type.instanceFields) if (!field.nullable) {
                initializeParameter(place.field(field.identifier), field.type)
            }
        }
    }
    fun field(name: String, type: TypeId): Symbol = fields.getOrPut(name) {
        Symbol(declarationIds.getOrPut(Int.MIN_VALUE / 2 + fieldNames.indexOf(name), SymbolId::fresh), name, type,
            mutable = false).also { symbols["\$field_$name"] = it }
    }

    fun initializers(): List<String> {
        val initializers = requireNotNull(initializerFields)
        for ((name, initializer) in initializers.expressions) {
            try {
                val value = boundValue(contextualExpression(initializer, initializers.declared[name]))
                if (value.type == MCFPPPrivateType.Void.typeId) invalid("A void expression cannot initialize field '$name'")
                val declaration = fields[name] ?: field(name, register(value.type).typeId).also {
                    inferredFields[name] = types.getValue(it.declaredType)
                }
                // Keep nominal field types; actual RHS facts refine erased fields for later inference.
                write(declaration, promote(value, declaration.declaredType))
            } catch (failure: PrimitiveInvalid) {
                diagnostics += failure.diagnostic
            }
        }
        return diagnostics.toList()
    }

    fun receiverSelection(node: Parser.VarWithSelectorContext): Parser.VarWithSuffixContext? {
        val property = node.jvmAccessExpression().propertyOperator()
        if (property.propertyOperatorExpression().isNotEmpty() || property.primary().THIS() == null) return null
        val selected = node.selector().singleOrNull()?.`var`()
        if (initializerFields == null && receiver != null &&
            (node.selector().size != 1 || selected?.functionCall() != null)) return null
        return selected?.varWithSuffix() ?: unsupported(Fallback.MEMBER_ACCESS, node)
    }

    fun receiverField(node: Parser.VarWithSelectorContext): ValueRef? {
        if (initializerFields == null && receiver == null) return null
        val selected = receiverSelection(node) ?: return null
        val name = selected.Identifier().canonicalName
        if (initializerFields == null) {
            val owner = requireNotNull(receiver)
            val type = types.getValue(owner.declaredType) as MCFPPDataTemplateType
            if (node.selector().any { it.SAFE_DOT() != null || it.EXCL().isNotEmpty() })
                unsupported(Fallback.MEMBER_ACCESS, selected)
            val field = readTemplateField(location(owner), type, name, selected)
            return indexed(selected, initialValue = field)
        }
        val symbol = fields[name] ?: if (name in initializerFields.expressions)
            invalid("Cannot infer field '$name' before its initializer is evaluated (forward or self reference)") else unsupported(Fallback.MEMBER_ACCESS, node)
        return indexed(selected, initialValue = read(symbol, selected))
    }
    fun newBlock() = Block(blocks.size).also(blocks::add)
    fun terminate(terminator: Terminator) { current.terminator = terminator }
    fun jump(block: Block) { if (current.terminator == null) terminate(Terminator.Jump(block.id)) }
    fun finish(): TypedIR {
        if (current.terminator == null) terminate(Terminator.Return(null))
        val capture = newCaptureEnvironment?.id
        val parentEnvironment = captureScope?.usesParentEnvironment() == true
        return TypedIR(0, blocks.map { BasicBlock(it.id, markedInstructions(it), it.terminator ?: Terminator.Unreachable) }, runtimeResults.toSet(),
            function.normalParams.filterNot { boundContextParameter(function, it.identifier) ||
                callbacks[it.identifier]?.hasEnvironment == false }
                .map { symbols.getValue(it.identifier).id } + listOfNotNull(capture.takeUnless { parentEnvironment }),
            externalRoots = setOfNotNull(receiver?.id, capture.takeIf { parentEnvironment }),
            declarations = symbols.values.associateBy { it.id }, boundTypes = types.toMap())
    }

    private fun markedInstructions(block: Block): List<Instruction> {
        if (!Project.config.debugInfo && !top.mcfpp.command.SourceStatement.enabled) return block.instructions
        return buildList {
            val reset = SourceMark(null)
            add(reset)
            var previous = reset
            block.instructions.forEachIndexed { index, instruction ->
                val site = sourceSites[block.id to index] ?: reset
                if (site != previous) add(site)
                add(instruction)
                previous = site
            }
            val exit = sourceExits[block.id] ?: reset
            if (exit != previous) add(exit)
        }
    }

    internal var nextResult = 0

    internal fun unsupported(reason: Fallback, site: ParserRuleContext? = null): Nothing =
        throw PrimitiveUnsupported(reason, site)

    internal fun invalid(message: String): Nothing = throw PrimitiveInvalid(message)

    internal fun lookup(name: String, site: Parser.VarWithSuffixContext? = null): Symbol {
        if (site != null && StructuredBindings.isBound(site)) {
            val use = top.mcfpp.model.function.StructuredBodyContexts.origin(site)?.nameUse
            if (use is top.mcfpp.library.syntax.NameUse.Local) semanticLocals[use.target]?.let { return it }
            when (val binding = StructuredBindings.name(site, function)) {
                is StructuredNameBinding.Frame -> {
                    // Parameters are established before lowering; locals carry their D directly above.
                    function.normalParams.firstOrNull { it.identifier == binding.identifier }?.let { parameter ->
                        exportedSymbols.firstOrNull { it.name == parameter.identifier }?.let { return it }
                    }
                }
                is StructuredNameBinding.Value -> {
                    val value = StructuredBindings.variable(site, function) ?: unsupported(Fallback.UNBOUND_REFERENCE, site)
                    symbols.values.firstOrNull { it.id == value.symbol?.id }?.let { return it }
                }
                else -> Unit
            }
            unsupported(Fallback.UNBOUND_REFERENCE, site)
        }
        return visible[name] ?: referenceCaptures[name]?.let(visible::get) ?: run {
        if (name in localNames && function.scope.getType(name) == null) invalid("Symbol is outside its scope: $name")
        unsupported(Fallback.UNBOUND_REFERENCE, site)
        }
    }

    internal fun declare(context: Parser.FieldDeclarationContext, type: TypeId, compilerOnly: Boolean = false): Symbol {
        if (context.QUEST() != null) unsupported(Fallback.UNSUPPORTED_TYPE, context)
        val name = context.Identifier().canonicalName
        if (!declaredHere.add(name)) invalid("Duplicate defined variable: $name")
        localNames.add(name)
        val modifier = context.fieldModifier()?.start?.text
        val storedName = if (depth == 0) name else "\$local_${context.start.tokenIndex}_$name"
        val symbol = Symbol(declarationIds.getOrPut(context.start.tokenIndex, SymbolId::fresh), name,
            type, modifier != "const", forceRuntime = context.fieldModifier()?.EXTERNAL() != null)
        symbols[storedName] = symbol
        declarationSites[symbol.id] = context
        top.mcfpp.model.function.StructuredBodyContexts.declaration(context)?.let { semanticLocals[it] = symbol }
        visible[name] = symbol
        if (!compilerOnly) instructions += Instruction.Declare(symbol)
        if (depth == 0) exportedSymbols.add(symbol)
        return symbol
    }

    internal fun assignable(value: ValueRef, target: TypeId): Boolean {
        if (value.type == target || target in erased || exploratory && value.type == any) return true
        val expected = types[target] ?: return false
        val actual = types[value.type] ?: return false
        return ((expected is MCFPPObjectType || nominalShape(expected) != null ||
            expected is MCFPPUnionType || actual is MCFPPLiteralType || actual is MCFPPUnionType) &&
            TypeRelations.isSubtype(actual, expected)) || matchingLiteral(value, expected) != null
    }

    internal fun matchingLiteral(value: ValueRef, target: MCFPPType): MCFPPLiteralType? {
        val actual = types[value.type] ?: return null
        return TypeCompositions.matchingLiteral(actual, target) { literalEvidence(value) }
    }

    internal fun literalEvidence(value: ValueRef): CompilerValue? = when (value) {
        is ValueRef.Constant -> value.value
        is ValueRef.Result -> accessDeclarations[value.instruction]?.takeUnless { it.mutable }
            ?.let { macroConstants[it.id] ?: provenConstants[value.instruction] }
        else -> null
    }

    internal fun runtimeOperand(value: ValueRef): ValueRef {
        val base = TypeCompositions.runtimeBase(value.type) ?: return value
        if (base == value.type) return value
        register(base)
        val literal = types[value.type] as? MCFPPLiteralType
        if (value is ValueRef.Result && literal != null &&
            accessDeclarations[value.instruction]?.let { !it.mutable && !it.forceRuntime } == true)
            return ValueRef.Constant(base, literal.widenedValue())
        if (value is ValueRef.Constant) {
            return ValueRef.Constant(base, literal?.widenedValue() ?: value.value)
        }
        val result = nextResult++
        if (runtime(value)) runtimeResults.add(result)
        instructions += Instruction.Convert(result, value, base)
        return ValueRef.Result(base, result)
    }

    fun runtime(value: ValueRef): Boolean = when (value) {
        is ValueRef.Result -> value.instruction in runtimeResults
        is ValueRef.Read -> value.place.root in runtimeSymbols
        else -> false
    }

    internal fun write(symbol: Symbol, value: ValueRef) {
        if (symbol.id in closedEntityLocals) unsupported(Fallback.UNSUPPORTED_TYPE)
        if (callbackSlots[symbol.name] === symbol) unsupported(Fallback.LAMBDA_CALL)
        val location = location(symbol)
        invalidateNarrowing(symbol.id)
        knowledge[symbol.id] = if (value.type in erased) TypeKnowledge.Unknown else TypeKnowledge.Exact(value.type)
        if (symbol.forceRuntime || runtime(value)) runtimeSymbols.add(symbol.id) else runtimeSymbols.remove(symbol.id)
        instructions += Instruction.Write(location, value, declaration = symbol)
    }

    internal fun read(symbol: Symbol, site: ParserRuleContext? = null, writing: Boolean = false): ValueRef {
        closedEntityLocals[symbol.id]?.let { return it }
        if (callbackSlots[symbol.name] === symbol) unsupported(Fallback.LAMBDA_CALL, site)
        borrowedListElements[symbol.id]?.let { return read(it, symbol.declaredType, site) }
        val narrowed = narrowedTypes[symbol.id]?.takeUnless { writing }?.typeId
        return read(location(symbol), symbol.declaredType, site, narrowedType = narrowed).also { value ->
            val result = (value as ValueRef.Result).instruction
            accessDeclarations[result] = symbol
            accessRebindings.add(result)
        }
    }

    internal fun read(location: Location, declared: TypeId, site: ParserRuleContext?, token: Int? = site?.start?.tokenIndex,
                     requiresPresence: Boolean = false, narrowedType: TypeId? = null): ValueRef {
        val place = location.place
        val result = nextResult++
        if (place.root in runtimeSymbols || location.indices.isNotEmpty() || location.keys.values.any { it is ValueRef.Result }) runtimeResults.add(result)
        val actual = token?.let(valueTypes::get) ?: if (place.path.isEmpty()) knowledge[place.root] else null
        val type = narrowedType ?: if (declared == any && !exploratory) (actual as? TypeKnowledge.Exact)?.type ?: any else declared
        register(type)
        if (token != null) valueSites[token] = current.id to result
        origins[result] = place
        locations[result] = location
        sourceTypes[result] = declared
        token?.let(valueConstants::get)?.takeIf { value ->
            (types[narrowedType] as? MCFPPLiteralType)?.matches(value) != false
        }?.let { provenConstants[result] = it }
        instructions += Instruction.Read(result, location, type, requiresPresence, narrowed = narrowedType != null && narrowedType != declared)
        return ValueRef.Result(type, result)
    }

    internal fun readonlyConstant(site: Parser.VarWithSuffixContext): ValueRef.Constant? {
        val readonly = function.boundReadonlyNames
        if (readonly.isEmpty()) return null
        val name = if (StructuredBindings.isBound(site)) {
            val use = top.mcfpp.model.function.StructuredBodyContexts.origin(site)?.nameUse
            if (use is top.mcfpp.library.syntax.NameUse.Local && use.target in semanticLocals) return null
            (StructuredBindings.name(site, function) as? StructuredNameBinding.Frame)?.identifier ?: return null
        } else site.Identifier().canonicalName.takeUnless { it in visible } ?: return null
        if (name !in readonly) return null
        val variable = function.scope.vars[name] ?: return null
        val type = variable.type
        if (!PrimitiveTypes.commandArgument(type.typeId)) return null
        var value = StorageAccess.snapshot(variable) ?: return null
        while (value is CompilerValue.Typed) value = value.payload
        return ValueRef.Constant(register(type).typeId, value)
    }

    /** Use the declaration's immutable value, independent of current storage facts. */
    internal fun fileFloatConstant(name: String, site: Parser.VarWithSuffixContext): ValueRef.Constant? {
        if (!FloatProviders.enabled || name in localNames || name in function.scope.vars) return null
        val declaration = if (StructuredBindings.isBound(site)) {
            val binding = StructuredBindings.name(site, function) as? StructuredNameBinding.Value ?: return null
            binding.resolve(StructuredBindings.frame(function))
        } else {
            val file = function.scope.parent.filterIsInstance<FileScope>().firstOrNull() ?: function.declarationFile?.field
            file?.vars?.get(name)
        }
        val constant = if (declaration != null) {
            declaration.takeIf(ConstantBinding::hasLiteralIdentity)
        } else if (!StructuredBindings.isBound(site)) {
            top.mcfpp.antlr.EnumEvaluation.current.variable(name, function, constOnly = true)
        } else null
        if (constant == null || constant.isError) return null
        val type = (constant.type as? MCFPPLiteralType)?.primitive ?: constant.type
        if (type != MCFPPBaseType.Float) return null
        val snapshot = constant.declarationConstant ?: StorageAccess.snapshot(constant) ?: return null
        val value = (snapshot as? CompilerValue.Typed)?.payload ?: snapshot
        return (value as? CompilerValue.FloatBits)?.let { ValueRef.Constant(float, it) }
    }

    fun closedCapture(name: String): ValueRef.Constant? {
        val capture = captureScope?.closedScalar(name) ?: return null
        register(capture.type)
        readsClosedCapture = true
        return capture
    }

    internal fun runtimeCapture(name: String, site: Parser.VarWithSuffixContext): ValueRef? {
        val scope = captureScope ?: return null
        val capture = runtimeCaptures[name] ?: scope.runtimeScalarCapture(name) ?: return null
        val parent = scope.parentEnvironmentName()
        val existing = if (parent == null) scope.environmentParameterName()?.let(symbols::getValue) else null
        val environment = existing ?: newCaptureEnvironment
            ?: Symbol(declarationIds.getOrPut(Int.MIN_VALUE + 1, SymbolId::fresh), parent ?: "mcfpp-captures",
                MCFPPNBTType.NBT.typeId, mutable = true, readonly = true).also {
                newCaptureEnvironment = it
                symbols[it.name] = it
                runtimeSymbols.add(it.id)
                initializeParameter(place(it), MCFPPNBTType.NBT)
            }
        runtimeCaptures.putIfAbsent(name, capture)
        runtimeSymbols.add(environment.id)
        val location = location(environment).child(PathSegment.Field(capture.field)).inFrame(if (parent == null) 0 else 1)
        val type = register(capture.source.type).typeId
        initialFacts.refine(location.place, ValueFacts(TypeKnowledge.Exact(type), ValueKnowledge.Unknown))
        return read(location, type, site)
    }

    internal fun boundValue(value: ValueRef): ValueRef = if (value is ValueRef.Result)
        provenResults[value.instruction]?.let { value.copy(type = it) } ?: value else value

    internal fun checkOrdinary(value: ValueRef) {
        val constant = when (value) {
            is ValueRef.Constant -> value.value
            is ValueRef.Result -> provenConstants[value.instruction]
            else -> null
        }
        val type = types[value.type] ?: return
        TypeUsage.ordinaryDiagnostic(type, constant)?.let { throw PrimitiveInvalid(it, recoverDeclaration = false) }
    }

    internal fun promote(value: ValueRef, target: TypeId): ValueRef {
        val literal = types[target]?.let { matchingLiteral(value, it) }
        if (literal != null && value.type != literal.typeId) {
            register(literal)
            return ValueRef.Constant(literal.typeId, literal.widenedValue())
        }
        if (target == MCFPPNBTType.NBT.typeId && value.type != target &&
            types[value.type]?.let { TypeRelations.resolveImplicitConversion(it, MCFPPNBTType.NBT) } != null) {
            val result = nextResult++
            if (runtime(value)) runtimeResults.add(result)
            instructions += Instruction.Convert(result, value, target)
            return ValueRef.Result(target, result)
        }
        val base = TypeCompositions.runtimeBase(value.type)
        if (base != null && base == target) return runtimeOperand(value)
        if (base != int || target != float) return value
        val input = runtimeOperand(value)
        register(MCFPPBaseType.Float)
        val result = nextResult++
        if (runtime(input)) runtimeResults.add(result)
        instructions += Instruction.Promote(result, input, float)
        return ValueRef.Result(float, result)
    }

    internal fun memberResult(context: ParserRuleContext, result: Int, type: TypeId, runtime: Boolean): Place {
        if (runtime) runtimeResults.add(result)
        valueSites[context.start.tokenIndex] = current.id to result
        val identifier = "\$member_${context.start.tokenIndex}"
        val symbol = Symbol(declarationIds.getOrPut(-context.start.tokenIndex - 1, SymbolId::fresh), identifier, type, mutable = false, forceRuntime = runtime)
        symbols[identifier] = symbol
        sourceTypes[result] = type
        return Place(symbol.id).also { origins[result] = it; locations[result] = Location(it) }
    }
}
