package top.mcfpp.analysis

import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.analysis.PrimitiveTypes.bool
import top.mcfpp.analysis.PrimitiveTypes.float
import top.mcfpp.analysis.PrimitiveTypes.int
import top.mcfpp.mni.api.BinaryOperator
import top.mcfpp.mni.api.ConversionKind
import top.mcfpp.mni.api.SymbolId as PlanBindingId
import top.mcfpp.mni.api.UnaryOperator
import top.mcfpp.mni.expand.*
import top.mcfpp.type.*

/** Splice validated operations into the caller, including the source argument prelude. */
internal class MacroPlanToTypedIR(
    private val out: PrimitiveLowering,
    private val site: ParserRuleContext,
    private val call: TypedMacroCall.Ready
) {
    private val plan = call.cached.plan
    private val roots = mutableMapOf<PlanBindingId, Symbol>()
    private val addresses = mutableMapOf<PlanLocationId, Address>()
    private val values = mutableMapOf<PlanTemp, ValueRef>()
    private val locals = mutableMapOf<PlanTemp, Symbol>()
    private val constants = mutableMapOf<PlanBindingId, ValueRef.Constant>()
    private val string = MCFPPBaseType.String.typeId

    private data class Address(val location: Location, val type: TypeId, val root: Symbol,
                               val container: TypeId? = null, val map: PrimitiveLowering.MapDestination? = null,
                               val narrowed: Boolean = false)

    fun lower(): ValueRef {
        if (plan.contextRegions.isNotEmpty() || call.cached.changes.helpers.isNotEmpty() ||
            call.cached.changes.resources.isNotEmpty()) fail()
        val ordered = macroBlockOrder(plan)
        val blocks = ordered.associate { it.id to out.newBlock() }
        val after = out.newBlock()
        val result = plan.resultType?.let { local("result", type(it)) }
        for (temp in macroSpills(ordered)) locals[temp] = local("temp_${temp.index}", type(temp.type))
        out.jump(blocks.getValue(plan.entry))
        for (block in ordered) {
            out.current = blocks.getValue(block.id)
            for (operation in block.operations) operation(operation)
            out.terminate(when (val exit = block.terminator) {
                is PlanTerminator.Jump -> {
                    requireEmpty(exit.unwind)
                    Terminator.Jump(blocks.getValue(exit.target).id)
                }
                is PlanTerminator.Branch -> {
                    requireEmpty(exit.ifTrueUnwind)
                    requireEmpty(exit.ifFalseUnwind)
                    val condition = value(exit.condition)
                    if (condition.type != bool) fail()
                    Terminator.Branch(condition, blocks.getValue(exit.ifTrue).id, blocks.getValue(exit.ifFalse).id)
                }
                is PlanTerminator.ListHeadBranch -> {
                    val head = address(exit.head)
                    Terminator.PresenceBranch(head.location.place, head.type,
                        blocks.getValue(exit.ifPresent).id, blocks.getValue(exit.ifAbsent).id)
                }
                is PlanTerminator.Exit -> {
                    requireEmpty(exit.unwind)
                    if (exit.kind == PlanExitKind.CALLBACK) fail()
                    if (result != null) write(address(result), value(exit.value ?: fail()))
                    else if (exit.value != null) fail()
                    Terminator.Jump(after.id)
                }
                is PlanTerminator.Unreachable -> Terminator.Unreachable
                is PlanTerminator.ContextEnter, is PlanTerminator.ContextNext -> fail()
            })
        }
        out.current = after
        return result?.let { read(address(it)) } ?: ValueRef.Result(MCFPPPrivateType.Void.typeId, -1)
    }

    private fun operation(op: PlanOperation) {
        when (op) {
            is PlanOperation.Literal -> set(op.result, literal(op))
            is PlanOperation.DeclareLocal -> {
                val symbol = local("local_${op.location.root.index}", type(op.location.type))
                roots[op.location.root.binding] = symbol
                val initial = value(op.initialValue)
                if (!op.location.writable && initial is ValueRef.Constant) constants[op.location.root.binding] = initial
                write(address(symbol), initial)
            }
            is PlanOperation.CaptureLocation -> addresses[op.result] = locate(op.location)
            is PlanOperation.Read -> set(op.result, read(address(op.location)))
            is PlanOperation.Write -> write(address(op.location), value(op.value))
            is PlanOperation.PopListHead -> {
                val source = address(op.head).root
                out.instructions += Instruction.ListMember(ListAction.RemoveAt(ListIndex(ValueRef.Constant(int, CompilerValue.Integral(0)), 0)),
                    out.location(source), source.declaredType, source)
            }
            is PlanOperation.Move -> set(op.result, value(op.value))
            is PlanOperation.Unary -> {
                val operand = value(op.operand)
                val result = when (op.operator) {
                    UnaryOperator.NOT -> out.binary("==", operand, ValueRef.Constant(bool, CompilerValue.Bool(false)))
                    UnaryOperator.NEGATE -> {
                        val bits = (operand as? ValueRef.Constant)?.value as? CompilerValue.FloatBits
                        when {
                            bits != null -> ValueRef.Constant(float, CompilerValue.FloatBits(bits.bits xor Int.MIN_VALUE))
                            operand.type == float -> out.binary("*", ValueRef.Constant(float, CompilerValue.FloatBits((-1f).toRawBits())), operand)
                            else -> out.binary("-", ValueRef.Constant(int, CompilerValue.Integral(0)), operand)
                        }
                    }
                }
                set(op.result, result)
            }
            is PlanOperation.Binary -> set(op.result, out.binary(op.operator.text, value(op.left), value(op.right)))
            is PlanOperation.Convert -> set(op.result, convert(value(op.operand), type(op.result.type), op.kind))
            is PlanOperation.Field -> set(op.result, read(field(address(locals.getValue(op.receiver)), op.field, false)))
            is PlanOperation.Index -> set(op.result,
                read(index(address(locals.getValue(op.receiver)), value(op.index), type(op.result.type))))
            is PlanOperation.Call -> {
                val receiver = op.receiver?.let { address(it.location) }
                val receiverValue = receiver?.let(::read)
                val arguments = op.arguments.map {
                    when (it) {
                        is PlanArgument.Value -> value(it.value)
                        is PlanArgument.Reference -> fail()
                    }
                }
                val result = out.macroPlanCall(site, op, call.functions[op.function.key] ?: fail(), arguments,
                    receiverValue, receiver?.location, ::sourceType,
                    { target, runtime -> out.macroSymbol(site, "call_${out.nextResult}", target, runtime) })
                op.result?.let { set(it, result) }
            }
            is PlanOperation.CaptureScore, is PlanOperation.BlockMatches -> fail()
        }
    }

    private fun local(name: String, type: TypeId): Symbol = out.macroSymbol(site, name, type).also {
        out.instructions += Instruction.Declare(it)
    }

    private fun literal(op: PlanOperation.Literal): ValueRef {
        val type = type(op.result.type)
        val sequence = op.value as? PlanConstant.Sequence
        if (sequence == null || sequence.elements.isNotEmpty() || out.types[type] !is MCFPPListType)
            return ValueRef.Constant(type, op.value.compilerValue())
        val result = out.nextResult++
        val symbol = out.macroSymbol(site, "empty_${op.result.index}", type)
        val place = out.place(symbol)
        out.origins[result] = place
        out.locations[result] = Location(place)
        out.sourceTypes[result] = type
        out.instructions += Instruction.Construct(result, place, type, emptyMap(), sequence = true)
        return ValueRef.Result(type, result)
    }

    private fun sourceType(type: PlanType): MCFPPType = try { call.cached.bindings.type(type) }
    catch (_: IllegalArgumentException) { fail() }
    private fun type(type: PlanType): TypeId = out.register(sourceType(type)).typeId
    private fun value(temp: PlanTemp): ValueRef = locals[temp]?.let { read(address(it)) } ?: values[temp] ?: fail()
    private fun set(temp: PlanTemp, value: ValueRef) {
        if (value.type != type(temp.type)) fail()
        val slot = locals[temp]
        if (slot == null) values[temp] = value else write(address(slot), value)
    }

    private fun address(symbol: Symbol): Address =
        Address(out.borrowedListElements[symbol.id] ?: out.location(symbol), symbol.declaredType, symbol)

    private fun address(id: PlanLocationId): Address = addresses[id] ?: fail()
    private fun read(address: Address): ValueRef = out.read(address.location,
        if (address.narrowed) address.root.declaredType else address.type, null,
        narrowedType = address.type.takeIf { address.narrowed }).also {
        if (address.location.place.path.isEmpty()) out.accessDeclarations[(it as ValueRef.Result).instruction] = address.root
    }

    private fun write(address: Address, value: ValueRef) {
        if (address.narrowed || !out.assignable(value, address.type)) fail()
        if (!address.root.compilerTemporary) out.invalidateNarrowing(address.root.id)
        out.knowledge.remove(address.root.id)
        if (out.runtime(value)) out.runtimeSymbols.add(address.location.place.root)
        val map = address.map
        out.instructions += if (map != null)
            Instruction.MapMember(MapAction.Put(map.key, value), map.receiver, map.type, address.root)
        else Instruction.Write(address.location, value, address.container, address.root,
            mode = if (address.location.place.path.isEmpty()) WriteMode.REBIND else WriteMode.CONTENTS)
    }

    private fun root(binding: PlanBindingId): Symbol = roots.getOrPut(binding) {
        val names = call.cached.bindings.roots[binding] ?: fail()
        names.firstNotNullOfOrNull { bound ->
            val symbol = if (bound.name == "this") out.receiver else out.visible[bound.name]
            symbol?.takeIf { bound.callerLocal && it.declaredType == bound.type }
        } ?: fail()
    }

    private fun locate(location: PlanLocation): Address {
        if (location.executionContext != null) fail()
        var base = location.capturedBase?.let(::address) ?: address(root(location.root.binding))
        for ((index, step) in location.steps.withIndex()) {
            val writing = location.writable && index == location.steps.lastIndex
            base = when (step) {
                is PlanLocationStep.Field -> field(base, step.field, writing)
                is PlanLocationStep.Index -> index(base, ValueRef.Constant(int, CompilerValue.Integral(step.value.toLong())))
                is PlanLocationStep.Key -> index(base, ValueRef.Constant(string, CompilerValue.Text(step.value)))
                is PlanLocationStep.CapturedIndex -> index(base, read(address(root(step.symbol.binding))))
                is PlanLocationStep.CapturedKey -> index(base,
                    constants[step.symbol.binding] ?: read(address(root(step.symbol.binding))))
            }
        }
        val expected = type(location.type)
        if (base.type == expected) return base
        if (location.steps.isEmpty() && base.container == null && out.narrowedTypes[base.root.id]?.typeId == expected)
            return base.copy(type = expected, narrowed = true)
        fail()
    }

    private fun field(base: Address, field: PlanField, writing: Boolean): Address {
        val owner = out.types[base.type]
        val type = type(field.type)
        when (owner) {
            is MCFPPObjectType -> {
                val contract = owner.fieldsByName[field.name] ?: fail()
                if (contract.optional || !contract.readable || writing && !contract.writable) fail()
            }
            is MCFPPDataTemplateType -> out.storedTemplateField(owner, field.name, site, writing)
            else -> fail()
        }
        return Address(base.location.child(PathSegment.Field(field.name)), type, base.root)
    }

    private fun index(base: Address, key: ValueRef, expected: TypeId? = null): Address {
        val container = out.types[base.type]
        val element = TypeRelations.arrayElementType(base.type) ?: (container as? MCFPPTypeWithGeneric)?.generic?.singleOrNull()
            ?: fail()
        val type = out.register(element).typeId
        if (expected != null && type != expected) fail()
        val constant = (key as? ValueRef.Constant)?.value
        return when (container) {
            is MCFPPMapType -> {
                if (key.type != string) fail()
                val captured = if (constant is CompilerValue.Text) key else {
                    val result = out.nextResult++
                    out.instructions += Instruction.CaptureKey(result, key)
                    ValueRef.Result(string, result)
                }
                val item = base.location.child(PathSegment.Field("entries")).child(PathSegment.UnknownIndex, key = captured)
                    .child(PathSegment.Field("value"))
                Address(item, type, base.root, base.type, PrimitiveLowering.MapDestination(base.location, captured, base.type))
            }
            is MCFPPDictType -> {
                val field = (constant as? CompilerValue.Text)?.value ?: fail()
                Address(base.location.child(PathSegment.Field(field)), type, base.root, base.type)
            }
            else -> {
                if (key.type != int) fail()
                val number = (constant as? CompilerValue.Integral)?.value?.toInt()
                val location = if (number != null && number >= 0) base.location.child(PathSegment.Index(number))
                else {
                    val result = out.nextResult++
                    out.instructions += Instruction.CaptureIndex(result, key, base.location)
                    base.location.child(PathSegment.UnknownIndex, result)
                }
                Address(location, type, base.root, base.type)
            }
        }
    }

    private fun convert(value: ValueRef, target: TypeId, kind: ConversionKind): ValueRef {
        if (value.type == target) return value
        if (value.type == int && target == float) return out.promote(value, target)
        if (kind == ConversionKind.IMPLICIT) {
            if (!out.assignable(value, target)) fail()
            val slot = address(local("view_${out.nextResult}", target))
            write(slot, value)
            return read(slot)
        }
        if (!NumericConversion.supported(value.type, target)) fail()
        val result = out.nextResult++
        if (out.runtime(value)) out.runtimeResults.add(result)
        val symbol = out.macroSymbol(site, "convert_$result", target, out.runtime(value))
        out.instructions += Instruction.Convert(result, value, target, out.place(symbol))
        return ValueRef.Result(target, result)
    }

    private fun PlanConstant.compilerValue(): CompilerValue = when (this) {
        is PlanConstant.Integral -> CompilerValue.Integral(value)
        is PlanConstant.FloatBits -> CompilerValue.FloatBits(bits)
        is PlanConstant.DoubleBits -> CompilerValue.DoubleBits(bits)
        is PlanConstant.Bool -> CompilerValue.Bool(value)
        is PlanConstant.Text -> CompilerValue.Text(value)
        is PlanConstant.Nbt -> CompilerValue.Nbt(snbt)
        is PlanConstant.TypeValue -> CompilerValue.TypeValue(sourceType(type).typeId)
        PlanConstant.NullValue -> CompilerValue.NullValue
        is PlanConstant.Sequence -> CompilerValue.Sequence(elements.map { it.compilerValue() })
        is PlanConstant.Record -> CompilerValue.Record(fields.mapValues { it.value.compilerValue() })
    }

    private fun requireEmpty(unwind: PlanContextUnwind) {
        if (unwind.regions.isNotEmpty()) fail()
    }

    private fun fail(): Nothing = out.unsupported(Fallback.MACRO_CALL, site)
}

private val BinaryOperator.text: String get() = when (this) {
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
