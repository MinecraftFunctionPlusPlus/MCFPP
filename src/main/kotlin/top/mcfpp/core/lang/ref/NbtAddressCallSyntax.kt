package top.mcfpp.core.lang.ref

import top.mcfpp.antlr.positionalArguments
import top.mcfpp.antlr.mixedArguments

import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.lib.EntityFacts
import top.mcfpp.library.syntax.lookupName
import top.mcfpp.type.MCFPPGenericParamType
import top.mcfpp.type.MCFPPNBTRefType
import top.mcfpp.type.MCFPPNBTViewType
import top.mcfpp.type.MCFPPType

/** Shared parsing and validation for `.dat<S>()`, `.view<S>()`, and `.path<T>(fragment)` calls. */
internal object NbtAddressCallSyntax {
    sealed interface AddressCall {
        data class View(val type: MCFPPNBTViewType) : AddressCall
        data class Path(val valueType: MCFPPType, val fragment: Parser.ExpressionContext, val resultType: MCFPPNBTRefType) : AddressCall
    }

    fun isDatCall(receiverType: MCFPPType, call: Parser.FunctionCallContext): Boolean =
        call.namespaceID().lookupName == "dat" && NbtHostAddresses.supports(receiverType)

    fun isAddressCall(receiverType: MCFPPType, call: Parser.FunctionCallContext): Boolean =
        NbtSchemaResolver.isAddress(receiverType) && call.namespaceID().lookupName in setOf("path", "view")

    fun parseDat(
        receiverType: MCFPPType,
        facts: EntityFacts?,
        call: Parser.FunctionCallContext,
        expected: MCFPPType?,
        resolveSchema: (Parser.ExpressionContext) -> MCFPPType,
    ): MCFPPNBTViewType {
        val args = call.arguments()
        if (args.normalArgs().mixedArguments() != null || !args.normalArgs().positionalArguments().isNullOrEmpty())
            throw ContextAccessException("dat takes no value arguments")
        val schema = args.readOnlyArgs()?.let { supplied ->
            val syntax = supplied.expressionList()?.expression()?.singleOrNull()
                ?: throw ContextAccessException("dat requires one schema type argument")
            resolveSchema(syntax)
        }
        return NbtHostAddresses.viewType(receiverType, facts, schema, expected)
    }

    fun parseAddressCall(
        receiverType: MCFPPType,
        call: Parser.FunctionCallContext,
        resolveType: (Parser.ExpressionContext, String) -> MCFPPType,
    ): AddressCall {
        val name = call.namespaceID().lookupName
        val typeSyntax = call.arguments().readOnlyArgs()?.expressionList()?.expression()?.singleOrNull()
            ?: throw ContextAccessException("$name requires one type argument")
        val type = resolveType(typeSyntax, name)
        val args = call.arguments().normalArgs()
        val inputs = args.positionalArguments().orEmpty()
        if (name == "view") {
            if (args.mixedArguments() != null || inputs.isNotEmpty())
                throw ContextAccessException("view takes no value arguments")
            NbtSchemaResolver.viewConflict(receiverType, type)?.let { throw ContextAccessException(it) }
            return AddressCall.View(MCFPPNBTViewType(type))
        }
        val input = inputs.singleOrNull()?.takeIf { args.mixedArguments() == null }
            ?: throw ContextAccessException("path requires one string argument")
        if (type !is MCFPPGenericParamType && !type.hasRuntimeRepresentation)
            throw ContextAccessException("NBT path requires a type with a runtime storage layout")
        return AddressCall.Path(type, input, MCFPPNBTRefType(type))
    }
}
