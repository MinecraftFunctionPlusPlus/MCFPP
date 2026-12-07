package top.mcfpp.mni.expand

import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.analysis.BasicBlock
import top.mcfpp.analysis.CallOutput
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.Effect
import top.mcfpp.analysis.FlowFacts
import top.mcfpp.analysis.Instruction
import top.mcfpp.analysis.Location
import top.mcfpp.analysis.Place
import top.mcfpp.analysis.Symbol
import top.mcfpp.analysis.SymbolId
import top.mcfpp.analysis.Terminator
import top.mcfpp.analysis.TypeKnowledge
import top.mcfpp.analysis.TypedIR
import top.mcfpp.analysis.ValueFacts
import top.mcfpp.analysis.ValueKnowledge
import top.mcfpp.analysis.ValueRef
import top.mcfpp.mni.api.BinaryOperator
import top.mcfpp.mni.api.UnaryOperator
import top.mcfpp.optimization.ConstantPropagation
import top.mcfpp.optimization.PassContext
import top.mcfpp.optimization.PassIds
import top.mcfpp.optimization.foldBranch
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.TypeId

/**
 * Lets the common IR prove branch conditions inside an expansion. Backend operations remain in
 * their original order, including captured reads, calls and writes. Plans that require an
 * execution context or have address projections are passed through to the plan emitter.
 */
internal object MacroScalarControlFlow {
    fun simplify(plan: LoweringPlan, bindings: CompilerSourceBindings): LoweringPlan {
        val config = Project.config.optimization
        if (!CompileSettings.foldIRConstants || !config.enabled(PassIds.CONSTANTS) ||
            !config.enabled(PassIds.CONTROL, 2) || plan.contextRegions.isNotEmpty() ||
            plan.blocks.none { it.terminator is PlanTerminator.Branch }) return plan
        val projection = Projection(plan, bindings)
        val ir = projection.build() ?: return plan
        val typed = ConstantPropagation().run(ir, PassContext(config, projection.initial))
        val branches = typed.blocks.mapNotNull { block ->
            val branch = block.terminator as? Terminator.Branch ?: return@mapNotNull null
            val target = foldBranch(branch) as? Terminator.Jump ?: return@mapNotNull null
            PlanBlockId(block.id) to PlanBlockId(target.block)
        }.toMap()
        if (branches.isEmpty()) return plan
        val blocks = plan.blocks.associateBy { it.id }
        val seen = hashSetOf<PlanBlockId>()
        val pending = ArrayDeque<PlanBlockId>().apply { add(plan.entry) }
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (!seen.add(id)) continue
            val selected = branches[id]
            if (selected != null) pending.add(selected)
            else when (val end = blocks.getValue(id).terminator) {
                is PlanTerminator.Jump -> pending.add(end.target)
                is PlanTerminator.Branch -> { pending.add(end.ifTrue); pending.add(end.ifFalse) }
                else -> Unit
            }
        }
        val reduced = plan.blocks.filter { it.id in seen }.map { block ->
            val target = branches[block.id]
            if (target == null) block else PlanBasicBlock(block.id, block.scope, block.operations,
                PlanTerminator.Jump(target, block.terminator.site), block.executionFrame, block.contextRegions)
        }
        return LoweringPlan(plan.target, plan.entry, plan.resultType, reduced, plan.symbols, plan.scopes,
            plan.domain, plan.executionFrames, plan.contextRegions)
    }

    private class Projection(val plan: LoweringPlan, val bindings: CompilerSourceBindings) {
        val initial = FlowFacts()
        private val declarations = linkedMapOf<SymbolId, Symbol>()
        private val registers = hashMapOf<PlanTemp, Symbol>()
        private val locals = hashMapOf<PlanSymbol, Symbol>()
        private val external = hashMapOf<TypeId, Symbol>()
        private val types = hashMapOf<PlanType, TypeId>()
        private var result = 0

        fun build(): TypedIR? {
            val operations = plan.blocks.flatMap { it.operations }
            for (operation in operations.filterIsInstance<PlanOperation.DeclareLocal>()) {
                val location = operation.location
                locals[location.root] = symbol(operation.hint, scalar(location.type) ?: return null)
            }
            val captures = operations.filterIsInstance<PlanOperation.CaptureLocation>().associate { it.result to it.location }
            fun address(location: PlanLocation): Symbol? {
                if (location.steps.isNotEmpty() || location.capturedBase != null ||
                    location.executionContext != null && location.executionContext != plan.target.executionContext) return null
                val type = scalar(location.type) ?: return null
                return locals[location.root] ?: external.getOrPut(type) {
                    symbol("macro input", type).also {
                        initial.write(Place(it.id), ValueFacts(TypeKnowledge.Exact(type), ValueKnowledge.Unknown))
                    }
                }
            }
            val blocks = plan.blocks.map { block ->
                if (block.contextRegions.isNotEmpty() ||
                    block.executionFrame?.let { it.binding != plan.target.executionContext } == true) return null
                val instructions = arrayListOf<Instruction>()
                fun register(temp: PlanTemp) = registers.getOrPut(temp) { symbol("macro value", type(temp.type)) }
                fun read(symbol: Symbol): ValueRef.Result = ValueRef.Result(symbol.declaredType, ++result).also {
                    instructions += Instruction.Read(it.instruction, Location(Place(symbol.id)), it.type)
                }
                fun input(temp: PlanTemp): ValueRef.Result = read(register(temp))
                fun store(symbol: Symbol, value: ValueRef) {
                    instructions += Instruction.Write(Location(Place(symbol.id)), value)
                }
                fun binary(operation: String, left: ValueRef, right: ValueRef, resultType: TypeId): ValueRef.Result =
                    ValueRef.Result(resultType, ++result).also {
                        instructions += Instruction.Binary(it.instruction, operation, left, right, resultType)
                    }
                for (operation in block.operations) when (operation) {
                    is PlanOperation.CaptureLocation -> address(operation.location) ?: return null
                    is PlanOperation.DeclareLocal -> {
                        val symbol = address(operation.location) ?: return null
                        instructions += Instruction.Declare(symbol)
                        store(symbol, input(operation.initialValue))
                    }
                    is PlanOperation.Read -> {
                        val source = captures[operation.location]?.let(::address) ?: return null
                        store(register(operation.result), read(source))
                    }
                    is PlanOperation.Write -> {
                        val location = captures[operation.location] ?: return null
                        val local = locals[location.root]
                        // An outside write may alias a different capture. Only track writes to body-owned locations.
                        if (local != null) store(local, input(operation.value))
                    }
                    is PlanOperation.Literal -> {
                        val value = when (val literal = operation.value) {
                            is PlanConstant.Integral -> CompilerValue.Integral(literal.value)
                            is PlanConstant.Bool -> CompilerValue.Bool(literal.value)
                            else -> return null
                        }
                        val result = register(operation.result)
                        if (scalar(operation.result.type) == null) return null
                        store(result, ValueRef.Constant(result.declaredType, value))
                    }
                    is PlanOperation.Move -> store(register(operation.result), input(operation.value))
                    is PlanOperation.Convert -> {
                        if (operation.operand.type != operation.result.type) return null
                        store(register(operation.result), input(operation.operand))
                    }
                    is PlanOperation.Unary -> {
                        val type = scalar(operation.operand.type) ?: return null
                        val zero = if (operation.operator == UnaryOperator.NOT) CompilerValue.Bool(false) else CompilerValue.Integral(0)
                        val spelling = if (operation.operator == UnaryOperator.NOT) "==" else "-"
                        store(register(operation.result), binary(spelling, ValueRef.Constant(type, zero), input(operation.operand), type))
                    }
                    is PlanOperation.Binary -> {
                        if (scalar(operation.left.type) == null || scalar(operation.right.type) == null) return null
                        store(register(operation.result), binary(spelling(operation.operator), input(operation.left), input(operation.right),
                            type(operation.result.type)))
                    }
                    is PlanOperation.Call -> {
                        // Reference calls can write through a captured argument. Treat each call as
                        // an effect barrier, with only its result type known.
                        if (operation.function.kind == PlanCallKind.HELPER) return null
                        val id = operation.result?.let { ++result }
                        val resultType = operation.result?.let { scalar(it.type) ?: return null }
                        instructions += Instruction.Call(if (id == null) CallOutput.Discarded() else CallOutput.Value(id, requireNotNull(resultType)), bindings.function(operation.function.key).declarationId,
                            operation.arguments.filterIsInstance<PlanArgument.Value>().map { input(it.value) },
                            Effect.Unknown)
                        if (id != null) store(register(requireNotNull(operation.result)), ValueRef.Result(requireNotNull(resultType), id))
                    }
                    else -> return null
                }
                val end = when (val exit = block.terminator) {
                    is PlanTerminator.Jump -> Terminator.Jump(exit.target.index).takeIf { exit.unwind.regions.isEmpty() }
                    is PlanTerminator.Branch -> Terminator.Branch(input(exit.condition), exit.ifTrue.index, exit.ifFalse.index)
                        .takeIf { exit.ifTrueUnwind.regions.isEmpty() && exit.ifFalseUnwind.regions.isEmpty() }
                    is PlanTerminator.Exit -> Terminator.Return(exit.value?.let(::input)).takeIf { exit.unwind.regions.isEmpty() }
                    is PlanTerminator.Unreachable -> Terminator.Unreachable
                    else -> null
                } ?: return null
                BasicBlock(block.id.index, instructions, end)
            }
            return TypedIR(plan.entry.index, blocks, externalRoots = external.values.mapTo(hashSetOf()) { it.id },
                declarations = declarations)
        }

        private fun symbol(name: String, type: TypeId) = Symbol(SymbolId.fresh(), name, type, mutable = true)
            .also { declarations[it.id] = it }
        private fun type(type: PlanType) = types.getOrPut(type) { bindings.compilerType(type).typeId }
        private fun scalar(type: PlanType): TypeId? =
            type(type).takeIf { it == MCFPPBaseType.Int.typeId || it == MCFPPBaseType.Bool.typeId }
    }

    private fun spelling(operator: BinaryOperator) = when (operator) {
        BinaryOperator.ADD -> "+"
        BinaryOperator.SUBTRACT -> "-"
        BinaryOperator.MULTIPLY -> "*"
        BinaryOperator.DIVIDE -> "/"
        BinaryOperator.MODULO -> "%"
        BinaryOperator.EQ -> "=="
        BinaryOperator.NE -> "!="
        BinaryOperator.LT -> "<"
        BinaryOperator.LE -> "<="
        BinaryOperator.GT -> ">"
        BinaryOperator.GE -> ">="
        BinaryOperator.AND -> "&&"
        BinaryOperator.OR -> "||"
    }
}
