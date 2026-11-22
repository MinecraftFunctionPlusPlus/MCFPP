package top.mcfpp.analysis

import com.alibaba.fastjson2.JSON
import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.model.function.Function

internal enum class PrimitiveFallbackReason {
    BODY_UNAVAILABLE,
    CONTEXT_PARAMETER,
    MEMBER_FUNCTION,
    NATIVE_FUNCTION,
    GENERIC_FUNCTION,
    UNSUPPORTED_SIGNATURE,
    PREBOUND_LOCAL,
    MISSING_RETURN,
    CAPTURED_RUNTIME_EFFECT,
    UNSUPPORTED_CONSTRUCT,
    RAW_COMMAND_INTERPOLATION,
    IMPORTED_LOCAL,
    UNSUPPORTED_TYPE,
    UNBOUND_REFERENCE,
    TEMPLATE_LITERAL,
    MEMBER_ACCESS,
    OPTIONAL_OPERATOR,
    INDEX_ACCESS,
    COLLECTION_OPERATION,
    UNSUPPORTED_OPERATOR,
    MACRO_CALL,
    GENERIC_CALL,
    UNSUPPORTED_CALL,
    DEFAULT_ARGUMENT,
    LAMBDA_CALL,
    UNSUPPORTED_CAST,
}

/** Opt-in records are collected from each test worker's captured output or from the CLI. */
internal object PrimitiveFallbackTelemetry {
    fun record(function: Function, reason: PrimitiveFallbackReason, site: ParserRuleContext?): Boolean {
        if (System.getProperty("mcfpp.irFallbackReport") == "true") {
            val event = linkedMapOf(
                "reason" to reason.name,
                "namespace" to function.namespace,
                "function" to function.identifier,
                "file" to function.declarationFile?.absolutePath,
                "line" to site?.start?.line,
                "syntax" to site?.javaClass?.simpleName,
            )
            println("MCFPP_IR_FALLBACK " + JSON.toJSONString(event))
        }
        return false
    }
}
