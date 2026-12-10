package top.mcfpp.analysis

import top.mcfpp.library.syntax.canonicalName
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.analysis.PrimitiveTypes.any
import top.mcfpp.analysis.PrimitiveTypes.bool
import top.mcfpp.analysis.PrimitiveTypes.erased
import top.mcfpp.analysis.PrimitiveTypes.int
import top.mcfpp.analysis.PrimitiveTypes.types
import top.mcfpp.antlr.BranchNarrowing
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.antlr.singleExpression
import top.mcfpp.type.*

private fun PrimitiveLowering.scoped(block: Parser.BlockContext, bindings: Map<String, Symbol> = emptyMap()) {
    val prior = LinkedHashMap(visible)
    val priorDeclarations = declaredHere
    declaredHere = LinkedHashSet(bindings.keys)
    localNames.addAll(bindings.keys)
    visible.putAll(bindings)
    depth++
    try {
        if (block.curlBlock() != null) block.curlBlock().statement().forEach(::statement)
        else statement(block.statement())
    } finally {
        depth--
        visible.clear()
        visible.putAll(prior)
        declaredHere = priorDeclarations
    }
}

private fun PrimitiveLowering.condition(context: Parser.ExpressionContext): ValueRef =
    runtimeOperand(boundValue(expression(context))).also { if (it.type != bool && !(exploratory && it.type == any)) invalid("Condition must be bool") }

private fun PrimitiveLowering.condition(context: Parser.ConditionExpressionContext): ValueRef =
    runtimeOperand(boundValue(expression(context.commonBinaryOperatorExpression())))
        .also { if (it.type != bool && !(exploratory && it.type == any)) invalid("Condition must be bool") }

private fun PrimitiveLowering.presenceBranch(predicate: ParserRuleContext, whenTrue: Int, whenFalse: Int): Terminator.PresenceBranch? {
    var equality = singleExpression<Parser.EqualityExpressionContext>(predicate) ?: return null
    while (equality.op.isEmpty()) {
        val operand = equality.relationalExpression().singleOrNull() ?: return null
        equality = singleExpression<Parser.EqualityExpressionContext>(operand) ?: return null
    }
    val operation = equality.op.singleOrNull()?.text?.takeIf { it == "==" || it == "!=" } ?: return null
    val (left, right) = equality.relationalExpression()
    val operand = when {
        singleExpression<Parser.ValueContext>(right)?.NULL() != null -> left
        singleExpression<Parser.ValueContext>(left)?.NULL() != null -> right
        else -> return null
    }
    val target = singleExpression<Parser.VarWithSelectorContext>(operand) ?: return null
    val field = fieldPath(target, optional = true) ?: return null
    val place = readFieldParents(field).place
    val present = if (operation == "!=") whenTrue else whenFalse
    val absent = if (operation == "!=") whenFalse else whenTrue
    return Terminator.PresenceBranch(place, register(field.field.type).typeId, present, absent)
}

internal fun PrimitiveLowering.conditional(context: Parser.IfStatementContext) {
    val choices = listOf(context.conditionExpression() to context.block()) +
        context.elseIfStatement().map { it.conditionExpression() to it.block() }
    lowerNarrowedChoices(choices, context.elseStatement()?.block(), { scoped(it) }) { predicate, whenTrue, whenFalse ->
        terminate(presenceBranch(predicate, whenTrue.id, whenFalse.id)
            ?: Terminator.Branch(condition(predicate), whenTrue.id, whenFalse.id))
    }
}

internal fun PrimitiveLowering.loop(context: Parser.WhileStatementContext) = withLoopNarrowing(context) {
    val header = newBlock()
    val body = newBlock()
    val exit = newBlock()
    jump(header)
    current = header
    val predicate = context.conditionExpression()
    terminate(presenceBranch(predicate, body.id, exit.id)
        ?: Terminator.Branch(condition(predicate), body.id, exit.id))
    current = body
    loops.addLast(header.id to exit.id)
    try { scoped(context.block()) } finally { loops.removeLast() }
    jump(header)
    current = exit
}

internal fun PrimitiveLowering.loop(context: Parser.DoWhileStatementContext) = withLoopNarrowing(context) {
    val body = newBlock()
    val test = newBlock()
    val exit = newBlock()
    jump(body)
    current = body
    loops.addLast(test.id to exit.id)
    try { scoped(context.block()) } finally { loops.removeLast() }
    jump(test)
    current = test
    val predicate = context.expression()
    terminate(presenceBranch(predicate, body.id, exit.id)
        ?: Terminator.Branch(condition(predicate), body.id, exit.id))
    current = exit
}

internal fun PrimitiveLowering.range(node: ParserRuleContext): Parser.RangeContext? = if (node is Parser.RangeContext) node else
    node.children.orEmpty().filterIsInstance<ParserRuleContext>().singleOrNull()?.let(::range)

internal fun PrimitiveLowering.loop(context: Parser.ForeachStatementContext) = withLoopNarrowing(context) {
    val range = range(context.expression())
    fun bound(node: Parser.Range1Context?): ValueRef {
        if (node == null) invalid("Both sides of the iterated range must exist")
        return boundValue(expression(node.`var`() ?: node.value())).also {
            if (it.type != int && !(exploratory && it.type == any)) invalid("Range iteration requires integer bounds")
        }
    }
    val first: ValueRef
    val last: ValueRef
    if (range != null) {
        first = bound(range.num1)
        last = bound(range.num2)
    } else {
        val source = boundValue(expression(context.expression()))
        val collection = types[source.type]
        if (collection is MCFPPListType || collection is MCFPPImmutableListType) {
            listIteration(context, source, (collection as MCFPPTypeWithGeneric).generic.single())
            return@withLoopNarrowing
        }
        if (source.type != MCFPPBaseType.Range.typeId && !(exploratory && source.type == any)) {
            unsupported(Fallback.UNSUPPORTED_TYPE, context)
        }
        val location = locations[(source as? ValueRef.Result)?.instruction] ?: unsupported(Fallback.UNBOUND_REFERENCE, context)
        fun endpoint(name: String, token: Int): ValueRef = read(location.child(PathSegment.Field(name)), any, null, token).also {
            if (it.type != int && !exploratory) invalid("Range iteration requires proven integer endpoints on both sides")
        }
        first = endpoint("left", context.start.tokenIndex)
        last = endpoint("right", context.COLON().symbol.tokenIndex)
    }
    fun known(value: ValueRef) = ((if (value is ValueRef.Constant) value.value else
        (value as? ValueRef.Result)?.let { provenConstants[it.instruction] }) as? CompilerValue.Integral)?.value
    val start = known(first)
    val end = known(last)
    if (start != null && end != null && start > end) invalid("Left range bound must not exceed the right bound")

    val loopVariable = context.Identifier().canonicalName
    fun local(kind: String, label: String, token: Int): Symbol {
        val key = "\$for_${context.start.tokenIndex}_$kind"
        // Each synthetic declaration has a stable source token in every binding pass.
        return Symbol(declarationIds.getOrPut(-token - 1, SymbolId::fresh), "\$$label", int, mutable = true).also { symbols[key] = it }
    }
    val index = local("index", "${loopVariable}_index", context.start.tokenIndex)
    val limit = local("end", "${loopVariable}_end", context.COLON().symbol.tokenIndex)
    val item = local("value", loopVariable, context.Identifier().symbol.tokenIndex)
    top.mcfpp.model.function.StructuredBodyContexts.declaration(context)?.let { semanticLocals[it] = item }
    write(index, first)
    write(limit, last)
    val header = newBlock()
    val body = newBlock()
    val step = newBlock()
    val increment = newBlock()
    val exit = newBlock()
    jump(header)
    current = header
    terminate(Terminator.Branch(binary("<=", read(index), read(limit)), body.id, exit.id))
    current = body
    write(item, read(index))
    loops.addLast(step.id to exit.id)
    try { scoped(context.block(), mapOf(loopVariable to item)) } finally { loops.removeLast() }
    jump(step)
    current = step
    // Stop before incrementing the inclusive upper bound, including Int.MAX_VALUE.
    terminate(Terminator.Branch(binary("<", read(index), read(limit)), increment.id, exit.id))
    current = increment
    write(index, binary("+", read(index), ValueRef.Constant(int, CompilerValue.Integral(1))))
    // The step guard guarantees that the incremented index is within the range.
    jump(body)
    current = exit
}

private fun PrimitiveLowering.listIteration(context: Parser.ForeachStatementContext, source: ValueRef, element: MCFPPType) {
    if (!runtime(source) || element == MCFPPPrivateType.Wildcard || element.typeId in erased)
        unsupported(Fallback.UNSUPPORTED_TYPE, context)
    val elementType = register(element).typeId
    val name = context.Identifier().canonicalName
    val iteratorName = "\$foreach_${context.start.tokenIndex}_source"
    val iterator = Symbol(declarationIds.getOrPut(-context.start.tokenIndex - 1, SymbolId::fresh),
        iteratorName, source.type, mutable = true, compilerTemporary = true).also { symbols[iteratorName] = it }
    val item = Symbol(declarationIds.getOrPut(-context.Identifier().symbol.tokenIndex - 1, SymbolId::fresh),
        name, elementType, mutable = true).also { symbols["\$foreach_${context.start.tokenIndex}_value"] = it }
    top.mcfpp.model.function.StructuredBodyContexts.declaration(context)?.let { semanticLocals[it] = item }
    // The source expression is evaluated once. Iteration consumes its own snapshot.
    write(iterator, source)
    val container = location(iterator)
    val head = container.child(PathSegment.Index(0))
    val header = newBlock()
    val body = newBlock()
    val advance = newBlock()
    val exit = newBlock()
    jump(header)
    current = header
    terminate(Terminator.PresenceBranch(head.place, elementType, body.id, exit.id))
    current = body
    // Generated traversals read their item and own the list being consumed.
    if (!top.mcfpp.Project.config.debugInfo && preparedBodies.collections.borrowsListElements(function, callEffects))
        borrowedListElements[item.id] = head
    else write(item, read(head, elementType, null))
    loops.addLast(advance.id to exit.id)
    try { scoped(context.block(), mapOf(name to item)) } finally { loops.removeLast() }
    jump(advance)
    current = advance
    instructions += Instruction.ListMember(ListAction.RemoveAt(ListIndex(ValueRef.Constant(int, CompilerValue.Integral(0)), 0)),
        container, source.type, iterator)
    jump(header)
    current = exit
}

internal fun PrimitiveLowering.returnValue(syntax: Parser.ExpressionContext?) {
    val target = function.returnType
    val value = syntax?.let { node ->
        val value = boundValue(contextualExpression(node, target))
        checkOrdinary(value)
        promote(value, target.typeId)
    }
    if (value != null && (target === MCFPPPrivateType.Void || !assignable(value, target.typeId)))
        invalid("Return type mismatch")
    // A bare return in a context callback reports success to its execute wrapper.
    terminate(Terminator.Return(value, commandStatus = 1.takeIf { function.contextGenerated && value == null }))
}

internal fun PrimitiveLowering.isStatementValue(node: ParserRuleContext): Boolean {
    val parent = node.parent as? ParserRuleContext ?: return false
    return when (parent) {
        is Parser.ReturnStatementContext -> parent.expression() === node
        is Parser.FieldDeclarationContext -> parent.expression() === node
        is Parser.BucketExpressionContext -> parent.expression() === node && isStatementValue(parent)
        else -> parent.children?.singleOrNull() === node && isStatementValue(parent)
    }
}

private fun PrimitiveLowering.predicateFacts(syntax: ParseTree, emit: () -> Unit): ControlFlowNarrowing.Facts<SymbolId> {
    val previousOperands = comparisonOperands
    val previousPredicates = typePredicateFacts
    val previousWrites = narrowingWrites
    val operands = hashMapOf<ParserRuleContext, ValueRef>()
    val predicates = hashMapOf<Parser.FunctionCallContext, ControlFlowNarrowing.Facts<SymbolId>>()
    comparisonOperands = operands
    typePredicateFacts = predicates
    narrowingWrites = hashSetOf()
    try {
        emit()
        fun compare(subject: ParseTree, target: ParseTree, equal: Boolean): ControlFlowNarrowing.Facts<SymbolId> {
            if (BranchNarrowing.bareVariable(subject) == null) return ControlFlowNarrowing.Facts()
            val read = operands[subject] as? ValueRef.Result ?: return ControlFlowNarrowing.Facts()
            val id = accessDeclarations[read.instruction]?.id ?: return ControlFlowNarrowing.Facts()
            if (id in narrowingWrites) return ControlFlowNarrowing.Facts()
            val operand = operands[target] ?: return ControlFlowNarrowing.Facts()
            val type = types.getValue(operand.type)
            val literal = type as? MCFPPLiteralType ?: literalEvidence(operand)?.let { ConstantBinding.literalType(type, it) }
                ?: return ControlFlowNarrowing.Facts()
            return ControlFlowNarrowing.comparison(id, types.getValue(read.type), literal, equal, top.mcfpp.command.FloatProviders.enabled)
        }
        fun predicate(call: Parser.FunctionCallContext): ControlFlowNarrowing.Facts<SymbolId> {
            val facts = predicates[call] ?: return ControlFlowNarrowing.Facts()
            return ControlFlowNarrowing.Facts(facts.whenTrue - narrowingWrites, facts.whenFalse - narrowingWrites)
        }
        return BranchNarrowing.condition(syntax, ::predicate) { left, right, equal ->
            val first = compare(left, right, equal)
            val second = compare(right, left, equal)
            ControlFlowNarrowing.Facts(first.whenTrue + second.whenTrue, first.whenFalse + second.whenFalse)
        }.representable()
    } finally {
        comparisonOperands = previousOperands
        typePredicateFacts = previousPredicates
        previousWrites.addAll(narrowingWrites)
        narrowingWrites = previousWrites
    }
}

private data class PrimitiveBranchExit(
    val types: Map<SymbolId, MCFPPType>, val writes: Set<SymbolId>,
    val knowledge: Map<SymbolId, TypeKnowledge>, val runtime: Set<SymbolId>,
)

internal fun PrimitiveLowering.lowerNarrowedChoices(
    choices: List<Pair<Parser.ConditionExpressionContext, Parser.BlockContext>>, fallback: Parser.BlockContext?,
    scoped: (Parser.BlockContext) -> Unit,
    emit: (Parser.ConditionExpressionContext, PrimitiveLowering.Block, PrimitiveLowering.Block) -> Unit,
) {
    val merge = newBlock()
    fun lower(index: Int): Boolean {
        val choice = choices.getOrNull(index)
        if (choice == null) {
            fallback?.let(scoped)
            if (fallback?.let(BranchNarrowing::definitelyExits) == true || current.terminator != null) return false
            jump(merge)
            return true
        }
        val (predicate, body) = choice
        val positive = newBlock()
        val negative = newBlock()
        val facts = predicateFacts(predicate) { emit(predicate, positive, negative) }
        val entry = narrowedTypes
        val before = LinkedHashMap(knowledge)
        val runtimeBefore = runtimeSymbols.toSet()
        val writes = narrowingWrites
        fun run(block: PrimitiveLowering.Block, assumptions: Map<SymbolId, MCFPPType>, action: () -> Boolean): PrimitiveBranchExit? {
            current = block
            narrowedTypes = entry + assumptions
            narrowingWrites = hashSetOf()
            knowledge = LinkedHashMap(before)
            runtimeSymbols.clear()
            runtimeSymbols.addAll(runtimeBefore)
            return if (action()) PrimitiveBranchExit(narrowedTypes, narrowingWrites, knowledge, runtimeSymbols.toSet()) else null
        }
        val thenExit = run(positive, facts.whenTrue) {
            scoped(body)
            if (BranchNarrowing.definitelyExits(body) || current.terminator != null) false else { jump(merge); true }
        }
        val elseExit = run(negative, facts.whenFalse) { lower(index + 1) }
        val exits = listOfNotNull(thenExit, elseExit)
        val written = exits.flatMapTo(hashSetOf()) { it.writes }
        narrowedTypes = exits.singleOrNull()?.types ?: (entry - written)
        narrowingWrites = writes.apply { addAll(written) }
        knowledge = LinkedHashMap(before.mapValues { (id, original) ->
            exits.map { it.knowledge[id] ?: original }.reduceOrNull(TypeKnowledge::join) ?: original
        })
        runtimeSymbols.clear()
        exits.forEach { runtimeSymbols.addAll(it.runtime) }
        return exits.isNotEmpty()
    }
    val fallsThrough = lower(0)
    current = merge
    if (!fallsThrough) terminate(Terminator.Unreachable)
}

internal fun PrimitiveLowering.withLoopNarrowing(syntax: ParseTree, body: () -> Unit) {
    val candidates = visible.filterValues { it.id in narrowedTypes }
    BranchNarrowing.mutations(syntax, candidates.keys).forEach { invalidateNarrowing(candidates.getValue(it).id) }
    val entry = narrowedTypes
    val writes = narrowingWrites
    narrowingWrites = hashSetOf()
    try {
        body()
    } finally {
        narrowedTypes = entry - narrowingWrites
        writes.addAll(narrowingWrites)
        narrowingWrites = writes
    }
}
