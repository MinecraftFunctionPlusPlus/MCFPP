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

    fun isDeferredMember(enum: Enum, name: String): Boolean =
        Project.compileStage < Project.CompileStage.COMPILE && active.isEmpty() &&
            name !in enum.members && enums[enum]?.members?.containsKey(name) == true

    fun deferDefault(parameter: FunctionParam, file: MCFPPFile) {
        deferredDefaults[parameter] = file
    }

    fun member(enum: Enum, name: String): EnumMember? {
        if (Project.compileStage < Project.CompileStage.COMPILE && active.isEmpty()) return null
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
        val reassigned = hashSetOf<String>()
        if (unit != null && declarations.isNotEmpty()) {
            FileWriteScan(declarations.keys, reassigned).visit(unit)
        }
        return FileFields(declarations, reassigned)
    }

    private class FileWriteScan(
        private val fields: Set<String>,
        private val reassigned: MutableSet<String>,
    ) : mcfppParserBaseVisitor<Unit>() {
        private val locals = ArrayDeque<MutableSet<String>>()

        private inline fun inScope(names: List<String>, visit: () -> Unit) {
            locals.addLast(names.filterTo(hashSetOf()) { it in fields })
            try {
                visit()
            } finally {
                locals.removeLast()
            }
        }

        override fun visitCurlBlock(ctx: mcfppParser.CurlBlockContext) {
            val owner = ctx.parent as? ParserRuleContext
            val header = owner?.getRuleContext(mcfppParser.FunctionDeclarationPartContext::class.java, 0) ?: owner
            val parameters = header?.getRuleContext(mcfppParser.FunctionParamsContext::class.java, 0)
            val normal = parameters?.normalParams() ?: header?.getRuleContext(mcfppParser.NormalParamsContext::class.java, 0)
            val context = header?.getRuleContext(mcfppParser.ContextParametersContext::class.java, 0)
                ?: owner?.getRuleContext(mcfppParser.ContextParametersContext::class.java, 0)
            val names = buildList {
                normal?.parameterList()?.parameter()?.mapNotNullTo(this) { it.Identifier()?.canonicalName }
                parameters?.readOnlyParams()?.readOnlyParameterList()?.readOnlyParameter()
                    ?.mapNotNullTo(this) { it.Identifier()?.canonicalName }
                context?.contextParameter()?.mapNotNullTo(this) { it.Identifier()?.canonicalName }
            }
            inScope(names) { super.visitCurlBlock(ctx) }
        }

        override fun visitBlock(ctx: mcfppParser.BlockContext) {
            val iteration = (ctx.parent as? mcfppParser.ForeachStatementContext)?.Identifier()?.canonicalName
            inScope(listOfNotNull(iteration)) { super.visitBlock(ctx) }
        }

        override fun visitInlineLambda(ctx: mcfppParser.InlineLambdaContext) {
            val names = ctx.lambdaParameterList()?.lambdaParameter()
                ?.mapNotNull { it.Identifier()?.canonicalName }.orEmpty()
            inScope(names) { super.visitInlineLambda(ctx) }
        }

        override fun visitFieldDeclaration(ctx: mcfppParser.FieldDeclarationContext) {
            super.visitFieldDeclaration(ctx)
            ctx.Identifier()?.canonicalName?.takeIf(fields::contains)?.let { locals.lastOrNull()?.add(it) }
        }

        private fun write(name: String?) {
            if (name != null && name in fields && locals.none { name in it }) reassigned.add(name)
        }

        override fun visitStatementExpression(ctx: mcfppParser.StatementExpressionContext) {
            write(ctx.varWithSelector()?.jvmAccessExpression()?.propertyOperator()
                ?.primary()?.`var`()?.varWithSuffix()?.Identifier()?.canonicalName)
            super.visitStatementExpression(ctx)
        }

        override fun visitTryStoreStatement(ctx: mcfppParser.TryStoreStatementContext) {
            write(ctx.Identifier()?.canonicalName)
            super.visitTryStoreStatement(ctx)
        }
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
        val inProgress: Boolean get() = current.active.isNotEmpty()
    }
}
