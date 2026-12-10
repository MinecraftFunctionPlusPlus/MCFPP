package top.mcfpp.model.function

import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.TypeUsage
import top.mcfpp.antlr.EnumEvaluation
import top.mcfpp.antlr.MCFPPExprVisitor
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.command.*
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.Void
import top.mcfpp.io.MCFPPFile
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.*
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.scope.FunctionScope
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.model.function.Function.Companion.currFunction

internal fun Function.refreshParameterTypes() {
    if (bodyCompiled) return
    fun retagDeclaration(value: Var<*>, type: MCFPPType) {
        val declaration = value.symbol?.copy(declaredType = type.typeId) ?: return
        value.symbol = declaration
        value.storageBinding?.let { binding ->
            binding.data.types[type.typeId] = type
            binding.data.declarations[binding.place] = declaration
        }
    }
    val readonly = (this as? Generic<*>)?.readOnlyParams ?: (this as? NativeFunction)?.readOnlyParams.orEmpty()
    for (param in readonly + normalParams) {
        val previous = param.type
        param.type = TypeCompositions.normalizeResolved(previous)
        param.typeName = param.type.toString()
        if (param !in normalParams || param.isReadOnly ||
            param.type !is MCFPPDataTemplateType && param.type === previous) continue
        val value = param.buildVar()
        scope.putVar(param.identifier, value, true)
        retagDeclaration(value, param.type)
        value.storageBinding = null
        top.mcfpp.analysis.StorageAccess.bindIncomingParameter(value)
    }
    val previousReturn = returnType
    val normalizedReturn = TypeCompositions.normalizeResolved(previousReturn)
    if (normalizedReturn is MCFPPDataTemplateType || normalizedReturn !== previousReturn) {
        val previousValue = returnVar
        if (normalizedReturn !== previousReturn) returnType = normalizedReturn
        returnVar = buildReturnVar(normalizedReturn).apply { bindDeclaration(previous = previousValue) }
        retagDeclaration(returnVar, normalizedReturn)
    }
    validateTypePredicate()
}

internal fun Function.bindFrameParameters() {
    for (param in normalParams) if (!param.isReadOnly && param.type.hasRuntimeRepresentation) {
        scope.getVar(param.identifier)?.let { value ->
            val binding = value.storageBinding
            val capturedPayload = actualCallBody && binding != null &&
                binding.data.facts.read(binding.place)?.state == top.mcfpp.analysis.ValueState.INITIALIZED &&
                ((!top.mcfpp.analysis.StorageAccess.hasRuntimeRepresentation(value) &&
                top.mcfpp.analysis.StorageAccess.hasActualPayload(value)) ||
                param.type is MCFPPFunctionType && binding.data.callableTargets[binding.place]?.isNotEmpty() == true ||
                param.nullable ||
                hasReferenceEvidence(value) ||
                param.type is MCFPPDataTemplateType && !binding.trustConstants)
            if (!capturedPayload) top.mcfpp.analysis.StorageAccess.bindIncomingParameter(value)
        }
    }
}

internal fun Function.resolveFunctionParameterType(context: mcfppParser.TypeContext): MCFPPType {
    top.mcfpp.analysis.StructuredBindings.type(context, this)?.let { return it }
    val names = (this as? GenericFunction)?.readOnlyParams?.map { it.identifier }?.toSet().orEmpty()
    return if (dependsOnReadonly(context, names)) UnresolvedType(context.text)
    else MCFPPType.parseFromContextNotNull(context, scope, this)
}

private fun dependsOnReadonly(tree: org.antlr.v4.runtime.tree.ParseTree, names: Set<String>): Boolean =
    if (tree is org.antlr.v4.runtime.tree.TerminalNode)
        tree.symbol.type == top.mcfpp.antlr.mcfppLexer.Identifier && tree.text in names
    else (0 until tree.childCount).any { dependsOnReadonly(tree.getChild(it), names) }

internal fun Function.resolveFunctionReturnType(context: mcfppParser.TypeContext): MCFPPType {
    if (this is NativeFunction) {
        val head = context.typeBody().className()?.text?.substringAfterLast(':')
        val args = context.typeBody().readOnlyArgs()
        // A named library template needs concrete arguments before it can be instantiated.
        // Built-in reference types already represent an unbound type parameter.
        if (args != null && head != null && head !in setOf("EntityRef", "NBTRef", "NBTView") &&
            dependsOnReadonly(args, readOnlyParams.map { it.identifier }.toSet())) return UnresolvedType(context.text)
    }
    val type = parseDeclaredType(context)
    top.mcfpp.analysis.TypeUsage.ordinaryDiagnostic(type)?.let {
        LogProcessor.error(it)
        return MCFPPPrivateType.Void
    }
    return type
}

internal fun Function.buildDeclaredParameter(
    name: String,
    declaredType: MCFPPType,
    defaultSyntax: mcfppParser.ValueContext?,
    isReadOnly: Boolean,
    hasDefault: kotlin.reflect.KMutableProperty0<Boolean>,
    nullable: Boolean = false,
): Pair<FunctionParam, Var<*>> {
    val diagnostic = if (isReadOnly) null else top.mcfpp.analysis.TypeUsage.ordinaryDiagnostic(declaredType)
    diagnostic?.let(LogProcessor::error)
    //参数构建
    val param1 = FunctionParam(
        if (diagnostic == null) declaredType else MCFPPBaseType.Any,
        name,
        this,
        defaultSyntax != null,
        isReadOnly,
        nullable
    )
    val v = param1.buildVar()
    //检查缺省参数是否合法
    if(defaultSyntax == null && hasDefault.get()){
        LogProcessor.error("Default value must be at the end of the parameter list")
        hasDefault.set(false)
        for (p in normalParams){
            if(p.hasDefault){
                p.defaultVar = null
                p.hasDefault = false
            }
        }
    }else{
        if(defaultSyntax != null){
            hasDefault.set(true)
            param1.defaultContext = defaultSyntax
            try {
                param1.captureConstantDefault(defaultSyntax, declaredType)
            } catch (failure: DeclarationBinding.Failure) {
                if (failure is DeclarationBinding.DeferredEnumMember)
                    MCFPPFile.currFile?.let { EnumEvaluation.current.deferDefault(param1, it) }
                else if (isReadOnly) LogProcessor.error(failure.message ?: "Cannot bind default declaration")
            }
        }
    }
    return param1 to v
}

internal fun FunctionParam.captureConstantDefault(syntax: mcfppParser.ValueContext, expected: MCFPPType = type) {
    if (nullable && syntax.NULL() != null) {
        defaultValue = top.mcfpp.analysis.CompilerValue.NullValue
        defaultTypes = emptyMap()
        return
    }
    val bound = DeclarationBinding(function, emptyMap(), literalDefaultsOnly = !isReadOnly).value(syntax, expected)
    if (!isReadOnly) TypeUsage.ordinaryDiagnostic(bound.type, bound.constant)?.let { error ->
        LogProcessor.error(error)
        return
    }
    val constant = bound.constant
    if (constant == null) {
        if (isReadOnly) LogProcessor.error("Readonly default requires a complete immutable value")
        return
    }
    val types = bound.descriptors.toMutableMap().apply { put(bound.type.typeId, bound.type) }
    MCFPPType.registerSnapshotTypes(constant, types)
    defaultVar = StorageAccess.restore(bound.type, constant, identifier, types)
}

internal fun Function.createFunctionReturnVar(returnType: MCFPPType): Var<*> {
    if (returnType is UnresolvedType || returnType is top.mcfpp.type.MCFPPGenericParamType)
        return top.mcfpp.core.lang.UnknownVar("return", returnType)
    val result = if(returnType is MCFPPPrivateType){
        returnType.buildReturnVar()
    }else{
        returnType.buildUnConcrete("return", this)
    }
    if (returnType !is MCFPPPrivateType) {
        result.nbtPath = NBTPath.stack.intIndex(0).memberIndex("return")
        // Normal function calls are runtime operations; observing one constant
        // return statement cannot prove the value of all reachable returns.
        result.bindDeclaration("return")
    }
    return result
}


internal fun Function.validateFunctionDefaults() {
    if (this is Generic<*>) return
    for (parameter in normalParams) parameter.defaultSyntax()?.let { context ->
        if (parameter.nullable && context.NULL() != null) return@let
        try {
            val bound = top.mcfpp.analysis.DeclarationBinding(this, emptyMap()).value(context, parameter.type)
            top.mcfpp.analysis.TypeUsage.ordinaryDiagnostic(bound.type, bound.constant)?.let(LogProcessor::error)
            if (!ParameterMatcher.accepts(bound.type, parameter.type, bound.literalConstant))
                LogProcessor.error("Default value for '${parameter.identifier}' expects '${parameter.type.typeName}', found '${bound.type.typeName}'")
        } catch (failure: top.mcfpp.analysis.DeclarationBinding.Failure) {
            LogProcessor.error(failure.message ?: "Cannot bind default declaration")
        }
    }
}

internal fun Function.completeFunctionDefaults(
    args: LinkedHashMap<String, Var<*>>,
    receiver: CanSelectMember? = null,
    readonlyBindings: Map<String, Var<*>> = emptyMap(),
    declarationOwner: kotlin.reflect.KMutableProperty1<Function, CompoundData?>,
    declarationActive: kotlin.reflect.KMutableProperty1<Function, Boolean>,
): LinkedHashMap<String, Var<*>> {
    val completedArgs = LinkedHashMap<String, Var<*>>(args)
    val readonly = (this as? top.mcfpp.model.Generic<*>)?.readOnlyParams
        ?: (this as? NativeFunction)?.readOnlyParams.orEmpty()
    val boundSignature = if (readonlyBindings.isNotEmpty() || normalParams.any { it.type is UnresolvedType })
        SpecializationPolicy.resolveBoundSignature(this, readonly,
            readonly.mapNotNull { readonlyBindings[it.identifier] }) else null
    val boundTypes = boundSignature?.normalTypes
    // Declaration bindings are immutable compiler-only values. Installing the
    // caller's literal adapter would give it a new, uninitialized declaration.
    val readonlyScopeBindings = if (boundSignature != null)
        readonly.zip(boundSignature.readonlyValues).associate { (parameter,value) -> parameter.identifier to value }
        else readonlyBindings
    for (p in normalParams){
        if (p.identifier !in completedArgs) {
            val default = p.defaultSyntax()
            val expected = boundTypes?.get(normalParams.indexOf(p)) ?: p.type
            completedArgs[p.identifier] = if (p.nullable && (default?.NULL() != null || default == null && p.defaultValue == top.mcfpp.analysis.CompilerValue.NullValue)) {
                top.mcfpp.core.lang.Null
            } else if (default == null) {
                val value = p.defaultVar
                if (value == null) {
                    LogProcessor.error("Default value for '${p.identifier}' has no complete declaration payload")
                    UnknownVar(p.identifier, expected)
                } else if (expected is UnresolvedType) value else value.implicitCast(expected)
            } else {
                val caller = currFunction
                val previous = caller.scope
                val previousAccess = declarationOwner.get(caller)
                val previousActive = declarationActive.get(caller)
                val evaluate = {
                    caller.scope = top.mcfpp.model.scope.FunctionScope(scope).apply {
                        readonlyScopeBindings.forEach { (name,value) ->
                            putVar(name,value,true)
                            top.mcfpp.analysis.StorageAccess.resolveTypeValue(value)?.let { putType(name,it,true) }
                        }
                        for ((name,value) in completedArgs) {
                            val index=normalParams.indexOfFirst { it.identifier==name }
                            val type=boundTypes?.get(index) ?: normalParams[index].type
                            putVar(name,if(type is UnresolvedType || value === top.mcfpp.core.lang.Null) value else value.implicitCast(type),true)
                        }
                        if(receiver is Var<*>) putVar("this",receiver,true)
                    }
                    declarationOwner.set(caller, owner)
                    declarationActive.set(caller, true)
                    try {
                        val value = MCFPPExprVisitor(enumType = expected as? MCFPPEnumType).visitValue(default, expected)
                        value.implicitCast(expected)
                    }
                    finally { caller.scope = previous;declarationOwner.set(caller, previousAccess);declarationActive.set(caller, previousActive) }
                }
                restoreDeclarationEnvironment()?.withDeclarationContext(evaluate) ?: evaluate()
            }
        }
    }
    return completedArgs
}

internal fun Function.resolveReadonlyDefault(parameter: FunctionParam, bindings: Map<String, Var<*>>): Var<*>? {
    val context=parameter.defaultSyntax() ?: return parameter.defaultVar?.clone()
    val values=bindings.mapValues { (_,value) ->
        top.mcfpp.analysis.DeclarationBinding.Bound(value.type,top.mcfpp.analysis.StorageAccess.snapshot(value))
    }
    return try {
        val typeBindings=bindings.mapNotNull { (name,value) -> top.mcfpp.analysis.StorageAccess.resolveTypeValue(value)?.let { name to it } }.toMap()
        val frame = Function(this).apply {
            scope = top.mcfpp.model.scope.FunctionScope(this@resolveReadonlyDefault.scope).apply {
                bindings.forEach { (name, value) -> putVar(name, value, true) }
                typeBindings.forEach { (name, type) -> putType(name, type, true) }
            }
        }
        val bound=top.mcfpp.analysis.DeclarationBinding(frame,emptyMap(),values,typeBindings).value(context)
        val snapshot=bound.constant ?: run { LogProcessor.error("Readonly default requires a complete immutable value");return null }
        val types=bound.descriptors.toMutableMap().apply { put(bound.type.typeId, bound.type) }
        MCFPPType.registerSnapshotTypes(snapshot,types)
        top.mcfpp.analysis.StorageAccess.restore(bound.type,snapshot,parameter.identifier,types)
    } catch(failure: top.mcfpp.analysis.DeclarationBinding.Failure) {
        LogProcessor.error(failure.message ?: "Cannot bind readonly default")
        null
    }
}

internal fun Function.readFunctionParameters(
    ctx: mcfppParser.FunctionParamsContext,
    parseParameter: (mcfppParser.ParameterContext) -> Pair<FunctionParam, Var<*>>,
) {
    val n = ctx.normalParams().parameterList()?:return
    for (param in n.parameter()) {
        val (p,v) = parseParameter(param)
        normalParams.add(p)
        scope.putVar(p.identifier, v)
    }
}
