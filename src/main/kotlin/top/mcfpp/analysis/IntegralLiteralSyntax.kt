package top.mcfpp.analysis

import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.library.syntax.IntegralLiteralSyntax as ParsedIntegral
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPNBTType
import top.mcfpp.type.MCFPPType

/** Parse a literal's sign before its magnitude, so each signed minimum remains valid. */
internal object IntegralLiteralSyntax {
    sealed interface Result {
        data class Value(val type: MCFPPType, val value: CompilerValue.Integral) : Result
        data class Invalid(val diagnostic: String) : Result
    }

    fun parse(syntax: ParseTree): Result? = when (val parsed = ParsedIntegral.parse(syntax)) {
        is ParsedIntegral.Result.Value -> {
            val type = when (parsed.kind) {
                ParsedIntegral.Kind.BYTE -> MCFPPNBTType.Byte
                ParsedIntegral.Kind.SHORT -> MCFPPNBTType.Short
                ParsedIntegral.Kind.INT -> MCFPPBaseType.Int
                ParsedIntegral.Kind.LONG -> MCFPPNBTType.Long
            }
            Result.Value(type, CompilerValue.Integral(parsed.value))
        }
        is ParsedIntegral.Result.Invalid -> Result.Invalid(parsed.diagnostic)
        null -> null
    }
}
