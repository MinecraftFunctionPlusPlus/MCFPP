package top.mcfpp.mni.expand

/** An explicit, short-lived capability to write under an enclosing full compiler savepoint. */
internal class CompilerEnclosingPreparation internal constructor() {
    private var open = true
    private var failure: Throwable? = null

    fun generate(action: () -> Unit) {
        check(open) { "The enclosing compiler preparation is closed" }
        requireSuccessful()
        try {
            action()
        } catch (problem: Throwable) {
            failure = problem
            throw problem
        }
    }

    fun requireSuccessful() {
        failure?.let { throw it }
    }

    fun close() { open = false }
}
