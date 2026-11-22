package top.mcfpp.analysis

import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.Token
import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.analysis.PrimitiveTypes.any
import top.mcfpp.analysis.PrimitiveTypes.bool
import top.mcfpp.analysis.PrimitiveTypes.float
import top.mcfpp.analysis.PrimitiveTypes.int
import top.mcfpp.analysis.PrimitiveTypes.nbt
import top.mcfpp.analysis.PrimitiveTypes.types
import top.mcfpp.antlr.KeywordMemberCalls
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.command.FloatProviders
import top.mcfpp.mni.annotation.NoInstance
import top.mcfpp.model.Member
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.property.SimpleAccessor
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.type.*
import top.mcfpp.util.NBTUtil.toNBTByte
import top.mcfpp.util.NBTUtil.toNBTDouble
import top.mcfpp.util.NBTUtil.toNBTFloat
import top.mcfpp.util.NBTUtil.toNBTLong
import top.mcfpp.util.NBTUtil.toNBTShort

private fun PrimitiveLowering.construct(node: ParserRuleContext, parts: Map<PathSegment, ValueRef>, sequence: Boolean, valueType: MCFPPType? = null): ValueRef {
    val alternatives = parts.values.map { types[it.type] ?: invalid("A void expression cannot initialize a collection element") }.distinctBy { it.typeId }
    val element = when (alternatives.size) {
        0 -> if (sequence) MCFPPPrivateType.Wildcard else MCFPPBaseType.Any
        1 -> alternatives.single()
        else -> register(MCFPPUnionType(*alternatives.toTypedArray()))
    }
    val expected = expectedLiteral?.takeIf { it.first == node.start.tokenIndex }?.second
    val contextual = expected?.takeIf {
        if (sequence) it is MCFPPListType || it is MCFPPImmutableListType else it is MCFPPDictType
    }
    if (expected != null && expected != valueType && contextual == null &&
        (TemplateLiteralSupport.containsTemplateLiteralTarget(expected) || expected is MCFPPUnionType)
    ) unsupported(Fallback.TEMPLATE_LITERAL, node)
    if (contextual != null) {
        val target = (contextual as MCFPPTypeWithGeneric).generic.single()
        for (part in parts.values) if (!(exploratory && part.type == any) &&
            TypeRelations.resolveImplicitConversion(types.getValue(part.type), target) == null)
            invalid("Literal element cannot be assigned to ${target.typeName}")
    }
    val type = register(valueType ?: contextual ?: if (sequence) MCFPPListType(element) else MCFPPDictType(element)).typeId
    val token = if (node is Parser.RangeContext) node.RANGE().symbol.tokenIndex else node.start.tokenIndex
    val name = "\$collection_$token"
    val symbol = Symbol(declarationIds.getOrPut(-token - 1, SymbolId::fresh), name, type, mutable = true)
    symbols[name] = symbol
    val result = nextResult++
    if (parts.values.any(::runtime)) runtimeResults.add(result)
    val place = Place(symbol.id)
    origins[result] = place
    locations[result] = Location(place)
    sourceTypes[result] = type
    val assignedParts = if (contextual == null) parts.toMap() else
        parts.mapValues { promote(it.value, (contextual as MCFPPTypeWithGeneric).generic.single().typeId) }
    instructions += Instruction.Construct(result, place, type, assignedParts, sequence)
    return ValueRef.Result(type, result)
}

private fun PrimitiveLowering.objectLiteral(node: ParserRuleContext, entries: List<Pair<String, ParserRuleContext>>): ValueRef {
    val expected = expectedLiteral?.takeIf { it.first == node.start.tokenIndex }?.second
    val dictionary = expected as? MCFPPDictType
    val nominal = (expected as? MCFPPDataTemplateType)?.takeIf { type ->
        !type.template.isAbstract && type.template.annotations.none { it is NoInstance }
    }?.let(::nominalShape)
    if (expected != null && nominal == null && dictionary == null && TemplateLiteralSupport.containsTemplateLiteralTarget(expected))
        unsupported(Fallback.TEMPLATE_LITERAL, node)
    val contracts = (nominal ?: expected?.let(TypeCompositions::objectShape))?.fieldsByName.orEmpty()
    val parts = entries.associate { (name, child) ->
        val previous = expectedLiteral
        val target = dictionary?.generic?.single() ?: contracts[name]?.type
        expectedLiteral = target?.let { literalToken(child)?.let { token -> token to it } }
        val field = try {
            when {
                node is Parser.InlineLambdaContext && TemplateLiteralSupport.hasInactiveObjectParameter(node, name) -> read(lookup(name), child)
                child is Parser.NbtKeyValuePairContext -> child.expression()?.let(::expression) ?: read(lookup(name), child)
                else -> expression(child)
            }
        } finally { expectedLiteral = previous }
        val supplied = boundValue(field)
        val assigned = if (dictionary == null && target != null &&
            types[supplied.type]?.let { TypeRelations.resolveImplicitConversion(it, target) } != null)
            promote(supplied, target.typeId) else supplied
        PathSegment.Field(name) as PathSegment to assigned
    }
    val descriptor = when {
        nominal != null -> {
            val missing = nominal.fields.filter { !it.optional && PathSegment.Field(it.name) !in parts }
            if (missing.isNotEmpty())
                invalid("Missing required fields ${missing.joinToString { it.name }} for '${expected.typeName}'")
            for ((name, contract) in contracts) {
                val part = parts[PathSegment.Field(name)] ?: continue
                val actual = types[part.type] ?: invalid("A void expression cannot initialize an object field")
                if (!(exploratory && part.type == any) && TypeRelations.resolveImplicitConversion(actual, contract.type) == null)
                    invalid("Field '$name' expects '${contract.type.typeName}', found '${actual.typeName}'")
            }
            expected
        }
        dictionary != null -> null
        expected == MCFPPNBTType.NBT -> MCFPPNBTType.NBT
        else -> MCFPPObjectType(parts.map { (path, value) ->
            val name = (path as PathSegment.Field).name
            val supplied = types[value.type] ?: invalid("A void expression cannot initialize an object field")
            val target = contracts[name]?.type
            val fieldType = if (target != null && !TypeRelations.isSubtype(supplied, target) &&
                TypeRelations.resolveImplicitConversion(supplied, target) != null) target else supplied
            ObjectFieldContract(name, fieldType)
        })
    }
    return construct(node, parts, false, descriptor)
}

private fun PrimitiveLowering.mapRepresentation(type: MCFPPMapType): MCFPPObjectType = MCFPPObjectType(listOf(
    ObjectFieldContract("entries", MCFPPListType(MCFPPObjectType(listOf(
        ObjectFieldContract("key", MCFPPBaseType.String), ObjectFieldContract("value", type.generic.single())
    ))))
))

private fun PrimitiveLowering.array(node: Parser.NbtValueContext, type: MCFPPType, elements: List<Long>): ValueRef {
    val elementType = TypeRelations.arrayElementType(type.typeId)!!.typeId
    val parts = elements.mapIndexed { index, value ->
        PathSegment.Index(index) as PathSegment to ValueRef.Constant(elementType, CompilerValue.Integral(value))
    }.toMap()
    return construct(node, parts, sequence = true, valueType = type)
}

private fun PrimitiveLowering.rangeValue(node: Parser.RangeContext): ValueRef {
    val parts = linkedMapOf<PathSegment, ValueRef>()
    for ((name, endpoint) in listOf("left" to node.num1, "right" to node.num2)) {
        if (endpoint == null) continue
        val value = boundValue(expression(endpoint.`var`() ?: endpoint.value()))
        if (value.type !in setOf(int, float) && !(exploratory && value.type == any)) unsupported(Fallback.UNSUPPORTED_TYPE, node)
        parts[PathSegment.Field(name)] = value
    }
    val numbers = parts.values.map { value ->
        when (val number = (value as? ValueRef.Constant)?.value ?: (value as? ValueRef.Result)?.let { provenConstants[it.instruction] }) {
            is CompilerValue.Integral -> number.value.toDouble()
            is CompilerValue.FloatBits -> if (FloatProviders.enabled) Float.fromBits(number.bits).toDouble() else null
            else -> null
        }
    }
    if (numbers.size == 2 && numbers.all { it != null } && numbers[0]!! > numbers[1]!!)
        invalid("Left range bound must not exceed the right bound")
    return construct(node, parts, sequence = false, valueType = MCFPPBaseType.Range)
}

internal fun PrimitiveLowering.binary(operation: String, sourceLeft: ValueRef, sourceRight: ValueRef): ValueRef {
    var left = boundValue(sourceLeft)
    var right = boundValue(sourceRight)
    val text = MCFPPBaseType.JsonText
    if (operation == "+" && left.type == text.typeId) {
        val rightType = types[right.type] ?: unsupported(Fallback.UNSUPPORTED_OPERATOR)
        val operator = text.instanceData.getOperator(operation, rightType) as? NativeFunction
            ?: unsupported(Fallback.UNSUPPORTED_OPERATOR)
        if (operator.javaMethod.declaringClass != top.mcfpp.mni.JsonTextData::class.java ||
            callSignatureFallback(operator, acceptsReceiver = true) != null)
            unsupported(Fallback.UNSUPPORTED_OPERATOR)
        val result = nextResult++
        runtimeResults.add(result)
        calls[operator.declarationId] = operator
        instructions += Instruction.Call(result, operator.declarationId, listOf(right), Effect.ReadsRuntime,
            text.typeId, receiver = left)
        return ValueRef.Result(text.typeId, result)
    }
    fun hasMemberOperator(value: ValueRef): Boolean = types[value.type] is MCFPPDataTemplateType || types[value.type] is MCFPPEnumType
    if (hasMemberOperator(left) || hasMemberOperator(right))
        unsupported(Fallback.UNSUPPORTED_OPERATOR)
    if (left.type == MCFPPBaseType.String.typeId || right.type == MCFPPBaseType.String.typeId) unsupported(Fallback.UNSUPPORTED_OPERATOR)
    if (operation !in setOf("+", "-", "*", "/", "%", "==", "!=", "<", ">", "<=", ">=", "&&", "||")) unsupported(Fallback.UNSUPPORTED_OPERATOR)
    if (operation in setOf("/", "%") && left.type != float && right.type != float) {
        // Zero and unknown divisors can fail at runtime. Keep their existing lowering.
        val divisor = (right as? ValueRef.Constant)?.value as? CompilerValue.Integral
        if (left.type != int || right.type != int || divisor == null || divisor.value == 0L) unsupported(Fallback.UNSUPPORTED_OPERATOR)
    }
    val type = if (left.type == any || right.type == any) {
        if (!exploratory) invalid("Actual type of any is unknown; use 'as' before a concrete operation")
        any
    } else top.mcfpp.type.TypeRelations.resolveOperator(operation, left.type, right.type)
        ?: invalid("Unsupported operation '$operation' between ${left.type} and ${right.type}")
    if (left.type == float || right.type == float) {
        left = promote(left, float)
        right = promote(right, float)
    }
    val result = nextResult++
    if (runtime(left) || runtime(right)) runtimeResults.add(result)
    instructions += Instruction.Binary(result, operation, left, right, type)
    return ValueRef.Result(type, result)
}

private fun PrimitiveLowering.fold(nodes: List<ParserRuleContext>, operations: List<Token>): ValueRef {
    var value = expression(nodes.first())
    operations.forEachIndexed { index, operation -> value = binary(operation.text, value, expression(nodes[index + 1])) }
    return value
}

private fun PrimitiveLowering.integralLiteral(node: ParserRuleContext): IntegralLiteralSyntax.Result.Value? =
    when (val literal = IntegralLiteralSyntax.parse(node)) {
        is IntegralLiteralSyntax.Result.Value -> literal.also { register(it.type) }
        is IntegralLiteralSyntax.Result.Invalid -> invalid(literal.diagnostic)
        null -> null
    }

private fun PrimitiveLowering.elvis(node: Parser.ElvisExpressionContext): ValueRef {
    if (node.elvisOperand().isEmpty()) return expression(node.additiveExpression())
    val alternativeSyntax = node.elvisOperand().singleOrNull() ?: unsupported(Fallback.OPTIONAL_OPERATOR, node)
    var left: ParserRuleContext = node.additiveExpression()
    while (left !is Parser.VarWithSelectorContext) {
        left = (left.children?.singleOrNull() as? ParserRuleContext) ?: unsupported(Fallback.OPTIONAL_OPERATOR, node)
    }
    val selector = left.selector().singleOrNull() ?: unsupported(Fallback.OPTIONAL_OPERATOR, left)
    val selection = selector.`var`()?.varWithSuffix() ?: unsupported(Fallback.OPTIONAL_OPERATOR, selector)
    if (selector.SAFE_DOT() != null || selector.EXCL().isNotEmpty() || selection.identifierSuffix().isNotEmpty())
        unsupported(Fallback.OPTIONAL_OPERATOR, selection)
    val base = boundValue(expression(left.jvmAccessExpression())) as? ValueRef.Result
        ?: unsupported(Fallback.OPTIONAL_OPERATOR, left)
    val type = types[base.type] as? MCFPPDataTemplateType ?: unsupported(Fallback.OPTIONAL_OPERATOR, left)
    val location = locations[base.instruction] ?: unsupported(Fallback.OPTIONAL_OPERATOR, left)
    if (location.place.path.isNotEmpty() || location != Location(location.place) || sourceTypes[base.instruction] != type.typeId)
        unsupported(Fallback.OPTIONAL_OPERATOR, left)
    val name = selection.Identifier().text
    val field = TypeCompositions.objectShape(type)?.fieldsByName?.get(name)
        ?: unsupported(Fallback.OPTIONAL_OPERATOR, selection)
    if (!field.optional || !field.readable || !PrimitiveTypes.commandArgument(field.type.typeId))
        unsupported(Fallback.OPTIONAL_OPERATOR, selection)
    if (type !is MCFPPObjectType) {
        val declared = type.instanceFields.firstOrNull { it.identifier == name }
        val property = type.template.scope.getProperty(name)
        if (declared?.accessModifier != Member.AccessModifier.PUBLIC || property != null && property.accessor !is SimpleAccessor)
            unsupported(Fallback.OPTIONAL_OPERATOR, selection)
    }
    val source = location.place.field(name)
    val fieldType = register(field.type).typeId
    val origin = current
    val before = LinkedHashMap(knowledge)
    current = newBlock()
    val absent = current
    val earlyReturn = alternativeSyntax.returnExpression()
    val alternative = if (earlyReturn == null) {
        boundValue(expression(alternativeSyntax.additiveExpression())).also {
            if (it.type != fieldType && !(exploratory && it.type == any))
                unsupported(Fallback.OPTIONAL_OPERATOR, alternativeSyntax)
        }
    } else {
        if (!isStatementValue(node)) unsupported(Fallback.OPTIONAL_OPERATOR, node)
        returnValue(earlyReturn.expression())
        null
    }
    if (alternative is ValueRef.Constant && current === absent && absent.instructions.isEmpty()) {
        blocks.removeLast()
        current = origin
        val result = nextResult++
        val destination = memberResult(node, result, fieldType, runtime(base))
        instructions += Instruction.Elvis(result, source, alternative, destination)
        return ValueRef.Result(fieldType, result)
    }
    // Values evaluated earlier in a larger expression are local to their original block.
    if (initializerFields != null || !isStatementValue(node) || current !== absent)
        unsupported(Fallback.OPTIONAL_OPERATOR, node)
    val afterAbsent = knowledge
    knowledge = LinkedHashMap(before)
    val present = newBlock()
    origin.terminator = Terminator.PresenceBranch(source, fieldType, present.id, absent.id)
    if (earlyReturn != null) {
        current = present
        return read(Location(source), fieldType, null)
    }
    val nameKey = "\$elvis_${node.start.tokenIndex}"
    val destination = Symbol(declarationIds.getOrPut(-node.start.tokenIndex - 1, SymbolId::fresh),
        nameKey, fieldType, mutable = true).also { symbols[nameKey] = it }
    val merge = newBlock()
    current = present
    write(destination, read(Location(source), fieldType, null))
    jump(merge)
    current = absent
    write(destination, requireNotNull(alternative))
    jump(merge)
    current = merge
    knowledge = LinkedHashMap(before.mapValues { (id, fact) -> fact.join(afterAbsent[id] ?: fact) })
    runtimeSymbols.add(destination.id)
    return read(destination)
}

internal fun PrimitiveLowering.expression(node: ParserRuleContext): ValueRef {
    if (node is Parser.UnaryExpressionContext || node is Parser.NbtValueContext)
        integralLiteral(node)?.let { return ValueRef.Constant(it.type.typeId, it.value) }
    StructuredBindings.constant(node, function)?.let { bound ->
        bound.descriptors.values.forEach(::register)
        val type = register(bound.type)
        val constant = requireNotNull(bound.constant)
        return ValueRef.Constant(type.typeId, (constant as? CompilerValue.Typed)?.payload ?: constant)
    }
    return when (node) {
    is Parser.ExpressionContext -> node.lambdaCallExpression()?.let(::referenceLambdaCall)
        ?: expression(node.primary() ?: node.commonBinaryOperatorExpression())
    is Parser.CommonBinaryOperatorExpressionContext -> fold(node.conditionalOrExpression(), node.op)
    is Parser.ConditionalOrExpressionContext -> fold(node.conditionalAndExpression(), node.op)
    is Parser.ConditionalAndExpressionContext -> fold(node.equalityExpression(), node.op)
    is Parser.EqualityExpressionContext -> fold(node.relationalExpression(), node.op)
    is Parser.RelationalExpressionContext -> fold(node.elvisExpression(), node.op)
    is Parser.ElvisExpressionContext -> elvis(node)
    is Parser.AdditiveExpressionContext -> fold(node.multiplicativeExpression(), node.op)
    is Parser.MultiplicativeExpressionContext -> fold(node.castExpression(), node.op)
    is Parser.CastExpressionContext -> {
        val targetDescriptor = node.type()?.let(::type)
        val previous = expectedLiteral
        if (targetDescriptor is MCFPPDictType || targetDescriptor is MCFPPMapType)
            literalToken(node.unaryExpression())?.let { expectedLiteral = it to
                if (targetDescriptor is MCFPPMapType) mapRepresentation(targetDescriptor) else targetDescriptor }
        val source = try { expression(node.unaryExpression()) } finally { expectedLiteral = previous }
        if (targetDescriptor == null) source else {
            val target = targetDescriptor.typeId
            val nominal = nominalShape(targetDescriptor)
            if (!FloatProviders.enabled && target == float && boundValue(source).type in
                setOf(int, bool, MCFPPNBTType.Byte.typeId, MCFPPNBTType.Short.typeId)) unsupported(Fallback.UNSUPPORTED_CAST, node)
            if (target !in setOf(int, bool, float, MCFPPBaseType.Range.typeId, MCFPPNBTType.NBT.typeId) &&
                types[target] !is MCFPPTypeWithGeneric && TypeRelations.arrayElementType(target) == null && nominal == null
            ) unsupported(Fallback.UNSUPPORTED_CAST, node)
            val place = (source as? ValueRef.Result)?.let { origins[it.instruction] } ?: unsupported(Fallback.UNSUPPORTED_CAST, node)
            val sourceType = (source as? ValueRef.Result)?.let { sourceTypes[it.instruction] } ?: source.type
            if (nbt(target) && !nbt(sourceType)) unsupported(Fallback.UNSUPPORTED_CAST, node)
            // A fresh literal has no other aliases. Its proven NBT shape can be copied to a local.
            if (nominal != null && (!TemplateLiteralSupport.isCompoundLiteral(node.unaryExpression()) ||
                    types[sourceType]?.let { TypeRelations.isSubtype(it, targetDescriptor) } != true)
            ) unsupported(Fallback.UNSUPPORTED_CAST, node)
            if (sourceType != any) {
                val relation = top.mcfpp.type.TypeRelations.checkReinterpretation(types.getValue(sourceType), types.getValue(target))
                if (relation is top.mcfpp.type.ReinterpretationCompatibility.Result.Unproven)
                    warnings.add("Unproven reinterpretation: ${relation.reason}")
            }
            val result = nextResult++
            views.add(result)
            origins[result] = place
            locations[result] = locations.getValue((source as ValueRef.Result).instruction)
            sourceTypes[result] = target
            accessDeclarations[(source as ValueRef.Result).instruction]?.let { accessDeclarations[result] = it }
            if (source.instruction in accessRebindings) accessRebindings.add(result)
            runtimeResults.add(result)
            instructions += Instruction.View(result, ValueRef.TypedView(target, source, place, locations.getValue(result)))
            ValueRef.Result(target, result)
        }
    }
    is Parser.UnaryExpressionContext -> if (node.rightVarExpression() != null) expression(node.rightVarExpression()) else {
        val value = expression(node.unaryExpression())
        if (node.SUB() != null && value is ValueRef.Constant && value.value is CompilerValue.Integral &&
            value.type in setOf(int, MCFPPNBTType.Byte.typeId, MCFPPNBTType.Short.typeId, MCFPPNBTType.Long.typeId)) {
            val negated = when (value.type) {
                MCFPPNBTType.Byte.typeId -> (-value.value.value).toByte().toLong()
                MCFPPNBTType.Short.typeId -> (-value.value.value).toShort().toLong()
                MCFPPNBTType.Long.typeId -> -value.value.value
                else -> (-value.value.value.toInt()).toLong()
            }
            ValueRef.Constant(value.type, CompilerValue.Integral(negated))
        } else if (node.SUB() != null && value.type == MCFPPNBTType.Double.typeId &&
            value is ValueRef.Constant && value.value is CompilerValue.DoubleBits)
            ValueRef.Constant(value.type, CompilerValue.DoubleBits(value.value.bits xor Long.MIN_VALUE))
        else if (node.SUB() != null && value.type == float && value is ValueRef.Constant && value.value is CompilerValue.FloatBits)
            ValueRef.Constant(float, CompilerValue.FloatBits(value.value.bits xor Int.MIN_VALUE))
        else if (node.SUB() != null && boundValue(value).type == float)
            binary("*", ValueRef.Constant(float, CompilerValue.FloatBits((-1f).toRawBits())), value)
        else if (node.SUB() != null) binary("-", ValueRef.Constant(int, CompilerValue.Integral(0)), value)
        else binary("==", value, ValueRef.Constant(bool, CompilerValue.Bool(false)))
    }
    is Parser.RightVarExpressionContext -> expression(node.varWithSelector())
    is Parser.VarWithSelectorContext -> receiverField(node) ?: run {
        if (node.selector().any { it.SAFE_DOT() != null || it.EXCL().isNotEmpty() }) unsupported(Fallback.OPTIONAL_OPERATOR, node)
        if (initializerFields != null && node.selector().isNotEmpty()) unsupported(Fallback.MEMBER_ACCESS, node)
        val factory = staticFactory(node)
        val static = if (factory == null) staticMethod(node) else null
        val leading = factory?.let { (owner, syntax) -> call(syntax, owner) }
            ?: static?.let { (owner, syntax) -> call(syntax, staticOwner = owner) }
            ?: enumMember(node) ?: staticField(node)
        val value = leading ?: literalEntityReceiver(node) ?: expression(node.jvmAccessExpression())
        val selectors = if (leading == null) node.selector() else node.selector().drop(1)
        selectors.fold(value) { receiver, selector ->
            referenceRead(receiver, selector, selector.inlineLambda())?.let { return@fold it }
            if (selector.memberKeyword()?.text == "set" && types[receiver.type] is MCFPPReferenceType)
                return@fold member(receiver, KeywordMemberCalls.call(selector) ?: unsupported(Fallback.MEMBER_ACCESS, selector))
            val selected = selector.`var`() ?: unsupported(Fallback.MEMBER_ACCESS, selector)
            if (selected.functionCall() != null) member(receiver, selected.functionCall())
            else projection(receiver, selected.varWithSuffix() ?: unsupported(Fallback.MEMBER_ACCESS, selected))
        }
    }
    is Parser.JvmAccessExpressionContext -> expression(node.propertyOperator())
    is Parser.PropertyOperatorContext -> if (node.propertyOperatorExpression().isNotEmpty()) unsupported(Fallback.MEMBER_ACCESS, node) else expression(node.primary())
    is Parser.PrimaryContext -> when {
        node.THIS() != null -> read(receiver ?: unsupported(Fallback.MEMBER_ACCESS, node), node)
        node.inlineLambda() != null -> expression(node.inlineLambda())
        node.value() != null -> expression(node.value())
        node.`var`() != null -> expression(node.`var`())
        node.range() != null -> rangeValue(node.range())
        else -> unsupported(Fallback.UNSUPPORTED_CONSTRUCT, node)
    }
    is Parser.InlineLambdaContext -> {
        val entries = TemplateLiteralSupport.ambiguousObjectEntries(node) ?: unsupported(Fallback.TEMPLATE_LITERAL, node)
        objectLiteral(node, entries)
    }
    is Parser.VarContext -> when {
        node.bucketExpression() != null -> expression(node.bucketExpression().expression() ?: unsupported(Fallback.UNSUPPORTED_CONSTRUCT, node))
        node.varWithSuffix() != null -> expression(node.varWithSuffix())
        node.functionCall() != null -> call(node.functionCall())
        else -> unsupported(Fallback.UNSUPPORTED_CONSTRUCT, node)
    }
    is Parser.VarWithSuffixContext -> indexed(node)
    is Parser.ValueContext -> if (node.LineString() != null) ValueRef.Constant(MCFPPBaseType.String.typeId,
        CompilerValue.Text((Tag.toNBT(node.LineString().text) as StringTag).value))
        else expression(node.nbtValue() ?: unsupported(Fallback.UNSUPPORTED_CONSTRUCT, node))
    is Parser.NbtValueContext -> when {
        node.nbtByte() != null -> ValueRef.Constant(MCFPPNBTType.Byte.typeId, CompilerValue.Integral(node.nbtByte().text.toNBTByte().toLong()))
        node.nbtShort() != null -> ValueRef.Constant(MCFPPNBTType.Short.typeId, CompilerValue.Integral(node.nbtShort().text.toNBTShort().toLong()))
        node.nbtLong() != null -> ValueRef.Constant(MCFPPNBTType.Long.typeId, CompilerValue.Integral(node.nbtLong().text.toNBTLong()))
        node.nbtDouble() != null -> ValueRef.Constant(MCFPPNBTType.Double.typeId, CompilerValue.DoubleBits(node.nbtDouble().text.toNBTDouble().toRawBits()))
        node.nbtInt() != null -> ValueRef.Constant(int, CompilerValue.Integral(node.nbtInt().text.toIntOrNull()?.toLong()
            ?: unsupported(Fallback.UNSUPPORTED_CONSTRUCT, node)))
        node.nbtFloat() != null -> {
            register(MCFPPBaseType.Float)
            val value = node.nbtFloat().text.toNBTFloat()
            if (!value.isFinite()) invalid("Float values require finite input")
            ValueRef.Constant(float, CompilerValue.FloatBits(value.toRawBits()))
        }
        node.nbtBool() != null -> ValueRef.Constant(bool, CompilerValue.Bool(node.nbtBool().TRUE() != null))
        node.LineString() != null -> ValueRef.Constant(MCFPPBaseType.String.typeId, CompilerValue.Text((Tag.toNBT(node.LineString().text) as StringTag).value))
        node.nbtList() != null -> {
            val expected = expectedLiteral?.takeIf { it.first == node.start.tokenIndex }?.second
            val element = (expected as? MCFPPTypeWithGeneric)?.takeIf {
                it is MCFPPListType || it is MCFPPImmutableListType
            }?.generic?.single()
            val parts = node.nbtList().expression().mapIndexed { index, part ->
                val previous = expectedLiteral
                expectedLiteral = element?.let { literalToken(part)?.let { token -> token to it } }
                val value = try { expression(part) } finally { expectedLiteral = previous }
                PathSegment.Index(index) as PathSegment to boundValue(value)
            }.toMap()
            construct(node, parts, true)
        }
        node.nbtCompound() != null -> {
            val entries = try { TemplateLiteralSupport.compoundEntries(node.nbtCompound()) }
                catch (failure: DeclarationBinding.Failure) { invalid(failure.message.orEmpty()) }
            objectLiteral(node, entries)
        }
        node.nbtByteArray() != null -> array(node, MCFPPNBTType.ByteArray, node.nbtByteArray().nbtByte().map {
            integralLiteral(it)?.value?.value ?: unsupported(Fallback.UNSUPPORTED_CONSTRUCT, it)
        })
        node.nbtIntArray() != null -> array(node, MCFPPNBTType.IntArray, node.nbtIntArray().nbtInt().map {
            integralLiteral(it)?.value?.value ?: unsupported(Fallback.UNSUPPORTED_CONSTRUCT, it)
        })
        node.nbtLongArray() != null -> array(node, MCFPPNBTType.LongArray, node.nbtLongArray().nbtLong().map {
            integralLiteral(it)?.value?.value ?: unsupported(Fallback.UNSUPPORTED_CONSTRUCT, it)
        })
        else -> unsupported(Fallback.UNSUPPORTED_CONSTRUCT, node)
    }
    else -> unsupported(Fallback.UNSUPPORTED_CONSTRUCT, node)
    }
}
