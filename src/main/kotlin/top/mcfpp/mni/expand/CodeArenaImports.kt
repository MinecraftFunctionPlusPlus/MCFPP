package top.mcfpp.mni.expand

import top.mcfpp.mni.api.*

/** Each invocation clones internal bindings once; free bindings retain their original handles. */
internal fun <C : Code> CodeArena.importTree(
    code: C,
    targetScope: ScopeId,
    origin: Origin? = null,
    externalBindings: Map<SymbolId, Ref<*>> = emptyMap(),
    contextBindings: Map<ExecutionContextId, ExecutionContextFrame> = emptyMap()
): C {
    requireScope(targetScope)
    if ((code as OwnedCode).metadata.sessionId != sessionId)
        throw CodeModelException(code.source(), "Cross-session code requires an explicit child-tree import")
    return importOwnedChildTree(
        this,
        code,
        targetScope,
        origin,
        externalBindings,
        contextBindings,
        allowCapturedExternalBindings = false
    )
}

/** The compiler exports a live same-root session, explicitly binding ambient frames and free storage independently. */
internal fun <C : Code> CodeArena.importChildTree(
    sourceArena: CodeArena,
    code: C,
    targetScope: ScopeId,
    origin: Origin? = null,
    externalBindings: Map<SymbolId, Ref<*>> = emptyMap(),
    contextBindings: Map<ExecutionContextId, ExecutionContextFrame> = emptyMap()
): C = importOwnedChildTree(
    sourceArena,
    code,
    targetScope,
    origin,
    externalBindings,
    contextBindings,
    allowCapturedExternalBindings = false
)

/**
 * Explicit macro-child export. This is the only import path that may carry an external binding
 * whose reference already owns a captured address; only [ExpansionSession.importChildResult]
 * calls it, after proving the source is an adopted direct child. Same-family and source-arena
 * ownership are still checked here, and every alias then passes the normal use/location/address
 * validation in [CodeImporter].
 */
internal fun <C : Code> CodeArena.importMacroChildTree(
    sourceArena: CodeArena,
    code: C,
    targetScope: ScopeId,
    origin: Origin? = null,
    externalBindings: Map<SymbolId, Ref<*>> = emptyMap(),
    contextBindings: Map<ExecutionContextId, ExecutionContextFrame> = emptyMap()
): C = importOwnedChildTree(
    sourceArena,
    code,
    targetScope,
    origin,
    externalBindings,
    contextBindings,
    allowCapturedExternalBindings = true
)
