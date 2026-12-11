package top.mcfpp.analysis.lambda

import top.mcfpp.antlr.positionalArguments
import top.mcfpp.antlr.mixedArguments
import top.mcfpp.antlr.inlineLambda

import top.mcfpp.library.syntax.canonicalName
import org.antlr.v4.runtime.CommonToken
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.tree.TerminalNodeImpl
import top.mcfpp.analysis.ConstantBinding
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.antlr.MCFPPExprVisitor
import top.mcfpp.antlr.MCFPPReadonlyExprVisitor
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.core.lang.FunctionValue
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.Void
import top.mcfpp.core.lang.bool.BaseBool
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.function.ParameterMatcher
import top.mcfpp.model.function.SpecializationPolicy
import top.mcfpp.model.Generic
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.MCFPPFunctionType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool

/** Source sugar lowers to an ordinary isolated function and its owned value payload. */
internal object LambdaLowering {
    fun literal(syntax: P.InlineLambdaContext, expected: MCFPPFunctionType?): Var<*> {
        val caller = Function.currFunction
        val environment = DeclarationBinding(caller, emptyMap()).lambdaEnvironment()
        val bound = when (val binding = LambdaBinding.bind(syntax, expected, environment)) {
            is LambdaBinding.Result.Bound -> binding.value
            is LambdaBinding.Result.Rejected -> return fail(binding.diagnostic.render())
        }
        val structured = StructuredLambdaBodies.handle(syntax, caller, bound.resultType != MCFPPPrivateType.Void)
        val context = if (structured != null) null else sourceBody(syntax, bound)
        val target = top.mcfpp.model.function.OwnedFunction(TempPool.getFunctionIdentify("lambda"), caller, context)
        target.isDerivedImplementation = true
        target.bodyHandle = structured
        target.declarationFile = caller.declarationFile
        target.declarationEnvironment = caller.declarationEnvironment
        target.returnType = bound.resultType
        val captureScope = LambdaCaptureScope(target, caller.scope)
        target.scope = captureScope
        bound.parameters.forEach { target.appendNormalParam(it.type, it.name) }
        installContexts(target, bound.signature)
        target.buildParamVar()
        target.typePredicate = top.mcfpp.analysis.TypePredicateInference.lambda(caller, syntax, bound)
        if (bound.signature.contexts.isNotEmpty()) captureScope.discover(syntax, bound.parameters.map { it.name }.toSet())
        GlobalScope.getOrCreateNamespace(target.namespace).scope.addFunction(target, false)
        val errors = top.mcfpp.Project.errorCount
        target.compileBody()
        if (top.mcfpp.Project.errorCount != errors) return UnknownVar("lambda")
        val captures = captureScope.captures().map { result ->
            when (result) {
                is top.mcfpp.core.lang.LambdaCaptureResult.Captured -> result.capture
                is top.mcfpp.core.lang.LambdaCaptureResult.Rejected -> return fail(result.diagnostic.message)
            }
        }
        return FunctionValue(TempPool.getVarIdentify(), bound.signature, target).also { it.initializeEnvironment(captures) }
    }

    fun sourceBody(
        syntax: P.InlineLambdaContext,
        bound: LambdaBinding.BoundLambda,
        returnTail: Boolean = bound.resultType != MCFPPPrivateType.Void,
    ): P.CurlBlockContext {
        val body = P.CurlBlockContext(syntax, syntax.invokingState).apply {
            start = syntax.LCURL()?.symbol ?: syntax.start
            stop = syntax.RCURL()?.symbol ?: syntax.stop
            children = mutableListOf()
        }
        val tail = bound.tailExpression
        val statements = if (tail == null || returnTail) top.mcfpp.syntax.LambdaBodySyntax.statements(syntax.lambdaBody())
            else syntax.lambdaBody().statement()
        statements.forEach { body.children.add(it) }
        if (returnTail && tail != null) {
            val ret = P.ReturnStatementContext(null, -1).apply {
                start = tail.start
                stop = tail.stop
                children = mutableListOf(TerminalNodeImpl(CommonToken(mcfppLexer.RETURN, "return")), tail)
            }
            val stmt = P.StatementContext(body, -1).apply {
                start = tail.start
                stop = tail.stop
                children = mutableListOf(ret)
                ret.parent = this
            }
            body.children.add(stmt)
        }
        return body
    }

    fun empty(signature: MCFPPFunctionType): Var<*> {
        if (signature.executionCategory != MCFPPFunctionType.ExecutionCategory.NORMAL)
            return fail("Ordinary lambdas require the normal execution category")
        if (signature.parameters.isNotEmpty() || signature.result != MCFPPPrivateType.Void)
            return fail("An empty lambda requires target () -> void")
        val creator = Function.currFunction
        val structured = StructuredLambdaBodies.empty(creator)
        val context = if (structured != null) null else P.CurlBlockContext(null, -1).apply { children = mutableListOf() }
        val target = top.mcfpp.model.function.OwnedFunction(TempPool.getFunctionIdentify("lambda"), creator, context).apply {
            isDerivedImplementation = true
            bodyHandle = structured
            declarationFile = creator.declarationFile
            declarationEnvironment = creator.declarationEnvironment
        }
        installContexts(target, signature)
        GlobalScope.getOrCreateNamespace(target.namespace).scope.addFunction(target, false)
        target.compileBody()
        return FunctionValue(TempPool.getVarIdentify(), signature, target)
    }

    private fun installContexts(target: Function, signature: MCFPPFunctionType) {
        target.contextParametersPrepared = true
        signature.contexts.forEachIndexed { index, type ->
            target.declaredContextParameters += top.mcfpp.model.function.FunctionParam(type, "__context$index", target)
        }
    }

    fun hasCallbackTarget(name: String): Boolean = LambdaBinding.Environment(caller = Function.currFunction)
        .functions(name).any { function -> function.normalParams.any { it.type is MCFPPFunctionType ||
            (it.type as? top.mcfpp.type.UnresolvedType)?.originalTypeString?.let { source ->
                source.trimStart().startsWith("(") && source.contains("->") } == true } }

    private fun arguments(syntax: P.ArgumentsContext?): List<ParserRuleContext> {
        val normal = syntax?.normalArgs() ?: return emptyList()
        normal.mixedArguments()?.let { list -> return list.callArgument().filter { it.ASSIGNMENT() == null }.map { argument ->
            argument.inlineLambda() ?: argument.expression()
                ?: throw DeclarationBinding.Failure("REF arguments require a reference-capable call target")
        } }
        return normal.positionalArguments().orEmpty()
    }

    /** Resolve contextual arguments before lowering each once, in their source order. */
    fun call(name: String, syntax: P.ArgumentsContext?, trailing: P.InlineLambdaContext?, cache: ArrayList<Var<*>>,
             boundSite: ParserRuleContext? = null, member: FunctionValue? = null): Var<*> {
        val spills = StorageAccess.spill(cache)
        val previousSize = cache.size
        try {
            val binding = boundSite?.let { top.mcfpp.analysis.StructuredBindings.name(it, Function.currFunction) }
            val boundCandidates = boundSite?.let { top.mcfpp.analysis.StructuredBindings.functions(it, Function.currFunction) }
            val local = member ?: callableValue(if (binding != null && binding !is top.mcfpp.analysis.StructuredNameBinding.Functions)
                top.mcfpp.analysis.StructuredBindings.variable(requireNotNull(boundSite), Function.currFunction)
                else if (binding == null && !name.contains(':')) Function.currFunction.scope.getVar(name) else null)
            val fixedTarget = local?.let(::targetWithoutEnvironment)
            val callable = local?.let {
                val loaded = if (fixedTarget == null) StorageAccess.capture(it) else StorageAccess.read(it)
                if (loaded.isError) return loaded
                loaded as? FunctionValue ?: return fail("Cannot read callable '$name'")
            }
            val declarations = if (callable == null) boundCandidates
                ?: LambdaBinding.Environment(caller = Function.currFunction).functions(name) else emptyList()
            val readonly = syntax?.readOnlyArgs()?.expressionList()?.expression().orEmpty().mapIndexed { index, expression ->
                val expected = top.mcfpp.model.function.readonlyArgumentType(declarations, index)
                MCFPPReadonlyExprVisitor(expectedType = expected).visit(expression)
                    ?: return fail("Readonly argument is not concrete")
            }
            if (callable != null && readonly.isNotEmpty()) return fail("Function values do not accept readonly arguments")
            val nodes = arguments(syntax) + listOfNotNull(trailing)
            val supplied = readonly.map { DeclarationBinding.Bound(it.type, StorageAccess.snapshot(it), descriptors = StorageAccess.boundTypes(it)) }
            val signatures = declarations.mapNotNull { function ->
                val parameters = (function as? Generic<*>)?.readOnlyParams ?: (function as? NativeFunction)?.readOnlyParams.orEmpty()
                val bound = SpecializationPolicy.resolveDeclaredSignature(function, parameters, supplied) ?: return@mapNotNull null
                if (nodes.size > bound.normalTypes.size || function.normalParams.drop(nodes.size).any { !it.hasDefault }) null
                else function to bound.normalTypes
            }
            val args = arrayListOf<Var<*>>()
            val visitor = MCFPPExprVisitor(processVarCache = cache)
            val explicit = linkedMapOf<String, Var<*>>()
            val mixed = syntax?.normalArgs()?.mixedArguments()?.callArgument()
            val ordered = mixed?.map { argument ->
                (if (argument.ASSIGNMENT() != null) argument.Identifier().canonicalName else null) to
                    (argument.inlineLambda() ?: argument.expression())
            } ?: arguments(syntax).map { null to it }
            for ((parameterName, node) in ordered + listOfNotNull(trailing?.let { null to it })) {
                if (parameterName != null) {
                    if (parameterName in explicit) return fail("Duplicate context argument '$parameterName'")
                    val expression = node as? P.ExpressionContext ?: return fail("Context argument requires an expression")
                    val captured = StorageAccess.capture(visitor.visitExpression(expression))
                    if (captured.isError) return captured
                    explicit[parameterName] = captured
                    cache += captured
                    continue
                }
                val index = args.size
                val allowsNullable = callable == null && declarations.any { it.normalParams.getOrNull(index)?.nullable == true }
                val targets = if (callable != null) listOfNotNull((callable.type as MCFPPFunctionType).parameters.getOrNull(index))
                    else signatures.filter { (_, types) -> args.indices.all {
                        args[it] === top.mcfpp.core.lang.Null || ParameterMatcher.accepts(args[it], types[it])
                    } }.mapNotNull { it.second.getOrNull(index) }.distinctBy { it.typeId }
                val ambiguous = node is P.InlineLambdaContext && node !== trailing &&
                    top.mcfpp.analysis.TemplateLiteralSupport.ambiguousObjectEntries(node) != null
                val expected = if (node is P.ExpressionContext || ambiguous) {
                    top.mcfpp.analysis.TemplateLiteralSupport.selectExpectedLiteralType(node, targets) { candidate ->
                        val literalSite = node as? ParserRuleContext ?: return@selectExpectedLiteralType false
                        try { DeclarationBinding(Function.currFunction, emptyMap()).compoundLiteral(literalSite, candidate); true }
                        catch (_: DeclarationBinding.Failure) { false }
                    }
                } else targets.singleOrNull()
                val value = when (node) {
                    is P.InlineLambdaContext -> {
                        if (ambiguous && expected !is MCFPPFunctionType) visitor.visitAmbiguousObject(node, expected)
                        else {
                            if (targets.size > 1) return fail("Lambda target is ambiguous: ${targets.joinToString { it.typeName }}")
                            literal(node, expected as? MCFPPFunctionType)
                        }
                    }
                    is P.ExpressionContext -> {
                        if (allowsNullable && node.text == "null") top.mcfpp.core.lang.Null
                        else if (allowsNullable) {
                            val prevOptional = visitor.preserveOptionalOperand
                            visitor.preserveOptionalOperand = true
                            try { visitor.visitExpression(node, expected) }
                            finally { visitor.preserveOptionalOperand = prevOptional }
                        } else visitor.visitExpression(node, expected)
                    }
                    else -> return fail("Unsupported function-value argument")
                }
                if (value.isError) return value
                val captured = StorageAccess.capture(value)
                if (captured.isError) return captured
                args += captured
                cache += captured
            }
            if (callable != null) {
                val result = top.mcfpp.core.lang.context.ContextParameters.withExplicit(explicit) {
                    fixedTarget?.let { top.mcfpp.analysis.ResourceArguments.check(it, args, nodes) }
                    invoke(callable, args, destination = null, fixedTarget = fixedTarget)
                }
                val site = boundSite?.parent as? P.FunctionCallContext
                if (!result.isError && trailing == null && site != null && top.mcfpp.antlr.BranchNarrowing.recordsPredicates) {
                    (fixedTarget ?: callable.knownTarget())?.typePredicate?.let {
                        top.mcfpp.antlr.BranchNarrowing.recordPredicate(site, it)
                    }
                }
                return result
            }
            val selected = ParameterMatcher.selectDeclaredTypes(declarations,
                if (boundCandidates != null) declarations.firstOrNull()?.identifier ?: name else name,
                supplied, args.map(ParameterMatcher::argumentType), normalConstants = args.map(ConstantBinding::literalSnapshot))
            val target = when (selected) {
                is ParameterMatcher.TypeSelection.Selected -> selected.function
                is ParameterMatcher.TypeSelection.Ambiguous -> return fail(ParameterMatcher.ambiguity(name, selected.functions))
                else -> return fail("Cannot resolve function '$name' for supplied argument types")
            }
            if (!top.mcfpp.antlr.validateOptionalCallArgs(target, args)) return UnknownVar("callback_call")
            top.mcfpp.analysis.ResourceArguments.check(target, args, nodes)
            Function.currFunction.recordCall(target)
            val result = top.mcfpp.core.lang.context.ContextParameters.withExplicit(explicit) { when (target) {
                is Generic<*> -> target.invoke(readonly, args, null)
                is NativeFunction -> target.invoke(readonly, args, null)
                else -> target.invoke(args, null)
            } }
            if (!result.isError && trailing == null && boundSite?.parent is P.FunctionCallContext) {
                val predicate = selected.signature?.typePredicate
                if (predicate != null)
                    top.mcfpp.antlr.BranchNarrowing.recordPredicate(boundSite.parent as P.FunctionCallContext, predicate)
            }
            return result
        } catch (failure: DeclarationBinding.Failure) {
            return fail(failure.message ?: "Cannot bind callback arguments")
        } catch (failure: top.mcfpp.core.lang.context.ContextAccessException) {
            return fail(failure.message.orEmpty())
        } finally {
            while (cache.size > previousSize) cache.removeAt(cache.lastIndex)
            StorageAccess.restore(spills)
        }
    }

    internal fun callableValue(value: Var<*>?): FunctionValue? = when (value) {
        is FunctionValue -> value
        is top.mcfpp.core.lang.obj.EnumVar -> if (value.enum.dataType is MCFPPFunctionType)
            value.getMemberVar("data", top.mcfpp.model.Member.AccessModifier.PUBLIC).candidate as? FunctionValue else null
        else -> null
    }

    fun reference(name: String, target: MCFPPFunctionType, site: ParserRuleContext): Var<*> {
        val environment = LambdaBinding.Environment(caller = Function.currFunction)
        val candidates = top.mcfpp.analysis.StructuredBindings.functions(site, Function.currFunction) ?: environment.functions(name)
        return when (val binding = LambdaBinding.resolveReference(candidates.firstOrNull()?.identifier ?: name, target, candidates, site)) {
            is LambdaBinding.Result.Bound -> FunctionValue(TempPool.getVarIdentify(), target, binding.value.function)
            is LambdaBinding.Result.Rejected -> fail(binding.diagnostic.render())
        }
    }

    fun invoke(value: FunctionValue, arguments: List<Var<*>>): Var<*> = invoke(value, arguments, null)

    internal fun singleTarget(value: FunctionValue): Function? {
        if (top.mcfpp.Project.config.debugInfo ||
            !top.mcfpp.Project.config.optimization.enabled(top.mcfpp.optimization.PassIds.SAVES) ||
            value.candidates().size != 1) return null
        return value.knownTarget()
    }

    internal fun targetWithoutEnvironment(value: FunctionValue): Function? {
        val signature = value.type as MCFPPFunctionType
        return singleTarget(value)?.takeIf { it.normalParams.size == signature.parameters.size }
    }

    internal fun invokeBooleanInto(value: FunctionValue, arguments: List<Var<*>>, destination: NBTPath) {
        val result = invoke(value, arguments, destination)
        if (result is BaseBool) StorageAccess.encodeTo(destination, result)
    }

    private fun invoke(value: FunctionValue, arguments: List<Var<*>>, destination: NBTPath?, fixedTarget: Function? = null): Var<*> {
        val signature = value.type as MCFPPFunctionType
        if (arguments.size != signature.parameters.size || arguments.indices.any {
                !ParameterMatcher.accepts(arguments[it], signature.parameters[it]) })
            return fail("Arguments do not match function value '${signature.typeName}'")
        if (fixedTarget != null) return invokeKnown(value, arguments, fixedTarget, destination)
        val targets = value.knownTargets()
        if (targets.isEmpty()) return fail("Function value '${value.identifier}' requires finite compiler-known callable targets; " +
            "arbitrary string addresses and loading persistent callable data are not supported")
        if (targets.size > 1) return LambdaDispatch.invoke(value, arguments, targets)
        val target = targets.single()
        return invokeKnown(value, arguments, target, destination)
    }

    internal fun invokeKnown(
        value: FunctionValue, arguments: List<Var<*>>, target: Function, destination: NBTPath? = null,
    ): Var<*> {
        val signature = value.type as MCFPPFunctionType
        Function.currFunction.recordCall(target)
        val actualArguments = if (target.normalParams.size == signature.parameters.size + 1)
            arguments + value.environment() else arguments
        if (destination != null && target.tryInvokeBooleanInto(actualArguments, destination)) return Void
        val returned = target.invoke(actualArguments, null)
        return if (signature.result == MCFPPPrivateType.Void || returned.isError) returned else returned.implicitCast(signature.result)
    }

    private fun fail(message: String): Var<*> {
        LogProcessor.error(message)
        return UnknownVar("lambda")
    }
}
