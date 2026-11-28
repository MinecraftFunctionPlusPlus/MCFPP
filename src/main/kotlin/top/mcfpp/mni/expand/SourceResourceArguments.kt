package top.mcfpp.mni.expand

import top.mcfpp.analysis.ResourceArgument
import top.mcfpp.mni.api.ConstantValue
import top.mcfpp.mni.api.FunctionKind
import top.mcfpp.mni.api.ImmutableFunctionRef
import top.mcfpp.mni.api.SourceSpan

internal class SourceResourceArguments(private val environment: SourceProjectionEnvironment) {
    private val macros by lazy {
        (environment.macros.namespaces.values.flatMap { it.functions } + environment.macros.memberFunctions)
            .associateBy { it.reference.key }
    }

    fun check(target: SourceFunction, index: Int, constant: ConstantValue?, source: SourceSpan) {
        val value = constant as? ConstantValue.Text ?: return
        val function = target.function as? ImmutableFunctionRef<*> ?: return
        val kind = if (function.kind == FunctionKind.MACRO)
            macros[function.key]?.prepared?.parameters?.getOrNull(index)?.resourceKind
        else environment.bindings.resourceKind(function.key, index)
        if (kind == null) return
        val reference = ResourceArgument(kind, value.value, source)
        reference.warning()?.let { message ->
            val session = environment.session
            session.transaction.warning(ExpansionDiagnostic(reference.source, message, session.budget.frames()))
        }
    }
}
