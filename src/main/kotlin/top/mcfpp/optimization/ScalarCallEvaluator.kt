package top.mcfpp.optimization

import top.mcfpp.analysis.*
import top.mcfpp.backend.StandardTextOperations
import top.mcfpp.command.FloatProviders
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.MCFPPObjectType
import top.mcfpp.type.TypeCompositions
import top.mcfpp.type.TypeId

/** Interpret closed scalar calls using the same arithmetic as the primitive backend. */
internal class ScalarCallEvaluator(
    private val resolve: (SymbolId) -> TypedIR?,
    private val target: (SymbolId) -> Function?,
) {
    private val int = MCFPPBaseType.Int.typeId
    private val bool = MCFPPBaseType.Bool.typeId
    private val float = MCFPPBaseType.Float.typeId
    private val string = MCFPPBaseType.String.typeId
    private val text = MCFPPBaseType.JsonText.typeId
    private val floats = FloatProviders.enabled
    private val arithmetic = setOf("+", "-", "*", "/", "%")
    private data class Body(val ir: TypedIR, val blocks: Map<Int, BasicBlock>)
    private data class Call(val declaration: SymbolId, val arguments: List<CompilerValue>, val type: TypeId,
                            val receiver: Pair<SymbolId, CompilerValue>?)
    private val bodies = hashMapOf<SymbolId, Body?>()
    private val nativeMethods = hashMapOf<SymbolId, java.lang.reflect.Method?>()

    fun evaluate(declaration: SymbolId, arguments: List<CompilerValue>, type: TypeId,
                 receiver: Pair<SymbolId, CompilerValue>? = null): CompilerValue? =
        Evaluation().invoke(declaration, arguments, type, receiver)

    fun evaluateNative(call: Instruction.Call, arguments: List<CompilerValue>, receiver: CompilerValue?): CompilerValue? {
        if (call.effect != Effect.Pure && call.effect != Effect.ReadsRuntime ||
            call.nativeReadonly.isNotEmpty() || call.borrowedArguments.isNotEmpty() ||
            call.receiverDestination != null) return null
        val method = nativeMethods.getOrPut(call.declaration) { (target(call.declaration) as? NativeFunction)?.javaMethod }
            ?: return null
        return StandardTextOperations.foldKnown(method, receiver, arguments)
    }

    private fun supported(type: TypeId) = type == int || type == bool || type == float && floats
    private val listTypes = setOf(TypeId.Builtin("list"), TypeId.Builtin("ImmutableList"))
    private fun list(type: TypeId) = (type as? TypeId.Applied)?.constructor in listTypes
    private fun interpretable(symbol: Symbol) = !symbol.forceRuntime || symbol.compilerTemporary

    private fun scalar(value: CompilerValue?, type: TypeId): CompilerValue? {
        val payload = if (value is CompilerValue.Typed) value.payload else value
        return when (type) {
            int -> (payload as? CompilerValue.Integral)?.takeIf { it.value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }
            bool -> payload as? CompilerValue.Bool
            float -> (payload as? CompilerValue.FloatBits)?.takeIf { floats && Float.fromBits(it.bits).isFinite() }
            else -> null
        }
    }

    private fun typedValue(value: CompilerValue?, type: TypeId): CompilerValue? = when {
        supported(type) -> scalar(value, type)
        value is CompilerValue.Typed -> value.takeIf { it.type == type }
        value is CompilerValue.Sequence && list(type) -> CompilerValue.Typed(type, value)
        value is CompilerValue.Text && type == string -> CompilerValue.Typed(type, value)
        value is CompilerValue.Nbt && type == text -> CompilerValue.Typed(type, value)
        else -> null
    }

    private inner class Evaluation {
        // Charge each visited block and instruction, including revisits and nested calls.
        private var remaining = 4096
        private val active = hashSetOf<Call>()
        private val completed = hashMapOf<Call, CompilerValue>()

        fun invoke(declaration: SymbolId, arguments: List<CompilerValue>, type: TypeId,
                   receiver: Pair<SymbolId, CompilerValue>? = null): CompilerValue? {
            if (remaining <= 0 || active.size >= 64) return null
            val body = bodies.getOrPut(declaration) {
                resolve(declaration)?.let { Body(it, it.blocks.associateBy(BasicBlock::id)) }
            } ?: return null
            val ir = body.ir
            if (!supported(type) && !list(type) && type != string && type != text &&
                ir.boundTypes[type] !is MCFPPDataTemplateType) return null
            if (ir.parameters.size != arguments.size || ir.externalRoots != setOfNotNull(receiver?.first)) return null
            val inputs = ir.parameters.zip(arguments).map { (parameter, value) ->
                val declared = ir.declarations[parameter]?.takeUnless { it.forceRuntime } ?: return null
                typedValue(value, declared.declaredType) ?: run {
                    val contract = ir.boundTypes[declared.declaredType] as? MCFPPDataTemplateType ?: return null
                    val record = value as? CompilerValue.Typed ?: return null
                    val structural = (record.type as? TypeId.Applied)?.constructor == TypeId.Builtin(TypeCompositions.OBJECT)
                    if (contract !is MCFPPObjectType && !structural) return null
                    val payload = record.payload as? CompilerValue.Record ?: return null
                    if (!StorageAccess.constantLayoutMatches(value, contract)) return null
                    CompilerValue.Typed(contract.typeId, payload)
                }
            }
            val call = Call(declaration, inputs, type, receiver)
            completed[call]?.let { return it }
            if (!active.add(call)) return null
            return try {
                execute(body, ir.parameters.zip(inputs).toMap().toMutableMap(), type, receiver)?.also { completed[call] = it }
            } finally {
                active.remove(call)
            }
        }

        private fun execute(body: Body, locals: MutableMap<SymbolId, CompilerValue>, type: TypeId,
                            receiver: Pair<SymbolId, CompilerValue>?): CompilerValue? {
            fun local(place: Place): Symbol? = if (place.path.isEmpty()) body.ir.declarations[place.root] else null
            fun child(value: CompilerValue, part: PathSegment): CompilerValue? {
                val payload = (value as? CompilerValue.Typed)?.payload ?: value
                return when (part) {
                    is PathSegment.Field -> (payload as? CompilerValue.Record)?.fields?.get(part.name)
                    is PathSegment.Index -> (payload as? CompilerValue.Sequence)?.elements?.let { elements ->
                        elements.getOrNull(if (part.index >= 0) part.index else elements.size + part.index)
                    }
                    PathSegment.UnknownIndex -> null
                }
            }
            fun read(place: Place): CompilerValue? {
                var value = if (place.root == receiver?.first) receiver.second
                    else body.ir.declarations[place.root]?.takeIf(::interpretable)?.let { locals[it.id] } ?: return null
                for (part in place.path) {
                    value = child(value, part) ?: return null
                }
                return value
            }
            val results = hashMapOf<Int, CompilerValue>()
            fun value(ref: ValueRef): CompilerValue? = typedValue(when (ref) {
                is ValueRef.Constant -> ref.value
                is ValueRef.Read -> read(ref.place)
                is ValueRef.Result -> results[ref.instruction]
                is ValueRef.TypedView -> null
            }, ref.type)

            var next = body.ir.entry
            while (--remaining >= 0) {
                val block = body.blocks[next] ?: return null
                results.clear()
                for (instruction in block.instructions) {
                    if (instruction is SourceMark && instruction.site == null) continue
                    if (--remaining < 0) return null
                    when (instruction) {
                        is Instruction.Declare -> {
                            if (!interpretable(instruction.symbol)) return null
                            locals.remove(instruction.symbol.id)
                        }
                        is Instruction.Read -> {
                            val location = instruction.location
                            val path = location.place.path.mapIndexed { index, part ->
                                if (part != PathSegment.UnknownIndex) part else {
                                    val capture = location.indices[index] ?: return null
                                    val offset = results[capture] as? CompilerValue.Integral ?: return null
                                    PathSegment.Index(offset.value.toInt())
                                }
                            }
                            if (location != Location(instruction.place, location.indices)) return null
                            results[instruction.result] = typedValue(read(Place(instruction.place.root, path)), instruction.type) ?: return null
                        }
                        is Instruction.CaptureIndex ->
                            results[instruction.result] = value(instruction.value) as? CompilerValue.Integral ?: return null
                        is Instruction.Write -> {
                            if (instruction.removesField) return null
                            val symbol = local(instruction.place) ?: return null
                            if (!interpretable(symbol) || instruction.location != Location(instruction.place)) return null
                            locals[symbol.id] = typedValue(value(instruction.value), symbol.declaredType) ?: return null
                        }
                        is Instruction.Binary -> {
                            if (instruction.comparesNbtTags()) return null
                            val left = value(instruction.left) ?: return null
                            val right = value(instruction.right) ?: return null
                            // A fused float provider can carry a non-finite intermediate to its final consumer.
                            val result = if (left is CompilerValue.FloatBits && right is CompilerValue.FloatBits &&
                                instruction.operation in arithmetic) {
                                val result = FloatProviders.arithmeticResult(Float.fromBits(left.bits), Float.fromBits(right.bits), instruction.operation)
                                CompilerValue.FloatBits(result.toRawBits())
                            } else PrimitiveEvaluation.binary(instruction.operation, left, right)
                            results[instruction.result] = scalar(result, instruction.type) ?: return null
                        }
                        is Instruction.Construct -> {
                            val parts = instruction.parts.mapValues { (_, ref) ->
                                val part = value(ref) ?: return null
                                if (part is CompilerValue.Typed) part else CompilerValue.Typed(ref.type, part)
                            }
                            val payload = if (instruction.sequence) CompilerValue.Sequence(parts.values.toList())
                                else CompilerValue.Record(parts.mapKeys { (it.key as PathSegment.Field).name })
                            results[instruction.result] = CompilerValue.Typed(instruction.type, payload)
                        }
                        is Instruction.ListMember -> {
                            val owner = local(instruction.receiver.place)?.takeIf(::interpretable) ?: return null
                            if (instruction.receiver != Location(Place(owner.id)) || owner.declaredType != instruction.type) return null
                            val current = (locals[owner.id] as? CompilerValue.Typed)?.payload as? CompilerValue.Sequence ?: return null
                            if (instruction.operation == ListOperation.SIZE) {
                                results[instruction.result!!] = CompilerValue.Integral(current.elements.size.toLong())
                                continue
                            }
                            val updated = when (instruction.operation) {
                                ListOperation.APPEND -> current.elements + (instruction.argument?.let(::value) ?: return null)
                                ListOperation.REMOVE_AT -> {
                                    val index = instruction.knownIndex?.takeIf { it in current.elements.indices } ?: return null
                                    current.elements.toMutableList().also { it.removeAt(index) }
                                }
                                else -> return null
                            }
                            locals[owner.id] = CompilerValue.Typed(owner.declaredType, CompilerValue.Sequence(updated))
                        }
                        is Instruction.EnumProjection -> {
                            val enum = body.ir.boundTypes[instruction.value.type]?.let(top.mcfpp.type.TypeCompositions::runtimeBase)
                                as? top.mcfpp.type.MCFPPEnumType ?: return null
                            val input = value(instruction.value) ?: return null
                            val type = body.ir.boundTypes.getValue(instruction.type)
                            results[instruction.result] = instruction.field.constant(enum, input, type) ?: return null
                        }
                        is Instruction.TextStyleRead -> {
                            val input = value(instruction.value) ?: return null
                            results[instruction.result] = instruction.style.constant(input) ?: return null
                        }
                        is Instruction.Elvis -> {
                            val snapshot = read(Place(instruction.source.root, instruction.source.path.dropLast(1))) as? CompilerValue.Typed ?: return null
                            val record = snapshot.payload as? CompilerValue.Record ?: return null
                            val name = (instruction.source.path.last() as PathSegment.Field).name
                            results[instruction.result] = typedValue(instruction.select(record.fields[name]),
                                instruction.alternative.type) ?: return null
                        }
                        is Instruction.Call -> {
                            if (instruction.provisional || instruction.result == null) return null
                            val returnType = instruction.returnType
                            val arguments = instruction.arguments.map { value(it) ?: return null }
                            val receiverValue = instruction.receiver?.let { value(it) ?: return null }
                            val callee = resolve(instruction.declaration)
                            val result = if (callee == null) {
                                evaluateNative(instruction, arguments, receiverValue) ?: return null
                            } else {
                                if (instruction.receiverDestination != null || instruction.effect != Effect.Pure &&
                                    !(returnType == text && instruction.effect == Effect.ReadsRuntime)) return null
                                val receiver = receiverValue?.let { input ->
                                    (callee.externalRoots.singleOrNull() ?: return null) to input
                                }
                                invoke(instruction.declaration, arguments, returnType, receiver) ?: return null
                            }
                            results[instruction.result] = result
                            instruction.resultPlace?.let {
                                val symbol = local(it) ?: return null
                                locals[symbol.id] = typedValue(result, symbol.declaredType) ?: return null
                            }
                        }
                        else -> return null
                    }
                }
                next = when (val terminator = block.terminator) {
                    is Terminator.Jump -> terminator.block
                    is Terminator.Branch -> {
                        val condition = (value(terminator.condition) as? CompilerValue.Bool)?.value ?: return null
                        if (condition) terminator.whenTrue else terminator.whenFalse
                    }
                    is Terminator.PresenceBranch -> {
                        val snapshot = read(Place(terminator.source.root, terminator.source.path.dropLast(1))) as? CompilerValue.Typed ?: return null
                        val path = terminator.source.path.lastOrNull() ?: return null
                        if (path is PathSegment.Field && snapshot.payload !is CompilerValue.Record ||
                            path is PathSegment.Index && snapshot.payload !is CompilerValue.Sequence ||
                            path == PathSegment.UnknownIndex) return null
                        val field = child(snapshot, path)
                        if (field == null || field == CompilerValue.NullValue ||
                            (field as? CompilerValue.Typed)?.payload == CompilerValue.NullValue)
                            terminator.whenAbsent else terminator.whenPresent
                    }
                    is Terminator.Return -> return typedValue(terminator.value?.let(::value), type)
                    is Terminator.ScoreBranch -> return null
                    Terminator.Unreachable -> return null
                }
            }
            return null
        }
    }
}
