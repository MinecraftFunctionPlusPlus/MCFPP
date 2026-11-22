package top.mcfpp.compiler

import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.util.LogLevel

/** An isolated compiler context that closes its library handles and restores the caller's context. */
class CompilationSession private constructor(
    private val state: CompilerState,
    private val previous: CompilerState?,
) : AutoCloseable {
    private val owner = Thread.currentThread()
    private var closed = false

    fun configure(config: ProjectConfig) {
        checkActive()
        Project.config = config
    }

    private fun checkActive() {
        check(!closed) { "CompilationSession is already closed" }
        check(Thread.currentThread() === owner && currentState === state) {
            "CompilationSession must be used on its owning thread in nesting order"
        }
    }

    override fun close() {
        if (closed) return
        checkActive()
        closed = true
        try {
            Project.closeCompilation()
        } finally {
            restore(previous)
        }
    }

    companion object {
        private val threadState = ThreadLocal<CompilerState>()
        internal val currentState: CompilerState get() = threadState.get() ?: CompilerState().also(threadState::set)

        private fun restore(previous: CompilerState?) {
            if (previous == null) threadState.remove() else threadState.set(previous)
        }

        /** Binds the state of an externally serialized compiler instance for one call. */
        internal fun <T> withState(state: CompilerState, block: () -> T): T {
            val caller = threadState.get()
            threadState.set(state)
            return try {
                block()
            } finally {
                restore(caller)
            }
        }

        fun open(logLevel: LogLevel = LogLevel.INFO): CompilationSession {
            val previous = threadState.get()
            val state = CompilerState().also { it.diagnostics.level = logLevel }
            return CompilationSession(state, previous).also { threadState.set(state) }
        }

        inline fun <T> runIsolated(logLevel: LogLevel = LogLevel.INFO, block: (CompilationSession) -> T): T =
            open(logLevel).use(block)
    }
}
