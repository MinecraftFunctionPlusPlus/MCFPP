package top.mcfpp.analysis

import top.mcfpp.library.syntax.lookupName
import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.api.resources.MinecraftNames
import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.Project
import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.antlr.singleExpression
import top.mcfpp.antlr.KeywordMemberCalls
import top.mcfpp.core.lang.context.*
import top.mcfpp.core.lang.entity.EntityMembers
import top.mcfpp.core.lang.entity.EntityReadCallbacks
import top.mcfpp.lib.EntityFacts
import top.mcfpp.lib.EntityTargetText
import top.mcfpp.lib.SelectorExpression
import top.mcfpp.mni.EntityTargetData
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.function.ParameterMatcher
import top.mcfpp.type.*


/** Compiler capabilities and closed command literals have no runtime frame slot. */
internal sealed interface EntityOperand {
    val type: MCFPPType

    data class Literal(override val type: MCFPPType, val value: ValueRef.Constant) : EntityOperand
    data class Borrow(override val type: MCFPPType, val slot: Int) : EntityOperand
}

internal data class EntityAddress(
    val result: Int, val type: MCFPPReferenceType, val target: EntityOperand,
    val field: String? = null, val objective: ValueRef? = null,
) : Instruction

internal data class ContextRegion(
    val receiver: EntityOperand?, val operands: List<EntityOperand>, val operation: String, val callback: Int,
) : Instruction

internal data class BorrowedContextCall(
    val target: SymbolId, val arguments: Map<String, EntityOperand.Borrow>,
) : Instruction

internal fun Instruction.isContextBoundary() = this is ContextRegion || this is BorrowedContextCall

internal fun PrimitiveLowering.selectedExpression(
    syntax: Parser.JvmAccessExpressionContext,
    selectors: List<Parser.SelectorContext>,
    trailing: Parser.InlineLambdaContext? = null,
): ValueRef {
    if (selectors.isNotEmpty()) {
        for (count in minOf(selectors.size - 1, 2) downTo 0) {
            val borrowed = borrowedOperand(syntax, selectors.take(count)) ?: continue
            val remaining = selectors.drop(count)
            contextSelection(borrowed, remaining, trailing)?.let { return it }
            contextBlockSelection(borrowed, remaining)?.let { return selectValue(it, remaining.drop(1), trailing) }
            entityAddress(borrowed, remaining)?.let { (address, consumed) ->
                return selectValue(address, remaining.drop(consumed), trailing)
            }
        }
    }
    return selectValue(expression(syntax), selectors, trailing)
}

internal fun PrimitiveLowering.selectValue(
    value: ValueRef, selectors: List<Parser.SelectorContext>, trailing: Parser.InlineLambdaContext? = null,
): ValueRef {
    val target = entityOperand(value)
    if (target != null) {
        contextSelection(target, selectors, trailing)?.let { return it }
        entityAddress(target, selectors)?.let { (address, consumed) ->
            return selectValue(address, selectors.drop(consumed), trailing)
        }
    }
    if (trailing != null && selectors.isEmpty()) unsupported(Fallback.LAMBDA_CALL, trailing)
    return selectors.foldIndexed(value) { index, receiver, selector ->
        val lambda = trailing.takeIf { index == selectors.lastIndex } ?: selector.inlineLambda()
        referenceRead(receiver, selector, lambda)?.let { return@foldIndexed it }
        memberMacro(selector, lambda, receiver)?.let { return@foldIndexed it }
        collectionSelection(receiver, selector, lambda)?.let { return@foldIndexed it }
        if (lambda != null) unsupported(Fallback.LAMBDA_CALL, selector)
        if (selector.memberKeyword()?.text == "set" && types[receiver.type] is MCFPPReferenceType)
            return@foldIndexed member(receiver, KeywordMemberCalls.call(selector) ?: unsupported(Fallback.MEMBER_ACCESS, selector))
        val selected = selector.`var`() ?: unsupported(Fallback.MEMBER_ACCESS, selector)
        selected.functionCall()?.let { member(receiver, it) }
            ?: projection(receiver, selected.varWithSuffix() ?: unsupported(Fallback.MEMBER_ACCESS, selected))
    }
}

private fun PrimitiveLowering.contextSelection(
    receiver: EntityOperand, selectors: List<Parser.SelectorContext>, trailing: Parser.InlineLambdaContext?,
): ValueRef? {
    val site = selectors.singleOrNull() ?: return null
    val call = try {
        ContextCallbacks.selector(site, trailing, receiver.type)
    } catch (_: DeclarationBinding.Failure) {
        unsupported(Fallback.LAMBDA_CALL, site)
    } ?: return null
    return contextRegion(receiver, call)
}

internal fun directEntityFactory(function: Function): SelectorExpression.DirectKind? {
    if (function !is NativeFunction || function.javaMethod.declaringClass != EntityTargetData::class.java) return null
    return when (function.javaMethod.name) {
        "entityByName" -> SelectorExpression.DirectKind.PLAYER_NAME
        "entityByUUID" -> SelectorExpression.DirectKind.UUID_TEXT
        else -> null
    }
}

internal fun PrimitiveLowering.directEntity(
    function: Function, kind: SelectorExpression.DirectKind, args: List<ValueRef>, site: ParserRuleContext,
): ValueRef.Constant {
    val text = (args.singleOrNull() as? ValueRef.Constant)?.value as? CompilerValue.Text
        ?: unsupported(Fallback.NATIVE_FUNCTION, site)
    if (!EntityTargetText.isValid(kind, text.value)) unsupported(Fallback.NATIVE_FUNCTION, site)
    val type = function.returnType as? MCFPPEntityType ?: unsupported(Fallback.NATIVE_FUNCTION, site)
    types[type.typeId] = type
    return ValueRef.Constant(type.typeId, CompilerValue.Record(mapOf(
        "targetKind" to CompilerValue.Text(kind.name),
        "operand" to CompilerValue.Typed(MCFPPBaseType.String.typeId, text),
    )))
}

internal fun PrimitiveLowering.entityOperand(value: ValueRef): EntityOperand? {
    val constant = value as? ValueRef.Constant ?: return null
    val type = types[value.type]?.takeIf(PrimitiveTypes::closedCommandOperand) ?: return null
    return EntityOperand.Literal(type, constant)
}

/** Retrieve only lexical context capabilities. This query must not allocate a capture. */
internal fun PrimitiveLowering.borrowedOperand(syntax: ParserRuleContext): EntityOperand.Borrow? {
    val selection = singleExpression<Parser.VarWithSelectorContext>(syntax)
    return borrowedOperand(selection?.jvmAccessExpression() ?: syntax, selection?.selector().orEmpty())
}

private fun PrimitiveLowering.borrowedOperand(
    syntax: ParserRuleContext, selectors: List<Parser.SelectorContext>,
): EntityOperand.Borrow? {
    val root = singleExpression<Parser.VarWithSuffixContext>(syntax) ?: return null
    if (root.identifierSuffix().isNotEmpty()) return null
    val name = root.Identifier().canonicalName
    if (name in visible || name in localNames) return null
    val source = function.scope.vars[name] ?: (function.scope as? top.mcfpp.analysis.lambda.LambdaCaptureScope)
        ?.lexicalBorrow(name) ?: return null
    if (StructuredBindings.isBound(root)) {
        val bound = try { StructuredBindings.variable(root, function) }
            catch (_: DeclarationBinding.Failure) { return null }
        if (bound !== source) return null
    }
    val payload = ContextBorrowing.payload(source) ?: return null
    if (selectors.isEmpty()) return bindBorrow(source.type, payload)
    if (selectors.size > 2 || selectors.any { it.SAFE_DOT() != null || it.EXCL().isNotEmpty() }) return null
    val member = selectors.first().`var`()?.varWithSuffix()
        ?.takeIf { it.identifierSuffix().isEmpty() }?.Identifier()?.canonicalName ?: return null
    val type = ContextTypes.memberType(source.type, member) ?: return null
    val component = payload.member(member) ?: return null
    val transform = selectors.getOrNull(1) ?: return bindBorrow(type, component)
    val position = component as? ContextBorrowPayload.Position ?: return null
    val offset = transform.`var`()?.functionCall() ?: return null
    if (offset.namespaceID().lookupName != "offset" || offset.arguments().readOnlyArgs() != null) return null
    val arguments = offset.arguments().normalArgs().expressionList()?.expression() ?: return null
    if (arguments.size != 3) return null
    val coordinates = arguments.map { input ->
        val syntax = singleExpression<Parser.ValueContext>(input) ?: return null
        val literal = try { DeclarationBinding(function, emptyMap()).value(syntax).constant }
            catch (_: DeclarationBinding.Failure) { return null }
        when (val value = (literal as? CompilerValue.Typed)?.payload) {
            is CompilerValue.Integral -> value.value.toDouble()
            is CompilerValue.FloatBits -> Float.fromBits(value.bits).toDouble()
            is CompilerValue.DoubleBits -> Double.fromBits(value.bits)
            else -> return null
        }.takeIf(Double::isFinite) ?: return null
    }
    val moved = try { position.binding.offset(coordinates[0], coordinates[1], coordinates[2]) }
        catch (_: ContextAccessException) { return null }
    return bindBorrow(type, position.copy(binding = moved))
}

private fun PrimitiveLowering.bindBorrow(type: MCFPPType, payload: ContextBorrowPayload): EntityOperand.Borrow {
    val index = contextBorrows.indexOf(payload).takeIf { it >= 0 } ?: contextBorrows.size.also { contextBorrows += payload }
    return EntityOperand.Borrow(type, index)
}

internal fun PrimitiveLowering.scopedCall(
    site: Parser.FunctionCallContext, candidates: List<Function>,
): ValueRef? {
    if (initializerFields != null || ContextBorrowing.currentContext == null) return null
    val syntax = site.arguments().normalArgs()
    val ordinary = syntax.expressionList()?.expression().orEmpty()
    val named = syntax.callArgumentList()?.callArgument().orEmpty()
    if (ordinary.isEmpty() && candidates.any { it.contextParams.isNotEmpty() }) {
        val target = candidates.singleOrNull { it.contextParams.isNotEmpty() && it.normalParams.isEmpty() &&
            it.returnType == MCFPPPrivateType.Void && it.ownerType == Function.Companion.OwnerType.NONE &&
            it.hasBody && it !is NativeFunction && it !is top.mcfpp.model.Generic<*> }
        if (target != null && candidates.size == 1) {
            val explicit = linkedMapOf<String, EntityOperand.Borrow>()
            for (argument in named) {
                if (argument.ASSIGNMENT() == null) unsupported(Fallback.CONTEXT_PARAMETER, site)
                val name = argument.Identifier().canonicalName
                val value = argument.expression()?.let(::borrowedOperand)
                    ?: unsupported(Fallback.CONTEXT_PARAMETER, argument)
                if (contextBorrows[value.slot] !is ContextBorrowPayload.Context || explicit.put(name, value) != null)
                    unsupported(Fallback.CONTEXT_PARAMETER, argument)
            }
            calls[target.declarationId] = target
            instructions += BorrowedContextCall(target.declarationId, explicit)
            knowledge.replaceAll { _, _ -> TypeKnowledge.Unknown }
            return ValueRef.Result(MCFPPPrivateType.Void.typeId, -1)
        }
    }
    if (ordinary.size != 2 || candidates.none(::contextNative)) return null
    val borrowed = ordinary.map(::borrowedOperand)
    if (borrowed.all { it == null }) return null
    val values = ordinary.mapIndexed { index, argument ->
        if (borrowed[index] != null) null else closedCommandLiteral(argument) ?: boundValue(expression(argument))
    }
    val argumentTypes = values.mapIndexed { index, value ->
        borrowed[index]?.type ?: types[requireNotNull(value).type] ?: unsupported(Fallback.NATIVE_FUNCTION, site)
    }
    val selected = ParameterMatcher.selectDeclaredTypes(candidates, null, emptyList(), argumentTypes)
        as? ParameterMatcher.TypeSelection.Selected ?: unsupported(Fallback.NATIVE_FUNCTION, site)
    val target = selected.function.takeIf(::contextNative) ?: unsupported(Fallback.NATIVE_FUNCTION, site)
    if (target.normalParams.map { it.type } != argumentTypes ||
        values.filterNotNull().any { PrimitiveTypes.closedCommandOperand(types[it.type]) && it !is ValueRef.Constant })
        unsupported(Fallback.NATIVE_FUNCTION, site)
    recordResourceArguments(target, values, ordinary)
    return emitCall(site, target, values.filterNotNull(), target.returnType,
        Effect.Unknown, borrowedArguments = borrowed.mapIndexedNotNull { index, operand ->
            operand?.let { index to it.slot }
        }.toMap())
}

private fun contextNative(function: Function): Boolean {
    if (function !is NativeFunction || function.contextParams.isNotEmpty() || function.readOnlyParams.isNotEmpty()) return false
    val method = function.javaMethod
    return literalTeleport(function) ||
        method.declaringClass == top.mcfpp.mni.minecraft.EntityTeleportData::class.java &&
        method.name == "teleportEntitiesToContextPosition" ||
        method.declaringClass.name == top.mcfpp.mni.minecraft.STD_COMMANDS_PROVIDER && method.name == "summonAtContext"
}

internal fun PrimitiveLowering.contextRegion(
    receiver: EntityOperand?, call: ContextCallbacks.Call,
): ValueRef {
    if (initializerFields != null || call.first) unsupported(Fallback.LAMBDA_CALL, call.site)
    val lambda: Parser.InlineLambdaContext
    val operands: List<EntityOperand>
    try {
        lambda = call.lambda()
        // Validate the signature against the live frame before deferring the scoped body.
        ContextCallbacks.target(receiver?.type ?: MCFPPPrivateType.Void, call)
        operands = call.operands().map { syntax ->
            borrowedOperand(syntax) ?: closedCommandLiteral(syntax)?.let(::entityOperand)
                ?: unsupported(Fallback.LAMBDA_CALL, syntax)
        }
    } catch (_: DeclarationBinding.Failure) {
        unsupported(Fallback.LAMBDA_CALL, call.site)
    }
    // A deferred body may borrow a capability already in its lexical scope. Its
    // ordinary captures need a call-site frame snapshot before they can be lowered.
    if (visible.isNotEmpty() && lambda.lambdaBody().mentions(visible.keys))
        unsupported(Fallback.LAMBDA_CALL, call.site)
    val callback = contextCallbacks.size
    contextCallbacks += call
    instructions += ContextRegion(receiver, operands, call.name, callback)
    knowledge.replaceAll { _, _ -> TypeKnowledge.Unknown }
    return ValueRef.Result(MCFPPPrivateType.Void.typeId, -1)
}

private fun org.antlr.v4.runtime.tree.ParseTree.mentions(names: Set<String>): Boolean {
    if (this is Parser.VarWithSuffixContext && Identifier().canonicalName in names ||
        this is Parser.FunctionCallContext && namespaceID().lookupName in names) return true
    return (0 until childCount).any { getChild(it).mentions(names) }
}

internal fun PrimitiveLowering.entityAddress(
    target: EntityOperand, selectors: List<Parser.SelectorContext>,
): Pair<ValueRef, Int>? {
    if (target.type !is MCFPPEntityType) return null
    fun selected(index: Int) = selectors.getOrNull(index)?.`var`()?.varWithSuffix()
    val call = selectors.firstOrNull()?.`var`()?.functionCall()?.takeIf { it.namespaceID().lookupName == "dat" }
    if (call != null && target !is EntityOperand.Borrow &&
        (selectors.size < 3 || selected(1)?.identifierSuffix()?.isEmpty() != true ||
            EntityReadCallbacks.memberName(selectors[2]) != "tryRead")) return null
    val projection = selected(0)
    val site = call ?: projection ?: return null
    val path: String?
    val objective: ValueRef?
    val type: MCFPPReferenceType
    val consumed: Int
    when (if (call != null) "dat" else projection?.Identifier()?.canonicalName) {
        "score" -> {
            val index = checkNotNull(projection).identifierSuffix().singleOrNull()?.expression()
                ?: unsupported(Fallback.MEMBER_ACCESS, projection)
            objective = boundValue(expression(index))
            if (objective.type != MCFPPBaseType.String.typeId) unsupported(Fallback.MEMBER_ACCESS, index)
            val name = ((objective as? ValueRef.Constant)?.value as? CompilerValue.Text)?.value
            if (name != null && !MinecraftNames.isSimpleName(name)) unsupported(Fallback.MEMBER_ACCESS, index)
            path = null
            type = MCFPPScoreRefType
            consumed = 1
        }
        "dat" -> {
            if (call == null) return null
            val args = call.arguments()
            if (args.normalArgs().callArgumentList() != null || !args.normalArgs().expressionList()?.expression().isNullOrEmpty())
                invalid("dat takes no value arguments")
            val selectedSchema = args.readOnlyArgs()?.let {
                val syntax = it.expressionList()?.expression()?.singleOrNull() ?: invalid("dat requires one schema type argument")
                val bound = readonlyArgument(syntax, MCFPPConcreteType.Type)
                val payload = (bound.constant as? CompilerValue.Typed)?.payload as? CompilerValue.TypeValue
                    ?: unsupported(Fallback.GENERIC_CALL, syntax)
                bound.descriptors[payload.id] ?: MCFPPType.resolveTypeId(payload.id)
                    ?: unsupported(Fallback.GENERIC_CALL, syntax)
            }
            val fieldSyntax = selected(1)?.takeIf { it.identifierSuffix().isEmpty() }
                ?: unsupported(Fallback.MEMBER_ACCESS, site)
            val facts = entityFacts(target)
            val schema = try {
                top.mcfpp.core.lang.ref.NbtHostAddresses.viewType(target.type, facts, selectedSchema, null).valueType
            } catch (_: IllegalArgumentException) {
                unsupported(Fallback.MEMBER_ACCESS, call)
            } catch (_: ContextAccessException) {
                unsupported(Fallback.MEMBER_ACCESS, call)
            }
            val field = top.mcfpp.core.lang.ref.NbtSchemaResolver.field(schema, fieldSyntax.Identifier().canonicalName)
                ?: unsupported(Fallback.MEMBER_ACCESS, fieldSyntax)
            val owner = field.declaredParentTemplate
            if (owner != null && function.accessTo(owner) < field.accessModifier) unsupported(Fallback.MEMBER_ACCESS, fieldSyntax)
            path = field.identifier
            objective = null
            type = MCFPPNBTRefType(field.type)
            consumed = 2
        }
        else -> return null
    }
    if (!entityFacts(target).selectingSingleEntity) unsupported(Fallback.MEMBER_ACCESS, site)
    val next = selectors.getOrNull(consumed) ?: unsupported(Fallback.MEMBER_ACCESS, site)
    if (top.mcfpp.core.lang.entity.EntityReadCallbacks.provider(type, next) == null)
        unsupported(Fallback.MEMBER_ACCESS, site)
    register(type)
    val result = nextResult++
    runtimeResults += result
    instructions += EntityAddress(result, type, target, path, objective)
    return ValueRef.Result(type.typeId, result) to consumed
}

internal fun PrimitiveLowering.entityFacts(target: EntityOperand): EntityFacts = when (target) {
    is EntityOperand.Borrow -> (contextBorrows[target.slot] as? ContextBorrowPayload.Executor)?.binding?.facts ?: EntityFacts.UNKNOWN
    is EntityOperand.Literal -> SelectorExpression.restore(CompilerValue.Typed(target.type.typeId, target.value.value))
        ?.let { expression ->
            when (expression.directTarget?.kind) {
                SelectorExpression.DirectKind.PLAYER_NAME -> EntityFacts.PLAYER
                SelectorExpression.DirectKind.UUID_TEXT -> EntityFacts.SINGLE
                null -> expression.selector(emptyMap(), null)?.facts()
            }
        } ?: EntityFacts.UNKNOWN
}
