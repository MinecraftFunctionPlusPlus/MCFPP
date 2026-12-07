package top.mcfpp.library.api

import top.mcfpp.CompileSettings
import top.mcfpp.util.LogLevel
import top.mcfpp.util.LogProcessor

/** Initialize invocation settings in the active compiler state. */
internal object CompilerHostSettings {
    fun applyDefaults(level: LogLevel) {
        CompileSettings.isDebug = false
        CompileSettings.ignoreStdLib = false
        CompileSettings.isLib = false
        CompileSettings.maxWhileInline = 32
        CompileSettings.printAll = false
        LogProcessor.level = level
    }
}
