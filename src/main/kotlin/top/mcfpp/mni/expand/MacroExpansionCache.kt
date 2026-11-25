package top.mcfpp.mni.expand

import top.mcfpp.Project
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.PreparationDiagnostic
import top.mcfpp.analysis.SpecializationArgument
import top.mcfpp.analysis.SymbolId
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.mni.api.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NoStackFunction
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.TypeId
import java.nio.file.Path

internal data class MacroCacheKey(
    val callerId: SymbolId,
    val span: SourceSpan,
    val canonicalSignature: String,
    val configurationKey: String,
    val specialization: List<SpecializationArgument>
)

internal data class MacroCallSite(
    val callerId: SymbolId,
    val span: SourceSpan,
    val configurationKey: String,
    val callerArguments: List<SpecializationArgument>
) {
    companion object {
        fun of(caller: Function, span: SourceSpan): MacroCallSite {
            val file = span.file.replace('\\', '/')
            val normalized = if (file.startsWith('<')) file else
                runCatching { Path.of(file).normalize().toString().replace('\\', '/') }.getOrDefault(file)
            val owner = generateSequence(caller) { (it as? NoStackFunction)?.parent?.firstOrNull() }.last()
            val specialization = owner.macroSpecialization
            return MacroCallSite(specialization?.declaration ?: owner.declarationId, span.copy(file = normalized,
                startLine = 1, startColumn = 1, endLine = 1, endColumn = 1),
                "${Project.config.version}/${Project.config.macroExpansion}", specialization?.arguments.orEmpty())
        }
    }
}

internal sealed interface CachedMacroPlan {
    data class Expanded(
        val plan: LoweringPlan,
        val changes: CompilerChanges,
        val helperPlans: Map<FunctionKey, LoweringPlan>,
        val bindings: MacroPlanBindings,
        val dump: String?
    ) : CachedMacroPlan

    data class Failed(
        val expansion: List<ExpansionDiagnostic> = emptyList(),
        val preparation: List<PreparationDiagnostic> = emptyList()
    ) : CachedMacroPlan
}

/** Binding identities in the plan's original domain. Physical locations are captured at use. */
internal data class MacroRootBinding(val name: String, val type: TypeId, val declaration: SymbolId?, val callerLocal: Boolean)
internal data class MacroFunctionBinding(
    val declaration: SymbolId?,
    val signature: String,
    val readonly: List<CompilerValue>,
    val collectionOperation: String?
)

internal class MacroPlanBindings(
    val types: SourceTypeCatalog,
    val target: LoweringTarget,
    val roots: Map<top.mcfpp.mni.api.SymbolId, List<MacroRootBinding>>,
    val functions: Map<FunctionKey, MacroFunctionBinding>,
    val fields: Set<FieldKey>
) {
    fun type(type: PlanType): MCFPPType {
        val canonical = types.graph.type(type.key)
        require(PlanType.from(canonical) == type) { "Plan type differs from its canonical source descriptor" }
        return types.source(canonical)
    }
}

/** Shared by exploratory lowering and the eager visitor within one compilation. */
internal class MacroExpansionCache {
    private val plans = linkedMapOf<MacroCacheKey, CachedMacroPlan>()
    private val rejected = linkedMapOf<MacroCallSite, CachedMacroPlan.Failed>()
    private val referenceArguments = java.util.IdentityHashMap<mcfppParser.FunctionCallContext, Set<Int>>()

    fun bindReferences(call: mcfppParser.FunctionCallContext, positions: Set<Int>) {
        require(positions.all { it >= 0 })
        referenceArguments[call] = positions.toSet()
    }

    fun references(call: mcfppParser.FunctionCallContext): Set<Int> = referenceArguments[call].orEmpty()

    fun getOrExpand(key: MacroCacheKey, expand: () -> CachedMacroPlan): CachedMacroPlan = plans.getOrPut(key, expand)
    operator fun get(key: MacroCacheKey): CachedMacroPlan? = plans[key]
    fun reject(site: MacroCallSite, diagnostics: List<PreparationDiagnostic>): CachedMacroPlan.Failed =
        rejected.getOrPut(site) { CachedMacroPlan.Failed(preparation = diagnostics.map { it.copy(cause = null) }) }

    fun clear() {
        plans.clear()
        rejected.clear()
        referenceArguments.clear()
    }
}

internal fun ConstantValue.compilerValue(types: SourceTypeCatalog): CompilerValue = when (this) {
    is ConstantValue.Integral -> CompilerValue.Integral(value)
    is ConstantValue.FloatBits -> CompilerValue.FloatBits(bits)
    is ConstantValue.DoubleBits -> CompilerValue.DoubleBits(bits)
    is ConstantValue.Bool -> CompilerValue.Bool(value)
    is ConstantValue.Text -> CompilerValue.Text(value)
    is ConstantValue.Nbt -> CompilerValue.Nbt(snbt)
    is ConstantValue.TypeValue -> CompilerValue.TypeValue(types.facts(type).id)
    ConstantValue.NullValue -> CompilerValue.NullValue
    is ConstantValue.Sequence -> CompilerValue.Sequence(elements.map { it.compilerValue(types) })
    is ConstantValue.Record -> CompilerValue.Record(fields.mapValues { it.value.compilerValue(types) })
}

internal fun SourceCall.cacheKey(site: MacroCallSite, types: SourceTypeCatalog): MacroCacheKey {
    fun typeFact(type: TypeRef<*>) = SpecializationArgument.Constant(CompilerValue.TypeValue(types.facts(type).id))
    fun valueFact(expression: BoundExpr) = SpecializationArgument.Constant(
        CompilerValue.Typed(types.facts(expression.type).id, requireNotNull(expression.constant).compilerValue(types))
    )
    val specialization = buildList {
        addAll(site.callerArguments)
        add(typeFact(target.function.returnType()))
        receiver?.type?.let { add(typeFact(it)) }
        readonlyArguments.forEach { add(valueFact(it)) }
        arguments.forEach { arg ->
            add(when (arg) {
                is BoundCallArgument.Value -> if (arg.mode == ParamMode.CONST && arg.expression.constant != null)
                    valueFact(arg.expression) else typeFact(arg.expression.type)
                is BoundCallArgument.Reference -> typeFact(arg.location.type)
                is BoundCallArgument.Callback -> SpecializationArgument.Unknown
            })
        }
    }
    return MacroCacheKey(site.callerId, site.span, canonicalMacroSignature(target.function), site.configurationKey, specialization)
}

internal fun canonicalMacroSignature(function: FunctionRef<*>): String =
    function.parameters().joinToString(",", "${function.name()}(", ")->${function.returnType().name()}") {
        "${it.mode()} ${it.type().name()}"
    }
