package top.mcfpp.compiler

import top.mcfpp.mni.expand.PreparedCompilerCommit

/** Prepare a replacement state once, leaving the live compiler at its original checkpoint. */
internal fun prepareCheckpoint(
    owner: CompilerState,
    restoreBefore: () -> Unit,
    preserveFunctionCursor: Boolean = false,
    captureAfter: () -> (() -> Unit),
): PreparedCompilerCommit {
    owner.requireActive()
    val functions = if (preserveFunctionCursor) owner.functions else null
    val caller = functions?.currFunction
    val forced = functions?.forcedField
    var failure: Throwable? = null
    val restoreAfter: () -> Unit
    try {
        restoreAfter = captureAfter()
    } catch (problem: Throwable) {
        failure = problem
        throw problem
    } finally {
        try {
            restoreBefore()
        } catch (rollback: Throwable) {
            if (failure == null) throw rollback
            failure.addSuppressed(rollback)
        } finally {
            if (functions != null && caller != null) {
                functions.currFunction = caller
                functions.forcedField = forced
            }
        }
    }
    return object : PreparedCompilerCommit {
        override fun apply() = restoreAfter()
        override fun rollback() = restoreBefore()
    }
}
