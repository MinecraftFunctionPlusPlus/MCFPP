package top.mcfpp.analysis

import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.mni.expand.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.GenericFunction
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.function.TemplateFactory
import top.mcfpp.type.*

internal fun macroBlockOrder(plan: LoweringPlan): List<PlanBasicBlock> {
    val blocks = plan.blocks.associateBy { it.id }
    val visited = hashSetOf<PlanBlockId>()
    val pending = ArrayDeque<Pair<PlanBlockId, Boolean>>()
    val postorder = arrayListOf<PlanBasicBlock>()
    pending.add(plan.entry to false)
    while (pending.isNotEmpty()) {
        val (id, done) = pending.removeLast()
        val block = blocks.getValue(id)
        if (done) {
            postorder += block
        } else if (visited.add(id)) {
            pending.add(id to true)
            when (val exit = block.terminator) {
                is PlanTerminator.Jump -> pending.add(exit.target to false)
                is PlanTerminator.Branch -> {
                    pending.add(exit.ifFalse to false)
                    pending.add(exit.ifTrue to false)
                }
                is PlanTerminator.ListHeadBranch -> {
                    pending.add(exit.ifAbsent to false)
                    pending.add(exit.ifPresent to false)
                }
                else -> Unit
            }
        }
    }
    return postorder.asReversed()
}

/** A value local to one block can stay in SSA. Shared registers and value projections need slots. */
internal fun macroSpills(blocks: List<PlanBasicBlock>): Set<PlanTemp> {
    val spills = linkedSetOf<PlanTemp>()
    val definitions = mutableMapOf<PlanTemp, PlanBlockId>()
    val uses = mutableMapOf<PlanTemp, PlanBlockId>()
    for (block in blocks) {
        fun define(temp: PlanTemp?) {
            if (temp != null && definitions.put(temp, block.id) != null) spills += temp
        }
        fun use(temp: PlanTemp?) {
            if (temp != null && uses.put(temp, block.id)?.let { it != block.id } == true) spills += temp
        }
        for (op in block.operations) when (op) {
            is PlanOperation.Literal -> define(op.result)
            is PlanOperation.DeclareLocal -> use(op.initialValue)
            is PlanOperation.Read -> define(op.result)
            is PlanOperation.Write -> use(op.value)
            is PlanOperation.Move -> { define(op.result); use(op.value) }
            is PlanOperation.Unary -> { define(op.result); use(op.operand) }
            is PlanOperation.Binary -> { define(op.result); use(op.left); use(op.right) }
            is PlanOperation.Convert -> { define(op.result); use(op.operand) }
            is PlanOperation.Field -> { define(op.result); spills += op.receiver }
            is PlanOperation.Index -> { define(op.result); spills += op.receiver; use(op.index) }
            is PlanOperation.Call -> {
                define(op.result)
                op.arguments.filterIsInstance<PlanArgument.Value>().forEach { use(it.value) }
            }
            else -> Unit
        }
        when (val exit = block.terminator) {
            is PlanTerminator.Exit -> use(exit.value)
            is PlanTerminator.Branch -> use(exit.condition)
            else -> Unit
        }
    }
    uses.forEach { (temp, block) -> if (definitions[temp] != block) spills += temp }
    return spills
}

internal fun PrimitiveLowering.macroPlanCall(
    site: ParserRuleContext,
    operation: PlanOperation.Call,
    declaration: Function,
    arguments: List<ValueRef>,
    receiver: ValueRef?,
    receiverLocation: Location?,
    type: (PlanType) -> MCFPPType,
    resultSymbol: (TypeId, Boolean) -> Symbol,
): ValueRef {
    fun fail(): Nothing = unsupported(Fallback.MACRO_CALL, site)
    val readonly = operation.readonlyArguments.map {
        val (id, constant) = when (val value = it.value) {
            is PlanConstant.TypeValue -> {
                val descriptor = type(value.type)
                MCFPPConcreteType.Type.typeId to CompilerValue.TypeValue(descriptor.typeId)
            }
            is PlanConstant.Integral -> type(it.type).typeId to CompilerValue.Integral(value.value)
            is PlanConstant.Bool -> type(it.type).typeId to CompilerValue.Bool(value.value)
            is PlanConstant.FloatBits -> type(it.type).typeId to CompilerValue.FloatBits(value.bits)
            is PlanConstant.Text -> type(it.type).typeId to CompilerValue.Text(value.value)
            else -> fail()
        }
        val sourceType = type(it.type)
        val descriptors = (it.value as? PlanConstant.TypeValue)?.let { value ->
            type(value.type).let { descriptor -> mapOf(descriptor.typeId to descriptor) }
        }.orEmpty()
        DeclarationBinding.Bound(sourceType, CompilerValue.Typed(id, constant), descriptors = descriptors)
    }
    val receiverType = receiver?.let { types[it.type] ?: fail() }
    val target = when (declaration) {
        is GenericFunction -> preparedBodies.bind(declaration, readonly) ?: fail()
        is NativeFunction -> if (receiverType is MCFPPTypeWithGeneric && receiverType.generic.size == 1)
            declaration.replaceGenericParams(mapOf("E" to receiverType.generic.single())) else declaration
        else -> declaration.takeIf { readonly.isEmpty() } ?: fail()
    }
    if (operation.function.kind == PlanCallKind.HELPER ||
        (target is NativeFunction) != (operation.function.kind == PlanCallKind.LEGACY_NATIVE) ||
        target.normalParams.size != arguments.size) fail()
    val args = target.normalParams.zip(arguments).map { (parameter, argument) ->
        val converted = promote(argument, register(parameter.type).typeId)
        if (!assignable(converted, parameter.type.typeId)) fail()
        converted
    }
    val resultType = type(operation.function.resultType)
    if (target.returnType.typeId != resultType.typeId) fail()
    if (CollectionCallbackCommand.matches(target)) {
        val text = (args.singleOrNull() as? ValueRef.Constant)?.value as? CompilerValue.Text ?: fail()
        val command = Instruction.RawCommand(listOf(text.value), emptyList())
        instructions += command
        if (command.effect == Effect.Unknown) knowledge.replaceAll { _, _ -> TypeKnowledge.Unknown }
        return ValueRef.Result(MCFPPPrivateType.Void.typeId, -1)
    }
    if (target is NativeFunction && receiverType is MCFPPTypeWithGeneric &&
        (receiverType is MCFPPMapType || receiverType is MCFPPListType ||
            receiverType is MCFPPImmutableListType || receiverType is MCFPPDictType))
        return emitCollectionMember(site, requireNotNull(receiver), receiverType, target, args, resultSymbol)
    if (conversion(target)) {
        val input = args.single()
        if (!NumericConversion.supported(input.type, resultType.typeId)) fail()
        val result = nextResult++
        val place = place(resultSymbol(resultType.typeId, runtime(input)))
        if (runtime(input)) runtimeResults.add(result)
        instructions += Instruction.Convert(result, input, resultType.typeId, place)
        return ValueRef.Result(resultType.typeId, result)
    }
    if (storageReferenceFactory(target) || scoreboardObjectiveCommand(target) || literalTeleport(target)) fail()
    val nativeReadonly = if (target is NativeFunction) readonly.map {
        val constant = it.constant as CompilerValue.Typed
        ValueRef.Constant(constant.type, constant.payload)
    } else emptyList()
    if (callSignatureFallback(target, receiver != null, nativeReadonly.size) != null) fail()
    if (referenceWrite(target)) {
        instructions += Instruction.ReferenceWrite(requireNotNull(receiver), args.single())
        knowledge.replaceAll { _, _ -> TypeKnowledge.Unknown }
        return ValueRef.Result(MCFPPPrivateType.Void.typeId, -1)
    }
    if (target is TemplateFactory && function.accessTo(target.template) < target.accessModifier) fail()
    val effect = if (target is NativeFunction) EffectAnalysis.previewCall(target)
    else callEffects[target.declarationId] ?: target.runtimeEffect
    val writeback = if (receiver != null && target !is NativeFunction) {
        val owner = receiverType as? MCFPPDataTemplateType ?: fail()
        if (owner.template !== target.owner || target.isStatic || target.isEntityMember ||
            target.bodyCompiled && target.typedIR?.externalRoots?.size != 1) fail()
        if ((!exploratory || target.bodyCompiled) && effect == Effect.Unknown) fail()
        callReceivers[target.declarationId] = owner
        val destination = receiverLocation?.place?.takeIf { it.path.isEmpty() && receiverLocation == Location(it) }
        if (effect is Effect.Writes && destination == null) fail()
        destination?.takeIf { exploratory || effect is Effect.Writes }
    } else null
    return emitCall(site, target, args, resultType, effect, receiver = receiver, writeback = writeback,
        nativeReadonly = nativeReadonly, resultSymbol = resultSymbol)
}
