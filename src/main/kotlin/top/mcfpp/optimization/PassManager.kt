package top.mcfpp.optimization

import top.mcfpp.analysis.*
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.TypeCompositions

enum class AnalysisKind { FLOW, CALL_GRAPH, EFFECTS, LIVENESS, STORAGE }

/** Analysis ownership is one compilation/module; transformed IR never reuses stale facts. */
class AnalysisManager {
    private val values = mutableMapOf<AnalysisKind, java.util.IdentityHashMap<Any, Any>>()
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(kind: AnalysisKind, owner: Any, compute: () -> T): T =
        values.getOrPut(kind) { java.util.IdentityHashMap() }.getOrPut(owner, compute) as T
    fun invalidate(kinds: Set<AnalysisKind>) { kinds.forEach(values::remove) }
}

interface FunctionPass {
    val id: String
    val requires: Set<AnalysisKind> get() = emptySet()
    val invalidates: Set<AnalysisKind> get() = AnalysisKind.entries.toSet()
    fun run(ir: TypedIR, context: PassContext): TypedIR
}

interface ModulePass {
    val id: String
    val requires: Set<AnalysisKind> get() = emptySet()
    val invalidates: Set<AnalysisKind> get() = AnalysisKind.entries.toSet()
    fun run(module: Map<SymbolId, TypedIR>, context: PassContext): Map<SymbolId, TypedIR>
}

class PassContext(
    val config: OptimizationConfig,
    val initial: FlowFacts = FlowFacts(),
    val module: Map<SymbolId, TypedIR> = emptyMap(),
    val analyses: AnalysisManager = AnalysisManager(),
    val trace: (String, TypedIR, TypedIR) -> Unit = { _, _, _ -> },
) {
    private val summarize by lazy { ReturnTypeAnalysis.summarizer(module) }
    internal var callSummary: ((Instruction.Call, List<FlowAnalysis.Snapshot>) -> ReturnTypeAnalysis.Summary)? = null
    internal var resolveTarget: ((SymbolId) -> top.mcfpp.model.function.Function?)? = null
    fun flow(ir: TypedIR): FlowAnalysis.Result = analyses.get(AnalysisKind.FLOW, ir) {
        FlowAnalysis.analyze(ir, initial, PrimitiveEvaluation::binary,
            canFoldBranch = { it !is ValueRef.Result || it.instruction !in ir.runtimeValues },
            callSummary = callSummary ?: summarize,
            declarations = ir.declarations, boundTypes = ir.boundTypes)
    }
}

class PassManager(private val passes: List<FunctionPass>) {
    fun simplify(input: TypedIR, context: PassContext): TypedIR {
        var ir = input
        do {
            val before = ir
            ir = run(ir, context)
        } while (ir !== before && ir != before)
        return ir
    }

    fun run(input: TypedIR, context: PassContext): TypedIR {
        var ir = input
        for (pass in passes) if (context.config.enabled(pass.id)) {
            val next = pass.run(ir, context)
            val changed = next !== ir && next != ir
            if (changed) context.analyses.invalidate(pass.invalidates)
            context.trace(pass.id, ir, next)
            // Preserve the owner of cached analyses when a pass only rebuilt equal containers.
            if (changed) ir = next
        }
        return ir
    }
}

class ModulePassManager(private val passes: List<ModulePass>) {
    fun run(input: Map<SymbolId, TypedIR>, context: PassContext): Map<SymbolId, TypedIR> {
        var module = input
        for (pass in passes) {
            val next = pass.run(module, context)
            if (next != module) {
                context.analyses.invalidate(pass.invalidates)
                module = next
            }
        }
        return module
    }
}

internal object IRVerifier {
    fun verify(ir: TypedIR) {
        val blocks = ir.blocks.map { it.id }
        require(blocks.distinct().size == blocks.size && ir.entry in blocks) { "Invalid optimized CFG" }
        val results = ir.blocks.flatMap { it.instructions }.mapNotNull { it.resultId() }
        require(results.distinct().size == results.size) { "Duplicate optimized result ID" }
        val defined = results.toSet()
        fun optionalField(place: Place) = (place.path.singleOrNull() as? PathSegment.Field)?.let { part ->
            ir.declarations[place.root]?.declaredType?.let(ir.boundTypes::get)
                ?.let(TypeCompositions::objectShape)?.fieldsByName?.get(part.name)
        }
        for (block in ir.blocks) {
            require(block.terminator.successors().all { it in blocks }) { "Missing optimized block" }
            require(block.instructions.flatMap { it.references() }.all { it in defined }) { "Missing optimized value" }
            for ((index, instruction) in block.instructions.withIndex()) {
                val provider = instruction as? NumberProvider ?: continue
                val indices = hashSetOf<Int>()
                fun verify(node: ProviderNode) {
                    when (node) {
                        is ProviderNode.Input -> indices.add(node.index)
                        is ProviderNode.Operation -> node.operands.forEach(::verify)
                        is ProviderNode.Literal -> Unit
                    }
                }
                require(provider.expression.bounded &&
                    provider.type in setOf(PrimitiveTypes.float, PrimitiveTypes.int)) { "Invalid number provider" }
                verify(provider.expression)
                require(indices == provider.inputs.indices.toSet() &&
                    provider.inputs.all { it.type in setOf(PrimitiveTypes.float, PrimitiveTypes.int, PrimitiveTypes.bool) }) {
                    "Invalid number provider inputs"
                }
                val result = ValueRef.Result(provider.type, provider.result)
                val consumer = block.instructions.drop(index + 1).firstOrNull { it !is SourceMark }
                require(if (consumer == null) (block.terminator as? Terminator.Return)?.value == result
                    else (consumer as? Instruction.Write)?.value == result) { "Missing adjacent provider consumer" }
            }
            for (call in block.instructions.filterIsInstance<Instruction.Call>()) {
                if (call.scoreReferenceFactory) {
                    val string = top.mcfpp.type.MCFPPBaseType.String.typeId
                    require(call.result != null && call.returnType == top.mcfpp.type.MCFPPScoreRefType.typeId &&
                        call.receiver == null && call.effect == Effect.ReadsRuntime && call.nativeReadonly.isEmpty() &&
                        call.arguments.map { it.type } == listOf(string, string)) { "Invalid score reference factory" }
                }
                if (call.nbtStorageReferenceFactory) {
                    val string = top.mcfpp.type.MCFPPBaseType.String.typeId
                    require(call.result != null && call.receiver == null && call.effect == Effect.ReadsRuntime &&
                        call.arguments.map { it.type } == listOf(string, string)) { "Invalid storage reference factory" }
                }
                if (call.nativeReadonly.isNotEmpty()) {
                    require(call.receiver == null && call.effect == Effect.ReadsRuntime &&
                        call.nativeReadonly.all { argument ->
                            top.mcfpp.analysis.PrimitiveTypes.commandArgument(argument.type) ||
                                argument.type == top.mcfpp.type.MCFPPConcreteType.Type.typeId &&
                                (argument.value as? CompilerValue.TypeValue)?.id?.let(ir.boundTypes::containsKey) == true
                        }) {
                        "Invalid readonly native call"
                    }
                }
                call.receiver?.let { receiver ->
                    val template = ir.boundTypes[receiver.type] is MCFPPDataTemplateType && call.effect != Effect.Unknown &&
                        (call.effect is Effect.Writes) == (call.receiverDestination != null)
                    val text = receiver.type == top.mcfpp.type.MCFPPBaseType.JsonText.typeId &&
                        call.effect == Effect.ReadsRuntime && call.receiverDestination == null
                    val selector = receiver is ValueRef.Constant && ir.boundTypes[receiver.type] is top.mcfpp.type.MCFPPEntityType &&
                        call.effect == Effect.ReadsRuntime && call.receiverDestination == null && call.result != null
                    require(template || text || selector) {
                        "Invalid instance call"
                    }
                }
                call.receiverDestination?.let { destination ->
                    val effect = call.effect as? Effect.Writes
                    val declaration = ir.declarations[destination.root]
                    require(call.receiver != null && destination.path.isEmpty() && declaration?.mutable == true &&
                        declaration.declaredType == call.receiver.type && effect != null &&
                        effect.places.all { it.root == destination.root } && effect.contents.all { it.root == destination.root }) {
                        "Invalid instance call writeback"
                    }
                }
            }
            for (read in block.instructions.filterIsInstance<Instruction.ReferenceRead>()) {
                require(ir.boundTypes[read.reference.type] is top.mcfpp.type.MCFPPReferenceType && read.captures.all {
                    ir.boundTypes[it.type] in top.mcfpp.analysis.PrimitiveTypes.scalarFrameArguments
                }) {
                    "Invalid reference read"
                }
            }
            for (write in block.instructions.filterIsInstance<Instruction.ReferenceWrite>()) {
                val reference = ir.boundTypes[write.reference.type] as? top.mcfpp.type.MCFPPReferenceType
                val input = ir.boundTypes[write.value.type]
                require(reference != null && input != null &&
                    top.mcfpp.type.TypeRelations.resolveImplicitConversion(input, reference.valueType) != null) {
                    "Invalid reference write"
                }
            }
            for (command in block.instructions.filterIsInstance<Instruction.RawCommand>()) {
                require(command.text.size == command.arguments.size + command.borrowedArguments.size + 1 &&
                    command.borrowedArguments.keys.all { it in 0 until command.text.lastIndex } &&
                    command.arguments.all { top.mcfpp.analysis.PrimitiveTypes.commandArgument(it.type) ||
                        it is ValueRef.Constant && top.mcfpp.analysis.PrimitiveTypes.closedCommandOperand(ir.boundTypes[it.type]) }) {
                    "Invalid raw command interpolation"
                }
            }
            for (read in block.instructions.filterIsInstance<Instruction.StaticRead>()) {
                require(read.place.path.isEmpty() && ir.declarations[read.place.root]?.declaredType == read.type) {
                    "Invalid static field read"
                }
            }
            for (read in block.instructions.filterIsInstance<Instruction.Read>()) if (read.requiresPresence) {
                val field = optionalField(read.place)
                require(field?.optional == true && field.readable && field.type.typeId == read.type &&
                    read.location == Location(read.place)) { "Invalid optional field read" }
            }
            for (write in block.instructions.filterIsInstance<Instruction.Write>()) if (write.optionalField) {
                val field = optionalField(write.place)
                require(field?.optional == true && field.writable &&
                    (field.type.typeId == write.value.type || ir.boundTypes[write.value.type]?.let { actual ->
                        top.mcfpp.type.TypeRelations.isSubtype(actual, field.type)
                    } == true) && write.location == Location(write.place) && !write.rebindsDeclaration) {
                    "Invalid optional field write"
                }
            }
            for (write in block.instructions.filterIsInstance<Instruction.StaticWrite>()) {
                require(write.type == write.value.type || ir.boundTypes[write.value.type]?.let { actual ->
                    ir.boundTypes[write.type]?.let { expected -> top.mcfpp.type.TypeRelations.isSubtype(actual, expected) }
                } == true) { "Invalid static field write" }
            }
            for (projection in block.instructions.filterIsInstance<Instruction.EnumProjection>()) {
                require(ir.boundTypes[projection.value.type] is top.mcfpp.type.MCFPPEnumType &&
                    projection.place.path.isEmpty() &&
                    ir.declarations[projection.place.root]?.declaredType == projection.field.type) {
                    "Invalid enum projection"
                }
            }
            for (read in block.instructions.filterIsInstance<Instruction.TextStyleRead>()) {
                require(read.value.type == top.mcfpp.type.MCFPPBaseType.JsonText.typeId &&
                    read.place.path.isEmpty() && ir.declarations[read.place.root]?.declaredType == read.style.type.typeId) {
                    "Invalid text style read"
                }
            }
            for (read in block.instructions.filterIsInstance<Instruction.Elvis>()) {
                val field = optionalField(read.source)
                require(field?.optional == true && field.readable && field.type.typeId == read.alternative.type &&
                    read.place.path.isEmpty() && ir.declarations[read.place.root]?.declaredType == read.alternative.type) {
                    "Invalid optional field default"
                }
            }
            (block.terminator as? Terminator.PresenceBranch)?.let { branch ->
                val testedType = if (branch.source.path.singleOrNull() == PathSegment.Index(0)) {
                    val owner = ir.declarations[branch.source.root]?.declaredType?.let(ir.boundTypes::get)
                    (owner as? top.mcfpp.type.MCFPPTypeWithGeneric)
                        ?.takeIf { it is top.mcfpp.type.MCFPPListType || it is top.mcfpp.type.MCFPPImmutableListType }
                        ?.generic?.singleOrNull()?.typeId
                } else optionalField(branch.source)?.takeIf { it.optional && it.readable }?.type?.typeId
                require(testedType == branch.type && branch.whenPresent != branch.whenAbsent) { "Invalid storage presence branch" }
            }
            for (construction in block.instructions.filterIsInstance<Instruction.Construct>()) {
                val type = ir.boundTypes[construction.type] as? MCFPPDataTemplateType ?: continue
                val shape = requireNotNull(TypeCompositions.objectShape(type))
                require(!construction.sequence && construction.parts.keys.all { it is PathSegment.Field } &&
                    shape.fields.all { it.optional || PathSegment.Field(it.name) in construction.parts }) {
                    "Invalid template construction for ${type.typeName}"
                }
            }
            val exitUses = when (val exit = block.terminator) {
                is Terminator.Return -> {
                    require(exit.commandStatus == null || exit.value == null) { "A command status requires a void return" }
                    exit.value?.resultReferences().orEmpty()
                }
                is Terminator.Branch -> exit.condition.resultReferences()
                else -> emptySet()
            }
            require(exitUses.all { it in defined }) { "Missing optimized terminator value" }
            (block.terminator as? Terminator.ScoreBranch)?.let {
                require(Terminator.ScoreBranch.validRange(it.range)) { "Invalid scoreboard branch range" }
            }
        }
    }
}
