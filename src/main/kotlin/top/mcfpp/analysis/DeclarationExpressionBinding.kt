package top.mcfpp.analysis

import top.mcfpp.library.syntax.canonicalName
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.core.lang.context.ContextCallbacks
import top.mcfpp.model.function.*
import top.mcfpp.type.*
import top.mcfpp.analysis.DeclarationBinding.Bound
import top.mcfpp.analysis.DeclarationBinding.Failure

internal fun DeclarationBinding.integralLiteral(node: ParserRuleContext): Bound? = when (val parsed = IntegralLiteralSyntax.parse(node)) {
    is IntegralLiteralSyntax.Result.Value -> Bound(parsed.type, CompilerValue.Typed(parsed.type.typeId, parsed.value))
    is IntegralLiteralSyntax.Result.Invalid -> if (preparation != null) unsupported(node, parsed.diagnostic)
        else throw Failure(parsed.diagnostic)
    null -> null
}

internal fun DeclarationBinding.bind(node: ParseTree, expected: MCFPPType?): Bound = when (node) {
    is Parser.ElvisExpressionContext -> {
        var result = bind(node.additiveExpression(), expected)
        if (node.elvisOperand().isNotEmpty() && result.type == MCFPPPrivateType.Null)
            throw Failure("null is only allowed for field deletion and existence checks")
        for (operand in node.elvisOperand()) {
            if (operand.returnExpression() != null) {
                operand.returnExpression().expression()?.let { bind(it, declarationFunction?.returnType) }
            } else {
                val right = bind(operand.additiveExpression(), expected ?: result.type)
                if (right.type == MCFPPPrivateType.Null)
                    throw Failure("null is only allowed for field deletion and existence checks; ?: null is not supported")
                if (expected != null && (TypeRelations.resolveImplicitConversion(result.type, expected) == null ||
                        TypeRelations.resolveImplicitConversion(right.type, expected) == null))
                    throw Failure("Elvis operands must be assignable to '${expected.typeName}'")
                result = Bound(expected ?: OptionalExpressions.resultType(result.type, right.type),
                    dependencies = result.dependencies + right.dependencies,
                    descriptors = result.descriptors + right.descriptors)
            }
        }
        result
    }
    is Parser.InlineLambdaContext -> bindInlineLambda(node, expected)
    is Parser.ExpressionContext -> node.lambdaCallExpression()?.let { bindLambdaCall(it, expected) }
        ?: bind(node.commonBinaryOperatorExpression(), expected)
    is Parser.CastExpressionContext -> if (node.type() != null) {
        val source = bind(node.unaryExpression())
        val target = type(node.type())
        if (preparation != null && source.type.typeId != target.typeId)
            unsupported(node, "Readonly reinterpretation requires prepared conversion facts")
        val snapshot = source.constant?.let { frozen ->
            var represented = frozen
            while (represented is CompilerValue.Typed && represented.payload is CompilerValue.Typed &&
                represented.type in setOf(MCFPPBaseType.Any.typeId, MCFPPBaseType.Object.typeId)) represented = represented.payload
            if (represented is CompilerValue.Typed && represented.type == target.typeId) represented
            else if (TypeRelations.checkReinterpretation(source.type, target) is ReinterpretationCompatibility.Result.Compatible &&
                source.type !in setOf(MCFPPBaseType.Any, MCFPPBaseType.Object) || StorageAccess.constantLayoutMatches(represented, target))
                CompilerValue.Typed(target.typeId, if (represented is CompilerValue.Typed) represented.payload else represented)
            else null
        }
        Bound(target, snapshot, source.dependencies + dependencies(node.type()), node.type().text, source.descriptors,
            literalIdentity = source.literalIdentity)
    } else bind(node.unaryExpression(), expected)
    is Parser.UnaryExpressionContext -> integralLiteral(node) ?: contextualDecimalLiteral(node, expected)
        ?: node.rightVarExpression()?.let { bind(it, expected) }
        ?: bind(node.unaryExpression()).let {
        val operation = if (node.EXCL() != null) "!" else "-"
        val operandType = TypeCompositions.runtimeBase(it.type)
        if (operandType == null || (operandType != it.type || operandType is MCFPPVectorType) &&
            TypeRelations.resolveUnaryOperator(operation, it.type.typeId) == null)
            throw Failure("No declared unary operator '$operation' for '${it.type}'")
        val value = primitivePayload(it.constant)
        val type = if (node.EXCL() != null) MCFPPBaseType.Bool else operandType
        if (node.SUB() != null && (value is CompilerValue.FloatBits || value is CompilerValue.DoubleBits)) {
            val negated = when (value) {
                is CompilerValue.FloatBits -> CompilerValue.FloatBits(value.bits xor Int.MIN_VALUE)
                is CompilerValue.DoubleBits -> CompilerValue.DoubleBits(value.bits xor Long.MIN_VALUE)
            }
            return@let it.copy(type = type, constant = CompilerValue.Typed(type.typeId, negated))
        }
        if (preparation != null) {
            val operator = if (node.EXCL() != null) top.mcfpp.mni.api.UnaryOperator.NOT else top.mcfpp.mni.api.UnaryOperator.NEGATE
            val result = top.mcfpp.mni.expand.SourceConstantFacts.compilerUnary(operator, it.constant)
            return@let Bound(type, result?.let { value -> CompilerValue.Typed(type.typeId, value) }, it.dependencies,
                descriptors = it.descriptors, literalIdentity = it.literalIdentity)
        }
        val constant = when {
            node.EXCL() != null && value is CompilerValue.Bool -> CompilerValue.Bool(!value.value)
            node.EXCL() == null && operandType == MCFPPBaseType.Int && value is CompilerValue.Integral -> CompilerValue.Integral((-value.value.toInt()).toLong())
            else -> null
        }
        Bound(type, constant?.let { payload -> CompilerValue.Typed(type.typeId, payload) }, it.dependencies,
            literalIdentity = it.literalIdentity)
    }
    is Parser.VarWithSelectorContext -> {
        if (preparation != null && node.jvmAccessExpression().propertyOperator().propertyOperatorExpression().isNotEmpty())
            unsupported(node, "Property operators cannot supply readonly facts")
        var result = bind(node.jvmAccessExpression().propertyOperator().primary(),
            if (node.selector().isEmpty()) expected else null)
        for ((index, selector) in node.selector().withIndex()) {
            if (selector.EXCL().isNotEmpty()) {
                for (suffix in selector.identifierSuffix()) {
                    val element = (result.type as? MCFPPTypeWithGeneric)?.generic?.singleOrNull()
                        ?: TypeRelations.arrayElementType(result.type.typeId)
                        ?: throw Failure("Declaration type '${result.type}' cannot be indexed")
                    suffix.expression()?.let(::bind)
                    result = Bound(element, dependencies = result.dependencies)
                }
                continue
            }
            val variable = selector.`var`()
            if (top.mcfpp.core.lang.pool.PoolCallbacks.selector(result.type, selector) != null) {
                result = bindSelector(result, selector)
                continue
            }
            val context = ContextCallbacks.selector(selector, receiver = result.type)
            if (context != null) {
                result = Bound(contextPlan(result.type, context, result.entityFacts).result)
                continue
            }
            val expectedSelection = expected.takeIf { index == node.selector().lastIndex }
            val macro = memberMacroType(result.type, selector, expectedResult = expectedSelection)
            if (macro != null) {
                result = Bound(macro)
                continue
            }
            val collection = top.mcfpp.analysis.lambda.LambdaCollections.selector(selector)?.copy(expectedResult = expectedSelection)
            if (collection != null && top.mcfpp.analysis.lambda.LambdaCollections.supports(result.type, collection.name)) {
                result = Bound(collectionPlan(result.type, collection).result)
                continue
            }
            if (variable == null) {
                result = bindSelector(result, selector)
                continue
            }
            val name = variable.varWithSuffix()?.takeIf { it.identifierSuffix().isEmpty() }?.Identifier()?.canonicalName
            if (index == node.selector().lastIndex && expected is MCFPPFunctionType && name != null &&
                top.mcfpp.analysis.lambda.LambdaMemberReference.hasMethod(result.type, name)) {
                top.mcfpp.analysis.lambda.LambdaMemberReference.resolve(result.type, name, expected, selector, function)
                result = Bound(expected)
            } else result = member(result, variable, expected.takeIf { index == node.selector().lastIndex })
        }
        result
    }
    is Parser.PrimaryContext -> when {
        expected is MCFPPFunctionType && expected.parameters.isEmpty() && expected.result == MCFPPPrivateType.Void &&
            node.value()?.nbtValue()?.nbtCompound()?.text == "{}" -> Bound(expected)
        node.inlineLambda() != null -> bindInlineLambda(checkNotNull(node.inlineLambda()), expected)
        node.`var`()?.varWithSuffix() != null && expected is MCFPPFunctionType ->
            bindFunctionReference(checkNotNull(node.`var`()), expected)
        node.THIS() != null -> {
            if (declarationFunction is TemplateFactory)
                throw Failure("Factory has no implicit 'this'; declare an ordinary parameter")
            preparation?.receiver(node) ?: values["this"]
                ?: declarationFunction?.let { lookupVariable("this") }?.let { Bound(it.type, entityFacts = entityFacts(it)) }
                ?: Bound(template?.getType()?.let { if (function.isEntityMember) MCFPPEntityRefType(it) else it }
                    ?: throw Failure("'this' requires a declaration owner"))
        }
        node.SUPER() != null -> throw Failure("'super' is unavailable: template functions are receiver functions")
        node.type() != null -> {
            val type = type(node.type())
            Bound(MCFPPConcreteType.Type, CompilerValue.Typed(MCFPPConcreteType.Type.typeId, CompilerValue.TypeValue(type.typeId)), dependencies(node.type()), descriptors = mapOf(type.typeId to type))
        }
        node.range() != null -> range(node.range())
        node.value() != null -> literal(node.value(), expected)
        else -> bind(node.`var`(), expected)
    }
    is Parser.VarContext -> when {
        node.functionCall() != null -> call(node.functionCall(), expectedResult = expected)
        node.bucketExpression() != null -> node.bucketExpression().expression()?.let { bind(it, expected) }
            ?: throw Failure("An empty expression cannot initialize a declaration")
        else -> {
            val suffixNode = node.varWithSuffix()
            val enumTarget = expected as? MCFPPEnumType
            if (enumTarget != null && suffixNode.identifierSuffix().isEmpty()) {
                val memberName = suffixNode.Identifier().canonicalName
                val enumMember = try { variable(memberName, node) } catch (_: Failure) { null }
                if (enumMember != null) suffix(enumMember, suffixNode)
                else enumTarget.enum.getMember(memberName)?.let { member ->
                    Bound(enumTarget, enumTarget.snapshot(member))
                } ?: suffix(variable(memberName, node), suffixNode)
            } else suffix(variable(suffixNode.Identifier().canonicalName, node), suffixNode)
        }
    }
    is Parser.RightVarExpressionContext -> bind(node.varWithSelector(), expected)
    else -> {
        val children = (0 until node.childCount).map(node::getChild).filterIsInstance<ParserRuleContext>()
        if (children.isEmpty()) throw Failure("Cannot bind declaration expression '${node.text}'")
        if (children.size == 1) bind(children.single(), expected)
        else if (node is Parser.EqualityExpressionContext && children.size == 2) {
            val left = bind(children.first())
            binary(node, listOf(left, bind(children.last(), TypeCompositions.runtimeBase(left.type) as? MCFPPEnumType)))
        } else binary(node, children.map(::bind))
    }
}

/** Optional source spelling is not authoritative; debug type text must not emit diagnostics. */
internal fun DeclarationBinding.sourceTypeBody(text: String): Parser.TypeBodyContext? =
    TypeSyntaxResolver.parseSyntax(text)?.typeBody()

internal fun DeclarationBinding.suffix(value: Bound, node: Parser.VarWithSuffixContext): Bound {
    if (preparation != null && node.identifierSuffix().isNotEmpty())
        unsupported(node, "Indexing requires prepared source location facts")
    var result = value
    for (index in node.identifierSuffix()) {
        val keyBinding = index.expression()?.let(::bind)
        val key = keyBinding?.constant?.let { if (it is CompilerValue.Typed) it.payload else it }
        val payload = (result.constant as? CompilerValue.Typed)?.payload
        val constant = when {
            payload is CompilerValue.Sequence && key is CompilerValue.Integral -> {
                val index = key.value.toInt()
                val offset = if (index < 0 && result.type is MCFPPVectorType && top.mcfpp.command.FloatProviders.enabled)
                    payload.elements.size + index else index
                payload.elements.getOrNull(offset)
            }
            payload is CompilerValue.Record && key is CompilerValue.Text -> payload.fields[key.value]
            else -> null
        }
        val source = result.declaredTypeText?.let(::sourceTypeBody)?.let { body ->
            if (body.LIST() != null || body.DICT() != null || body.MAP() != null || body.IMMUTABLE_LIST() != null) body.type()?.text else null
        }
        result = when (val type = result.type) {
            is MCFPPNBTRefType, is MCFPPNBTViewType -> {
                val projection = top.mcfpp.core.lang.ref.NbtSchemaResolver.index(type)
                    ?: throw Failure("NBT address '$type' cannot be indexed")
                if (keyBinding == null || keyBinding.type != projection.keyType)
                    throw Failure("NBT address '$type' requires a '${projection.keyType}' index")
                Bound(MCFPPNBTRefType(projection.valueType), dependencies = result.dependencies + keyBinding.dependencies)
            }
            is top.mcfpp.type.MCFPPVectorType -> {
                val offset = (key as? CompilerValue.Integral)?.value
                val modern = top.mcfpp.command.FloatProviders.enabled
                val first = if (modern) -type.dimension.toLong() else 0L
                if (keyBinding?.type != MCFPPBaseType.Int || offset == null && !modern ||
                    offset != null && offset !in first until type.dimension.toLong())
                    throw Failure("Vector index requires an int within its declared dimension")
                Bound(type.componentType, dependencies = result.dependencies + keyBinding.dependencies)
            }
            is MCFPPListType -> Bound(type.generic.single(), dependencies = result.dependencies)
            is MCFPPImmutableListType -> Bound(type.generic.single(), dependencies = result.dependencies)
            is MCFPPDictType -> Bound(type.generic.single(), dependencies = result.dependencies)
            is MCFPPMapType -> Bound(type.generic.single(), dependencies = result.dependencies)
            else -> TypeRelations.arrayElementType(type.typeId)?.let { Bound(it, dependencies = result.dependencies) }
                ?: throw Failure("Declaration type '${result.type}' cannot be indexed")
        }.copy(constant = constant, declaredTypeText = source, descriptors = result.descriptors,
            literalIdentity = result.literalIdentity && keyBinding?.literalIdentity == true)
    }
    return result
}

private fun DeclarationBinding.binary(node: ParseTree, operands: List<Bound>): Bound {
    val operators = (0 until node.childCount).map(node::getChild).filter { it !is ParserRuleContext }
        .map { it.text }.filter { it !in setOf("\n", "\r\n") }
    var result = operands.first()
    for ((index, next) in operands.drop(1).withIndex()) {
        val operation = operators.getOrNull(index) ?: throw Failure("Cannot bind binary declaration expression '${node.text}'")
        val leftType = TypeCompositions.runtimeBase(result.type)
        val rightType = TypeCompositions.runtimeBase(next.type)
        val enumEquality = leftType is MCFPPEnumType && leftType == rightType && operation in setOf("==", "!=")
        val resolved = TypeRelations.resolveScoreOperator(operation, result.type.typeId, next.type.typeId)
            ?: TypeRelations.resolveOperator(operation, result.type.typeId, next.type.typeId)
        val presenceTest = operation in setOf("==", "!=") &&
            (result.optionalField && next.type == MCFPPPrivateType.Null ||
                next.optionalField && result.type == MCFPPPrivateType.Null)
        val type = when {
            enumEquality || presenceTest -> MCFPPBaseType.Bool
            resolved != null -> checkNotNull(MCFPPType.resolveTypeId(resolved))
            operation == "|" && result.type == MCFPPConcreteType.Type && next.type == MCFPPConcreteType.Type -> MCFPPConcreteType.Type
            else -> {
                if (preparation != null) unsupported(node as ParserRuleContext, "Operator requires prepared declaration facts")
                val selected = leftType?.instanceData?.getOperator(operation, rightType ?: next.type)?.candidate
                    ?.takeIf { rightType != null }
                    ?: throw Failure("No declared operator '$operation' for '${result.type}' and '${next.type}'")
                selected.returnType
            }
        }
        val left = primitivePayload(result.constant)
        val right = primitivePayload(next.constant)
        val descriptors = (result.descriptors + next.descriptors).toMutableMap()
        val constant = if (enumEquality) {
            val enum = leftType as MCFPPEnumType
            val a = enum.member(left)
            val b = enum.member(right)
            if (a == null || b == null) null else CompilerValue.Bool((a.value == b.value) == (operation == "=="))
        } else if (TypeRelations.isHeterogeneousUnionEquality(operation, result.type.typeId, next.type.typeId)) {
            val a = result.constant?.let { StorageAccess.snapshotTag(it, result.type.typeId, descriptors) }
            val b = next.constant?.let { StorageAccess.snapshotTag(it, next.type.typeId, descriptors) }
            if (a == null || b == null) null else CompilerValue.Bool((a == b) == (operation == "=="))
        } else if (preparation != null && operation != "|") {
            top.mcfpp.mni.expand.SourceConstantFacts.compilerBinary(operation, type.typeId, result.constant, next.constant)
        } else if (left != null && right != null) {
            if (operation == "|" && left is CompilerValue.TypeValue && right is CompilerValue.TypeValue) {
                val a = descriptors[left.id] ?: if (preparation == null) MCFPPType.resolveTypeId(left.id) else null
                val b = descriptors[right.id] ?: if (preparation == null) MCFPPType.resolveTypeId(right.id) else null
                if (a == null || b == null) throw Failure("Unknown readonly type")
                val union = if (preparation == null && top.mcfpp.Project.shouldDeferTypeCompositions)
                    TypeCompositions.deferUnion(listOf(a, b)) else TypeCompositions.union(a, b)
                descriptors[union.typeId] = union
                CompilerValue.TypeValue(union.typeId)
            } else if (leftType == MCFPPBaseType.String && rightType == MCFPPBaseType.String &&
                left is CompilerValue.Text && right is CompilerValue.Text) when (operation) {
                "+" -> CompilerValue.Text(left.value + right.value)
                "==" -> CompilerValue.Bool(left.value == right.value)
                "!=" -> CompilerValue.Bool(left.value != right.value)
                else -> null
            }
            else if (leftType == MCFPPBaseType.Int && rightType == MCFPPBaseType.Int ||
                leftType == MCFPPBaseType.Bool && rightType == MCFPPBaseType.Bool ||
                leftType in setOf(MCFPPBaseType.Int, MCFPPBaseType.Float) &&
                rightType in setOf(MCFPPBaseType.Int, MCFPPBaseType.Float) &&
                (leftType == MCFPPBaseType.Float || rightType == MCFPPBaseType.Float)) {
                val floating = leftType == MCFPPBaseType.Float || rightType == MCFPPBaseType.Float
                if (!floating && operation in setOf("/", "%") &&
                    right is CompilerValue.Integral && right.value == 0L)
                    throw Failure("Integer division requires a nonzero divisor")
                fun promoted(value: CompilerValue) = if (floating && value is CompilerValue.Integral)
                    CompilerValue.FloatBits(value.value.toInt().toFloat().toRawBits()) else value
                PrimitiveEvaluation.binary(operation, promoted(left), promoted(right))
            } else null
        } else null
        result = Bound(type, constant?.let { CompilerValue.Typed(type.typeId, it) }, result.dependencies + next.dependencies,
            descriptors = descriptors, literalIdentity = result.literalIdentity && next.literalIdentity)
    }
    return result
}

private tailrec fun primitivePayload(value: CompilerValue?): CompilerValue? =
    if (value is CompilerValue.Typed) primitivePayload(value.payload) else value
