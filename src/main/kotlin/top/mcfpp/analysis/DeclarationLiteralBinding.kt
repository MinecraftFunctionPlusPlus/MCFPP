package top.mcfpp.analysis

import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.library.syntax.Expression
import top.mcfpp.library.syntax.ScalarTypeLiteral
import top.mcfpp.model.function.*
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.type.*
import top.mcfpp.analysis.DeclarationBinding.Bound
import top.mcfpp.analysis.DeclarationBinding.Failure

/** Unsuffixed decimals denote doubles in type syntax and default to float in value syntax. */
internal fun contextualDecimalLiteral(syntax: ParseTree, expected: MCFPPType?): Bound? {
    fun hasDoubleLiteral(type: MCFPPType?): Boolean = when (type) {
        is MCFPPLiteralType -> type.primitive == MCFPPNBTType.Double
        is MCFPPUnionType -> type.types.any(::hasDoubleLiteral)
        else -> false
    }
    if (!hasDoubleLiteral(expected)) return null

    var node = syntax
    var negate = false
    while (node !is Parser.NbtFloatContext) {
        node = when {
            node is Parser.UnaryExpressionContext && node.SUB() != null && !negate -> {
                negate = true
                node.unaryExpression()
            }
            node is Parser.BucketExpressionContext -> node.expression() ?: return null
            node.childCount == 1 -> node.getChild(0)
            else -> return null
        }
    }
    val text = node.text
    if (text.endsWith('f', ignoreCase = true) || negate && text.startsWith('-')) return null
    val number = (if (negate) "-$text" else text).toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
    val target = checkNotNull(expected)
    val type = MCFPPNBTType.Double
    val payload = CompilerValue.DoubleBits(number.toRawBits())
    if (TypeCompositions.matchingLiteral(type, target) { payload } == null) return null
    val float = CompilerValue.FloatBits(number.toFloat().toRawBits())
    if (TypeRelations.resolveImplicitConversion(MCFPPBaseType.Float, target) != null ||
        TypeCompositions.matchingLiteral(MCFPPBaseType.Float, target) { float } != null) return null
    return Bound(type, CompilerValue.Typed(type.typeId, payload))
}

internal fun DeclarationBinding.compoundLiteralImpl(node: ParserRuleContext, expected: MCFPPType?): Bound =
    TemplateLiteralSupport.unwrapNbtLiteral(node)?.let { nbtLiteral(it, expected) }
        ?: TemplateLiteralSupport.unwrapAmbiguousObject(node)?.let { ambiguousObjectLiteral(it, expected) }
        ?: throw Failure("Expression is not an object literal")

internal fun DeclarationBinding.ambiguousObjectLiteralImpl(syntax: Parser.InlineLambdaContext, expected: MCFPPType?): Bound =
    preparationGuard(syntax) {
        val entries = TemplateLiteralSupport.ambiguousObjectEntries(syntax)
            ?: throw Failure("Expression is not an object shorthand literal")
        val target = if (expected is MCFPPUnionType)
            TemplateLiteralSupport.selectExpectedLiteralType(syntax, expected.types.toList()) { candidate ->
                try { ambiguousObjectLiteral(syntax, candidate); true } catch (_: Failure) { false }
            } ?: expected else expected
        val dictionary = target as? MCFPPDictType
        val shapeTarget = target?.let(TypeCompositions::objectShape)
        val members = entries.map { (name, expression) ->
            val fieldTarget = dictionary?.generic?.single() ?: shapeTarget?.fieldsByName?.get(name)?.type
            val raw = if (TemplateLiteralSupport.hasInactiveObjectParameter(syntax, name))
                variable(name, expression, ignoreStructured = true) else bind(expression, fieldTarget)
            val bound = if (dictionary != null) {
                val element = dictionary.generic.single()
                if (!acceptsLiteralInput(raw, element))
                    throw Failure("Dictionary value for '$name' expects '${element.typeName}', found '${raw.type.typeName}'")
                constrain(raw, element)
            } else contextualObjectField(raw, fieldTarget)
            name to bound
        }
        val type = when {
            target == MCFPPNBTType.NBT -> MCFPPNBTType.NBT
            dictionary != null -> dictionary
            else -> MCFPPObjectType(members.map { (name, bound) -> ObjectFieldContract(name, bound.type) })
        }
        if (target != null && TypeRelations.resolveImplicitConversion(type, target) == null)
            throw Failure("Object literal '${type.typeName}' does not satisfy '${target.typeName}'")
        val payload = if (members.all { it.second.constant != null })
            CompilerValue.Record(members.associate { it.first to it.second.constant!! }) else null
        val result = Bound(type, payload?.let { CompilerValue.Typed(type.typeId, it) },
            members.flatMap { it.second.dependencies }.toSet(),
            descriptors = members.flatMap { it.second.descriptors.entries }.associate { it.key to it.value } +
                members.associate { it.second.type.typeId to it.second.type } + mapOf(type.typeId to type))
        if (shapeTarget == null) result else constrain(result, checkNotNull(target))
    }

internal fun DeclarationBinding.range(context: Parser.RangeContext): Bound {
    val endpoints = linkedMapOf<String, Bound>()
    fun endpoint(name: String, node: Parser.Range1Context?) {
        if (node == null) return
        val bound = if (node.`var`() != null) bind(node.`var`()) else literal(node.value())
        if (bound.type != MCFPPBaseType.Int && bound.type != MCFPPBaseType.Float)
            throw Failure("Range endpoints require int or float")
        endpoints[name] = bound
    }
    endpoint("left", context.num1)
    endpoint("right", context.num2)
    val complete = endpoints.values.all { bound ->
        when (val payload = (bound.constant as? CompilerValue.Typed)?.payload) {
            is CompilerValue.Integral -> bound.type == MCFPPBaseType.Int
            is CompilerValue.FloatBits -> bound.type == MCFPPBaseType.Float && Float.fromBits(payload.bits).isFinite()
            else -> false
        }
    }
    return Bound(MCFPPBaseType.Range,
        if (complete) CompilerValue.Typed(MCFPPBaseType.Range.typeId,
            CompilerValue.Record(endpoints.mapValues { it.value.constant!! })) else null,
        endpoints.values.flatMap { it.dependencies }.toSet())
}

internal fun DeclarationBinding.literal(context: Parser.ValueContext, expected: MCFPPType? = null): Bound {
    context.nbtValue()?.nbtCompound()?.let(TemplateLiteralSupport::compoundEntries)
    StructuredBindings.constant(context, declarationFunction)?.let { return it }
    context.enumDefault()?.let { reference ->
        val syntax = TypeSyntaxResolver.parseSyntax(reference.text) ?: throw Failure("Invalid enum default '${reference.text}'")
        val literal = type(syntax) as? MCFPPLiteralType
        val enum = literal?.primitive as? MCFPPEnumType ?: throw Failure("Expected an enum member, found '${reference.text}'")
        val name = (literal.value as CompilerValue.Text).value
        if (top.mcfpp.antlr.EnumEvaluation.current.isDeferredMember(enum.enum, name))
            throw DeclarationBinding.DeferredEnumMember(name)
        val member = enum.enum.getMember(name) ?: throw Failure("Unknown enum member '${reference.text}'")
        return Bound(enum, enum.snapshot(member))
    }
    context.coordinate()?.let { coordinate ->
        val type = if (coordinate.coordinateDimension().size == 2) MCFPPBaseType.Pos2 else MCFPPBaseType.Pos3
        val dimensions = coordinate.coordinateDimension().map { dimension ->
            val text = dimension.text
            val prefix = text.take(1).takeIf { it == "~" || it == "^" }.orEmpty()
            val number = text.removePrefix(prefix).ifEmpty { "0" }
            val payload = when {
                dimension.nbtFloat() != null -> CompilerValue.FloatBits(number.trimEnd('f', 'F').toFloat().toRawBits())
                dimension.nbtDouble() != null -> CompilerValue.DoubleBits(number.trimEnd('d', 'D').toDouble().toRawBits())
                number.toLongOrNull() != null -> CompilerValue.Integral(number.toLong())
                else -> CompilerValue.FloatBits(number.toFloat().toRawBits())
            }
            CompilerValue.Typed(MCFPPPrivateType.MCFPPCoordinateDimension.typeId,
                CompilerValue.Sequence(listOf(CompilerValue.Text(prefix), payload)))
        }
        return Bound(type, CompilerValue.Typed(type.typeId, CompilerValue.Sequence(dimensions)))
    }
    if (context.TargetSelector() != null) {
        val selector = top.mcfpp.lib.EntitySelector(context.TargetSelector().text[1])
        val type = MCFPPEntityType(selector.getLimit().takeUnless { it == Int.MAX_VALUE },
            selector.getType().takeUnless { it.isEmpty() }?.map { if (it.value) "!${it.key}" else it.key.toString() })
        val expression = top.mcfpp.lib.SelectorExpression(selector.selectorType, emptyList())
        return Bound(type, expression.snapshot(type.typeId), entityFacts = selector.facts())
    }
    if (context.NULL() != null) return Bound(MCFPPPrivateType.Null, CompilerValue.Typed(MCFPPPrivateType.Null.typeId, CompilerValue.NullValue))
    context.LineString()?.let {
        val text = ScalarTypeLiteral.decodeString(it.symbol)
        return Bound(MCFPPBaseType.String, CompilerValue.Typed(MCFPPBaseType.String.typeId, CompilerValue.Text(text)))
    }
    context.multiLineStringLiteral()?.let { literal ->
        val parts = literal.multiLineStringContent()
        val expressions = parts.mapNotNull { it.multiLineStringExpression()?.expression() }
        if (expressions.isNotEmpty()) {
            val dependencies = expressions.flatMapTo(linkedSetOf()) { bind(it).dependencies }
            return Bound(MCFPPBaseType.JsonText, dependencies = dependencies)
        }
        val text = parts.joinToString("") { it.text } + literal.TRIPLE_QUOTE_CLOSE()?.text?.drop(3).orEmpty()
        return Bound(MCFPPBaseType.String, CompilerValue.Typed(MCFPPBaseType.String.typeId, CompilerValue.Text(text)))
    }
    return nbtLiteral(context.nbtValue(), expected)
}

internal fun DeclarationBinding.nbtLiteralImpl(value: Parser.NbtValueContext, expected: MCFPPType? = null): Bound {
    value.nbtCompound()?.let(TemplateLiteralSupport::compoundEntries)
    StructuredBindings.constant(value, declarationFunction)?.let { return it }
    integralLiteral(value)?.let { return it }
    contextualDecimalLiteral(value, expected)?.let { return it }
    if (value.nbtCompound() != null) {
        val target = when (expected) {
            is MCFPPUnionType -> TemplateLiteralSupport.resolveCompoundUnionTarget(expected) { candidate ->
                try { nbtLiteral(value, candidate); true } catch (_: Failure) { false }
            }
            else -> expected
        }
        if (target != null && TemplateLiteralSupport.isTemplateLiteralType(target)) {
            if (preparation != null) unsupported(value, "Template literal binding requires source preparation")
            return bindTemplateCompound(value.nbtCompound(), target as MCFPPDataTemplateType)
        }
        val expectedDict = target as? MCFPPDictType
        val expectedShape = target?.let(TypeCompositions::objectShape)
        val members = TemplateLiteralSupport.compoundEntries(value.nbtCompound()).map { (key, entry) ->
            val fieldTarget = expectedDict?.generic?.single() ?: expectedShape?.fieldsByName?.get(key)?.type
            val raw = entry.expression()?.let { bind(it, fieldTarget) } ?: variable(key, entry)
            val constrained = if (expectedDict != null) {
                val elem = expectedDict.generic.single()
                if (!acceptsLiteralInput(raw, elem))
                    throw Failure("Dictionary value for '$key' expects '${elem.typeName}', found '${raw.type.typeName}'")
                constrain(raw, elem)
            } else contextualObjectField(raw, fieldTarget)
            key to constrained
        }
        val type = when {
            target == MCFPPNBTType.NBT -> MCFPPNBTType.NBT
            expectedDict != null -> expectedDict
            else -> MCFPPObjectType(members.map { (name, bound) -> ObjectFieldContract(name, bound.type) })
        }
        val payload = if (members.all { it.second.constant != null })
            CompilerValue.Record(members.associate { it.first to it.second.constant!! }) else null
        val result = Bound(type, payload?.let { CompilerValue.Typed(type.typeId, it) },
            members.flatMap { it.second.dependencies }.toSet(),
            descriptors = members.flatMap { it.second.descriptors.entries }.associate { it.key to it.value } +
                members.associate { it.second.type.typeId to it.second.type } + mapOf(type.typeId to type))
        if (expectedShape != null) {
            val shapeTarget = checkNotNull(target)
            if (!TypeRelations.isSubtype(type, shapeTarget))
                throw Failure("Object literal '${type.typeName}' does not satisfy '${shapeTarget.typeName}'")
            return constrain(result, shapeTarget)
        }
        return result
    }
    if (value.nbtList() != null) {
        val target = when (expected) {
            is MCFPPUnionType -> TemplateLiteralSupport.resolveListUnionTarget(expected)
            else -> expected
        }
        val expectedList = target?.takeIf { it is MCFPPListType || it is MCFPPImmutableListType }
        val vector = vectorRepresentation(target)
        val expressions = value.nbtList().expression()
        if (vector != null && expressions.size != vector.dimension)
            throw Failure("${target?.typeName} requires ${vector.dimension} components")
        val elemTarget = vector?.componentType ?: (expectedList as? MCFPPTypeWithGeneric)?.generic?.single()
        val elements = expressions.map { expr ->
            val raw = bind(expr, elemTarget)
            if (elemTarget != null) {
                if (!acceptsLiteralInput(raw, elemTarget) && !(vector?.floating == true &&
                        TypeCompositions.runtimeBase(raw.type) == MCFPPBaseType.Int))
                    throw Failure("List element expects '${elemTarget.typeName}', found '${raw.type.typeName}'")
                constrain(raw, elemTarget)
            } else raw
        }
        val type = if (vector != null) requireNotNull(target) else expectedList ?: MCFPPListType(common(elements))
        val payload = if (elements.all { it.constant != null })
            CompilerValue.Sequence(elements.map { it.constant!! }) else null
        return Bound(type, payload?.let { CompilerValue.Typed(type.typeId, it) },
            elements.flatMap { it.dependencies }.toSet(),
            descriptors = elements.flatMap { it.descriptors.entries }.associate { it.key to it.value } +
                mapOf(type.typeId to type))
    }
    val type = when {
        value.nbtBool() != null -> MCFPPBaseType.Bool
        value.nbtInt() != null -> MCFPPBaseType.Int
        value.nbtFloat() != null -> MCFPPBaseType.Float
        value.nbtDouble() != null -> MCFPPNBTType.Double
        value.nbtByte() != null -> MCFPPNBTType.Byte
        value.nbtShort() != null -> MCFPPNBTType.Short
        value.nbtLong() != null -> MCFPPNBTType.Long
        value.LineString() != null -> MCFPPBaseType.String
        value.nbtByteArray() != null -> MCFPPNBTType.ByteArray
        value.nbtIntArray() != null -> MCFPPNBTType.IntArray
        value.nbtLongArray() != null -> MCFPPNBTType.LongArray
        else -> MCFPPNBTType.NBT
    }
    val payload = when {
        value.nbtBool() != null -> CompilerValue.Bool(value.text == "true")
        value.nbtInt() != null -> CompilerValue.Integral(value.text.toLong())
        value.nbtByte() != null || value.nbtShort() != null || value.nbtLong() != null -> CompilerValue.Integral(value.text.dropLast(1).toLong())
        value.nbtFloat() != null -> CompilerValue.FloatBits(value.text.trimEnd('f', 'F').toFloat().toRawBits())
        value.nbtDouble() != null -> CompilerValue.DoubleBits(value.text.trimEnd('d', 'D').toDouble().toRawBits())
        value.LineString() != null -> CompilerValue.Text(ScalarTypeLiteral.decodeString(value.LineString().symbol))
        value.nbtByteArray() != null || value.nbtIntArray() != null || value.nbtLongArray() != null -> {
            val tag = Tag.toNBT(value.text)
            val elements: List<Long> = when (tag) {
                is top.mcfpp.nbt.tags.collection.ByteArrayTag -> tag.value.map { it.toLong() }
                is top.mcfpp.nbt.tags.collection.IntArrayTag -> tag.value.map { it.toLong() }
                is top.mcfpp.nbt.tags.collection.LongArrayTag -> tag.value.toList()
                else -> throw Failure("Invalid closed NBT array")
            }
            val element = TypeRelations.arrayElementType(type.typeId)!!
            CompilerValue.Sequence(elements.map { CompilerValue.Typed(element.typeId, CompilerValue.Integral(it)) })
        }
        else -> null
    }
    if (preparation != null && (type == MCFPPBaseType.Int && payload is CompilerValue.Integral &&
            payload.value !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() ||
            payload is CompilerValue.FloatBits && !Float.fromBits(payload.bits).isFinite() ||
            payload is CompilerValue.DoubleBits && !Double.fromBits(payload.bits).isFinite()))
        unsupported(value, "Numeric value is outside its finite declared representation")
    return Bound(type, payload?.let { CompilerValue.Typed(type.typeId, it) })
}

private fun DeclarationBinding.bindTemplateCompound(compound: Parser.NbtCompoundContext, templateType: MCFPPDataTemplateType): Bound {
    templateType.tryResolve()
    val targetTemplate = templateType.template
    val instanceFields = templateType.instanceFields
    val fieldsByName = instanceFields.associateBy { it.identifier }
    val supplied = linkedMapOf<String, Bound>()
    for ((key, entry) in TemplateLiteralSupport.compoundEntries(compound)) {
        val declared = fieldsByName[key]
        val raw = entry.expression()?.let { bind(it, declared?.type) } ?: variable(key, entry)
        TypeUsage.ordinaryDiagnostic(raw.type, raw.constant)?.let { throw Failure(it) }
        supplied[key] = contextualObjectField(raw, declared?.type)
    }
    val shape = MCFPPObjectType(supplied.map { (name, bound) -> ObjectFieldContract(name, bound.type) })
    if (!TypeRelations.isSubtype(shape, templateType)) {
        val contracts = TypeCompositions.objectShape(templateType)?.fields.orEmpty()
        for (field in contracts) {
            val provided = supplied[field.name]
            if (provided == null && !field.optional)
                throw Failure("Missing required field '${field.name}' for template '${targetTemplate.namespaceID}'")
            if (provided != null && !TypeRelations.isSubtype(provided.type, field.type))
                throw Failure("Field '${field.name}' of '${targetTemplate.namespaceID}' expects '${field.type.typeName}', found '${provided.type.typeName}'")
        }
        throw Failure("Object literal '${shape.typeName}' does not satisfy '${templateType.typeName}'")
    }
    val recordFields = linkedMapOf<String, CompilerValue>()
    val dependencies = linkedSetOf<String>()
    val descriptors = linkedMapOf<TypeId, MCFPPType>(templateType.typeId to templateType, shape.typeId to shape)
    var allConstant = true
    for ((key, bound) in supplied) {
        dependencies.addAll(bound.dependencies)
        descriptors.putAll(bound.descriptors)
        descriptors[bound.type.typeId] = bound.type
        val constant = bound.constant
        if (constant == null) allConstant = false else recordFields[key] = constant
    }
    val snapshot = if (allConstant) CompilerValue.Typed(templateType.typeId, CompilerValue.Record(recordFields)) else null
    return Bound(templateType, snapshot, dependencies, descriptors = descriptors)
}

/** A known entry keeps its singleton contract until a mutable destination widens it. */
private fun DeclarationBinding.contextualObjectField(bound: Bound, target: MCFPPType?): Bound {
    val precise = objectFieldValue(bound)
    if (target == null || TypeRelations.isSubtype(precise.type, target)) return precise
    return if (TypeRelations.resolveImplicitConversion(bound.type, target) != null)
        objectFieldValue(constrain(bound, target)) else precise
}

private fun DeclarationBinding.objectFieldValue(bound: Bound): Bound {
    if (bound.type == MCFPPPrivateType.Void) throw Failure("A void expression cannot initialize an object field")
    if (bound.type == MCFPPPrivateType.Null) throw Failure("Object fields cannot contain null; omit an optional field instead")
    if (bound.type is MCFPPLiteralType) return bound
    val constant = bound.literalConstant ?: return bound
    val literal = ConstantBinding.literalType(bound.type, constant) ?: return bound
    return bound.copy(type = literal, constant = CompilerValue.Typed(literal.typeId, literal.value),
        descriptors = bound.descriptors + (literal.typeId to literal) + (bound.type.typeId to bound.type))
}

private fun acceptsLiteralInput(value: Bound, target: MCFPPType): Boolean =
    TypeRelations.resolveImplicitConversion(value.type, target) != null ||
        TypeCompositions.matchingLiteral(value.type, target) { value.literalConstant } != null

private fun DeclarationBinding.common(values: List<Bound>, empty: MCFPPType = MCFPPPrivateType.Wildcard): MCFPPType {
    val types = values.map { it.type }.distinctBy { it.typeId }
    return when (types.size) { 0 -> empty; 1 -> types.single(); else -> MCFPPUnionType(*types.toTypedArray()) }
}
