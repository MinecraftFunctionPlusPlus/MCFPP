package top.mcfpp.mni.expand

import top.mcfpp.mni.api.*
import top.mcfpp.model.function.OverloadOrdering
import top.mcfpp.model.function.RankedOverload
import top.mcfpp.type.TypeId

internal object SourceCallResolution {
    fun selectTarget(
        candidates: List<SourceFunction>,
        readonly: List<BoundExpr>,
        argumentTypes: List<TypeRef<*>?>,
        source: SourceSpan,
        env: BindingEnvironment,
        receiver: TypeRef<*>?
    ): SourceFunction {
        fun match(candidate: SourceFunction): RankedOverload<SourceFunction, TypeRef<*>>? {
            val function = candidate.function as? ImmutableFunctionRef<*> ?: return null
            val params = function.parameters()
            if (readonly.size > candidate.readonlyParameters.size || argumentTypes.size > params.size) return null
            val missingReadonly = (readonly.size until candidate.readonlyParameters.size).toSet()
            val missingNormal = (argumentTypes.size until params.size).toSet()
            if (!candidate.defaultedReadonlyParameters.containsAll(missingReadonly) ||
                !candidate.defaultedNormalParameters.containsAll(missingNormal)
            ) return null
            if (readonly.any { it.constant == null }) return null
            if (!SourceDefaultBinder.acceptsPrepared(candidate, readonly, env.types)) return null
            val entityReceiver = receiver?.let { env.types.facts(it).id as? TypeId.Applied }
                ?.constructor == TypeId.Builtin("EntityRef")
            val receiverTarget = if (receiver == null) null else if (entityReceiver)
                candidate.declaredEntityReceiver ?: candidate.declaredReceiver else candidate.declaredReceiver
            val targetTypes = listOfNotNull(receiverTarget) + candidate.readonlyParameters.take(readonly.size).map { it.type } +
                params.take(argumentTypes.size).map { it.type() }
            val ranks = arrayListOf<Int>()
            if (receiverTarget != null) ranks += env.types.conversionRank(requireNotNull(receiver), receiverTarget) ?: return null
            for ((actual, target) in readonly.map { it.type }.zip(candidate.readonlyParameters.map { it.type })) {
                ranks += env.types.conversionRank(actual, target) ?: return null
            }
            for ((param, actual) in params.take(argumentTypes.size).zip(argumentTypes)) {
                if (actual == null) {
                    ranks += 0
                } else {
                    ranks += env.types.conversionRank(actual, param.type()) ?: return null
                }
            }
            return RankedOverload(
                candidate,
                immutableList(ranks),
                immutableList(targetTypes),
                missingReadonly.size + missingNormal.size
            )
        }
        val matches = candidates.mapNotNull(::match)
        val best = OverloadOrdering.best(matches, env.types::isSubtype)
        return best.singleOrNull()?.declaration ?: fail(
            source,
            when {
                candidates.isEmpty() -> "No declaration snapshot contains this function"
                matches.isEmpty() -> "No overload accepts these source argument types and defaults"
                else -> "The source call is ambiguous"
            }
        )
    }

    fun validateSelectedArguments(
        target: SourceFunction,
        readonly: List<BoundExpr>,
        arguments: List<BoundCallArgument>,
        source: SourceSpan,
        env: BindingEnvironment
    ): List<BoundCallArgument> {
        if (readonly.size > target.readonlyParameters.size)
            fail(source, "Too many readonly arguments for the selected declaration")
        for ((value, parameter) in readonly.zip(target.readonlyParameters)) {
            if (value.constant == null) fail(value.source, "Readonly arguments require a proven closed constant")
            if (env.types.conversionRank(value.type, parameter.type) == null)
                fail(value.source, "Readonly argument type does not match the selected declaration")
        }
        val function = target.function as? ImmutableFunctionRef<*>
            ?: fail(source, "Call target is not a compiler-issued immutable function snapshot")
        if (arguments.size > function.parameters().size) fail(source, "Too many normal arguments")
        return arguments.mapIndexed { index, argument ->
            val parameter = function.parameters()[index]
            when (argument) {
                is BoundCallArgument.Value -> when (parameter.mode()) {
                    ParamMode.VALUE -> {
                        if (env.types.conversionRank(argument.expression.type, parameter.type()) == null)
                            fail(argument.source, "Argument type does not match the selected function")
                        argument
                    }
                    ParamMode.CONST -> {
                        if (function.kind != FunctionKind.MACRO || argument.expression.constant == null)
                            fail(argument.source, "CONST requires a proven constant argument to a macro")
                        if (env.types.conversionRank(argument.expression.type, parameter.type()) == null)
                            fail(argument.source, "CONST argument type does not match the selected macro")
                        argument.copy(mode = ParamMode.CONST)
                    }
                    ParamMode.REF -> fail(argument.source, "Compiler-only REF parameters require compiler-issued location handles; public source calls pass ScoreRef or NBTRef<T> as VALUE")
                    ParamMode.INLINE -> if (function.runtimeTraversal != null) argument else
                        fail(argument.source, "INLINE requires a static lambda body or ordinary source function; dynamic function values cannot be expanded")
                }
                is BoundCallArgument.Reference -> {
                    if (function.kind != FunctionKind.MACRO || parameter.mode() != ParamMode.REF)
                        fail(argument.source, "Only macro REF parameters accept explicit ref arguments")
                    if (!argument.location.writable || !parameter.type().sameType(argument.location.type))
                        fail(argument.source, "REF requires a writable location with the exact parameter type")
                    argument
                }
                is BoundCallArgument.Callback -> {
                    if (function.kind != FunctionKind.MACRO || parameter.mode() != ParamMode.INLINE)
                        fail(argument.source, "Only macro INLINE parameters accept callback syntax")
                    val expected = parameter.inlineSignature() ?: parameter.type().inlineSignature()
                        ?: fail(argument.source, "Selected INLINE parameter has no callback signature")
                    val expectedType = env.types.inlineType(expected)
                        ?: fail(argument.source, "Selected callback signature is outside the type snapshot")
                    if (!expectedType.sameType(argument.callback.callbackType))
                        fail(argument.source, "Callback signature does not match the selected macro parameter")
                    argument
                }
            }
        }
    }


    private fun fail(source: SourceSpan, message: String): Nothing = throw SourceBindingFailure(source, message)
}
