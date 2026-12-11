package top.mcfpp.antlr

import top.mcfpp.library.syntax.canonicalName
import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.Project
import top.mcfpp.Project.withCompilationContext
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.PreparationFactFailure
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageWriteContracts
import top.mcfpp.analysis.lambda.LambdaBinding
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.FunctionValue
import top.mcfpp.core.lang.obj.StaticMemberView
import top.mcfpp.core.lang.obj.snapshotObject
import top.mcfpp.io.MCFPPFile
import top.mcfpp.model.compound.Enum
import top.mcfpp.model.compound.EnumMember
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.FunctionParam
import top.mcfpp.model.function.captureConstantDefault
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.type.TypeCompositions
import top.mcfpp.util.LogProcessor
import java.util.IdentityHashMap

/** Source enum members share a dependency stack with initializers in their declaration files. */
internal class EnumEvaluation {
    private data class MemberSource(val context: mcfppParser.EnumMemberContext, val ordinal: Int)
    private data class EnumSource(val file: MCFPPFile, val members: Map<String, MemberSource>)
    private data class FileFields(val declarations: Map<String, mcfppParser.FieldDeclarationContext>, val reassigned: Set<String>)
    private data class Dependency(val site: ParserRuleContext, val name: String)
    private class Failure(message: String) : RuntimeException(message)

    private val enums = linkedMapOf<Enum, EnumSource>()
    private val deferredDefaults = linkedMapOf<FunctionParam, MCFPPFile>()
    private val fields = IdentityHashMap<MCFPPFile, FileFields>()
    private val values = IdentityHashMap<mcfppParser.FieldDeclarationContext, Var<*>>()
    private val active = arrayListOf<Dependency>()
    private val failures = IdentityHashMap<ParserRuleContext, Failure>()
    private val reported = java.util.Collections.newSetFromMap(IdentityHashMap<Failure, Boolean>())

    fun reset() {
        enums.clear()
        deferredDefaults.clear()
        fields.clear()
        values.clear()
        active.clear()
        failures.clear()
        reported.clear()
    }

    fun register(file: MCFPPFile, enum: Enum, body: mcfppParser.EnumBodyContext) {
        val members = linkedMapOf<String, MemberSource>()
        for (member in body.enumMember()) {
            val name = member.Identifier().canonicalName
            if (members.putIfAbsent(name, MemberSource(member, members.size)) != null) {
                withCompilationContext(member) { LogProcessor.error("Duplicate enum member '${enum.identifier}.$name'") }
            }
        }
        enums[enum] = EnumSource(file, members)
    }

    fun complete() {
        for ((enum, source) in enums) {
            source.members.keys.forEach(enum::getMember)
            val ordered = enum.members.values.sortedBy(EnumMember::value)
            enum.members.clear()
            ordered.forEachIndexed { index, member ->
                member.value = index
                enum.members[member.identifier] = member
            }
        }
        val defaults = deferredDefaults.toList()
        deferredDefaults.clear()
        for ((parameter, file) in defaults) {
            val syntax = parameter.defaultContext ?: continue
            file.withDeclarationContext {
                try {
                    parameter.captureConstantDefault(syntax)
                } catch (_: DeclarationBinding.Failure) {
                    // Defaults that depend on runtime values are still evaluated at the call site.
                }
            }
        }
    }

    fun declaresMember(enum: Enum, name: String): Boolean =
        name in enum.members || enums[enum]?.members?.containsKey(name) == true

    fun isDeferredMember(enum: Enum, name: String, declarationBinding: Boolean): Boolean =
        !canEvaluate(declarationBinding) &&
            name !in enum.members && enums[enum]?.members?.containsKey(name) == true

    private fun canEvaluate(declarationBinding: Boolean): Boolean {
        // Parameter defaults are probed during indexing, before all function signatures and imports are available.
        val firstStage = if (declarationBinding) Project.CompileStage.RUN_ANNOTATION else Project.CompileStage.COMPILE
        return Project.compileStage >= firstStage || active.isNotEmpty()
    }

    fun deferDefault(parameter: FunctionParam, file: MCFPPFile) {
        deferredDefaults[parameter] = file
    }

    fun member(enum: Enum, name: String, declarationBinding: Boolean = false): EnumMember? {
        if (!canEvaluate(declarationBinding)) return null
        val source = enums[enum] ?: return null
        val declaration = source.members[name] ?: return null
        val qualifiedName = "${enum.identifier}.$name"
        val context = declaration.context
        val nested = active.isNotEmpty()
        return source.file.withDeclarationContext {
            withCompilationContext(context) {
                try {
                    resolve(context, qualifiedName) {
                        val expression = context.expression()
                        val member = if (expression == null) EnumMember(name, declaration.ordinal, StringTag(name))
                        else inInitializerFrame {
                            val reference = functionReference(source.file, expression)
                            val value = reference?.first ?: MCFPPExprVisitor().visitExpression(expression)
                            val tag = StorageAccess.constantEncoding(value, canonicalFloats = true)
                                ?: fail("the value must be a compile-time constant with an NBT representation")
                            val snapshot = StorageAccess.snapshot(value)
                            val payload = (snapshot as? CompilerValue.Typed)?.payload as? CompilerValue.Record
                            val environment = payload?.fields?.get("environment") as? CompilerValue.Record
                            val target = reference?.second ?: (value as? FunctionValue)
                                ?.takeIf { environment?.fields?.isEmpty() == true }
                                ?.knownTarget()?.takeUnless { it.isDerivedImplementation }
                            EnumMember(name, declaration.ordinal, tag, TypeCompositions.widen(value.type),
                                snapshot, StorageAccess.boundTypes(value).toMap(), dataCallable = target)
                        }
                        enum.addMember(member, ::fail)
                        member
                    }
                } catch (failure: Failure) {
                    if (nested) throw failure
                    if (reported.add(failure)) LogProcessor.error("Cannot evaluate enum member '$qualifiedName': ${failure.message}")
                    null
                }
            }
        }
    }

    /** Resolve a file const on demand without lowering top-level statements. */
    fun closedFileConstant(name: String, function: Function): Var<*>? {
        val file = function.declarationFile ?: MCFPPFile.currFile ?: return null
        val declaration = fields.getOrPut(file) { scanFileFields(file) }.declarations[name] ?: return null
        if (declaration.fieldModifier()?.CONST() == null) throw DeclarationBinding.Failure("'$name' is not a compile-time constant")
        return values[declaration]?.takeIf { it.isConst } ?: try {
            file.withDeclarationContext {
                resolve(declaration, name) {
                    val initializer = declaration.expression() ?: fail("Constant '$name' has no initializer")
                    val binder = DeclarationBinding(file.topFunction, emptyMap(), declarationConstantsOnly = true)
                    val expected = declaration.type()?.let(binder::type)
                    val bound = binder.readonly(initializer, expected)
                    val typed = if (expected == null) bound else binder.constrain(bound, expected)
                    val value = binder.closedValue(typed)
                    value.isConst = true
                    values[declaration] = value
                    value
                }
            }
        } catch (error: Failure) {
            throw DeclarationBinding.Failure(error.message.orEmpty())
        }
    }

    private fun functionReference(file: MCFPPFile, expression: mcfppParser.ExpressionContext): Pair<FunctionValue, Function>? {
        val selection = singleExpression<mcfppParser.VarWithSelectorContext>(expression) ?: return null
        if (selection.selector().isNotEmpty()) return null
        val suffix = singleExpression<mcfppParser.VarWithSuffixContext>(selection.jvmAccessExpression())
            ?.takeIf { it.identifierSuffix().isEmpty() } ?: return null
        val name = suffix.Identifier().canonicalName
        val declarations = fields.getOrPut(file) { scanFileFields(file) }.declarations
        if (name in declarations || Function.currFunction.scope.getVar(name) != null) return null
        val candidates = LambdaBinding.Environment(caller = Function.currFunction).functions(name)
        if (candidates.isEmpty()) return null
        val target = candidates.singleOrNull()
            ?: fail("function reference '$name' is overloaded; use a constant with an explicit function type")
        val signature = LambdaBinding.functionType(target)
            ?: fail("function reference '$name' requires a concrete signature")
        return FunctionValue(name, signature, target) to target
    }

    /** File variables have the same lookup precedence as they do during ordinary body compilation. */
    fun variable(name: String, function: Function = Function.currFunction, constOnly: Boolean = false): Var<*>? {
        val file = function.declarationFile ?: MCFPPFile.currFile ?: return null
        val fileFields = fields.getOrPut(file) { scanFileFields(file) }
        val declaration = fileFields.declarations[name] ?: return null
        if (constOnly && declaration.fieldModifier()?.CONST() == null) return null
        val dependency = active.isNotEmpty()
        if (!dependency) {
            if (declaration.fieldModifier()?.CONST() == null) return null
            values[declaration]?.let { return it }
            // A call from another file can lower a routine before this file's top
            // statements have populated the file scope. Resolve its const on demand.
            if (function === file.topFunction || Project.compileStage < Project.CompileStage.COMPILE) return null
        }
        return values[declaration] ?: file.withDeclarationContext {
            withCompilationContext(declaration) {
                try { resolve(declaration, name) {
                    val expression = declaration.expression()
                    val modifier = declaration.fieldModifier()
                    if (expression == null || modifier?.EXTERNAL() != null || modifier?.IMPORT() != null ||
                        name in fileFields.reassigned && modifier?.CONST() == null)
                        fail("Enum value depends on non-constant variable '$name'")
                    inInitializerFrame {
                        val expected = declaration.type()?.let {
                            DeclarationBinding(Function.currFunction, emptyMap()).type(it)
                        }
                        val value = MCFPPExprVisitor().visitExpression(expression, expected)
                        val type = expected ?: if (modifier?.CONST() != null) value.type else TypeCompositions.widen(value.type)
                        val stored = if (value.type == type) value else {
                            val target = type.buildUnConcrete(name)
                            StorageWriteContracts.prepare(target, value)?.convert()
                                ?: fail("Cannot initialize enum constant dependency '$name' as $type")
                        }
                        val snapshot = StorageAccess.snapshot(stored)
                        if (stored.isError || snapshot == null) fail("Enum value depends on non-constant variable '$name'")
                        StorageAccess.literal(type, snapshot, name, StorageAccess.boundTypes(stored)).also {
                            values[declaration] = it
                        }
                    }
                } } catch (failure: Failure) {
                    if (dependency) throw failure
                    if (reported.add(failure)) LogProcessor.error(failure.message.orEmpty())
                    top.mcfpp.core.lang.UnknownVar(name)
                }
            }
        }
    }

    private fun scanFileFields(file: MCFPPFile): FileFields {
        val unit = Project.trees[file] as? mcfppParser.CompilationUnitContext
        val declarations = linkedMapOf<String, mcfppParser.FieldDeclarationContext>()
        for (statement in unit?.topStatement()?.statement().orEmpty()) {
            statement.fieldDeclaration()?.let { declarations.putIfAbsent(it.Identifier().canonicalName, it) }
        }
        val reassigned = if (unit != null && declarations.isNotEmpty()) {
            BranchNarrowing.mutations(unit, declarations.keys)
        } else emptySet()
        return FileFields(declarations, reassigned)
    }

    private fun <T> resolve(site: ParserRuleContext, name: String, evaluate: () -> T): T {
        failures[site]?.let { throw it }
        val start = active.indexOfFirst { it.site === site }
        if (start >= 0) {
            val cycle = active.drop(start).map(Dependency::name) + name
            fail("Cyclic enum/const reference: ${cycle.joinToString(" -> ")}")
        }
        if (active.size >= 64) fail("Enum constant dependency nesting is too deep at '$name'")
        active += Dependency(site, name)
        try {
            return evaluate()
        } catch (failure: Failure) {
            failures[site] = failure
            throw failure
        } catch (failure: DeclarationBinding.Failure) {
            fail("Cannot evaluate enum constant '$name': ${failure.message}")
        } catch (failure: PreparationFactFailure) {
            fail("Cannot evaluate enum constant '$name': ${failure.message}")
        } catch (failure: NumberFormatException) {
            fail("Invalid numeric value in enum constant '$name': ${failure.message}")
        } catch (failure: ArithmeticException) {
            fail("Invalid arithmetic in enum constant '$name': ${failure.message}")
        } finally {
            active.removeAt(active.lastIndex)
        }
    }

    private fun <T> inInitializerFrame(evaluate: () -> T): T =
        Function("enum_initializer", Project.currNamespace, context = null).runInFunction(evaluate)

    private fun fail(message: String): Nothing = throw Failure(message)

    companion object {
        val current: EnumEvaluation get() = CompilationSession.currentState.enumEvaluation
        private val inProgress: Boolean get() = current.active.isNotEmpty()

        internal fun constantTypeObject(view: StaticMemberView): Var<*>? =
            if (inProgress) view.snapshotObject() else null

        internal fun shouldMaterializeCast(hasLiteral: Boolean): Boolean = hasLiteral || inProgress

        internal fun recordRuntimeCall(caller: Function, callee: Function) {
            if (!inProgress) caller.recordCall(callee)
        }

        internal fun checkRuntimeCall(function: Function): Var<*>? {
            if (!inProgress || function !is top.mcfpp.model.Generic<*> &&
                function !is top.mcfpp.model.function.MCFunction) return null
            LogProcessor.error("Runtime function '${function.identifier}' cannot be called in a compile-time enum value")
            return top.mcfpp.core.lang.UnknownVar(function.identifier, function.returnType)
        }

        internal fun evaluateCall(function: Function, compileTime: () -> Var<*>): Var<*>? {
            if (!inProgress) return null
            if (function is top.mcfpp.compiletime.CompileTimeFunction ||
                function is top.mcfpp.model.function.TemplateFactory) return compileTime()
            if (function is top.mcfpp.model.function.DataTemplateConstructor) return null
            LogProcessor.error("Runtime function '${function.identifier}' cannot be called in a compile-time enum value")
            return top.mcfpp.core.lang.UnknownVar(function.identifier, function.returnType)
        }
    }
}
