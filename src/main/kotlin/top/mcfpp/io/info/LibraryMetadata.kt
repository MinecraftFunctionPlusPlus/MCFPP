package top.mcfpp.io.info

import top.mcfpp.compiler.CompilationSession
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.GenericDataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.FunctionTag
import java.util.IdentityHashMap

/** Metadata graph memoization and construction context belong to one compilation project. */
object LibraryMetadata {
    internal class State {
        var function: Function? = null
        var abstractTemplate: DataTemplate? = null
        var template: DataTemplate? = null
        var genericTemplate: DataTemplate? = null
        val templateCache = IdentityHashMap<DataTemplate, DataTemplateInfo>()
        val genericTemplateCache = IdentityHashMap<GenericDataTemplate, GenericDataTemplateInfo>()
        val decodedTemplates = HashMap<DataTemplateInfo, DataTemplate>()
        val decodedGenericTemplates = HashMap<GenericDataTemplateInfo, GenericDataTemplate>()
        val tagCache = HashMap<FunctionTagInfo, FunctionTag>()
    }

    internal val state get() = CompilationSession.currentState.libraryMetadata

    fun reset() {
        AbstractFunctionInfo.currFunction = null
        AbstractTemplateInfo.currTemplate = null
        DataTemplateInfo.resetCaches()
        GenericDataTemplateInfo.resetCaches()
        FunctionTagInfo.resetCache()
    }
}
