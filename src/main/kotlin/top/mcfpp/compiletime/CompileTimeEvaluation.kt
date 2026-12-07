package top.mcfpp.compiletime

import top.mcfpp.Project
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.command.Comment
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.Void
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.util.LogProcessor

internal class CompileTimeEvaluation {
    var depth = 0
    private var remaining = 4096

    fun charge() {
        if (--remaining < 0) throw Failure("compile-time evaluation exceeded its step limit")
    }

    class Failure(message: String) : RuntimeException(message, null, false, false)
}

/** Evaluate a closed body in its author scope without publishing a runtime function or frame. */
internal fun Function.evaluateCompileTime(arguments: LinkedHashMap<String, Var<*>>): Var<*> {
    if (arguments.values.any { it.isError }) return UnknownVar(identifier, returnType)
    val compiler = CompilationSession.currentState
    val previous = compiler.compileTimeEvaluation
    val budget = previous ?: CompileTimeEvaluation().also { compiler.compileTimeEvaluation = it }
    try {
        if (++budget.depth > 64) throw CompileTimeEvaluation.Failure("compile-time call nesting limit exceeded")
        budget.charge()
        val syntax = bodyContext() ?: throw CompileTimeEvaluation.Failure("no body is available")
        val errors = Project.errorCount
        val file = restoreDeclarationEnvironment()
        val evaluate = {
            val frame = Function(this).apply {
                commands.clear()
                scope = CompileTimeFunctionScope(this@evaluateCompileTime.scope.parent).apply {
                    types.putAll(this@evaluateCompileTime.scope.types)
                    fieldTypeSet.addAll(this@evaluateCompileTime.scope.fieldTypeSet)
                }
            }
            frame.runInFunction {
                for (parameter in normalParams) {
                    val value = arguments[parameter.identifier]?.implicitCast(parameter.type)
                    if (value == null || value.isError || StorageAccess.snapshot(value) == null)
                        throw CompileTimeEvaluation.Failure("argument '${parameter.identifier}' requires a compile-time constant")
                    val local = parameter.type.buildUnConcrete(parameter.identifier, frame)
                    local.bindDeclaration()
                    val binding = local.storageBinding ?: StorageAccess.declare(local, requireNotNull(local.symbol))
                    binding.data.retainCompilerValue()
                    val assigned = local.assignedBy(value)
                    if (assigned.isError) return@runInFunction assigned
                    frame.scope.putVar(parameter.identifier, assigned, true)
                }
                val visitor = MCFPPCompileTimeVisitor(returnType, budget)
                visitor.visitCurlBlock(syntax)
                if (Project.errorCount != errors) return@runInFunction UnknownVar(identifier, returnType)
                val returned = visitor.returnValue ?: if (returnType == MCFPPPrivateType.Void) Void
                    else throw CompileTimeEvaluation.Failure("a return value is required")
                val value = if (returned.isError || returned.type == returnType) returned else returned.implicitCast(returnType)
                if (!value.isError && (frame.commands.any { it !is Comment } ||
                        value !== Void && StorageAccess.snapshot(value) == null))
                    throw CompileTimeEvaluation.Failure("the body requires runtime execution")
                value
            }
        }
        return if (file == null) evaluate() else file.withDeclarationContext(evaluate)
    } catch (failure: CompileTimeEvaluation.Failure) {
        LogProcessor.error("Cannot evaluate '$identifier' at compile time: ${failure.message}")
        return UnknownVar(identifier, returnType)
    } finally {
        budget.depth--
        compiler.compileTimeEvaluation = previous
    }
}
