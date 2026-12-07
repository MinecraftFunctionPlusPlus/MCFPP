package top.mcfpp.analysis.lambda

import top.mcfpp.library.syntax.canonicalName
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.io.MCFPPFile
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.SpecializationPolicy
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.model.scope.IScopeWithType
import top.mcfpp.model.scope.SimpleScopeWithType
import top.mcfpp.mni.api.SourceSpan
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPFunctionType
import top.mcfpp.type.MCFPPFunctionType.ExecutionCategory
import top.mcfpp.type.MCFPPGenericParamType
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.TypeRelations
import top.mcfpp.type.UnresolvedType
import top.mcfpp.util.StringHelper.splitNamespaceID

/**
 * Source-level target-signature binding for ordinary synchronous lambdas and function
 * references. Parsing and the runtime function-value representation stay outside this
 * object: it consumes real parse-tree nodes plus already resolved types and functions,
 * and it never executes the lambda body.
 */
internal object LambdaBinding {

    enum class DiagnosticCode {
        MISSING_TARGET_SIGNATURE,
        MISSING_PARAMETER_TYPE,
        PARAMETER_COUNT_MISMATCH,
        PARAMETER_TYPE_MISMATCH,
        UNBOUND_IT,
        AMBIGUOUS_TARGET,
        NO_MATCHING_TARGET,
        UNSUPPORTED_EXECUTION_CATEGORY,
        MISSING_RETURN,
        RETURN_TYPE_MISMATCH,
        UNRESOLVED_RETURN_TYPE
    }

    data class Diagnostic(
        val source: SourceSpan,
        val code: DiagnosticCode,
        val message: String
    ) {
        fun render(): String = "$source: $message"
    }

    sealed interface Result<out T> {
        data class Bound<T>(val value: T) : Result<T>
        data class Rejected(val diagnostic: Diagnostic) : Result<Nothing>
    }

    data class Parameter(
        val name: String,
        val type: MCFPPType,
        /** True when this parameter was supplied by the target signature (including `it`). */
        val inferred: Boolean = false,
        /** True only for the implicit single-parameter `it` binding. */
        val implicitIt: Boolean = false
    )

    class BoundLambda(
        val signature: MCFPPFunctionType,
        val parameters: List<Parameter>,
        val implicitIt: Parameter?,
        val resultType: MCFPPType,
        val tailExpression: P.ExpressionContext?,
        val source: SourceSpan
    )

    class BoundReference(
        val name: String,
        val function: Function,
        val signature: MCFPPFunctionType,
        val readonlyTypes: Map<String, MCFPPType>,
        val source: SourceSpan
    )

    /**
     * Resolution hooks owned by the caller. Tests and declaration preparation can supply
     * complete snapshots without touching the global mutable compiler state.
     */
    class Environment(
        val caller: Function? = null,
        val scope: IScopeWithType? = null,
        val resolveType: (P.TypeContext) -> MCFPPType? = { syntax ->
            val lookup = scope ?: MCFPPFile.currFile?.field ?: SimpleScopeWithType.getTypeScope()
            MCFPPType.parseFromContext(syntax, lookup, caller)
        },
        val functions: (String) -> List<Function> = { name ->
            val (namespace, identifier) = name.splitNamespaceID()
            GlobalScope.getFunctionCandidates(namespace, identifier,
                caller?.restoreDeclarationEnvironment()?.field ?: MCFPPFile.currFile?.field)
        },
        val symbolTypes: Map<String, MCFPPType> = emptyMap(),
        val callReturnType: (P.FunctionCallContext) -> MCFPPType? = { null },
        /**
         * Resolves the target signatures of a nested lambda occurrence. The caller owns
         * call/declaration lookup: returning several distinct signatures is reported as an
         * ambiguous target, while an empty list means no target is available and the
         * nested lambda is treated as zero-parameter.
         */
        val lambdaTargets: (P.InlineLambdaContext) -> List<MCFPPFunctionType> = { emptyList() },
        /** Normal argument types resolved in this lambda's lexical scope, without evaluation. */
        val callReturnTypeWithArguments: (P.FunctionCallContext, List<MCFPPType?>) -> MCFPPType? =
            { call, _ -> callReturnType(call) }
    )

    fun bind(
        syntax: P.InlineLambdaContext,
        expected: MCFPPFunctionType?,
        environment: Environment = Environment(),
        inheritedIt: Parameter? = null
    ): Result<BoundLambda> = bindInternal(syntax, expected, environment, inheritedIt)

    /** Ambiguous overloads are rejected at the lambda rather than guessing a signature. */
    fun bind(
        syntax: P.InlineLambdaContext,
        candidates: List<MCFPPFunctionType>,
        environment: Environment = Environment(),
        inheritedIt: Parameter? = null
    ): Result<BoundLambda> {
        val distinct = candidates.distinctBy { it.typeId }
        return when (distinct.size) {
            0 -> rejected(syntax, DiagnosticCode.MISSING_TARGET_SIGNATURE,
                "Cannot infer this lambda's signature: no target function type was supplied")
            1 -> bind(syntax, distinct.single(), environment, inheritedIt)
            else -> rejected(syntax, DiagnosticCode.AMBIGUOUS_TARGET,
                "Cannot infer this lambda's signature: overloaded targets are ambiguous (" +
                    distinct.joinToString { it.typeName } + ")")
        }
    }

    /**
     * Resolves one ordinary function name against a function-value target signature.
     * The ordinary function carries a NORMAL execution category; member references need a
     * receiver and are not represented as bare function values here.
     */
    fun resolveReference(
        name: String,
        target: MCFPPFunctionType,
        candidates: List<Function>,
        site: ParserRuleContext,
        readonlyTypes: Map<String, MCFPPType> = emptyMap()
    ): Result<BoundReference> {
        val matching = candidates.mapNotNull { function ->
            val signature = functionType(function, readonlyTypes) ?: return@mapNotNull null
            function to signature
        }
        val exact = matching.filter { it.second.typeId == target.typeId }
        val compatible = matching.filter { TypeRelations.isSubtype(it.second, target) }
        val selected = when {
            exact.size == 1 -> exact.single()
            exact.size > 1 -> return rejected(site, DiagnosticCode.AMBIGUOUS_TARGET,
                "Function reference '$name' is ambiguous for target ${target.typeName}: " +
                    exact.joinToString { it.second.typeName })
            compatible.size == 1 -> compatible.single()
            compatible.size > 1 -> return rejected(site, DiagnosticCode.AMBIGUOUS_TARGET,
                "Function reference '$name' is ambiguous for target ${target.typeName}: " +
                    compatible.joinToString { it.second.typeName })
            else -> return rejected(site, DiagnosticCode.NO_MATCHING_TARGET,
                "Function reference '$name' has no unique declaration compatible with ${target.typeName}")
        }
        return Result.Bound(BoundReference(name, selected.first, selected.second, readonlyTypes, span(site)))
    }

    /** Resolves the declared normal-parameter type after generic readonly bindings. */
    fun parameterType(
        function: Function,
        index: Int,
        readonlyTypes: Map<String, MCFPPType> = emptyMap()
    ): MCFPPType? {
        val parameter = function.normalParams.getOrNull(index) ?: return null
        return specialize(parameter.type, readonlyTypes)
    }

    fun parameterTypes(function: Function, readonlyTypes: Map<String, MCFPPType> = emptyMap()): List<MCFPPType>? {
        return function.normalParams.map { specialize(it.type, readonlyTypes) ?: return null }
    }

    fun returnType(function: Function, readonlyTypes: Map<String, MCFPPType> = emptyMap()): MCFPPType? =
        specialize(function.returnType, readonlyTypes)

    /** Convenience for generic higher-order functions: substitute T and hand the target to [bind]. */
    fun bindContextualArgument(
        function: Function,
        index: Int,
        syntax: P.InlineLambdaContext,
        readonlyTypes: Map<String, MCFPPType> = emptyMap(),
        environment: Environment = Environment()
    ): Result<BoundLambda> {
        val target = parameterType(function, index, readonlyTypes)
            ?: return rejected(syntax, DiagnosticCode.MISSING_TARGET_SIGNATURE,
                "Parameter ${index + 1} of '${function.identifier}' has no declared type")
        if (target !is MCFPPFunctionType) return rejected(syntax, DiagnosticCode.MISSING_TARGET_SIGNATURE,
            "Parameter ${index + 1} of '${function.identifier}' is '${target.typeName}', not a function type")
        return bind(syntax, target, environment)
    }

    /** A bare ordinary function value always uses the NORMAL execution category. */
    fun functionType(function: Function, readonlyTypes: Map<String, MCFPPType> = emptyMap()): MCFPPFunctionType? {
        val parameters = function.normalParams.map { specialize(it.type, readonlyTypes) ?: return null }
        val result = specialize(function.returnType, readonlyTypes) ?: return null
        return MCFPPFunctionType(parameters, result, ExecutionCategory.NORMAL, function.contextParams.map { it.type })
    }

    private fun specialize(type: MCFPPType, readonlyTypes: Map<String, MCFPPType>): MCFPPType? {
        return when (type) {
            is UnresolvedType -> {
                val scope = SimpleScopeWithType.getTypeScope()
                readonlyTypes.forEach { (name, resolved) -> scope.putType(name, resolved, true) }
                val parsed = MCFPPType.parseFromString(type.originalTypeString, scope) ?: return null
                if (readonlyTypes.isEmpty()) parsed else try {
                    SpecializationPolicy.bind(parsed, readonlyTypes)
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
            is MCFPPGenericParamType -> readonlyTypes[type.identifier]
            else -> if (readonlyTypes.isEmpty()) type else try {
                SpecializationPolicy.bind(type, readonlyTypes).takeUnless {
                    it is UnresolvedType || it is MCFPPGenericParamType
                }
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }

    /** Collection callbacks know their input types before their result is inferred. */
    internal fun bindWithParameterTypes(syntax: P.InlineLambdaContext, parameters: List<MCFPPType>,
                                       environment: Environment): Result<BoundLambda> =
        bindInternal(syntax, MCFPPFunctionType(parameters, MCFPPPrivateType.Void), environment, null, true)

    private fun bindInternal(
        syntax: P.InlineLambdaContext,
        expected: MCFPPFunctionType?,
        environment: Environment,
        inheritedIt: Parameter?,
        inferResult: Boolean = false
    ): Result<BoundLambda> {
        val explicitSyntax = syntax.lambdaParameterList()?.lambdaParameter().orEmpty()
        val explicit = explicitSyntax.isNotEmpty()
        val source = span(syntax)
        if (expected != null && expected.executionCategory != ExecutionCategory.NORMAL) return rejected(
            syntax, DiagnosticCode.UNSUPPORTED_EXECUTION_CATEGORY,
            "Ordinary lambdas cannot target the ${expected.executionCategory.identityName} execution category"
        )

        val resolved = arrayListOf<Parameter>()
        var implicitIt: Parameter? = null
        if (explicit) {
            if (expected != null && explicitSyntax.size != expected.parameters.size) return rejected(
                syntax, DiagnosticCode.PARAMETER_COUNT_MISMATCH,
                "Lambda declares ${explicitSyntax.size} parameter(s) but target ${expected.typeName} expects " +
                    "${expected.parameters.size}"
            )
            for ((index, parameter) in explicitSyntax.withIndex()) {
                val name = parameter.Identifier().canonicalName
                val declared = parameter.type()?.let { typeSyntax ->
                    environment.resolveType(typeSyntax) ?: return rejected(typeSyntax,
                        DiagnosticCode.MISSING_PARAMETER_TYPE,
                        "Cannot resolve lambda parameter '$name' type '${typeSyntax.text}'")
                }
                val targetType = expected?.parameters?.getOrNull(index)
                val type = when {
                    declared != null && targetType != null -> {
                        // The target passes its parameter type; the declared type must accept it.
                        if (!TypeRelations.isSubtype(targetType, declared)) return rejected(parameter,
                            DiagnosticCode.PARAMETER_TYPE_MISMATCH,
                            "Lambda parameter '$name' declares '${declared.typeName}' but target ${expected.typeName} " +
                                "passes '${targetType.typeName}'")
                        declared
                    }
                    declared != null -> declared
                    targetType != null -> targetType
                    else -> return rejected(parameter, DiagnosticCode.MISSING_PARAMETER_TYPE,
                        "Lambda parameter '$name' requires a type annotation; no target signature is available")
                }
                resolved += Parameter(name, type, inferred = declared == null || targetType != null)
            }
        } else if (expected != null) {
            when (expected.parameters.size) {
                0 -> Unit
                1 -> {
                    implicitIt = Parameter("it", expected.parameters.single(), inferred = true, implicitIt = true)
                    resolved += implicitIt
                }
                else -> return rejected(syntax, DiagnosticCode.PARAMETER_COUNT_MISMATCH,
                    "A lambda without a parameter list can only target zero or one parameter, but " +
                        "${expected.typeName} expects ${expected.parameters.size}")
            }
        }

        val visible = LinkedHashMap<String, MCFPPType?>()
        environment.symbolTypes.forEach { (name, type) -> visible[name] = type }
        (inheritedIt?.let(::listOf).orEmpty() + resolved).forEach { visible[it.name] = it.type }

        val expectedResult = expected?.result?.takeUnless { inferResult }
        val body = when (val analysis = LambdaBodyBinding.analyze(syntax, visible, environment, expectedResult)) {
            is Result.Bound -> analysis.value
            is Result.Rejected -> return analysis
        }
        val tail = body.tail
        val tailType = body.tailType
        val sourceResults = body.returned.map { it.type } + listOfNotNull(tailType)

        val resultType: MCFPPType
        if (expected != null && !inferResult) {
            if (tail != null && tailType == null && !isVoid(expected.result)) return rejected(tail,
                DiagnosticCode.UNRESOLVED_RETURN_TYPE,
                "Cannot resolve the lambda tail expression type '${tail.text}' for target ${expected.typeName}")
            if (isVoid(expected.result)) {
                body.returned.firstOrNull { it.type != MCFPPPrivateType.Void }?.let { returned ->
                    return Result.Rejected(diagnostic(returned.site,
                        DiagnosticCode.RETURN_TYPE_MISMATCH,
                        "Void lambda cannot return a value of type '${returned.type.typeName}'"))
                }
                resultType = MCFPPPrivateType.Void
            } else {
                if (sourceResults.isEmpty()) return rejected(syntax.lambdaBody(),
                    DiagnosticCode.MISSING_RETURN,
                    "Lambda targeting '${expected.result.typeName}' has no return value on its completion path")
                for (returned in body.returned) {
                    val actual = returned.type
                    if (TypeRelations.resolveImplicitConversion(actual, expected.result) == null)
                        return Result.Rejected(returned.site.let {
                            diagnostic(it, DiagnosticCode.RETURN_TYPE_MISMATCH,
                                "Lambda return type '${actual.typeName}' is not assignable to '${expected.result.typeName}'")
                        })
                }
                if (tailType != null && TypeRelations.resolveImplicitConversion(tailType, expected.result) == null)
                    return rejected(tail!!, DiagnosticCode.RETURN_TYPE_MISMATCH,
                        "Lambda tail expression type '${tailType.typeName}' is not assignable to '${expected.result.typeName}'")
                resultType = expected.result
            }
        } else {
            if (explicit && resolved.any { it.type is MCFPPGenericParamType }) return rejected(syntax,
                DiagnosticCode.MISSING_TARGET_SIGNATURE,
                "Cannot infer the lambda result from unresolved generic parameter types")
            if (tail != null && tailType == null) return rejected(tail,
                DiagnosticCode.UNRESOLVED_RETURN_TYPE,
                "Cannot resolve the lambda tail expression type '${tail.text}'; provide a target signature " +
                    "or an inferable expression")
            if (sourceResults.isEmpty()) resultType = MCFPPPrivateType.Void
            else {
                val distinct = sourceResults.distinctBy { it.typeId }
                resultType = if (distinct.size == 1) distinct.single() else {
                    if (sourceResults.any { expressionTypeUnknown(it) }) return rejected(syntax,
                        DiagnosticCode.UNRESOLVED_RETURN_TYPE,
                        "Cannot infer a common lambda return type from unresolved result expressions")
                    top.mcfpp.type.MCFPPUnionType(*distinct.toTypedArray())
                }
            }
        }

        val signature = MCFPPFunctionType(resolved.map { it.type }, resultType, ExecutionCategory.NORMAL, expected?.contexts.orEmpty())
        return Result.Bound(BoundLambda(signature, resolved, implicitIt, resultType, tail, source))
    }

    private fun isVoid(type: MCFPPType): Boolean = type == MCFPPPrivateType.Void
    private fun expressionTypeUnknown(type: MCFPPType): Boolean = type == MCFPPBaseType.Any

    private fun rejected(site: ParserRuleContext, code: DiagnosticCode, message: String): Result<Nothing> =
        Result.Rejected(diagnostic(site, code, message))

    internal fun diagnostic(site: ParserRuleContext, code: DiagnosticCode, message: String): Diagnostic =
        Diagnostic(span(site), code, message)

    private fun span(context: ParserRuleContext): SourceSpan {
        val first = context.start
        val last = context.stop ?: first
        val start = first.startIndex.coerceAtLeast(0)
        val text = last.text.orEmpty()
        val lines = text.split('\n')
        return SourceSpan(
            first.tokenSource?.sourceName?.takeIf { it.isNotBlank() } ?: "<lambda>",
            start,
            (last.stopIndex + 1).coerceAtLeast(start),
            first.line.coerceAtLeast(1),
            first.charPositionInLine + 1,
            last.line.coerceAtLeast(first.line) + lines.size - 1,
            if (lines.size == 1) last.charPositionInLine + text.length + 1 else lines.last().length + 1
        )
    }
}
