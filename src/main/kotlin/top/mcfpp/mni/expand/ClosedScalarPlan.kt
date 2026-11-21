package top.mcfpp.mni.expand

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.mni.api.ConstantValue
import top.mcfpp.mni.api.SymbolId
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPType

/** Evaluates a validated plan whose only storage is its own scalar locals and registers. */
internal object ClosedScalarPlan {
    fun evaluate(plan: LoweringPlan, resolveType: (PlanType) -> MCFPPType): CompilerValue? {
        if (plan.resultType == null || plan.contextRegions.isNotEmpty()) return null
        val resultType = resolveType(plan.resultType)
        if (resultType != MCFPPBaseType.Int && resultType != MCFPPBaseType.Bool) return null
        return Evaluation(plan, resolveType).run(plan.resultType)?.let { value ->
            when (value) {
                is ConstantValue.Integral -> CompilerValue.Integral(value.value)
                is ConstantValue.Bool -> CompilerValue.Bool(value.value)
                else -> null
            }
        }
    }

    private class Evaluation(val plan: LoweringPlan, val resolveType: (PlanType) -> MCFPPType) {
        private val registers = hashMapOf<PlanTemp, ConstantValue>()
        private val locals = hashMapOf<SymbolId, ConstantValue>()
        private val addresses = hashMapOf<PlanLocationId, SymbolId>()
        private val types = hashMapOf<PlanType, MCFPPType>()

        private fun type(value: PlanType): MCFPPType = types.getOrPut(value) { resolveType(value) }

        private fun matches(type: PlanType, value: ConstantValue): Boolean = when (type(type)) {
            MCFPPBaseType.Int -> value is ConstantValue.Integral && value.value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
            MCFPPBaseType.Bool -> value is ConstantValue.Bool
            else -> false
        }

        private fun store(target: PlanTemp, value: ConstantValue?): Boolean {
            if (value == null || !matches(target.type, value)) return false
            registers[target] = value
            return true
        }

        private fun root(location: PlanLocation): SymbolId? = location.root.binding.takeIf {
            location.steps.isEmpty() && location.capturedBase == null &&
                (location.executionContext == null || location.executionContext == plan.target.executionContext)
        }

        fun run(resultType: PlanType): ConstantValue? {
            val operations = plan.blocks.flatMap { it.operations }
            val owned = operations.filterIsInstance<PlanOperation.DeclareLocal>().mapTo(hashSetOf()) {
                root(it.location) ?: return null
            }
            if (operations.any { operation ->
                    when (operation) {
                        is PlanOperation.CaptureLocation -> root(operation.location) !in owned
                        is PlanOperation.Literal, is PlanOperation.DeclareLocal, is PlanOperation.Read,
                        is PlanOperation.Write, is PlanOperation.Unary, is PlanOperation.Binary,
                        is PlanOperation.Convert, is PlanOperation.Move -> false
                        else -> true
                    }
                }) return null

            val blocks = plan.blocks.associateBy { it.id }
            var next = plan.entry
            var remaining = 4096
            while (remaining > 0) {
                val block = blocks[next] ?: return null
                remaining -= block.operations.size + 1
                if (remaining < 0 || !block.operations.all(::execute)) return null
                next = when (val end = block.terminator) {
                    is PlanTerminator.Jump -> end.target
                    is PlanTerminator.Branch -> when ((registers[end.condition] as? ConstantValue.Bool)?.value) {
                        true -> end.ifTrue
                        false -> end.ifFalse
                        null -> return null
                    }
                    is PlanTerminator.Exit -> return end.value?.let(registers::get)?.takeIf { matches(resultType, it) }
                    else -> return null
                }
            }
            return null
        }

        private fun execute(operation: PlanOperation): Boolean {
            when (operation) {
                is PlanOperation.Literal -> return store(operation.result, when (val literal = operation.value) {
                    is PlanConstant.Integral -> ConstantValue.Integral(literal.value)
                    is PlanConstant.Bool -> ConstantValue.Bool(literal.value)
                    else -> null
                })
                is PlanOperation.Move -> return store(operation.result, registers[operation.value])
                is PlanOperation.Convert -> return operation.operand.type == operation.result.type &&
                    store(operation.result, registers[operation.operand])
                is PlanOperation.Unary -> return store(operation.result,
                    SourceConstantFacts.unary(operation.operator, registers[operation.operand]))
                is PlanOperation.Binary -> return store(operation.result, SourceConstantFacts.binary(
                    operation.operator, type(operation.result.type).typeId, registers[operation.left], registers[operation.right]))
                is PlanOperation.DeclareLocal -> {
                    val value = registers[operation.initialValue] ?: return false
                    val root = root(operation.location) ?: return false
                    if (!matches(operation.location.type, value)) return false
                    locals[root] = value
                }
                is PlanOperation.CaptureLocation -> {
                    val root = root(operation.location) ?: return false
                    if (root !in locals) return false
                    addresses[operation.result] = root
                }
                is PlanOperation.Read -> return store(operation.result, addresses[operation.location]?.let(locals::get))
                is PlanOperation.Write -> {
                    val value = registers[operation.value] ?: return false
                    val root = addresses[operation.location] ?: return false
                    if (!matches(operation.location.type, value)) return false
                    locals[root] = value
                }
                else -> return false
            }
            return true
        }
    }
}
