package top.mcfpp.analysis

import top.mcfpp.antlr.positionalArguments
import top.mcfpp.antlr.mixedArguments

import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.compiler.CompilerResourceIndex
import top.mcfpp.core.lang.Var
import top.mcfpp.mni.api.SourceSpan
import top.mcfpp.mni.expand.StructuredSourceFacts
import top.mcfpp.model.function.Function
import top.mcfpp.util.LogProcessor

internal data class ResourceArgument(val kind: String, val id: String, val source: SourceSpan) {
    fun warning(): String? = if (CompilerResourceIndex.isMissing(kind, id)) "Unknown $kind resource '$id'" else null

    fun report() {
        warning()?.let { LogProcessor.warnAt(source, it) }
    }
}

internal object ResourceArguments {
    fun check(target: Function, arguments: List<Var<*>>, syntax: Parser.ArgumentsContext) {
        if (target.normalParams.none { it.resourceKind != null }) return
        val normal = syntax.normalArgs()
        val sites = normal.mixedArguments()?.callArgument()?.filter { it.ASSIGNMENT() == null }?.map { it.expression() }
            ?: normal.positionalArguments().orEmpty()
        check(target, arguments, sites)
    }

    fun check(target: Function, arguments: List<Var<*>>, sites: List<ParserRuleContext?>) {
        target.normalParams.forEachIndexed { index, parameter ->
            val kind = parameter.resourceKind ?: return@forEachIndexed
            val site = sites.getOrNull(index) ?: return@forEachIndexed
            val argument = arguments.getOrNull(index)?.takeUnless { it.isError || it.symbol?.forceRuntime == true }
                ?: return@forEachIndexed
            reference(kind, StorageAccess.snapshot(argument), site)?.report()
        }
    }

    fun reference(kind: String, value: CompilerValue?, site: ParserRuleContext): ResourceArgument? {
        val text = (if (value is CompilerValue.Typed) value.payload else value) as? CompilerValue.Text ?: return null
        return ResourceArgument(kind, text.value, StructuredSourceFacts.span(site))
    }
}

internal fun PrimitiveLowering.recordResourceArguments(
    target: Function,
    arguments: List<ValueRef?>,
    sites: List<ParserRuleContext>,
) {
    if (exploratory) return
    target.normalParams.forEachIndexed { index, parameter ->
        val kind = parameter.resourceKind ?: return@forEachIndexed
        val site = sites.getOrNull(index) ?: return@forEachIndexed
        val value = when (val argument = arguments.getOrNull(index)) {
            is ValueRef.Constant -> argument.value
            is ValueRef.Result -> if (runtime(argument)) null else provenConstants[argument.instruction]
            else -> null
        }
        ResourceArguments.reference(kind, value, site)?.let(resourceArguments::add)
    }
}
