package top.mcfpp

import top.mcfpp.compiler.CompilationSession

object CompileSettings {
    internal class State {
        var isDebug = false
        var ignoreStdLib = false
        var isLib = false
        var maxWhileInline = 32
        var printAll = false
        var foldIRConstants = true
    }

    private val state get() = CompilationSession.currentState.settings

    /**
     * 是否是debug模式
     */
    var isDebug: Boolean
        get() = state.isDebug
        set(value) { state.isDebug = value }

    /**
     * 是否忽略标准库
     */
    var ignoreStdLib: Boolean
        get() = state.ignoreStdLib
        set(value) { state.ignoreStdLib = value }

    /**
     * 是否是库（不用包含入口函数）
     */
    var isLib: Boolean
        get() = state.isLib
        set(value) { state.isLib = value }

    /**
     * 最大循环内联次数
     */
    var maxWhileInline: Int
        get() = state.maxWhileInline
        set(value) { state.maxWhileInline = value }

    /**
     * 是否输出全部编译结果
     */
    var printAll: Boolean
        get() = state.printAll
        set(value) { state.printAll = value }

    /** Internal optimization switch for the migrated IR; language binding always runs. */
    var foldIRConstants: Boolean
        get() = state.foldIRConstants
        set(value) { state.foldIRConstants = value }
}
