package top.mcfpp.optimization

import top.mcfpp.analysis.*
import top.mcfpp.type.*

/** Whole-function invariants checked at the optimization boundary. */
internal object IRVerifier {
    fun verify(ir: TypedIR, expectedReturnType: MCFPPType? = null) {
        val blockMap = ir.blocks.associateBy { it.id }
        require(blockMap.size == ir.blocks.size && ir.entry in blockMap) { "Invalid optimized CFG" }
        val defBlock = hashMapOf<Int, Int>()
        val defIndex = hashMapOf<Int, Int>()
        for (block in ir.blocks) for ((index, instruction) in block.instructions.withIndex()) {
            instruction.resultId()?.let { id ->
                require(defBlock.put(id, block.id) == null) { "Duplicate optimized result ID" }
                defIndex[id] = index
            }
        }
        val dominators = computeDominators(ir.entry, blockMap)
        val verifier = OperationVerifier(ir)
        var returnProducesValue: Boolean? = null
        fun checkUse(use: Int, useBlock: Int, useIndex: Int) {
            val definingBlock = defBlock[use] ?: throw IllegalArgumentException("Missing optimized value")
            if (definingBlock == useBlock) {
                require(defIndex.getValue(use) < useIndex) { "Value used before definition in block $useBlock" }
            } else {
                require(useBlock in dominators && definingBlock in dominators.getValue(useBlock)) {
                    "Non-dominating use of value $use in block $useBlock"
                }
            }
        }
        for (block in ir.blocks) {
            require(block.terminator.successors().all { it in blockMap }) { "Missing optimized block" }
            val directConsumers = block.directProviderConsumers()
            for ((index, instruction) in block.instructions.withIndex()) {
                for (use in instruction.references()) checkUse(use, block.id, index)
                verifier.verify(instruction, directConsumers)
            }
            val exitUses = when (val exit = block.terminator) {
                is Terminator.Return -> {
                    require(exit.commandStatus == null || exit.value == null) { "A command status requires a void return" }
                    verifier.verifyReturn(exit.value, expectedReturnType, returnProducesValue, block.id in dominators)
                    returnProducesValue = returnProducesValue ?: (exit.value != null)
                    exit.value?.resultReferences().orEmpty()
                }
                is Terminator.Branch -> {
                    require(TypeCompositions.runtimeBase(exit.condition.type) == PrimitiveTypes.bool) {
                        "Branch condition must be bool"
                    }
                    exit.condition.resultReferences()
                }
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
            val endIndex = block.instructions.size
            for (use in exitUses) {
                val definingBlock = defBlock[use]
                    ?: throw IllegalArgumentException("Missing optimized terminator value")
                if (definingBlock == block.id) {
                    require(defIndex.getValue(use) < endIndex) { "Value used before definition in block ${block.id}" }
                } else {
                    require(block.id in dominators && definingBlock in dominators.getValue(block.id)) {
                        "Non-dominating terminator use of value $use in block ${block.id}"
                    }
                }
            }
        }
    }

    private fun computeDominators(entry: Int, blockMap: Map<Int, BasicBlock>): Map<Int, Set<Int>> {
        val visited = hashSetOf<Int>()
        val postOrder = arrayListOf<Int>()
        fun dfs(id: Int) {
            if (!visited.add(id)) return
            val block = blockMap[id] ?: return
            for (succ in block.terminator.successors()) dfs(succ)
            postOrder.add(id)
        }
        dfs(entry)
        val rpo = postOrder.asReversed()
        val reachable = visited.toSet()
        val predecessors = reachable.associateWith { mutableListOf<Int>() }
        for (id in reachable) {
            for (succ in blockMap.getValue(id).terminator.successors()) {
                if (succ in reachable) predecessors.getValue(succ).add(id)
            }
        }
        val dom = hashMapOf<Int, Set<Int>>()
        dom[entry] = setOf(entry)
        for (id in rpo) if (id != entry) dom[id] = reachable
        var changed = true
        while (changed) {
            changed = false
            for (id in rpo) {
                if (id == entry) continue
                val preds = predecessors.getValue(id)
                val next = if (preds.isEmpty()) setOf(id) else {
                    val common = dom.getValue(preds.first()).toMutableSet()
                    for (i in 1 until preds.size) common.retainAll(dom.getValue(preds[i]))
                    common.add(id)
                    common
                }
                if (next != dom[id]) {
                    dom[id] = next
                    changed = true
                }
            }
        }
        return dom
    }

    private fun BasicBlock.directProviderConsumers(): Map<Int, ValueRef.Result> = buildMap {
        putAll(directWriteOrReturnResults())
        val components = hashSetOf<Int>()
        for (instruction in instructions) when (instruction) {
            is NumberProvider -> if (!instruction.materialize &&
                instruction.type in setOf(PrimitiveTypes.float, PrimitiveTypes.int))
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
    private val symbols: Map<SymbolId, Symbol> = ir.declarations +
        ir.blocks.flatMap { it.instructions }.filterIsInstance<Instruction.Declare>().associate { it.symbol.id to it.symbol }

    private fun resolveType(id: TypeId): MCFPPType? = ir.boundTypes[id] ?: MCFPPType.resolveTypeId(id)

    private fun compatibleWrite(actualId: TypeId, expectedId: TypeId): Boolean {
        if (actualId == expectedId || expectedId in PrimitiveTypes.erased) return true
        val actual = resolveType(actualId) ?: return false
        val expected = resolveType(expectedId) ?: return false
        return TypeRelations.resolveImplicitConversion(actual, expected) != null ||
            TypeRelations.isSubtype(actual, expected) ||
            (expected is MCFPPLiteralType && TypeCompositions.runtimeBase(actualId) == TypeCompositions.runtimeBase(expectedId))
    }

    fun verifyReturn(value: ValueRef?, expectedReturnType: MCFPPType?, previousReturnProducesValue: Boolean?, reachable: Boolean) {
        if (previousReturnProducesValue != null && reachable) {
            require((value != null) == previousReturnProducesValue) { "Inconsistent return value presence" }
        }
        if (value == null) {
            if (reachable && expectedReturnType != null) {
                require(expectedReturnType === MCFPPPrivateType.Void) { "Non-void function missing return value" }
            }
            return
        }
        require(value.type != MCFPPPrivateType.Void.typeId && resolveType(value.type) != null) { "Invalid return value type" }
        if (expectedReturnType != null) {
            require(expectedReturnType !== MCFPPPrivateType.Void && compatibleWrite(value.type, expectedReturnType.typeId)) {
                "Return type mismatch"
            }
        }
    }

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
            } else {
                val symbol = symbols[instruction.place.root]
                require(symbol != null && instruction.type != MCFPPPrivateType.Void.typeId && resolveType(instruction.type) != null) {
                    "Invalid read instruction"
                }
                if (instruction.place.path.isEmpty() && !instruction.narrowed) {
                    require(instruction.type == symbol.declaredType || symbol.declaredType == PrimitiveTypes.any) {
                        "Read type mismatch for ${symbol.name}"
                    }
                }
            }
            is Instruction.Write -> if (instruction.mode == WriteMode.OPTIONAL_FIELD) {
                val field = optionalField(instruction.place)
                require(field?.optional == true && field.writable &&
                    (field.type.typeId == instruction.value.type || ir.boundTypes[instruction.value.type]?.let { actual ->
                        top.mcfpp.type.TypeRelations.isSubtype(actual, field.type)
                    } == true) && instruction.location == Location(instruction.place)) {
                    "Invalid optional field write"
                }
            } else {
                val symbol = symbols[instruction.place.root]
                require(symbol != null && !instruction.removesField &&
                    instruction.value.type != MCFPPPrivateType.Void.typeId && resolveType(instruction.value.type) != null) {
                    "Invalid write instruction"
                }
                if (instruction.place.path.isEmpty() && instruction.mode == WriteMode.REBIND) {
                    require(compatibleWrite(instruction.value.type, symbol.declaredType)) {
                        "Write type mismatch for ${symbol.name}"
                    }
                }
            }
            is Instruction.Binary -> {
                val expected = TypeRelations.resolveOperator(instruction.operation, instruction.left.type, instruction.right.type)
                    ?: TypeRelations.resolveScoreOperator(instruction.operation, instruction.left.type, instruction.right.type)
                    ?: MCFPPBaseType.Bool.typeId.takeIf { instruction.comparesNbtTags() }
                require(expected != null && (instruction.type == expected ||
                    TypeCompositions.runtimeBase(instruction.type) == expected)) {
                    "Invalid binary instruction"
                }
            }
            is VectorOperation -> {
                val expected = when (instruction.operator) {
                    "negation" -> instruction.operands.singleOrNull()?.let { operand ->
                        TypeRelations.resolveUnaryOperator("negation", operand.type)
                    }
                    "length" -> instruction.operands.singleOrNull()?.takeIf {
                        TypeCompositions.runtimeBase(it.type) == instruction.vector.typeId
                    }?.let { PrimitiveTypes.float }
                    else -> if (instruction.operands.size == 2 && instruction.operands.any {
                            TypeCompositions.runtimeBase(it.type) == instruction.vector.typeId
                        }) TypeRelations.resolveOperator(instruction.operator, instruction.operands[0].type, instruction.operands[1].type) else null
                }
                require(expected != null && instruction.type == expected) { "Invalid vector operation" }
            }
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
                val raw = ir.boundTypes[instruction.type]
                val type = ((raw as? MCFPPTypeDataTemplateType)?.typeAs ?: raw) as? MCFPPDataTemplateType ?: return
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
            if (node is ProviderNode.Input) indices.add(node.index)
            else node.children.forEach(::verify)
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
            CallDispatch.ScoreReference, is CallDispatch.StorageReference, is CallDispatch.BlockReference -> {
                val string = MCFPPBaseType.String.typeId
                val int = PrimitiveTypes.int
                val expectedArgs = if (dispatch is CallDispatch.BlockReference) listOf(string, int, int, int, string)
                    else listOf(string, string)
                require(call.result != null && call.effect == Effect.ReadsRuntime &&
                    call.arguments.map { it.type } == expectedArgs) { "Invalid reference factory" }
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
