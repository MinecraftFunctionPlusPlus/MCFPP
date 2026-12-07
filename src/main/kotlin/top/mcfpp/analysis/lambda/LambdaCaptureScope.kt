package top.mcfpp.analysis.lambda

import top.mcfpp.library.syntax.lookupName
import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.Project
import top.mcfpp.analysis.*
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.context.ContextBorrowing
import top.mcfpp.core.lang.nbt.NBTBasedData
import top.mcfpp.core.lang.pool.PoolTypes
import top.mcfpp.core.lang.ref.ReferenceValues
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.FunctionScope
import top.mcfpp.model.scope.IScopeWithVar
import top.mcfpp.lib.NBTPath
import top.mcfpp.optimization.PassIds
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPEntityRefType
import top.mcfpp.type.MCFPPLiteralType
import top.mcfpp.type.MCFPPNBTType
import top.mcfpp.util.TempPool

/** Resolves free names against their lexical declarations, never a creator's live frame. */
internal class LambdaCaptureScope(private val target: Function, private val lexical: FunctionScope,
                                  private val controlledContext: Boolean = false,
                                  private val parentEnvironment: Var<*>? = null) :
    FunctionScope(target.scope.parent) {
    init {
        target.isDerivedImplementation = true
    }

    private val sources = linkedMapOf<SymbolId, Var<*>>()
    private val aliases = linkedMapOf<String, Var<*>>()
    private var incomingEnvironment: Var<*>? = null

    internal fun declarationCaptureInputs(): List<Any?> = listOf(lexical, sources, aliases, incomingEnvironment)

    /** This ABI parameter already has capture aliases in the compiled lambda body. */
    internal fun isEnvironmentParameter(name: String): Boolean = incomingEnvironment?.identifier == name

    /** MNI transactions retain the actual aliases/sources, not only inherited local vars. */
    internal fun checkpointCaptures(): Pair<List<Any>, () -> Unit> {
        val savedSources = LinkedHashMap(sources)
        val savedAliases = LinkedHashMap(aliases)
        val savedEnvironment = incomingEnvironment
        return (listOf(lexical) + savedSources.values + savedAliases.values + listOfNotNull(savedEnvironment)) to {
            sources.clear(); sources.putAll(savedSources)
            aliases.clear(); aliases.putAll(savedAliases)
            incomingEnvironment = savedEnvironment
        }
    }

    override val allVars: Collection<Var<*>> get() = vars.values + aliases.values

    private fun environment(preferredName: String? = null): Var<*> = incomingEnvironment ?: run {
        val name = preferredName ?: TempPool.getVarIdentify()
        val value = if (parentEnvironment == null) {
            target.appendNormalParam(MCFPPNBTType.NBT, name)
            target.normalParams.last().buildVar().also { putVar(name, it) }
        } else NBTBasedData(name).apply {
            nbtPath = NBTPath.stack.intIndex(1).memberIndex(parentEnvironment.identifier)
        }
        val binding = StorageAccess.bindIncomingParameter(value)
        // Later bindIncomingParameters must retain the already established child layouts.
        val declaration = value.symbol!!.copy(readonly = true)
        value.symbol = declaration
        binding.data.declarations[binding.place] = declaration
        incomingEnvironment = value
        value
    }

    /** The environment is owned by the caller and accessed from a regular argument frame. */
    fun usesParentEnvironment(): Boolean = parentEnvironment != null
    fun parentEnvironmentName(): String? = parentEnvironment?.identifier

    override fun getVar(key: String): Var<*>? {
        vars[key]?.let { it.stackIndex = 0; return it }
        aliases[key]?.let { restoreCaptureEvidence(it); it.stackIndex = 0; return it }
        val outer = lexicalSource(key, bindEnclosing = true)
        if (outer == null || !isLocalCapture(outer, key)) {
            val global = outer ?: super.getVar(key) ?: return null
            return global.clone().also { copy ->
                copy.storageBinding = global.storageBinding?.copy(trustConstants = false)
                copy.isStatic = true
            }
        }
        return boundCapture(outer, key)
    }

    private fun lexicalSource(key: String, bindEnclosing: Boolean): Var<*>? {
        var scope: top.mcfpp.model.scope.IScope? = lexical
        while (scope is FunctionScope) {
            scope.vars[key]?.let { return it }
            // Nested lambdas must first resolve a free name through the enclosing capture
            // scope, so both environments preserve the same lexical SymbolId.
            if (scope is LambdaCaptureScope) {
                if (!bindEnclosing) return scope.aliases[key]
                scope.getVar(key)?.let { return it }
            }
            scope = scope.parent.firstOrNull()
        }
        return if (bindEnclosing) (scope as? IScopeWithVar)?.getVar(key) else null
    }

    private fun isLocalCapture(source: Var<*>, key: String): Boolean {
        val fileDeclaration = target.declarationFile?.field?.getVar(key)?.symbol?.id
        return !source.isStatic && (fileDeclaration == null || source.symbol?.id != fileDeclaration)
    }

    internal fun lexicalBorrow(name: String): Var<*>? {
        if (!controlledContext) return null
        var scope: top.mcfpp.model.scope.IScope? = lexical
        aliases[name]?.let { return it.takeIf { ContextBorrowing.payload(it) != null } }
        while (scope is FunctionScope) {
            scope.vars[name]?.let { return it.takeIf { ContextBorrowing.payload(it) != null } }
            if (scope is LambdaCaptureScope) return scope.lexicalBorrow(name)
            scope = scope.parent.firstOrNull()
        }
        return null
    }

    /** The typed explorer can read a closed capture without allocating or changing an environment. */
    internal fun closedScalar(key: String): ValueRef.Constant? {
        val source = aliases[key] ?: lexicalSource(key, bindEnclosing = false) ?: return null
        if (!PrimitiveTypes.supportedType(source.type) || LambdaCaptureRules.contractFor(source.type) != LambdaCopyContract.SCALAR_SNAPSHOT ||
            !isLocalCapture(source, key)) return null
        val symbol = source.symbol ?: return null
        var value = constantCapture(source, symbol) ?: return null
        while (value is CompilerValue.Typed) value = value.payload
        return ValueRef.Constant(source.type.typeId, value)
    }

    internal data class RuntimeScalarCapture(val name: String, val source: Var<*>, val field: String)

    internal fun environmentParameterName(): String? = incomingEnvironment?.identifier

    /** Plan a read of an owned scalar capture without allocating an environment. */
    internal fun runtimeScalarCapture(name: String): RuntimeScalarCapture? {
        val source = aliases[name]?.symbol?.id?.let(sources::get) ?: lexicalSource(name, bindEnclosing = false) ?: return null
        if (!PrimitiveTypes.supportedType(source.type) || LambdaCaptureRules.contractFor(source.type) != LambdaCopyContract.SCALAR_SNAPSHOT ||
            source.isError || !isLocalCapture(source, name) || ContextBorrowing.provenance(source).isNotEmpty()) return null
        val symbol = source.symbol ?: return null
        val binding = source.storageBinding ?: return null
        if (binding.data.facts.read(binding.place)?.state != ValueState.INITIALIZED ||
            !StorageAccess.hasRuntimeRepresentation(source) || constantCapture(source, symbol) != null) return null
        return RuntimeScalarCapture(name, source, captureKey(symbol.id))
    }

    internal fun bindRuntimeScalarCapture(capture: RuntimeScalarCapture, environmentName: String) {
        environment(environmentName)
        val alias = boundCapture(capture.source, capture.name)
        check(alias.storageBinding?.place?.path?.lastOrNull() == PathSegment.Field(capture.field)) {
            "Captured scalar '${capture.name}' changed before its environment was published"
        }
    }

    /** Resolve a persisted lexical D through its actual source, even after a namesake is declared. */
    internal fun boundCapture(source: Var<*>, key: String = source.identifier): Var<*> {
        source.bindDeclaration()
        val symbol = source.symbol!!
        aliases.values.firstOrNull { it.symbol?.id == symbol.id }?.let { restoreCaptureEvidence(it); return it }
        // Only compiler capabilities can be reconstructed without a caller-frame copy.
        if (controlledContext && ContextBorrowing.payload(source) != null) {
            val borrowed = StorageAccess.capturePayload(source.type, source, key)
                ?: return source.clone().apply { isError = true }
            val declaration = borrowed.symbol?.copy(readonly = true, lambdaCaptureName = key)
            borrowed.symbol = declaration
            borrowed.storageBinding?.let { binding -> declaration?.let { binding.data.declarations[binding.place] = it } }
            aliases[key] = borrowed
            return borrowed
        }
        val constant = constantCapture(source, symbol)?.let {
            StorageAccess.restore(source.type, it, key, StorageAccess.boundTypes(source))
        }
        if (constant == null) sources.putIfAbsent(symbol.id, source)
        val alias = constant ?: if (EntityCaptures.dynamic(source)) {
            EntityCaptures.alias(source, key, StorageAccess.ensure(environment()).field(captureKey(symbol.id)))
        } else if (!StorageAccess.hasRuntimeRepresentation(source)) {
            StorageAccess.snapshot(source)?.let { snapshot ->
                StorageAccess.restore(source.type, snapshot, key, StorageAccess.boundTypes(source))
            } ?: return source.clone().apply { isError = true }
        } else {
            val root = StorageAccess.ensure(environment())
            val binding = root.field(captureKey(symbol.id))
            val actual = StorageAccess.actualType(source)
            binding.data.types.putAll(StorageAccess.boundTypes(source))
            binding.data.types[actual.typeId] = actual
            binding.data.facts.initialize(binding.place, ValueFacts(
                TypeKnowledge.Exact(actual.typeId), ValueKnowledge.Unknown))
            source.storageBinding?.let { original ->
                StorageAccess.copyRuntimeEvidence(original, binding)
            }
            StorageAccess.adapter(source.type, key, binding)
        }
        val declaration = symbol.copy(readonly = true, lambdaCaptureName = key)
        alias.symbol = declaration
        alias.storageBinding?.let { it.data.declarations[it.place] = declaration }
        // Capturing a free name does not declare that name in the body. A later local
        // declaration may shadow it, while normal duplicate-local checks still use vars.
        aliases[key] = alias
        return alias
    }

    /** A closed capture can be reconstructed in the callback's own frame. */
    private fun constantCapture(source: Var<*>, symbol: Symbol): CompilerValue? {
        if (source.isError) return null
        // Pool lookup needs the ID even when ordinary constant folding is disabled.
        if (!symbol.mutable && PoolTypes.pool(source.type) != null) return PoolTypes.constant(source)
        if (symbol.forceRuntime || source.isStatic || Project.config.debugInfo ||
            !Project.config.optimization.enabled(PassIds.CONSTANTS) || ContextBorrowing.provenance(source).isNotEmpty()) return null
        ReferenceValues.addressSnapshot(source)?.let { return it }
        val type = source.type
        val snapshot = StorageAccess.snapshot(source) ?: return null
        val primitive = (type as? MCFPPLiteralType)?.primitive ?: type
        val scalar = LambdaCaptureRules.contractFor(primitive) == LambdaCopyContract.SCALAR_SNAPSHOT
        val payload = (snapshot as? CompilerValue.Typed)?.payload
        val fixedEntity = type is MCFPPEntityRefType && (payload is CompilerValue.Text || payload is CompilerValue.Nbt)
        // Each lambda owns the value at creation. Later writes to a mutable scalar
        // cannot change that snapshot, and loop widening removes stale constants.
        return snapshot.takeIf { scalar && (!symbol.mutable || top.mcfpp.CompileSettings.foldIRConstants) ||
            fixedEntity && !symbol.mutable }
    }

    /** A branch can restore a snapshot taken before this immutable incoming capture was discovered. */
    private fun restoreCaptureEvidence(alias: Var<*>) {
        val binding = alias.storageBinding ?: return
        if (binding.data.facts.read(binding.place) != null) return
        val source = sources[alias.symbol?.id] ?: return
        if (EntityCaptures.dynamic(source)) {
            val declaration = alias.symbol
            val restored = EntityCaptures.alias(source, alias.identifier,
                StorageAccess.ensure(environment()).field(captureKey(requireNotNull(declaration).id)))
            alias.setAs(restored)
            alias.symbol = declaration
            alias.storageBinding?.let { it.data.declarations[it.place] = declaration }
            return
        }
        val actual = StorageAccess.actualType(source)
        binding.data.types.putAll(StorageAccess.boundTypes(source))
        binding.data.types[actual.typeId] = actual
        binding.data.facts.initialize(binding.place, ValueFacts(TypeKnowledge.Exact(actual.typeId), ValueKnowledge.Unknown))
        source.storageBinding?.let { StorageAccess.copyRuntimeEvidence(it, binding) }
    }

    /** Run only back in the creator: capture copies are emitted at expression evaluation. */
    fun captures(): List<LambdaCaptureResult> = sources.values.map {
        if (controlledContext) LambdaCaptureRules.captureControlled(it, it.symbol)
        else LambdaCaptureRules.capture(it, it.symbol)
    }

    /** Context-dependent bodies compile at invocation; freeze their free variables at creation. */
    fun discover(syntax: top.mcfpp.antlr.mcfppParser.InlineLambdaContext, parameters: Set<String>) {
        fun scan(node: org.antlr.v4.runtime.tree.ParseTree, locals: MutableSet<String>) {
            when (node) {
                is top.mcfpp.antlr.mcfppParser.InlineLambdaContext -> {
                    val nested = locals.toMutableSet()
                    node.lambdaParameterList()?.lambdaParameter()?.forEach { nested += it.Identifier().canonicalName }
                    if (node.lambdaParameterList() == null) nested += "it"
                    scan(node.lambdaBody(), nested)
                    return
                }
                is top.mcfpp.antlr.mcfppParser.CurlBlockContext -> {
                    val nested = locals.toMutableSet()
                    node.statement().forEach { scan(it, nested) }
                    return
                }
                is top.mcfpp.antlr.mcfppParser.FieldDeclarationContext -> {
                    node.expression()?.let { scan(it, locals) }
                    locals += node.Identifier().canonicalName
                    return
                }
                is top.mcfpp.antlr.mcfppParser.PrimaryContext -> node.`var`()?.varWithSuffix()?.let {
                    val name = it.Identifier().canonicalName
                    if (name !in locals) getVar(name)
                }
                is top.mcfpp.antlr.mcfppParser.FunctionCallContext -> {
                    val name = node.namespaceID().lookupName
                    if (name !in locals && !name.contains(':') && lexical.getVar(name) is FunctionValue) getVar(name)
                }
            }
            for (index in 0 until node.childCount) scan(node.getChild(index), locals)
        }
        scan(syntax.lambdaBody(), parameters.toMutableSet())
    }

    internal fun bindAliases(body: Function) {
        for ((name, alias) in aliases) {
            val environment = incomingEnvironment?.let { body.scope.getVar(it.identifier) }
            val sourceBinding = alias.storageBinding
            val rebound = if (environment != null && sourceBinding != null && alias.symbol?.id in sources) {
                val binding = StorageAccess.ensure(environment).field(captureKey(requireNotNull(alias.symbol).id))
                StorageAccess.copyRuntimeEvidence(sourceBinding, binding)
                binding.data.types[alias.type.typeId] = alias.type
                val fact = binding.data.facts.read(binding.place)
                    ?: ValueFacts(TypeKnowledge.Exact(alias.type.typeId), ValueKnowledge.Unknown)
                binding.data.facts.refine(binding.place, fact.copy(type = TypeKnowledge.Exact(alias.type.typeId),
                    value = ValueKnowledge.Unknown, state = ValueState.INITIALIZED,
                    readableLayout = fact.readableLayout?.takeIf { it == alias.type.typeId }))
                StorageAccess.adapter(alias.type, name, binding)
            } else alias.clone()
            rebound.symbol = alias.symbol
            body.scope.putVar(name, rebound, true)
        }
    }

    /** Type binding may inspect a nested body before runtime name lookup creates its aliases. */
    fun lexicalTypes(): Map<String, top.mcfpp.type.MCFPPType> {
        val result = linkedMapOf<String, top.mcfpp.type.MCFPPType>()
        if (lexical is LambdaCaptureScope) result.putAll(lexical.lexicalTypes())
        StorageAccess.visibleValues(lexical).asReversed().forEach { result[it.identifier] = it.type }
        return result
    }

    companion object {
        fun captureKey(symbol: SymbolId) = "capture_${symbol.value}"
    }
}
