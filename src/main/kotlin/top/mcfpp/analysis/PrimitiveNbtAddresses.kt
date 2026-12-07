package top.mcfpp.analysis

import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.core.lang.context.ContextBorrowPayload
import top.mcfpp.core.lang.context.ContextTypes
import top.mcfpp.core.lang.ref.NbtHostAddresses
import top.mcfpp.core.lang.ref.NbtSchemaResolver
import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.library.syntax.lookupName
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.type.*

internal enum class NbtAddressOperation { BLOCK_AT, BOUND_BLOCK, DAT, FIELD, INDEX, PATH, VIEW }

internal data class NbtAddress(
    val result: Int, val type: MCFPPReferenceType, val operation: NbtAddressOperation,
    val inputs: List<ValueRef>, val field: String? = null, val borrow: ContextBorrowPayload? = null,
) : Instruction

internal data class NbtCopy(val destination: ValueRef, val source: ValueRef) : Instruction

internal fun blockFactory(function: top.mcfpp.model.function.Function): Boolean =
    function is NativeFunction && function.javaMethod.declaringClass == top.mcfpp.mni.BlockReferenceData::class.java

internal fun PrimitiveLowering.nbtAddress(type: MCFPPReferenceType, operation: NbtAddressOperation,
                                           inputs: List<ValueRef>, field: String? = null,
                                           borrow: ContextBorrowPayload? = null): ValueRef {
    register(type)
    val result = nextResult++
    runtimeResults += result
    instructions += NbtAddress(result, type, operation, inputs, field, borrow)
    return ValueRef.Result(type.typeId, result)
}

internal fun PrimitiveLowering.contextBlockSelection(target: EntityOperand, selectors: List<Parser.SelectorContext>): ValueRef? {
    val borrow = (target as? EntityOperand.Borrow)?.let { contextBorrows[it.slot] } ?: return null
    val block = selectors.firstOrNull()?.`var`()?.varWithSuffix() ?: return null
    if (block.Identifier().canonicalName != "block" || block.identifierSuffix().isNotEmpty() ||
        ContextTypes.memberType(target.type, "block") == null) return null
    // Scoped references that are stored or passed still use the full borrow-aware source boundary.
    val last = selectors.lastOrNull() ?: return null
    val name = last.memberKeyword()?.text ?: last.`var`()?.functionCall()?.namespaceID()?.lookupName
        ?: last.`var`()?.varWithSuffix()?.Identifier()?.canonicalName
    if (name !in setOf("tryRead", "set", "copyFrom")) return null
    val position = (borrow as? ContextBorrowPayload.Position) ?: borrow.member("pos") ?: return null
    return nbtAddress(MCFPPBlockRefType, NbtAddressOperation.BOUND_BLOCK, emptyList(), borrow = position)
}

private fun PrimitiveLowering.schemaArgument(call: Parser.FunctionCallContext): MCFPPType? =
    call.arguments().readOnlyArgs()?.let { args ->
        val syntax = args.expressionList()?.expression()?.singleOrNull() ?: invalid("Expected one NBT type argument")
        val bound = readonlyArgument(syntax, MCFPPConcreteType.Type)
        val payload = (bound.constant as? CompilerValue.Typed)?.payload as? CompilerValue.TypeValue
            ?: unsupported(Fallback.GENERIC_CALL, syntax)
        bound.descriptors[payload.id] ?: MCFPPType.resolveTypeId(payload.id) ?: unsupported(Fallback.GENERIC_CALL, syntax)
    }

internal fun PrimitiveLowering.nbtMember(receiver: ValueRef, call: Parser.FunctionCallContext): ValueRef? {
    val host = types[receiver.type] ?: return null
    val name = call.namespaceID().lookupName
    val arguments = call.arguments().normalArgs()
    if (name == "dat" && NbtHostAddresses.supports(host)) {
        if (arguments.callArgumentList() != null || !arguments.expressionList()?.expression().isNullOrEmpty())
            invalid("dat takes no value arguments")
        val explicit = schemaArgument(call)
        val expected = expectedCallResult?.takeIf { it.first === call }?.second
        val facts = entityOperand(receiver)?.let(::entityFacts)
        val type = try {
            NbtHostAddresses.viewType(host, facts, explicit, expected)
        } catch (failure: ContextAccessException) {
            invalid(failure.message.orEmpty())
        } catch (failure: IllegalArgumentException) {
            invalid(failure.message.orEmpty())
        }
        return nbtAddress(type, NbtAddressOperation.DAT, listOf(receiver))
    }
    if (!NbtSchemaResolver.isAddress(host) || name !in setOf("path", "view", "copyFrom")) return null
    val args = arguments.expressionList()?.expression().orEmpty()
    if (arguments.callArgumentList() != null) unsupported(Fallback.MEMBER_ACCESS, call)
    return when (name) {
        "copyFrom" -> {
            if (host !is MCFPPNBTRefType || call.arguments().readOnlyArgs() != null || args.size != 1)
                invalid("copyFrom requires one NBTRef of the same type")
            val source = boundValue(contextualExpression(args.single(), host))
            if (source.type != receiver.type) invalid("copyFrom requires NBT references with the same stored type")
            instructions += NbtCopy(receiver, source)
            knowledge.replaceAll { _, _ -> TypeKnowledge.Unknown }
            ValueRef.Result(MCFPPPrivateType.Void.typeId, -1)
        }
        "view" -> {
            if (args.isNotEmpty()) invalid("view takes no value arguments")
            val schema = schemaArgument(call) ?: invalid("view requires a schema type")
            NbtSchemaResolver.viewConflict(host, schema)?.let { invalid(it) }
            nbtAddress(MCFPPNBTViewType(schema), NbtAddressOperation.VIEW, listOf(receiver))
        }
        else -> {
            val valueType = schemaArgument(call) ?: invalid("path requires a type argument")
            if (args.size != 1) invalid("path requires one string argument")
            nbtAddress(MCFPPNBTRefType(valueType), NbtAddressOperation.PATH,
                listOf(receiver, boundValue(contextualExpression(args.single(), MCFPPBaseType.String))))
        }
    }
}

internal fun PrimitiveLowering.nbtField(receiver: ValueRef, field: Parser.VarWithSuffixContext): ValueRef {
    val host = types.getValue(receiver.type)
    val name = field.Identifier().canonicalName
    val declaration = NbtSchemaResolver.field(host, name) ?: unsupported(Fallback.MEMBER_ACCESS, field)
    val owner = declaration.declaredParentTemplate
    if (owner != null && function.accessTo(owner) < declaration.accessModifier) unsupported(Fallback.MEMBER_ACCESS, field)
    val address = nbtAddress(MCFPPNBTRefType(declaration.type), NbtAddressOperation.FIELD, listOf(receiver), name)
    return nbtIndices(address, field.identifierSuffix())
}

internal fun PrimitiveLowering.nbtIndices(address: ValueRef, indices: List<Parser.IdentifierSuffixContext>): ValueRef =
    indices.fold(address) { receiver, index ->
        val layout = NbtSchemaResolver.index(types.getValue(receiver.type)) ?: unsupported(Fallback.INDEX_ACCESS, index)
        val input = index.expression() ?: unsupported(Fallback.INDEX_ACCESS, index)
        val key = boundValue(contextualExpression(input, layout.keyType))
        if (key.type != layout.keyType.typeId) invalid("NBT address index requires '${layout.keyType}'")
        nbtAddress(MCFPPNBTRefType(layout.valueType), NbtAddressOperation.INDEX, listOf(receiver, key))
    }
