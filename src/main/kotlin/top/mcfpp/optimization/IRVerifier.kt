package top.mcfpp.optimization

import top.mcfpp.analysis.*
import top.mcfpp.type.*

/** Whole-function invariants checked at the optimization boundary. */
internal object IRVerifier {
    fun verify(ir: TypedIR) {
        val blocks = ir.blocks.mapTo(hashSetOf()) { it.id }
        require(blocks.size == ir.blocks.size && ir.entry in blocks) { "Invalid optimized CFG" }
        val defined = hashSetOf<Int>()
        for (block in ir.blocks) for (instruction in block.instructions) {
            instruction.resultId()?.let { require(defined.add(it)) { "Duplicate optimized result ID" } }
        }
        val verifier = OperationVerifier(ir)
        for (block in ir.blocks) {
            require(block.terminator.successors().all { it in blocks }) { "Missing optimized block" }
            val directConsumers = block.directProviderConsumers()
            for (instruction in block.instructions) {
                require(instruction.references().all { it in defined }) { "Missing optimized value" }
                verifier.verify(instruction, directConsumers)
            }
            val exitUses = when (val exit = block.terminator) {
                is Terminator.Return -> {
                    require(exit.commandStatus == null || exit.value == null) { "A command status requires a void return" }
                    exit.value?.resultReferences().orEmpty()
                }
                is Terminator.Branch -> exit.condition.resultReferences()
                is Terminator.PresenceBranch -> {
                    verifier.verify(exit)
                    emptySet()
                }
                is Terminator.ScoreBranch -> {
                    require(Terminator.ScoreBranch.validRange(exit.range)) { "Invalid scoreboard branch range" }
                    emptySet()
                }
                else -> emptySet()
            }
            require(exitUses.all { it in defined }) { "Missing optimized terminator value" }
        }
    }

    private fun BasicBlock.directProviderConsumers(): Map<Int, ValueRef.Result> = buildMap {
        putAll(directWriteOrReturnResults())
        val components = hashSetOf<Int>()
        for (instruction in instructions) when (instruction) {
            is NumberProvider -> if (!instruction.materialize && instruction.type == PrimitiveTypes.float)
                components.add(instruction.result) else components.clear()
            is Instruction.Read, is Instruction.Declare, is SourceMark -> Unit
            is Instruction.Construct -> {
                if (instruction.sequence) for (part in instruction.parts.values) {
                    if (part is ValueRef.Result && part.instruction in components) put(part.instruction, part)
                }
                components.clear()
            }
            else -> components.clear()
        }
    }
}

/** Operation-specific contracts; structural CFG checks do not depend on these. */
private class OperationVerifier(private val ir: TypedIR) {
    private fun optionalField(place: Place): top.mcfpp.type.ObjectFieldContract? {
        var type = ir.declarations[place.root]?.declaredType?.let(ir.boundTypes::get) ?: return null
        for ((index, part) in place.path.withIndex()) {
            val last = index == place.path.lastIndex
            when (part) {
                is PathSegment.Field -> {
                    if (type is top.mcfpp.type.MCFPPDictType) {
                        if (last) return null
                        type = type.generic.single()
                    } else {
                        val field = TypeCompositions.objectShape(type)?.fieldsByName?.get(part.name) ?: return null
                        if (last) return field
                        if (!field.readable) return null
                        type = field.type
                    }
                }
                is PathSegment.Index -> {
                    if (last) return null
                    type = top.mcfpp.type.TypeRelations.arrayElementType(type.typeId) ?: when (type) {
                        is top.mcfpp.type.MCFPPListType -> type.generic.single()
                        is top.mcfpp.type.MCFPPImmutableListType -> type.generic.single()
                        else -> return null
                    }
                }
                PathSegment.UnknownIndex -> return null
            }
        }
        return null
    }

    fun verify(instruction: Instruction, directConsumers: Map<Int, ValueRef.Result>) {
        when (instruction) {
            is NumberProvider -> verifyProvider(instruction, directConsumers)
            is Instruction.Call -> verifyCall(instruction)
            is Instruction.ScoreValue -> require(instruction.reference.type == top.mcfpp.type.MCFPPScoreRefType.typeId)
            is ScoreUpdate -> require(instruction.reference.type == top.mcfpp.type.MCFPPScoreRefType.typeId &&
                instruction.value.type in setOf(top.mcfpp.type.MCFPPScoreRefType.typeId, top.mcfpp.type.MCFPPBaseType.Int.typeId))
            is Instruction.ReferenceRead -> {
                require(ir.boundTypes[instruction.reference.type] is top.mcfpp.type.MCFPPReferenceType && instruction.captures.all {
                    ir.boundTypes[it.type]?.let(PrimitiveTypes::scalarCallbackCapture) == true
                }) {
                    "Invalid reference read"
                }
            }
            is Instruction.ReferenceWrite -> {
                val reference = ir.boundTypes[instruction.reference.type] as? top.mcfpp.type.MCFPPReferenceType
                val input = ir.boundTypes[instruction.value.type]
                require(reference != null && input != null &&
                    top.mcfpp.type.TypeRelations.resolveImplicitConversion(input, reference.valueType) != null) {
                    "Invalid reference write"
                }
            }
            is Instruction.RawCommand -> {
                require(instruction.text.size == instruction.arguments.size + instruction.borrowedArguments.size + 1 &&
                    instruction.borrowedArguments.keys.all { it in 0 until instruction.text.lastIndex } &&
                    instruction.arguments.all { top.mcfpp.analysis.PrimitiveTypes.commandArgument(it.type) ||
                        it is ValueRef.Constant && top.mcfpp.analysis.PrimitiveTypes.closedCommandOperand(ir.boundTypes[it.type]) }) {
                    "Invalid raw command interpolation"
                }
            }
            is Instruction.StaticRead -> {
                require(instruction.place.path.isEmpty() && ir.declarations[instruction.place.root]?.declaredType == instruction.type) {
                    "Invalid static field read"
                }
            }
            is Instruction.Read -> if (instruction.requiresPresence) {
                val field = optionalField(instruction.place)
                require(field?.optional == true && field.readable && field.type.typeId == instruction.type &&
                    instruction.location == Location(instruction.place)) { "Invalid optional field read" }
            } else Unit
            is Instruction.Write -> if (instruction.mode == WriteMode.OPTIONAL_FIELD) {
                val field = optionalField(instruction.place)
                require(field?.optional == true && field.writable &&
                    (field.type.typeId == instruction.value.type || ir.boundTypes[instruction.value.type]?.let { actual ->
                        top.mcfpp.type.TypeRelations.isSubtype(actual, field.type)
                    } == true) && instruction.location == Location(instruction.place)) {
                    "Invalid optional field write"
                }
            } else Unit
            is Instruction.StaticWrite -> {
                require(instruction.type == instruction.value.type || ir.boundTypes[instruction.value.type]?.let { actual ->
                    ir.boundTypes[instruction.type]?.let { expected -> top.mcfpp.type.TypeRelations.isSubtype(actual, expected) }
                } == true) { "Invalid static field write" }
            }
            is Instruction.EnumProjection -> {
                val source = ir.boundTypes[instruction.value.type]
                val descriptor = source?.let(TypeCompositions::runtimeBase) as? MCFPPEnumType
                val member = descriptor?.member((source as? MCFPPLiteralType)?.widenedValue()
                    ?: (instruction.value as? ValueRef.Constant)?.value)
                require(descriptor != null && (instruction.type == instruction.field.type(descriptor, member).typeId ||
                    instruction.type == instruction.field.type(descriptor).typeId) &&
                    instruction.place.path.isEmpty() &&
                    ir.declarations[instruction.place.root]?.declaredType == instruction.type) {
                    "Invalid enum projection"
                }
            }
            is Instruction.TextStyleRead -> {
                require(instruction.value.type == top.mcfpp.type.MCFPPBaseType.JsonText.typeId &&
                    instruction.place.path.isEmpty() && ir.declarations[instruction.place.root]?.declaredType == instruction.style.type.typeId) {
                    "Invalid text style read"
                }
            }
            is Instruction.Elvis -> {
                val field = optionalField(instruction.source)
                require(field?.optional == true && field.readable && field.type.typeId == instruction.alternative.type &&
                    instruction.place.path.isEmpty() && ir.declarations[instruction.place.root]?.declaredType == instruction.alternative.type) {
                    "Invalid optional field default"
                }
            }
            is Instruction.Construct -> {
                val type = ir.boundTypes[instruction.type] as? MCFPPDataTemplateType ?: return
                val shape = requireNotNull(TypeCompositions.objectShape(type))
                require(!instruction.sequence && instruction.parts.keys.all { it is PathSegment.Field } &&
                    shape.fields.all { it.optional || PathSegment.Field(it.name) in instruction.parts }) {
                    "Invalid template construction for ${type.typeName}"
                }
            }
            else -> Unit
        }
    }

    private fun verifyProvider(provider: NumberProvider, directConsumers: Map<Int, ValueRef.Result>) {
        val indices = hashSetOf<Int>()
        fun verify(node: ProviderNode) {
            when (node) {
                is ProviderNode.Input -> indices.add(node.index)
                is ProviderNode.Operation -> node.operands.forEach(::verify)
                is ProviderNode.Literal -> Unit
            }
        }
        require(provider.expression.depth <= ProviderNode.MAX_DEPTH &&
            provider.type in setOf(PrimitiveTypes.float, PrimitiveTypes.int)) { "Invalid number provider" }
        verify(provider.expression)
        require(indices == provider.inputs.indices.toSet() &&
            provider.inputs.all { it.type in setOf(PrimitiveTypes.float, PrimitiveTypes.int, PrimitiveTypes.bool) }) {
            "Invalid number provider inputs"
        }
        if (provider.materialize) {
            require(provider.type == PrimitiveTypes.float) { "Invalid materialized provider" }
            return
        }
        val result = ValueRef.Result(provider.type, provider.result)
        require(directConsumers[provider.result] == result) { "Missing direct provider consumer" }
    }

    private fun verifyCall(call: Instruction.Call) {
        when (val dispatch = call.dispatch) {
            CallDispatch.ScoreReference, is CallDispatch.StorageReference -> {
                val string = MCFPPBaseType.String.typeId
                require(call.result != null && call.effect == Effect.ReadsRuntime &&
                    call.arguments.map { it.type } == listOf(string, string)) { "Invalid reference factory" }
                if (dispatch == CallDispatch.ScoreReference)
                    require(call.returnType == MCFPPScoreRefType.typeId) { "Invalid score reference factory" }
            }
            is CallDispatch.Instance -> verifyInstance(call, dispatch)
            else -> Unit
        }
        if (call.nativeReadonly.isNotEmpty()) {
            require(call.effect == Effect.ReadsRuntime &&
                call.nativeReadonly.all { argument ->
                    top.mcfpp.analysis.PrimitiveTypes.commandArgument(argument.type) ||
                        argument.type == top.mcfpp.type.MCFPPConcreteType.Type.typeId &&
                        (argument.value as? CompilerValue.TypeValue)?.id?.let(ir.boundTypes::containsKey) == true
                }) {
                "Invalid readonly native call"
            }
        }
    }

    private fun verifyInstance(call: Instruction.Call, dispatch: CallDispatch.Instance) {
        val receiver = dispatch.receiver
        val template = ir.boundTypes[receiver.type] is MCFPPDataTemplateType && call.effect != Effect.Unknown &&
            (call.effect is Effect.Writes) == (dispatch.destination != null)
        val text = receiver.type in setOf(MCFPPBaseType.JsonText.typeId, MCFPPBaseType.String.typeId) &&
            call.effect == Effect.ReadsRuntime && dispatch.destination == null
        val selector = receiver is ValueRef.Constant && ir.boundTypes[receiver.type] is MCFPPEntityType &&
            call.effect == Effect.ReadsRuntime && dispatch.destination == null && call.result != null
        require(template || text || selector) { "Invalid instance call" }
        dispatch.destination?.let { destination ->
            val effect = call.effect as? Effect.Writes
            val declaration = ir.declarations[destination.root]
            require(destination.path.isEmpty() && declaration?.mutable == true &&
                declaration.declaredType == receiver.type && effect != null &&
                effect.places.all { it.root == destination.root } && effect.contents.all { it.root == destination.root }) {
                "Invalid instance call writeback"
            }
        }
    }

    fun verify(branch: Terminator.PresenceBranch) {
        val testedType = if (branch.source.path.singleOrNull() == PathSegment.Index(0)) {
            val owner = ir.declarations[branch.source.root]?.declaredType?.let(ir.boundTypes::get)
            (owner as? top.mcfpp.type.MCFPPTypeWithGeneric)
                ?.takeIf { it is top.mcfpp.type.MCFPPListType || it is top.mcfpp.type.MCFPPImmutableListType }
                ?.generic?.singleOrNull()?.typeId
        } else optionalField(branch.source)?.takeIf { it.optional && it.readable }?.type?.typeId
        require(testedType == branch.type && branch.whenPresent != branch.whenAbsent) { "Invalid storage presence branch" }
    }
}
