package top.mcfpp.antlr

import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.Project
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.TypeUsage
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.FunctionScope
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPEnumType
import top.mcfpp.type.MCFPPType
import top.mcfpp.util.LogProcessor

internal fun evaluateFieldDeclaration(
    ctx: mcfppParser.FieldDeclarationContext,
    isInTopStatement: Boolean,
    debugDeclarations: MutableList<Triple<FunctionScope, String, Var<*>?>>?,
    recovery: DeclarationRecovery,
    makeRuntime: (Var<*>) -> Unit,
    compileTime: Boolean = false,
): Any? {
    val declarationErrors = Project.errorCount
    val name = ctx.Identifier().canonicalName
    fun publish(value: Var<*>) {
        val scope = Function.currField
        if (debugDeclarations == null && !value.isError) scope.putVar(name, value, true)
        else {
            debugDeclarations?.add(Triple(scope, name, scope.vars[name]))
            scope.vars[name] = value
            scope.fieldVarSet.add(name)
        }
        top.mcfpp.analysis.StructuredBindings.publish(ctx, Function.currFunction, value)
    }
    fun invalid(type: MCFPPType? = null): Nothing? {
        val value = UnknownVar(name, type ?: MCFPPBaseType.Any)
        val scope = Function.currField
        debugDeclarations?.add(Triple(scope, name, scope.vars[name]))
        recovery.bind(scope, name, value)
        top.mcfpp.analysis.StructuredBindings.publish(ctx, Function.currFunction, value)
        return null
    }
    val fieldModifier = ctx.fieldModifier()?.start?.text
    if (fieldModifier == "const" && ctx.QUEST() != null) {
        LogProcessor.error("Constant '${ctx.Identifier().canonicalName}' cannot be nullable")
        return invalid()
    }
    if (fieldModifier == "const" && ctx.expression() == null) {
        top.mcfpp.analysis.ConstantBinding.requireValue(ctx.Identifier().canonicalName, null)
        return invalid()
    }
    val explicitExternal = ctx.fieldModifier()?.EXTERNAL() != null
    val debugRuntime = !compileTime && Project.config.debugInfo && fieldModifier != "const" && fieldModifier != "import"
    var type = ctx.type()?.let {
        MCFPPType.parseFromContextNotNull(it, Function.currFunction.scope)
    }
    if (type == null && ctx.expression() != null) {
        try {
            type = top.mcfpp.analysis.DeclarationBinding(Function.currFunction, emptyMap()).expression(ctx.expression()).type
        } catch (failure: top.mcfpp.analysis.DeclarationBinding.Failure) {
            LogProcessor.error(failure.message ?: "Cannot bind variable declaration")
            return invalid()
        } catch (failure: top.mcfpp.analysis.PreparationFactFailure) {
            LogProcessor.error(failure.message ?: "Cannot prepare variable declaration")
            return invalid()
        }
    }
    if (Project.errorCount != declarationErrors) return invalid(type)
    val inferredMutableLiteral = ctx.type() == null && fieldModifier != "const" && ctx.expression()?.let {
        top.mcfpp.analysis.TemplateLiteralSupport.isCompoundLiteral(it) ||
            top.mcfpp.analysis.TemplateLiteralSupport.isListLiteral(it)
    } == true
    if (type == null) {
        LogProcessor.error("Variable ${ctx.Identifier().canonicalName} must have a type or an initializer")
        return invalid()
    }
    if (ctx.type() == null && fieldModifier != "const")
        type = top.mcfpp.type.TypeCompositions.widen(type)
    val `var` = type.buildUnConcrete(ctx.Identifier().canonicalName, Function.currFunction)
    `var`.nullable = ctx.QUEST() != null
    if(isInTopStatement){
        `var`.nbtPath = NBTPath.getFileScopePath(`var`)
        `var`.isStatic = true
    }else{
        `var`.nbtPath = NBTPath.getNormalStackPath(`var`)
        if (debugDeclarations != null) `var`.nbtPath = NBTPath.stack.intIndex(0)
            .memberIndex("${`var`.identifier}__debug_${ctx.start.startIndex}")
    }
    if (Function.currField.containVar(ctx.Identifier().canonicalName)) {
        LogProcessor.error("Duplicate defined variable:" + ctx.Identifier().canonicalName)
    }
    `var`.isConst = fieldModifier == "const"
    `var`.bindDeclaration(forceRuntime = explicitExternal)
    if (compileTime) {
        val binding = `var`.storageBinding ?: StorageAccess.declare(`var`, requireNotNull(`var`.symbol))
        binding.data.retainCompilerValue()
    }
    if (debugDeclarations != null && StorageAccess.hasRuntimeRepresentation(`var`)) {
        val binding = `var`.storageBinding ?: StorageAccess.declare(`var`, requireNotNull(`var`.symbol))
        if (binding.data.layout == top.mcfpp.analysis.StorageLayout.Constant) {
            val address = `var`.nbtPath.clone()
            binding.data.allocate(address, top.mcfpp.analysis.StorageLayout.Nbt(address.source.toString(), address.toCommandPart().toString()), null)
        }
    }
    if (isInTopStatement) {
        StorageAccess.bindStaticField(`var`)
        `var`.nbtPath = StorageAccess.ensure(`var`).path.clone()
    }
    if (fieldModifier == "import") StorageAccess.bindIncomingParameter(`var`)
    if (`var`.nullable && (ctx.expression() == null || ctx.expression().text == "null")) {
        top.mcfpp.analysis.NullableStorage.initializeAbsent(`var`, emitRemove = isInTopStatement)
        publish(`var`)
        return null
    }
    val init = ctx.expression()?.let { expression ->
        Function.addComment(ctx.text)
        val visitor = MCFPPExprVisitor(type as? MCFPPEnumType)
        if (`var`.nullable) visitor.preserveOptionalOperand = true
        if (!compileTime && !isInTopStatement && fieldModifier != "const" && !Project.config.debugInfo &&
            Project.config.optimization.enabled(top.mcfpp.optimization.PassIds.COPIES))
            visitor.entityFieldInitializer = expression to `var`
        visitor.visitExpression(expression, if (ctx.type() != null || inferredMutableLiteral) type else null).also {
            if (it.isError) {
                if (Project.errorCount == declarationErrors)
                    LogProcessor.error("Cannot resolve initializer for variable '${ctx.Identifier().canonicalName}': ${expression.text}")
                return invalid(type)
            }
        }
    }
    TypeUsage.ordinaryDiagnostic(type, init?.let(StorageAccess::snapshot))?.let { LogProcessor.error(it); return null }
    if (fieldModifier == "const" && !top.mcfpp.analysis.ConstantBinding.requireValue(
            ctx.Identifier().canonicalName, init?.let(StorageAccess::snapshot))) return invalid(type)
    val stored = if (init != null && init !== `var`) {
        if (`var`.nullable && top.mcfpp.analysis.NullableStorage.isOptional(init))
            top.mcfpp.analysis.NullableStorage.writeOptional(`var`, init)
        else `var`.assignedBy(init)
    } else `var`
    if (Project.errorCount != declarationErrors) return invalid(type)
    publish(stored)
    if ((explicitExternal || debugRuntime) && !stored.isError) makeRuntime(stored)
    return null
}

/** Failed declarations remain visible during error recovery for the enclosing body only. */
internal class DeclarationRecovery {
    private data class Binding(val scope: FunctionScope, val name: String, val value: UnknownVar,
                               val previous: Var<*>?, val previouslyVisible: Boolean)
    private val bindings = arrayListOf<Binding>()
    fun mark(): Int = bindings.size

    fun bind(scope: FunctionScope, name: String, value: UnknownVar) {
        bindings += Binding(scope, name, value, scope.vars[name], name in scope.fieldVarSet)
        scope.vars[name] = value
        scope.fieldVarSet.add(name)
    }

    fun restore(mark: Int) {
        for (index in bindings.lastIndex downTo mark) {
            val binding = bindings.removeAt(index)
            if (binding.scope.vars[binding.name] !== binding.value) continue
            if (binding.previous == null) binding.scope.vars.remove(binding.name)
            else binding.scope.vars[binding.name] = binding.previous
            if (!binding.previouslyVisible) binding.scope.fieldVarSet.remove(binding.name)
        }
    }
}
