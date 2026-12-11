package top.mcfpp.analysis

import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.io.MCFPPFile
import top.mcfpp.mni.api.SourceSpan
import top.mcfpp.model.Generic
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.GenericDataTemplate
import top.mcfpp.model.compound.GenericObjectDataTemplate
import top.mcfpp.model.compound.ObjectDataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.scope.*
import top.mcfpp.type.*
import java.util.Collections
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.analysis.DeclarationLexicalCapture.ScopeView
import top.mcfpp.analysis.DeclarationLexicalCapture.frozenList
import top.mcfpp.analysis.DeclarationLexicalCapture.frozenMap

internal enum class PreparationFactCode { UNKNOWN_NAME, UNPREPARED_TYPE, FORMAL_DEPENDENCY, NON_CLOSED_VALUE, UNSUPPORTED_EXPRESSION }

internal class PreparationFactFailure(
    val code: PreparationFactCode,
    val source: SourceSpan,
    message: String,
    val completion: CompletionTarget? = null
) : RuntimeException(message)

internal fun preparationSpan(site: ParserRuleContext): SourceSpan {
    val first = DeclarationSyntaxToken.read(site.start)
    val last = DeclarationSyntaxToken.read(site.stop ?: site.start)
    val start = first.start.coerceAtLeast(0)
    val lines = last.spelling().split('\n')
    return SourceSpan(
        first.name.takeIf { it.isNotBlank() } ?: "<declaration>",
        start,
        (last.stop + 1).coerceAtLeast(start),
        first.line.coerceAtLeast(1),
        first.column + 1,
        last.line.coerceAtLeast(first.line) + lines.size - 1,
        if (lines.size == 1) last.column + lines.single().length + 1 else lines.last().length + 1
    )
}

/** Relationships and value proofs from the declaration, never from the current caller. */
internal class DeclarationLexicalSnapshot internal constructor(
    val namespace: String,
    imports: Map<String, String>,
    private val unqualified: List<ScopeView>,
    private val qualified: Map<String, List<ScopeView>>,
    localTypes: Map<String, MCFPPType>,
    freeValues: Map<String, DeclarationBinding.Bound>,
    private val freeNames: Set<String>,
    formals: List<Formal>,
    internal val headerSession: SignaturePreparationSession?,
    private val referencedHeads: List<TemplateHead>,
    internal val domainRoots: List<Any>
) {
    /** The relationship and header spelling are captured without consulting a type getter. */
    internal class TemplateHead(val model: DataTemplate) {
        private val supported = model.javaClass in setOf(
            DataTemplate::class.java,
            ObjectDataTemplate::class.java,
            GenericDataTemplate::class.java,
            GenericObjectDataTemplate::class.java
        )
        val namespace = if (supported) model.namespace else ""
        val name = if (supported) model.identifier else ""
        val flags = if (supported) model.isAbstract to model.isFinal else false to false
        private val prototype = if (supported) model as? GenericDataTemplate else null
        private val sourceParameters = prototype?.sourceReadonlyParameters().orEmpty()
        val readonly = frozenList(
            prototype?.readOnlyParams.orEmpty().mapIndexed { index, parameter ->
                Formal(parameter.identifier, parameter, parameter.type ?: UnresolvedType(parameter.typeIdentifier), true,
                    sourceParameters.getOrNull(index)?.expression())
            }
        )
        private val readonlySpellings = (if (supported) model as? GenericDataTemplate else null)?.readOnlyParams.orEmpty()
            .map { it.typeIdentifier }
        private val readonlyTypes = (if (supported) model as? GenericDataTemplate else null)?.readOnlyParams.orEmpty()
            .map { it.type }
        private val readonlyTypeGraph = TypeGraphStamp(readonly.map { it.type })
        val file = if (supported) model.declarationFile else null
        val declarationImports = frozenMap(if (supported) model.declarationEnvironment?.imports.orEmpty() else emptyMap())
        internal var declaration: DeclarationLexicalSnapshot? = null
            private set
        internal fun freezeDeclaration(value: DeclarationLexicalSnapshot) {
            check(declaration == null)
            declaration = value
        }
        fun requireCurrent(site: ParserRuleContext) {
            if (!supported ||
                model.namespace != namespace ||
                model.identifier != name ||
                (model.isAbstract to model.isFinal) != flags ||
                (model as? GenericDataTemplate)?.readOnlyParams.orEmpty().map { it.identifier } != readonly.map { it.name } ||
                (model as? GenericDataTemplate)?.readOnlyParams.orEmpty().map { it.typeIdentifier } != readonlySpellings ||
                (model as? GenericDataTemplate)?.readOnlyParams.orEmpty().withIndex().any { (index, parameter) ->
                    parameter.type !== readonlyTypes[index]
                } ||
                !readonlyTypeGraph.matches()
            )
                throw PreparationFactFailure(
                    PreparationFactCode.UNPREPARED_TYPE,
                    preparationSpan(site),
                    "Template declaration changed; prepare a fresh lexical domain"
                )
        }
    }

    /** Raw mutable syntax carriers only: never compute an identity or resolve a template slot. */
    internal class TypeGraphStamp(roots: List<MCFPPType>) {
        private class State(
            val children: List<MCFPPType> = emptyList(),
            val text: String? = null,
            val names: List<String>? = null,
            val target: Any? = null
        )
        private val states = java.util.IdentityHashMap<MCFPPType, State>()

        init {
            val pending = java.util.ArrayDeque<MCFPPType>()
            roots.forEach(pending::addLast)
            while (pending.isNotEmpty()) {
                val type = pending.removeFirst()
                if (states.containsKey(type)) continue
                val state = rawState(type)
                states[type] = state
                state.children.forEach(pending::addLast)
            }
        }

        fun matches(): Boolean = states.all { (type, before) ->
            val after = rawState(type)
            before.children.size == after.children.size &&
                before.children.indices.all {
                    before.children[it] === after.children[it]
                } &&
                before.text == after.text &&
                before.names == after.names &&
                before.target === after.target
        }

        private fun rawState(type: MCFPPType): State = when (type.javaClass) {
            MCFPPObjectType::class.java -> State(children = (type as MCFPPObjectType).fields.map { it.type })
            MCFPPLiteralType::class.java -> State(children = listOf((type as MCFPPLiteralType).primitive))
            MCFPPIntersectionType::class.java -> State(children = (type as MCFPPIntersectionType).components)
            MCFPPListType::class.java, MCFPPImmutableListType::class.java, MCFPPCompoundType::class.java,
            MCFPPDictType::class.java, MCFPPMapType::class.java ->
                State(children = ArrayList((type as MCFPPTypeWithGeneric).generic))
            MCFPPUnionType::class.java -> State(children = (type as MCFPPUnionType).types.toList())
            MCFPPFunctionType::class.java -> State(children = (type as MCFPPFunctionType).generic)
            MCFPPNBTViewType::class.java, MCFPPNBTRefType::class.java -> State(children = listOf((type as MCFPPReferenceType).valueType))
            MCFPPGenericParamType::class.java -> State(text = (type as MCFPPGenericParamType).identifier)
            MCFPPEntityType::class.java -> State(names = (type as MCFPPEntityType).types?.let { ArrayList(it) })
            top.mcfpp.type.MCFPPEntityRefType::class.java -> State(children = listOf((type as top.mcfpp.type.MCFPPEntityRefType).templateArgument))
            MCFPPDataTemplateType::class.java, MCFPPObjectDataTemplateType::class.java,
            MCFPPGenericDataTemplateType::class.java, MCFPPGenericObjectDataTemplateType::class.java ->
                State(target = (type as MCFPPDataTemplateType).checkpointPrivateState().elements.single())
            MCFPPEnumType::class.java -> State(target = (type as MCFPPEnumType).enum)
            // Immutable leaves and unresolved spelling need no getters. Unsupported classes are
            // also left opaque here; the preparation shape gate rejects them before consumption.
            else -> State()
        }
    }
    internal class Formal(
        val name: String,
        val identity: Any,
        val type: MCFPPType,
        val readonly: Boolean,
        val defaultSyntax: org.antlr.v4.runtime.ParserRuleContext? = null,
        val defaultValue: CompilerValue? = null,
        defaultTypes: Map<TypeId, MCFPPType> = emptyMap()
    ) {
        val defaultTypes: Map<TypeId, MCFPPType> = frozenMap(defaultTypes)
    }
    val imports: Map<String, String> = frozenMap(imports)
    val localTypes: Map<String, MCFPPType> = frozenMap(localTypes)
    val freeValues: Map<String, DeclarationBinding.Bound> = frozenMap(freeValues.mapValues { freeze(it.value) })
    val formals: List<Formal> = frozenList(formals)

    fun value(name: String, site: ParserRuleContext): DeclarationBinding.Bound? {
        fun missing(): Nothing = throw PreparationFactFailure(
            PreparationFactCode.NON_CLOSED_VALUE,
            preparationSpan(site),
            "Declaration variable '$name' has no prepared value fact"
        )
        if (name in freeNames) return freeValues[name] ?: missing()
        for (scope in unqualified) if (name in scope.valueNames) return scope.values[name] ?: missing()
        return null
    }

    fun functions(namespace: String?, name: String): List<Function> {
        val scopes = if (namespace == null) unqualified else qualified[namespace].orEmpty()
        // Namespace views already contain the complete namespace overload collection.
        return if (namespace != null) scopes.firstNotNullOfOrNull { it.functions[name]?.takeIf { it.isNotEmpty() } }.orEmpty()
        else scopes.groupBy { it.namespace }.values.flatMap { sameNamespace ->
            sameNamespace.firstNotNullOfOrNull { it.functions[name]?.takeIf { it.isNotEmpty() } }.orEmpty()
        }
    }

    fun type(namespace: String?, name: String, site: ParserRuleContext): MCFPPType? {
        if (namespace == null) localTypes[name]?.let { return it }
        for (scope in if (namespace == null) unqualified else qualified[namespace].orEmpty()) {
            scope.types[name]?.let { return it }
            scope.aliases[name]?.takeIf { it.cachedTarget == null }?.let {
                throw PreparationFactFailure(
                    PreparationFactCode.UNPREPARED_TYPE,
                    preparationSpan(site),
                    "Declaration alias '$name' requires controlled resolution",
                    CompletionTarget.Alias(it)
                )
            }
            if (name in scope.unresolved || name in scope.heads)
                throw PreparationFactFailure(
                    PreparationFactCode.UNPREPARED_TYPE,
                    preparationSpan(site),
                    "Declaration type '$name' requires controlled declaration preparation"
                )
        }
        return null
    }

    fun template(namespace: String?, name: String, site: ParserRuleContext): TemplateHead? {
        if (namespace == null && name in localTypes) return null
        for (scope in if (namespace == null) unqualified else qualified[namespace].orEmpty()) {
            if (name in scope.types || name in scope.unresolved) return null
            scope.heads[name]?.let {
                it.requireCurrent(site)
                return it
            }
        }
        return null
    }

    fun template(model: DataTemplate, site: ParserRuleContext): TemplateHead? = ((unqualified + qualified.values.flatten()).flatMap { it.heads.values } + referencedHeads).asSequence()
        .firstOrNull { it.model === model }?.also { it.requireCurrent(site) }

    companion object {
        fun capture(function: Function, headers: SignaturePreparationSession? = null): DeclarationLexicalSnapshot = capture(
            function.declarationFile,
            function.declarationEnvironment?.namespace ?: function.namespace,
            function.declarationEnvironment?.imports.orEmpty(),
            null,
            ((function as? Generic<*>)?.readOnlyParams ?: (function as? NativeFunction)?.readOnlyParams.orEmpty())
                .map { Formal(it.identifier, it, it.type, true, it.defaultContext, it.defaultValue, it.defaultTypes) } +
                function.normalParams.map { Formal(it.identifier, it, it.type, false, it.defaultContext, it.defaultValue, it.defaultTypes) },
            headers
        )

        /** Header readers can supply original file/owner formals without allocating a Function. */
        fun capture(
            file: MCFPPFile?,
            namespace: String,
            imports: Map<String, String> = emptyMap(),
            scope: FunctionScope? = null,
            formals: List<Formal> = emptyList(),
            headers: SignaturePreparationSession? = null
        ): DeclarationLexicalSnapshot =
            DeclarationLexicalCapture.capture(file, namespace, imports, scope, formals, headers)

        internal fun rawValue(value: top.mcfpp.core.lang.Var<*>): DeclarationBinding.Bound? {
            val binding = value.storageBinding ?: return null
            val symbol = value.symbol ?: return null
            val type = binding.data.types[symbol.declaredType] ?: return null
            val fact = binding.data.facts.read(binding.place)
            val proof = if ((value.isConst || !symbol.mutable && !symbol.foldedRuntimeValue) && binding.trustConstants &&
                fact?.state == ValueState.INITIALIZED &&
                fact.type == TypeKnowledge.Exact(symbol.declaredType)
            ) (fact.value as? ValueKnowledge.Constant)?.value else null
            return freeze(DeclarationBinding.Bound(type, proof, descriptors = binding.data.types))
        }

        private fun freeze(value: DeclarationBinding.Bound) = value.copy(
            dependencies = Collections.unmodifiableSet(LinkedHashSet(value.dependencies)),
            descriptors = frozenMap(value.descriptors)
        )
    }
}
