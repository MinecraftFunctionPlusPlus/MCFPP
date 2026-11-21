package top.mcfpp.compiler

import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.library.api.CompilerHostSettings
import top.mcfpp.util.LogLevel
import java.util.concurrent.locks.ReentrantLock

/**
 * Serialized, AutoCloseable boundary around the compiler's process-global state.
 * Guarantees deterministic initialization, mutual exclusion for embedded hosts/tests,
 * and complete cleanup (including URLClassLoader handles and GlobalScope) on close.
 */
class CompilationSession private constructor(
    private val hostSettings: CompilerHostSettings,
) : AutoCloseable {
    private var closed = false

    fun configure(config: ProjectConfig) {
        check(!closed) { "CompilationSession is already closed" }
        Project.config = config
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            Project.closeCompilation()
        } finally {
            try {
                hostSettings.restore()
            } finally {
                sessionLock.unlock()
            }
        }
    }

    companion object {
        private val sessionLock = ReentrantLock()

        fun open(logLevel: LogLevel = LogLevel.INFO): CompilationSession {
            sessionLock.lock()
            val saved = try {
                CompilerHostSettings().also {
                    CompilerHostSettings.applyDefaults(logLevel)
                }
            } catch (t: Throwable) {
                sessionLock.unlock()
                throw t
            }
            return CompilationSession(saved)
        }

        inline fun <T> runIsolated(logLevel: LogLevel = LogLevel.INFO, block: (CompilationSession) -> T): T =
            open(logLevel).use(block)
    }
}
