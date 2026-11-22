package top.mcfpp.util

import top.mcfpp.compiler.CompilationSession

object TempPool {
    internal data class State(
        var varCount: Int = 0,
        var functionCount: Int = 0,
        var functionParam: Int = 0,
        var anonymousTemplateCount: Int = 0,
        var namespaceCount: Int = 0,
    )

    private val state get() = CompilationSession.currentState.temporaries

    var varCount: Int
        get() = state.varCount
        set(value) { state.varCount = value }

    var functionCount: Int
        get() = state.functionCount
        set(value) { state.functionCount = value }

    var functionParam: Int
        get() = state.functionParam
        set(value) { state.functionParam = value }

    var anonymousTemplateCount: Int
        get() = state.anonymousTemplateCount
        set(value) { state.anonymousTemplateCount = value }

    var namespaceCount: Int
        get() = state.namespaceCount
        set(value) { state.namespaceCount = value }

    private fun nextVarId(): Int {
        return varCount++
    }

    @JvmStatic
    fun getVarIdentify(): String {
        return "temp_${nextVarId()}"
    }

    private fun nextFunctionId(): Int {
        return functionCount++
    }

    @JvmStatic
    fun getFunctionIdentify(prefix: String): String {
        return "${prefix}_${nextFunctionId()}"
    }

    private fun nextAnonymousTemplateID(): Int {
        return anonymousTemplateCount++
    }

    @JvmStatic
    fun getAnonymousTemplateIdentify(): String {
        return "data-${nextAnonymousTemplateID()}"
    }

    private fun nextNamespaceID(): Int {
        return namespaceCount++
    }

    @JvmStatic
    fun getNamespaceIdentify(): String {
        return "namespace_${nextNamespaceID()}"
    }

    private fun nextFunctionParamID(): Int {
        return functionParam++
    }

    @JvmStatic
    fun getFunctionParamIdentify(): String {
        return "p${nextFunctionParamID()}"
    }
}
