package top.mcfpp.analysis

import top.mcfpp.library.syntax.lookupName
import top.mcfpp.library.syntax.canonicalName
import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.Project
import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.analysis.PrimitiveLowering.MapDestination
import top.mcfpp.analysis.PrimitiveTypes.any
import top.mcfpp.analysis.PrimitiveTypes.bool
import top.mcfpp.analysis.PrimitiveTypes.int
import top.mcfpp.analysis.PrimitiveTypes.supportedType
import top.mcfpp.analysis.PrimitiveTypes.types
import top.mcfpp.antlr.KeywordMemberCalls
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.core.lang.Var
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.GenericDataTemplate
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.function.ParameterMatcher
import top.mcfpp.model.property.SimpleAccessor
import top.mcfpp.model.property.SimpleMutator
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.*

internal fun PrimitiveLowering.indexed(node: Parser.VarWithSuffixContext, writing: Boolean = false, readFinal: Boolean = true, initialValue: ValueRef? = null): ValueRef {
    val name = node.Identifier().canonicalName
    if (initialValue == null && !writing && node.identifierSuffix().isEmpty())
        readonlyConstant(node)?.let { return it }
    if (initialValue == null && !writing && node.identifierSuffix().isEmpty() && name !in visible &&
        !StructuredBindings.isBound(node)) {
        closedCapture(name)?.let { return it }
        runtimeCapture(name, node)?.let { return it }
    }
    if (initialValue == null && !writing && node.identifierSuffix().isEmpty() && name !in visible)
        fileFloatConstant(name, node)?.let { return it }
    val backing = if (initialValue == null) backingField(node) else null
    var value = initialValue ?: backing?.let { read(backingLocation(), register(it.type).typeId, node) }
        ?: read(lookup(name, node), node, writing)
    if (!writing && top.mcfpp.core.lang.ref.NbtSchemaResolver.isAddress(types[value.type]))
        return nbtIndices(value, node.identifierSuffix())
    val declaration = (value as? ValueRef.Result)?.let { accessDeclarations[it.instruction] }
    for ((index, suffix) in node.identifierSuffix().withIndex()) {
        val key = runtimeOperand(boundValue(expression(suffix.expression() ?: unsupported(Fallback.INDEX_ACCESS, suffix))))
        val container = if (value.type == any) {
            if (!exploratory) invalid("Actual type of any is unknown; use 'as' before indexed access")
            register(if (key.type == MCFPPBaseType.String.typeId) MCFPPDictType(MCFPPBaseType.Any) else MCFPPListType(MCFPPBaseType.Any))
        } else types[value.type] ?: unsupported(Fallback.INDEX_ACCESS, suffix)
        if (top.mcfpp.core.lang.ref.NbtSchemaResolver.isAddress(container))
            unsupported(Fallback.INDEX_ACCESS, suffix)
        if (writing && index == node.identifierSuffix().lastIndex && container is MCFPPImmutableListType)
            invalid("ImmutableList elements cannot be assigned")
        val vector = container as? MCFPPVectorType
        val arrayElement = vector?.componentType ?: TypeRelations.arrayElementType(container.typeId)
        val element = arrayElement ?: (container as? MCFPPTypeWithGeneric)?.generic?.single()
            ?: unsupported(Fallback.INDEX_ACCESS, suffix)
        val constant = when (key) {
            is ValueRef.Constant -> key.value
            is ValueRef.Result -> provenConstants[key.instruction]
            else -> null
        }
        val modernVector = vector != null && top.mcfpp.command.FloatProviders.enabled
        if (vector != null) {
            val component = (constant as? CompilerValue.Integral)?.value
            val first = if (modernVector) -vector.dimension.toLong() else 0
            if (key.type != int || component == null && !modernVector ||
                component != null && component !in first until vector.dimension.toLong())
                invalid("Vector index requires an int within its declared dimension")
        }
        if (container is MCFPPMapType) {
            if (key.type != MCFPPBaseType.String.typeId && !(exploratory && key.type == any)) invalid("Map index must be string")
            val source = locations[(value as? ValueRef.Result)?.instruction] ?: unsupported(Fallback.INDEX_ACCESS, suffix)
            val captured = MapFacts.text(constant)?.let { ValueRef.Constant(MCFPPBaseType.String.typeId, CompilerValue.Text(it)) } ?: run {
                val result = nextResult++
                instructions += Instruction.CaptureKey(result, key)
                ValueRef.Result(MCFPPBaseType.String.typeId, result)
            }
            val destination = source.child(PathSegment.Field("entries")).child(PathSegment.UnknownIndex, key = captured).child(PathSegment.Field("value"))
            value = if (!readFinal && index == node.identifierSuffix().lastIndex) {
                val result = nextResult++
                origins[result] = destination.place
                locations[result] = destination
                sourceTypes[result] = element.typeId
                ValueRef.Result(element.typeId, result)
            } else read(destination, element.typeId, suffix)
            val result = (value as ValueRef.Result).instruction
            parentTypes[result] = container.typeId
            declaration?.let { accessDeclarations[result] = it }
            mapDestinations[result] = MapDestination(source, key, container.typeId)
            continue
        }
        val knownSize = vector?.dimension ?:
            valueLengths[if (index == 0) node.start.tokenIndex else node.identifierSuffix()[index - 1].start.tokenIndex]
        val segment = when {
            container is MCFPPListType || container is MCFPPImmutableListType || arrayElement != null -> {
                if (key.type != int && !(exploratory && key.type == any)) invalid("Sequence index must be int")
                val number = (constant as? CompilerValue.Integral)?.value?.toInt()
                if (number == null) PathSegment.UnknownIndex
                else {
                    val normalized = if (number < 0) knownSize?.plus(number) else number
                    if (normalized == null) {
                        // Old targets retain their literal negative-index backend until captured offsets
                        // can be lowered without macros. Unknown runtime indices remain a diagnostic.
                        if (!exploratory && !top.mcfpp.command.TargetCapabilities.forVersion(Project.config.version)!!.functionMacros) {
                            unsupported(Fallback.INDEX_ACCESS, suffix)
                        }
                        PathSegment.UnknownIndex
                    }
                    else {
                        if (knownSize != null && normalized !in 0 until knownSize) invalid("Sequence index $number is outside length $knownSize")
                        PathSegment.Index(normalized)
                    }
                }
            }
            container is MCFPPDictType -> {
                if (key.type != MCFPPBaseType.String.typeId && !(exploratory && key.type == any)) invalid("Dictionary key must be string")
                val text = (constant as? CompilerValue.Text)?.value
                if (text == null) {
                    if (!exploratory) unsupported(Fallback.INDEX_ACCESS, suffix)
                    PathSegment.UnknownIndex
                } else PathSegment.Field(text)
            }
            else -> unsupported(Fallback.INDEX_ACCESS, suffix)
        }
        val source = locations[(value as? ValueRef.Result)?.instruction] ?: unsupported(Fallback.INDEX_ACCESS, suffix)
        val captured = if (segment == PathSegment.UnknownIndex && container !is MCFPPDictType) {
            val result = nextResult++
            instructions += Instruction.CaptureIndex(result, key, source, normalizeNegative = !modernVector)
            result
        } else null
        val destination = source.child(segment, captured)
        value = if (!readFinal && index == node.identifierSuffix().lastIndex) {
            val result = nextResult++
            origins[result] = destination.place
            locations[result] = destination
            sourceTypes[result] = element.typeId
            ValueRef.Result(element.typeId, result)
        } else read(destination, element.typeId, suffix)
        parentTypes[(value as ValueRef.Result).instruction] = container.typeId
        declaration?.let { accessDeclarations[value.instruction] = it }
    }
    return value
}

internal fun PrimitiveLowering.staticFactory(node: Parser.VarWithSelectorContext): Pair<DataTemplate, Parser.FunctionCallContext>? {
    val selector = node.selector().firstOrNull() ?: return null
    if (selector.memberKeyword()?.text != "new") return null
    val call = KeywordMemberCalls.call(selector) ?: return null
    val owner = (staticQualifier(node) as? MCFPPDataTemplateType)?.template ?: return null
    return owner to call
}

internal fun PrimitiveLowering.staticMethod(node: Parser.VarWithSelectorContext): Pair<DataTemplate, Parser.FunctionCallContext>? {
    val call = node.selector().firstOrNull()?.`var`()?.functionCall() ?: return null
    return staticOwner(node)?.let { it to call }
}

internal fun PrimitiveLowering.staticOwner(node: Parser.VarWithSelectorContext): DataTemplate? {
    val type = staticQualifier(node) as? MCFPPDataTemplateType ?: return null
    val owner = type.template as? top.mcfpp.model.compound.ObjectDataTemplate ?: type.template.companionObject
    return owner?.takeUnless { it is GenericDataTemplate || it is top.mcfpp.model.compound.CompiledGenericDataTemplate }
}

private data class StaticFieldBinding(val storage: StorageLayout.Nbt, val type: TypeId)

private fun PrimitiveLowering.staticFieldBinding(node: Parser.VarWithSelectorContext, selected: Parser.VarWithSuffixContext,
                               writing: Boolean = false): StaticFieldBinding? {
    if (StructuredBindings.isBound(selected)) return null
    val owner = staticOwner(node) ?: return null
    val storageOwner = owner as? top.mcfpp.model.compound.ObjectCompoundData ?: return null
    val name = selected.Identifier().canonicalName
    val field = owner.scope.getVar(name) ?: return null
    val property = owner.scope.getProperty(name)
    if (field.nullable || field.isConst || owner.deferredFields.containsKey(name) ||
        property != null && (property.accessor !is SimpleAccessor || writing && property.mutator !is SimpleMutator)) return null
    val declaredOwner = property?.declaredParentTemplate ?: field.declaredParentTemplate ?: owner
    if (function.accessTo(declaredOwner) < (property?.accessModifier ?: field.accessModifier))
        invalid("Cannot access member $name")
    // Direct operations use an existing initialized slot. First assignments still
    // need the declaration's flow contract to establish that slot on every path.
    val binding = field.storageBinding ?: return null
    if (binding.data.facts.read(binding.place)?.state != ValueState.INITIALIZED) return null
    val storage = StorageLayout.Nbt("mcfpp:system", storageOwner.nbtPath.fieldIndex(name).pathToCommandPart().toString())
    staticFieldOwners.add(owner)
    return StaticFieldBinding(storage, register(field.type).typeId)
}

private fun PrimitiveLowering.readStaticField(field: StaticFieldBinding, selected: Parser.VarWithSuffixContext): ValueRef {
    val result = nextResult++
    val place = memberResult(selected, result, field.type, runtime = true)
    instructions += Instruction.StaticRead(result, field.storage, field.type, place)
    return ValueRef.Result(field.type, result)
}

internal fun PrimitiveLowering.staticField(node: Parser.VarWithSelectorContext): ValueRef? {
    val selected = node.selector().firstOrNull()?.`var`()?.varWithSuffix() ?: return null
    val field = staticFieldBinding(node, selected) ?: return null
    return indexed(selected, initialValue = readStaticField(field, selected))
}

internal fun PrimitiveLowering.writeStaticField(node: Parser.VarWithSelectorContext, assignment: Parser.StatementExpressionContext): Boolean {
    val selector = node.selector().singleOrNull() ?: return false
    if (selector.SAFE_DOT() != null || selector.EXCL().isNotEmpty()) return false
    val selected = selector.`var`()?.varWithSuffix()?.takeIf { it.identifierSuffix().isEmpty() } ?: return false
    val destination = staticFieldBinding(node, selected, writing = true) ?: return false
    val operation = assignment.assignmentOperator().text
    val previous = if (operation == "=") null else readStaticField(destination, selected)
    if (previous?.type == MCFPPScoreRefType.typeId) {
        updateScore(previous, assignment)
        return true
    }
    val expected = if (previous == null) types[destination.type] else null
    val operand = boundValue(contextualExpression(assignment.expression(), expected))
    val result = if (previous == null) operand else binary(operation.dropLast(1), previous, operand)
    val value = promote(result, destination.type)
    checkOrdinary(value)
    if (!assignable(value, destination.type))
        invalid("Assignment type mismatch for ${selected.Identifier().canonicalName}")
    instructions += Instruction.StaticWrite(destination.storage, destination.type, value)
    return true
}

internal fun PrimitiveLowering.enumMember(node: Parser.VarWithSelectorContext): ValueRef.Constant? {
    val selector = node.selector().firstOrNull()?.`var`()?.varWithSuffix() ?: return null
    if (selector.identifierSuffix().isNotEmpty()) return null
    val type = staticQualifier(node) as? MCFPPEnumType ?: return null
    val member = type.enum.getMember(selector.Identifier().canonicalName) ?: unsupported(Fallback.MEMBER_ACCESS, selector)
    val literal = register(MCFPPLiteralType(type, CompilerValue.Text(member.identifier)))
    return ValueRef.Constant(literal.typeId, type.snapshot(member).payload)
}

private fun PrimitiveLowering.staticQualifier(node: Parser.VarWithSelectorContext): MCFPPType? {
    val property = node.jvmAccessExpression().propertyOperator()
    if (property.propertyOperatorExpression().isNotEmpty()) return null
    val primary = property.primary()
    return primary.type()?.let(::type) ?: primary.`var`()?.varWithSuffix()?.let { name ->
        if (name.identifierSuffix().isNotEmpty()) return null
        val identifier = name.Identifier().canonicalName
        when (val binding = StructuredBindings.name(name, function)) {
            is StructuredNameBinding.Type -> binding.type
            null -> if (identifier in visible || function.scope.getVar(identifier) != null) null
                else function.scope.getType(identifier) ?: GlobalScope.getTemplate(null, identifier)?.getType()
                    ?: (GlobalScope.getObject(null, identifier) as? DataTemplate)?.getType()
                    ?: GlobalScope.getEnum(null, identifier)?.getType()
            else -> null
        }
    }
}

internal fun PrimitiveLowering.projection(source: ValueRef, context: Parser.VarWithSuffixContext): ValueRef {
    val receiver = boundValue(source)
    val name = context.Identifier().canonicalName
    val declared = types[receiver.type]
    if (top.mcfpp.core.lang.ref.NbtSchemaResolver.isAddress(declared))
        return nbtField(receiver, context)
    if (declared == MCFPPBaseType.JsonText) {
        val style = TextStyle.named(name) ?: unsupported(Fallback.MEMBER_ACCESS, context)
        val result = nextResult++
        val type = style.type.typeId
        val place = memberResult(context, result, type, runtime(receiver))
        instructions += Instruction.TextStyleRead(result, receiver, style, place)
        return indexed(context, initialValue = ValueRef.Result(type, result))
    }
    val enumType = declared?.let(TypeCompositions::runtimeBase) as? MCFPPEnumType
    if (enumType != null) {
        val field = EnumField.entries.firstOrNull { it.sourceName == name }
            ?: unsupported(Fallback.MEMBER_ACCESS, context)
        val member = (declared as? MCFPPLiteralType)?.let { enumType.member(it.widenedValue()) }
            ?: enumType.member((receiver as? ValueRef.Constant)?.value)
        val type = register(field.type(enumType, member.takeUnless { declared is MCFPPUnionType })).typeId
        val result = nextResult++
        val place = memberResult(context, result, type, runtime(receiver))
        instructions += Instruction.EnumProjection(result, receiver, field, type, place)
        return indexed(context, initialValue = ValueRef.Result(type, result))
    }
    if (declared is MCFPPObjectType) {
        val contract = declared.fieldsByName[name] ?: unsupported(Fallback.MEMBER_ACCESS, context)
        if (!contract.readable) unsupported(Fallback.MEMBER_ACCESS, context)
        val location = locations[(receiver as? ValueRef.Result)?.instruction] ?: unsupported(Fallback.MEMBER_ACCESS, context)
        if (contract.optional && location != Location(location.place))
            unsupported(Fallback.OPTIONAL_OPERATOR, context)
        val field = location.child(PathSegment.Field(name))
        return indexed(context, initialValue = read(field, register(contract.type).typeId, context,
            requiresPresence = contract.optional))
    }
    if (declared is MCFPPDataTemplateType && supportedType(declared)) {
        val location = locations[(receiver as? ValueRef.Result)?.instruction] ?: unsupported(Fallback.MEMBER_ACCESS, context)
        return indexed(context, initialValue = readTemplateField(location, declared, name, context))
    }
    if (declared is MCFPPUnionType && declared.types.all { it is MCFPPDataTemplateType }) {
        val members = declared.types.map { alternative ->
            if (alternative is MCFPPObjectType) {
                alternative.fieldsByName[name]?.takeIf { !it.optional && it.readable }?.type
                    ?: unsupported(Fallback.MEMBER_ACCESS, context)
            } else storedTemplateField(alternative as MCFPPDataTemplateType, name, context).type
        }
        val type = register(TypeCompositions.union(members)).typeId
        val location = locations[(receiver as? ValueRef.Result)?.instruction] ?: unsupported(Fallback.MEMBER_ACCESS, context)
        return indexed(context, initialValue = read(location.child(PathSegment.Field(name)), type, context))
    }
    if (name !in setOf("keys", "keyValueSet")) unsupported(Fallback.MEMBER_ACCESS, context)
    val container = if (receiver.type == any) {
        if (!exploratory) invalid("Actual type of any is unknown; use 'as' before a map projection")
        register(MCFPPMapType(MCFPPBaseType.Any))
    } else types[receiver.type]
    if (container !is MCFPPMapType) unsupported(Fallback.MEMBER_ACCESS, context)
    val dictionary = name == "keyValueSet"
    val type = register(if (dictionary) MCFPPDictType(container.generic.single()) else MCFPPListType(MCFPPBaseType.String)).typeId
    val result = nextResult++
    val place = memberResult(context, result, type, runtime(receiver))
    val location = locations[(receiver as? ValueRef.Result)?.instruction] ?: unsupported(Fallback.MEMBER_ACCESS, context)
    instructions += Instruction.MapProjection(result, place, location, type, dictionary)
    return indexed(context, initialValue = ValueRef.Result(type, result))
}

internal fun PrimitiveLowering.readTemplateField(location: Location, type: MCFPPDataTemplateType, name: String, site: ParserRuleContext): ValueRef {
    val field = storedTemplateField(type, name, site,
        allowOptional = location == Location(location.place))
    return read(location.child(PathSegment.Field(name)), register(field.type).typeId, site,
        requiresPresence = field.nullable)
}

internal fun PrimitiveLowering.storedTemplateField(
    type: MCFPPDataTemplateType, name: String, site: ParserRuleContext, writing: Boolean = false,
    allowOptional: Boolean = false,
): Var<*> {
    val field = type.instanceFields.firstOrNull { it.identifier == name }
        ?: unsupported(Fallback.MEMBER_ACCESS, site)
    val property = type.template.scope.getProperty(name)
    val simple = property == null || property.accessor is SimpleAccessor && (!writing || property.mutator is SimpleMutator)
    if (field.nullable && !allowOptional || !simple || writing && field.isConst)
        unsupported(Fallback.MEMBER_ACCESS, site)
    val owner = property?.declaredParentTemplate ?: field.declaredParentTemplate ?: type.template
    val access = property?.accessModifier ?: field.accessModifier
    if (function.accessTo(owner) < access) invalid("Cannot access member $name")
    return field
}

internal fun PrimitiveLowering.member(source: ValueRef, context: Parser.FunctionCallContext): ValueRef {
    val receiver = boundValue(source)
    nbtMember(receiver, context)?.let { return it }
    if (types[receiver.type] is MCFPPVectorType && context.namespaceID().text == "length")
        return call(context, receiver = receiver)
    if (TypeCompositions.runtimeBase(receiver.type) == MCFPPBaseType.String.typeId && runtime(receiver))
        return call(context, receiver = runtimeOperand(receiver))
    if (types[receiver.type]?.let { top.mcfpp.mni.expand.MacroCallPipeline.isPotentialMember(context, function, it) } == true)
        unsupported(Fallback.MACRO_CALL, context)
    if (context.arguments().readOnlyArgs() != null) unsupported(Fallback.GENERIC_CALL, context)
    val name = context.namespaceID().lookupName
    val container = types[receiver.type].let { declared ->
        if (receiver.type != any) declared else if (exploratory) {
            val place = (receiver as? ValueRef.Result)?.let { origins[it.instruction] }
            types[(knowledge[place?.root] as? TypeKnowledge.Exact)?.type] ?:
                register(if (name in setOf("merge", "containsKey", "remove", "clear")) MCFPPDictType(MCFPPBaseType.Any) else MCFPPListType(MCFPPBaseType.Any))
        } else invalid("Actual type of any is unknown; use 'as' before a member call")
    }
    if (container is MCFPPDataTemplateType && container !is MCFPPObjectType &&
        receiver.type == container.typeId && supportedType(container))
        return call(context, receiver = receiver)
    if (container == MCFPPBaseType.JsonText || container is MCFPPReferenceType || container is MCFPPEntityType)
        return call(context, receiver = receiver)
    if (container !is MCFPPDictType && container !is MCFPPListType && container !is MCFPPImmutableListType && container !is MCFPPMapType) {
        unsupported(Fallback.MEMBER_ACCESS, context)
    }
    if (top.mcfpp.analysis.lambda.LambdaCollections.supports(container, name)) unsupported(Fallback.LAMBDA_CALL, context)
    val members = if (container is MCFPPDictType || container is MCFPPMapType) container.objectData else container.instanceData
    val frozen = StructuredBindings.memberFunctions(context.namespaceID(), container, function)
    if (frozen != null && frozen.isEmpty()) invalid("No author member candidate '$name'")
    if (frozen != null && frozen.any { it !is NativeFunction }) unsupported(Fallback.COLLECTION_OPERATION, context)
    val nativeCandidates = (frozen ?: members.scope.getFunctionCandidates(name)).filterIsInstance<NativeFunction>()
    // Dictionary mutations keep the element contract even when an NBT parent has the same name.
    val candidates = (if (container is MCFPPDictType && name in setOf("merge", "clear", "remove", "containsKey"))
        nativeCandidates.filter { it.javaMethod.declaringClass == top.mcfpp.mni.NBTDictionaryData::class.java }
        else nativeCandidates)
        .map { it.replaceGenericParams(mapOf("E" to (container as MCFPPTypeWithGeneric).generic.single())) }
    val arguments = context.arguments().normalArgs().expressionList()?.expression().orEmpty().mapIndexed { index, argument ->
        val expected = candidates.singleOrNull()?.normalParams?.getOrNull(index)?.type
        boundValue(contextualExpression(argument, expected))
    }.toMutableList()
    // Frozen candidates already identify the author's declarations and may have private runtime names.
    val selected = when (val selection = ParameterMatcher.selectDeclaredTypes(candidates, name.takeIf { frozen == null }, emptyList(),
        arguments.map { types[it.type] ?: unsupported(Fallback.UNSUPPORTED_TYPE, context) }, receiver = container,
        normalConstants = arguments.map(::literalEvidence))) {
        is ParameterMatcher.TypeSelection.Selected -> selection.function as NativeFunction
        is ParameterMatcher.TypeSelection.Ambiguous -> invalid("Ambiguous member '$name'")
        ParameterMatcher.TypeSelection.Missing -> if (exploratory && arguments.any { it.type == any })
            candidates.singleOrNull { it.normalParams.size == arguments.size } ?: unsupported(Fallback.COLLECTION_OPERATION, context)
        else invalid("No matching ${container.typeName} member '$name'")
    }
    selected.normalParams.forEachIndexed { index, parameter ->
        arguments[index] = promote(arguments[index], parameter.type.typeId)
    }
    return emitCollectionMember(context, receiver, container, selected, arguments)
}

internal fun PrimitiveLowering.emitCollectionMember(
    context: ParserRuleContext, receiver: ValueRef, container: MCFPPType, selected: NativeFunction,
    arguments: List<ValueRef>, resultSymbol: ((TypeId, Boolean) -> Symbol)? = null
): ValueRef {
    fun resultPlace(result: Int, type: TypeId, runtime: Boolean): Place {
        val symbol = resultSymbol?.invoke(type, runtime) ?: return memberResult(context, result, type, runtime)
        if (runtime) runtimeResults.add(result)
        val location = location(symbol)
        origins[result] = location.place
        locations[result] = location
        sourceTypes[result] = type
        return location.place
    }
    val location = locations[(receiver as? ValueRef.Result)?.instruction] ?: unsupported(Fallback.COLLECTION_OPERATION, context)
    val method = selected.javaMethod
    val intrinsic = method.getAnnotation(top.mcfpp.annotations.MNIFunction::class.java)
        ?.identifier?.ifEmpty { method.name } ?: unsupported(Fallback.COLLECTION_OPERATION, context)
    val declaration = (receiver as? ValueRef.Result)?.let { accessDeclarations[it.instruction] }
    fun output(type: TypeId, runtime: Boolean = runtime(receiver) || arguments.any(::runtime)): CollectionOutput {
        val id = nextResult++
        return CollectionOutput(id, resultPlace(id, type, runtime))
    }
    fun result(output: CollectionOutput?, type: TypeId): ValueRef =
        ValueRef.Result(if (output == null) MCFPPPrivateType.Void.typeId else type, output?.result ?: -1)
    if (method.declaringClass == top.mcfpp.mni.NBTMapData::class.java) {
        val action = when (intrinsic) {
            "clear" -> MapAction.Clear
            "remove" -> MapAction.Remove(arguments.single())
            "merge" -> MapAction.Merge(arguments.single())
            "containsKey" -> MapAction.ContainsKey(arguments.single(), output(bool))
            "size" -> MapAction.Size(output(int))
            "isEmpty" -> MapAction.IsEmpty(output(bool))
            else -> unsupported(Fallback.COLLECTION_OPERATION, context)
        }
        instructions += Instruction.MapMember(action, location, container.typeId, declaration)
        return result(action.output, if (action is MapAction.Size) int else bool)
    }
    if (method.declaringClass == top.mcfpp.mni.NBTListData::class.java || method.declaringClass == top.mcfpp.mni.ImmutableListData::class.java) {
        fun operand(value: ValueRef) = ListOperand(value, (value as? ValueRef.Result)?.let { origins[it.instruction] })
        fun index(value: ValueRef): ListIndex {
            val constant = if (value is ValueRef.Constant) value.value else (value as? ValueRef.Result)?.let { provenConstants[it.instruction] }
            return ListIndex(value, (constant as? CompilerValue.Integral)?.value?.toInt())
        }
        val action = when (intrinsic) {
            "clear" -> ListAction.Clear
            "add" -> ListAction.Append(operand(arguments.single()))
            "prepend" -> ListAction.Prepend(operand(arguments.single()))
            "addAll" -> ListAction.AppendAll(operand(arguments.single()))
            "prependAll" -> ListAction.PrependAll(operand(arguments.single()))
            "insert" -> ListAction.Insert(index(arguments.first()), operand(arguments.last()))
            "removeAt" -> ListAction.RemoveAt(index(arguments.single()))
            "indexOf" -> ListAction.IndexOf(operand(arguments.single()), output(int))
            "lastIndexOf" -> ListAction.LastIndexOf(operand(arguments.single()), output(int))
            "contains" -> ListAction.Contains(operand(arguments.single()), output(bool))
            "remove" -> ListAction.Remove(operand(arguments.single()))
            "size" -> ListAction.Size(output(int))
            else -> unsupported(Fallback.COLLECTION_OPERATION, context)
        }
        instructions += Instruction.ListMember(action, location, container.typeId, declaration)
        // A loop can build a runtime list from a concrete empty initializer.
        if (!action.operation.query && (loops.isNotEmpty() || arguments.any(::runtime))) runtimeSymbols.add(location.place.root)
        return result(action.output, if (action is ListAction.Contains) bool else int)
    }
    if (method.declaringClass != top.mcfpp.mni.NBTDictionaryData::class.java) unsupported(Fallback.COLLECTION_OPERATION, context)
    fun key(): DictionaryKey {
        val value = arguments.single()
        val constant = if (value is ValueRef.Constant) value.value else (value as? ValueRef.Result)?.let { provenConstants[it.instruction] }
        val text = (constant as? CompilerValue.Text)?.value
        if (text == null && !exploratory) invalid("Cannot generate dictionary access with an unknown string key: no verified NBT-path escaping backend is available")
        return DictionaryKey(value, text)
    }
    val action = when (intrinsic) {
        "clear" -> DictionaryAction.Clear
        "remove" -> DictionaryAction.Remove(key())
        "merge" -> DictionaryAction.Merge(arguments.single())
        "containsKey" -> DictionaryAction.ContainsKey(key(), output(bool, true))
        else -> unsupported(Fallback.COLLECTION_OPERATION, context)
    }
    instructions += Instruction.DictionaryMember(action, location, container.typeId, declaration)
    return result(action.output, bool)
}
