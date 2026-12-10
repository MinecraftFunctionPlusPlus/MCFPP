package top.mcfpp.antlr

import top.mcfpp.Project
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.ConstantBinding
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.StorageWriteContracts


import top.mcfpp.Project.withCompilationContext
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.entity.SelectorVar
import top.mcfpp.core.lang.nbt.*
import top.mcfpp.lib.EntitySelector
import top.mcfpp.lib.ListChatComponent
import top.mcfpp.model.function.Function
import top.mcfpp.model.MemberLookup
import top.mcfpp.model.scope.MCFPPFuncGetter
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPEnumType
import top.mcfpp.type.MCFPPListType
import top.mcfpp.type.MCFPPLiteralType
import top.mcfpp.type.MCFPPDictType
import top.mcfpp.type.MCFPPNBTType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPUnionType
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.NBTUtil.toNBTDouble
import top.mcfpp.util.NBTUtil.toNBTFloat
import java.util.*

private fun MCFPPExprVisitor.interpolatedText(ctx: mcfppParser.MultiLineStringLiteralContext): Var<*> {
    val text = top.mcfpp.backend.StandardTextOperations
    val pending = processVarCache.size
    var result: JsonText? = null
    fun append(part: JsonText) {
        val joined = result?.let { text.concatenate(it, part) } ?: part
        result = joined
        if (processVarCache.size == pending) processVarCache.add(joined)
        else processVarCache[pending] = joined
    }
    val literal = StringBuilder()
    fun flush() {
        if (literal.isEmpty()) return
        append(text.plain(literal.toString()))
        literal.clear()
    }
    try {
        for (part in ctx.multiLineStringContent()) {
            val expression = part.multiLineStringExpression()
            if (expression == null) {
                literal.append(part.text)
                continue
            }
            flush()
            val converted = withCompilationContext(expression) {
                val receiver = MCFPPExprVisitor(processVarCache = processVarCache)
                    .visitExpression(expression.expression(), null)
                if (receiver.isError) receiver else interpolationConversion(receiver)
            }
            if (converted.isError) return converted
            append(converted as JsonText)
        }
        literal.append(ctx.TRIPLE_QUOTE_CLOSE()?.text?.drop(3).orEmpty())
        flush()
        return result ?: text.empty()
    } finally {
        if (processVarCache.size > pending) processVarCache.removeAt(pending)
    }
}

private fun MCFPPExprVisitor.interpolationConversion(receiver: Var<*>): Var<*> {
    val value = StorageAccess.primitiveView(StorageAccess.read(receiver))
    if (value.isError) return value
    if (receiver.type is MCFPPLiteralType || receiver.type is MCFPPUnionType) {
        if (!StorageAccess.hasRuntimeRepresentation(value)) {
            LogProcessor.error("Cannot interpolate compiler-only value '${value.type}'")
            return UnknownVar("invalid_string_interpolation")
        }
        if (value.type == MCFPPBaseType.Bool)
            return top.mcfpp.backend.StandardTextOperations.ofScalar(value) ?: UnknownVar("invalid_string_interpolation")
        if (value.type != MCFPPBaseType.Int && value.type != MCFPPBaseType.String) {
            val component = top.mcfpp.backend.NativePrintOperations.nbtComponent(value)
            return JsonText(ListChatComponent().apply { append(component) })
        }
    }
    val lookup = MCFPPFuncGetter.getFunction(value, "toText", emptyList(), emptyList())
    val invalid = UnknownVar("invalid_string_interpolation")
    if (lookup !is MemberLookup.Found && lookup != MemberLookup.Missing) return invalid
    val method = lookup.candidate
    if (method == null || method.returnType != MCFPPBaseType.JsonText) {
        LogProcessor.error("String interpolation requires ${value.type.typeName}.toText() returning text")
        return invalid
    }
    val spills = StorageAccess.spill(processVarCache)
    val converted = try {
        invokeResolvedFunction(method, value, emptyList(), emptyList())
    } finally {
        StorageAccess.restore(spills)
    }
    return when {
        converted.isError -> converted
        converted is JsonText -> StorageAccess.capture(converted)
        else -> {
            LogProcessor.error("String interpolation requires ${value.type.typeName}.toText() to produce text")
            invalid
        }
    }
}

internal fun MCFPPExprVisitor.evaluateValue(ctx: mcfppParser.ValueContext): Var<*> = withCompilationContext(ctx) {
    top.mcfpp.analysis.StructuredBindings.literal(ctx)?.let { return@withCompilationContext it }
    if (ctx.LineString() != null || ctx.coordinate() != null || ctx.NULL() != null || ctx.enumDefault() != null) {
        return closedLiteral(top.mcfpp.analysis.DeclarationBinding(Function.currFunction, emptyMap()).value(ctx))
    }
    ctx.multiLineStringLiteral()?.let { literal ->
        return if (literal.multiLineStringContent().any { it.multiLineStringExpression() != null }) {
            interpolatedText(literal)
        } else {
            closedLiteral(DeclarationBinding(Function.currFunction, emptyMap()).value(ctx))
        }
    }
    if (ctx.nbtValue() != null){
        return visit(ctx.nbtValue())
    } else if (ctx.TargetSelector() != null){
        return SelectorVar(EntitySelector(ctx.TargetSelector()!!.text[1]))
    }
    throw IllegalArgumentException("value_" + ctx.text)
}

internal fun MCFPPExprVisitor.evaluateCoordinateDimension(ctx: mcfppParser.CoordinateDimensionContext): Var<*> = withCompilationContext(ctx) {
    val relative = ctx.RelativeValue()?.text
    val prefix = relative?.take(1).orEmpty()
    val payload: top.mcfpp.analysis.CompilerValue = when {
        ctx.nbtInt() != null -> top.mcfpp.analysis.CompilerValue.Integral(ctx.nbtInt().text.toLong())
        ctx.nbtFloat() != null -> top.mcfpp.analysis.CompilerValue.FloatBits(ctx.nbtFloat().text.toNBTFloat().toRawBits())
        ctx.nbtDouble() != null -> top.mcfpp.analysis.CompilerValue.DoubleBits(ctx.nbtDouble().text.toNBTDouble().toRawBits())
        relative?.length == 1 -> top.mcfpp.analysis.CompilerValue.Integral(0)
        else -> relative?.drop(1)?.toLongOrNull()?.let { top.mcfpp.analysis.CompilerValue.Integral(it) }
            ?: relative?.drop(1)?.toFloatOrNull()?.let { top.mcfpp.analysis.CompilerValue.FloatBits(it.toRawBits()) }
            ?: run {
                LogProcessor.error("Invalid relative value: ${ctx.text}")
                return UnknownVar("invalid_coordinate")
            }
    }
    val type = top.mcfpp.type.MCFPPPrivateType.MCFPPCoordinateDimension
    top.mcfpp.analysis.StorageAccess.literal(type, top.mcfpp.analysis.CompilerValue.Typed(type.typeId,
        top.mcfpp.analysis.CompilerValue.Sequence(listOf(top.mcfpp.analysis.CompilerValue.Text(prefix), payload))))
}

internal fun MCFPPExprVisitor.evaluateNbtValue(ctx: mcfppParser.NbtValueContext): Var<*> = withCompilationContext(ctx) {
    top.mcfpp.analysis.StructuredBindings.literal(ctx)?.let { return@withCompilationContext it }
    integralLiteral(ctx)?.let { return@withCompilationContext it }
    if (ctx.nbtCompound() == null && ctx.nbtList() == null) {
        return closedLiteral(top.mcfpp.analysis.DeclarationBinding(Function.currFunction, emptyMap()).nbtLiteral(ctx))
    }
    val rawExpected = expectedLiteral?.takeIf { it.first == ctx.start.tokenIndex }?.second
    if(ctx.nbtCompound() != null){
        val compoundExpected = when (rawExpected) {
            is top.mcfpp.type.MCFPPUnionType -> top.mcfpp.analysis.TemplateLiteralSupport.resolveCompoundUnionTarget(rawExpected) { candidate ->
                try { top.mcfpp.analysis.DeclarationBinding(Function.currFunction, emptyMap()).nbtLiteral(ctx, candidate); true }
                catch (_: top.mcfpp.analysis.DeclarationBinding.Failure) { false }
            } ?: rawExpected
            else -> rawExpected
        }
        if (compoundExpected != null && top.mcfpp.analysis.TemplateLiteralSupport.isTemplateLiteralType(compoundExpected)) {
            return visitObjectCompound(ctx, compoundExpected)
        }
        if (compoundExpected !is top.mcfpp.type.MCFPPDictType && compoundExpected != top.mcfpp.type.MCFPPNBTType.NBT)
            return visitObjectCompound(ctx, compoundExpected)
        val expectedDict = compoundExpected as? top.mcfpp.type.MCFPPDictType
        val expectedValueType = expectedDict?.generic?.single()
        val fields = linkedMapOf<String, Var<*>>()
        val entries = try { top.mcfpp.analysis.TemplateLiteralSupport.compoundEntries(ctx.nbtCompound()) }
            catch (failure: top.mcfpp.analysis.DeclarationBinding.Failure) {
                LogProcessor.error(failure.message.orEmpty())
                return UnknownVar("object_literal")
            }
        for ((key, kv) in entries){
            val value = top.mcfpp.analysis.StorageAccess.capture(
                kv.expression()?.let { MCFPPExprVisitor(enumType = expectedValueType as? MCFPPEnumType, processVarCache = processVarCache)
                    .visitExpression(it, expectedValueType) } ?: lexicalObjectField(key)
            ).also { processVarCache.add(it) }
            if (value.isError) return value
            fields[key] = value
        }
        val types = fields.values.map { it.type }.distinctBy { it.typeId }
        if (compoundExpected == top.mcfpp.type.MCFPPNBTType.NBT)
            return top.mcfpp.analysis.StorageAccess.dictionaryLiteral(top.mcfpp.type.MCFPPNBTType.NBT, fields)
        val element = when (types.size) {
            0 -> MCFPPBaseType.Any
            1 -> types.single()
            else -> top.mcfpp.type.MCFPPUnionType(*types.toTypedArray())
        }
        val contextual = expectedDict?.takeIf { target -> fields.values.all {
            StorageWriteContracts.accepts(it, target.generic.single())
        } }
        val typedFields = if (contextual == null) fields else fields.mapValues { (_, value) ->
            value.implicitCast(contextual.generic.single())
        }
        return top.mcfpp.analysis.StorageAccess.dictionaryLiteral(contextual ?: top.mcfpp.type.MCFPPDictType(element), typedFields)
    }else if(ctx.nbtList() != null){
        top.mcfpp.analysis.vectorRepresentation(rawExpected)?.let { vector ->
            val value = evaluateVectorElements(vector, ctx.nbtList().expression(), processVarCache)
            return if (value.isError || rawExpected == vector) value
            else top.mcfpp.analysis.StorageAccess.view(value, requireNotNull(rawExpected), diagnose = false)
        }
        val listExpected = when (rawExpected) {
            is top.mcfpp.type.MCFPPUnionType -> top.mcfpp.analysis.TemplateLiteralSupport.resolveListUnionTarget(rawExpected) ?: rawExpected
            else -> rawExpected
        }
        val expectedList = listExpected?.takeIf { it is MCFPPListType || it is top.mcfpp.type.MCFPPImmutableListType }
        val expectedElementType = (expectedList as? top.mcfpp.type.MCFPPTypeWithGeneric)?.generic?.single()
        val valueList = ArrayList<Var<*>>()
        for (expr in ctx.nbtList().expression()){
            val value = top.mcfpp.analysis.StorageAccess.capture(
                MCFPPExprVisitor(enumType = expectedElementType as? MCFPPEnumType, processVarCache = processVarCache)
                    .visitExpression(expr, expectedElementType)
            ).also { processVarCache.add(it) }
            if (value.isError) return value
            valueList.add(value)
        }
        val contextual = expectedList?.takeIf { expectedElementType != null && valueList.all {
            StorageWriteContracts.accepts(it, expectedElementType)
        } }
        val typedList = if (contextual == null || expectedElementType == null) valueList else valueList.map {
            val cast = it.implicitCast(expectedElementType)
            if (cast.isError) it else top.mcfpp.analysis.StorageAccess.capture(cast)
        }
        val re = if(typedList.isEmpty()){
            expectedList ?: MCFPPListType(top.mcfpp.type.MCFPPPrivateType.Wildcard)
        }else{
            val types = typedList.map { it.type }.distinctBy { it.typeId }
            val elementType = if (types.size == 1) types.single() else top.mcfpp.type.MCFPPUnionType(*types.toTypedArray())
            contextual ?: MCFPPListType(elementType)
        }
        return top.mcfpp.analysis.StorageAccess.listLiteral(re, typedList)
    }else {
        LogProcessor.error("Invalid NBT value")
        throw IllegalArgumentException("nbt:" + ctx.text)
    }
}

private fun MCFPPExprVisitor.lexicalObjectField(key: String, allowOptional: Boolean = false): Var<*> {
    val lookup = Function.currFunction.scope.getVar(key, Function.currFunction)
    val value = lookup.candidate
    if (value == null || lookup is top.mcfpp.model.MemberLookup.Inaccessible) {
        LogProcessor.error(if (value == null) "Undefined shorthand field '$key'" else "Cannot access shorthand field '$key'")
        return UnknownVar(key)
    }
    if (lookup is top.mcfpp.model.MemberLookup.Rejected) return value
    if (allowOptional && top.mcfpp.analysis.NullableStorage.isOptional(value)) return value
    if (value !is PropertyVar && value.nullable && !top.mcfpp.analysis.NullableStorage.canRead(value))
        return UnknownVar(key, value.type)
    return StorageAccess.read(if (value is PropertyVar) value.get() else value)
}

internal fun MCFPPExprVisitor.evaluateAmbiguousObject(ctx: mcfppParser.InlineLambdaContext, expected: MCFPPType?): Var<*> {
    val binder = top.mcfpp.analysis.DeclarationBinding(Function.currFunction, emptyMap())
    val bound = try { binder.ambiguousObjectLiteral(ctx, expected) }
        catch (failure: top.mcfpp.analysis.DeclarationBinding.Failure) {
            LogProcessor.error(failure.message.orEmpty())
            return UnknownVar("object_literal")
        }
    val dictionary = bound.type as? MCFPPDictType
    val contracts = expected?.let(top.mcfpp.type.TypeCompositions::objectShape)?.fieldsByName.orEmpty()
    val structuralContracts = (expected as? top.mcfpp.type.MCFPPObjectType)?.fieldsByName.orEmpty()
    val fields = linkedMapOf<String, Var<*>>()
    val descriptors = arrayListOf<top.mcfpp.type.ObjectFieldContract>()
    for ((key, expression) in checkNotNull(top.mcfpp.analysis.TemplateLiteralSupport.ambiguousObjectEntries(ctx))) {
        val target = dictionary?.generic?.single() ?: contracts[key]?.type
        val allowOptional = dictionary == null && (contracts[key]?.optional == true ||
            key in optionalRecordFields(ctx.start.tokenIndex))
        val value = if (top.mcfpp.analysis.TemplateLiteralSupport.hasInactiveObjectParameter(ctx, key)) lexicalObjectField(key, allowOptional)
            else MCFPPExprVisitor(enumType = target as? MCFPPEnumType, processVarCache = processVarCache).apply {
                if (allowOptional) preserveOptionalOperand = true
            }.visitExpression(expression, target)
        if (value.isError || value is UnknownVar) return value
        val contract = structuralContracts[key]
        if (allowOptional && top.mcfpp.analysis.NullableStorage.isOptional(value)) {
            when (top.mcfpp.analysis.NullableStorage.knownPresence(value)) {
                top.mcfpp.analysis.Presence.Absent -> continue
                top.mcfpp.analysis.Presence.Unknown -> {
                    val field = StorageAccess.capture(value).also { processVarCache.add(it) }
                    descriptors.add(contract ?: top.mcfpp.type.ObjectFieldContract(key, target ?: value.type, optional = true))
                    fields[key] = field
                    continue
                }
                top.mcfpp.analysis.Presence.Present -> {}
            }
        }
        val converted = contextualObjectValue(key, value, target)
        if (converted.isError) return converted
        val field = StorageAccess.capture(converted).also { processVarCache.add(it) }
        descriptors.add(contract ?: top.mcfpp.type.ObjectFieldContract(key, objectFieldType(converted)))
        fields[key] = field
    }
    val type = if (dictionary != null || bound.type == MCFPPNBTType.NBT) bound.type
        else top.mcfpp.type.MCFPPObjectType(descriptors)
    return top.mcfpp.analysis.StorageLiterals.encodeCapturedRecord(type, fields)
}

/** A literal owns a complete payload; target declarations do not supply hidden initializers. */
private fun MCFPPExprVisitor.visitObjectCompound(ctx: mcfppParser.NbtValueContext, expected: MCFPPType?): Var<*> {
    val contracts = expected?.let(top.mcfpp.type.TypeCompositions::objectShape)?.fieldsByName.orEmpty()
    val structuralContracts = (expected as? top.mcfpp.type.MCFPPObjectType)?.fieldsByName.orEmpty()
    val entries = try { top.mcfpp.analysis.TemplateLiteralSupport.compoundEntries(ctx.nbtCompound()) }
        catch (failure: top.mcfpp.analysis.DeclarationBinding.Failure) {
            LogProcessor.error(failure.message.orEmpty())
            return UnknownVar("object_literal")
        }
    try {
        top.mcfpp.analysis.DeclarationBinding(Function.currFunction, emptyMap()).nbtLiteral(ctx, expected)
    } catch (failure: top.mcfpp.analysis.DeclarationBinding.Failure) {
        LogProcessor.error(failure.message.orEmpty())
        return UnknownVar("object_literal")
    }
    val fields = linkedMapOf<String, Var<*>>()
    val descriptors = arrayListOf<top.mcfpp.type.ObjectFieldContract>()
    for ((key, entry) in entries) {
        val target = contracts[key]?.type
        val allowOptional = contracts[key]?.optional == true || key in optionalRecordFields(ctx.start.tokenIndex)
        val evaluated = entry.expression()?.let {
            MCFPPExprVisitor(enumType = target as? MCFPPEnumType, processVarCache = processVarCache).apply {
                if (allowOptional) preserveOptionalOperand = true
            }.visitExpression(it, target)
        } ?: lexicalObjectField(key, allowOptional)
        if (evaluated.isError || evaluated is UnknownVar) return evaluated
        val contract = structuralContracts[key]
        if (allowOptional && top.mcfpp.analysis.NullableStorage.isOptional(evaluated)) {
            when (top.mcfpp.analysis.NullableStorage.knownPresence(evaluated)) {
                top.mcfpp.analysis.Presence.Absent -> continue
                top.mcfpp.analysis.Presence.Unknown -> {
                    descriptors.add(contract ?: top.mcfpp.type.ObjectFieldContract(key, target ?: evaluated.type, optional = true))
                    fields[key] = StorageAccess.capture(evaluated).also { processVarCache.add(it) }
                    continue
                }
                top.mcfpp.analysis.Presence.Present -> {}
            }
        }
        val value = contextualObjectValue(key, evaluated, target)
        if (value.isError) return value
        descriptors.add(contract ?: top.mcfpp.type.ObjectFieldContract(key, objectFieldType(value)))
        fields[key] = StorageAccess.capture(value).also { processVarCache.add(it) }
    }
    val shape = top.mcfpp.type.MCFPPObjectType(descriptors)
    if (expected != null && top.mcfpp.type.TypeRelations.resolveImplicitConversion(shape, expected) == null) {
        val missing = contracts.values.filter { !it.optional && it.name !in fields }.map { it.name }
        val mismatched = descriptors.filter { supplied -> contracts[supplied.name]?.let {
            !top.mcfpp.type.TypeRelations.isSubtype(supplied.type, it.type)
        } == true }.map { it.name }
        LogProcessor.error(when {
            missing.isNotEmpty() -> "Missing required fields ${missing.joinToString()} for '${expected.typeName}'"
            mismatched.isNotEmpty() -> "Incompatible fields ${mismatched.joinToString()} for '${expected.typeName}'"
            else -> "Object literal '${shape.typeName}' does not satisfy '${expected.typeName}'"
        })
        return UnknownVar("object_literal")
    }
    return top.mcfpp.analysis.StorageLiterals.encodeCapturedRecord(shape, fields)
}

private fun contextualObjectValue(name: String, value: Var<*>, target: MCFPPType?): Var<*> {
    if (value is Null) {
        LogProcessor.error("Object field '$name' cannot contain null; omit an optional field instead")
        return UnknownVar(name)
    }
    if (target == null || value.type == target) return value
    if (StorageWriteContracts.accepts(value, target)) return value.implicitCast(target)
    LogProcessor.error("Field '$name' expects '${target.typeName}', found '${value.type.typeName}'")
    return UnknownVar(name, target)
}

private fun objectFieldType(value: Var<*>): MCFPPType = ConstantBinding.literalSnapshot(value)
    ?.let { ConstantBinding.literalType(value.type, it) } ?: value.type

@Suppress("ASSIGNED_BUT_NEVER_ACCESSED_VARIABLE", "UNUSED_VALUE")
internal fun closedLiteral(bound: top.mcfpp.analysis.DeclarationBinding.Bound): Var<*> {
    val value = bound.constant ?: run {
        LogProcessor.error("Literal '${bound.type}' requires a complete value")
        return UnknownVar("invalid_literal")
    }
    return top.mcfpp.analysis.StorageAccess.literal(bound.type, value, types = bound.descriptors)
}
