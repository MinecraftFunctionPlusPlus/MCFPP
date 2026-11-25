package top.mcfpp.mni.expand

import top.mcfpp.mni.api.*

internal enum class ValidationPhase { PRE_EXPANSION, FINAL }
internal data class ValidationRegion(val id: RegionId, val type: TypeRef<*>, val callback: Boolean = false)

/** Bindings are compiler-issued capabilities, never inferred from a symbol's display name. */
internal class ValidationEnvironment(
    val arena: CodeArena,
    externalBindings: List<Ref<*>> = emptyList(),
    functions: List<FunctionRef<*>> = emptyList(),
    inlineTargets: List<FunctionRef<*>> = emptyList(),
    val resultRegion: ValidationRegion? = null,
    types: List<TypeRef<*>> = emptyList(),
    fieldCapabilities: Set<FieldKey>? = null
) {
    val externalBindings = immutableList(externalBindings)
    val functions = immutableList(functions)
    val inlineTargets = immutableList(inlineTargets)
    val types = immutableList(types)
    val fieldCapabilities = fieldCapabilities?.let(::immutableSet)
}

internal sealed interface ValidationResult {
    val code: Code
    val environment: ValidationEnvironment
}
internal sealed class PrevalidatedCode : ValidationResult
internal sealed class ValidatedCode : ValidationResult
