package top.mcfpp.mni.expand

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.Effect
import top.mcfpp.analysis.EffectAnalysis
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.mni.NativeCallContext
import top.mcfpp.mni.api.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPPrivateType

/** Keep literal command statements on the normal call plan when a traversal inserts a callback. */
internal object CollectionCallbackCommand {
    private const val name = "\$collection_callback_command"
    private val method = CollectionCallbackCommand::class.java.getMethod("emit", NativeCallContext::class.java)

    fun prepare(catalog: SourceTypeCatalog, universe: Long, declarations: MutableMap<FunctionKey, Function>): SourceFunction {
        val native = NativeFunction(name, "mcfpp.lang", method).apply {
            appendNormalParam(MCFPPBaseType.String, "command")
        }
        val key = FunctionKey(universe, "collection:$name")
        val signature = FunctionSignature.of(listOf(ParameterView.of("command", catalog.ref(MCFPPBaseType.String), ParamMode.VALUE)),
            catalog.ref(MCFPPPrivateType.Void))
        declarations[key] = native
        return SourceFunction(name, ImmutableFunctionRef(key, name, signature, FunctionKind.NATIVE), effect = BoundEffect.UNKNOWN)
    }

    fun bind(syntax: P.OrgCommandContext, environment: BindingEnvironment, source: SourceSpan): BoundSourceStatement? {
        val target = environment.functions(name).singleOrNull() ?: return null
        val parts = syntax.orgCommandContent().map { it.OrgCommandText()?.text ?: return null }
        val text = ConstantValue.Text(parts.joinToString("").trim())
        val argument = BoundCallArgument.Value(BoundExpr(BoundExprNode.Literal(text),
            environment.types.ref(MCFPPBaseType.String), text, BoundEffect.PURE, source))
        val call = SourceCall(name, target, emptyList(), listOf(argument), source,
            listOf(SourceEvaluationArgument.Normal(argument)), listOf(BoundEffect.UNKNOWN), BoundEffect.UNKNOWN)
        return BoundSourceStatement.Evaluate(BoundExpr(BoundExprNode.Call(call), target.function.returnType(),
            null, call.effect, source), source)
    }

    fun matches(function: Function): Boolean = function is NativeFunction && function.javaMethod == method

    @JvmStatic
    fun emit(context: NativeCallContext) {
        val value = CompilerPlanValues.unwrap(requireNotNull(context.argumentSnapshot(0))) as CompilerValue.Text
        val observed = StorageAccess.visibleValues(Function.currField)
        StorageAccess.flush(observed)
        Function.addCommand(value.value)
        val effect = EffectAnalysis.rawCommandEffect(value.value)
        EffectAnalysis.recordEffect(effect)
        if (effect == Effect.Unknown) {
            val objective = EffectAnalysis.fixedScoreSetObjective(value.value)
            if (objective == null) StorageAccess.barrier(observed) else StorageAccess.barrierAfterScoreSet(observed, objective)
        }
    }
}
