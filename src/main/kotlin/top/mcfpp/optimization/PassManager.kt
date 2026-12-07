package top.mcfpp.optimization

import top.mcfpp.analysis.*

interface FunctionPass {
    val id: String
    fun run(ir: TypedIR, context: PassContext): TypedIR
}

class PassContext(
    val config: OptimizationConfig,
    val initial: FlowFacts = FlowFacts(),
    val module: Map<SymbolId, TypedIR> = emptyMap(),
    val trace: (String, TypedIR, TypedIR) -> Unit = { _, _, _ -> },
    internal val resolveTarget: (SymbolId) -> top.mcfpp.model.function.Function? = { null },
    internal val callSummary: ((Instruction.Call, List<FlowAnalysis.Snapshot>) -> ReturnTypeAnalysis.Summary)? = null,
) {
    private val flowFacts = java.util.IdentityHashMap<TypedIR, FlowAnalysis.Result>()
    private val summarize by lazy { ReturnTypeAnalysis.summarizer(module) }
    fun invalidateAnalyses() = flowFacts.clear()
    fun flow(ir: TypedIR): FlowAnalysis.Result = flowFacts.getOrPut(ir) {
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
            if (changed) context.invalidateAnalyses()
            context.trace(pass.id, ir, next)
            // Preserve the owner of cached analyses when a pass only rebuilt equal containers.
            if (changed) ir = next
        }
        return ir
    }
}
