package top.mcfpp.model.function

import top.mcfpp.Project
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.model.CanSelectMember
import top.mcfpp.model.Native
import top.mcfpp.mni.NativeCallContext
import top.mcfpp.mni.NativeSignatureValidator
import top.mcfpp.type.MCFPPNotCompiledGenericType
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPTypeWithGeneric
import top.mcfpp.util.LogProcessor
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method


/**
 * 表示了一个native方法
 * TODO Native 和 Generic 的关系
 */
class NativeFunction : Function, Native {

    /**
     * 要调用的java方法
     */
    @Transient
    var javaMethod: Method

    /**
     * 引用的java方法名。
     */
    var javaMethodName: String

    val readOnlyParams: ArrayList<FunctionParam> = ArrayList()

    var caller: MCFPPType = MCFPPPrivateType.Void

    var returnsConstWhenArgsConst = false

    /** Imported callables retain the revocable capability of their owning compilation. */
    @Transient
    internal var librarySessionGuard: (() -> Unit)? = null

    /**
     * 通过一个java方法来构造一个NativeFunction，同时手动指定mcfpp方法的名字
     *
     * @param name mcfpp方法的名字
     * @param javaMethod java方法
     * @param namespace 命名空间
     */
    constructor(name: String, namespace: String = Project.currNamespace, javaMethod: Method = defaultNativeMethod) : super(name, namespace, context = null) {
        this.javaMethod = javaMethod
        this.javaMethodName = name
    }

    constructor(name: String, namespace: String = Project.currNamespace, javaMethodString: String): super(name, namespace, context = null){
        //找到方法
        val clazz = javaMethodString.substringBeforeLast(".")
        val methodName = javaMethodString.substringAfterLast(".")
        val clazzObject = Project.classLoader.loadClass(clazz)
        val methods = clazzObject.methods.filter { it.name == methodName && !it.isBridge && !it.isSynthetic }
        javaMethod = methods.single { it.parameterTypes.contentEquals(arrayOf(NativeCallContext::class.java)) }
        this.javaMethodName = name
    }

    override fun invoke(normalArgs: LinkedHashMap<String, Var<*>>, caller: CanSelectMember?): Var<*> {
        return invoke(ArrayList(), normalArgs.values.toList(), caller)
    }

    fun invoke(readOnlyArgs: List<Var<*>>, normalArgs: List<Var<*>>, caller: CanSelectMember?): Var<*> =
        invoke(readOnlyArgs, normalArgs, caller, discardResult = false, ownedArguments = false)

    internal fun invoke(readOnlyArgs: List<Var<*>>, normalArgs: List<Var<*>>, caller: CanSelectMember?,
                        discardResult: Boolean, ownedArguments: Boolean): Var<*> {
        librarySessionGuard?.invoke()
        fun failed() = UnknownVar(identifier, returnType)
        if (!NativeSignatureValidator.validate(this)) return failed()
        if (readOnlyArgs.size > readOnlyParams.size || normalArgs.size > normalParams.size) {
            LogProcessor.error("Too many arguments for native function '$identifier'")
            return failed()
        }
        if (!acceptsOperandShapes(caller, normalArgs)) return failed()
        val bindingErrors = Project.errorCount
        val list = argPass(readOnlyArgs, normalArgs, caller)
        return invokePrepared(list, observedArguments(readOnlyArgs, normalArgs), caller, bindingErrors,
            receiverAlreadyAdapted = false, discardResult = discardResult,
            ownedArgumentCount = if (ownedArguments) normalArgs.size else 0)
    }

    /**
     * Complete-argument entry for detached plan callers.
     *
     * Every declared readonly and normal parameter is already evaluated and typed by the
     * lowering plan. This entry never completes a default, never visits a default expression
     * and never re-runs [argPass]. A missing argument is a contract failure rather than a
     * request to evaluate declaration code again.
     */
    internal fun invokeCompleteArguments(readOnlyArgs: LinkedHashMap<String, Var<*>>,
                                         normalArgs: LinkedHashMap<String, Var<*>>,
                                         caller: CanSelectMember?): Var<*> {
        librarySessionGuard?.invoke()
        fun failed() = UnknownVar(identifier, returnType)
        if (!NativeSignatureValidator.validate(this)) return failed()
        val missing = readOnlyParams.map { it.identifier }.filter { it !in readOnlyArgs } +
            normalParams.map { it.identifier }.filter { it !in normalArgs }
        require(missing.isEmpty()) {
            "Complete call to '$identifier' is missing declared arguments ${missing.joinToString()}; " +
                "defaults are never completed by the complete-argument entry"
        }
        require(readOnlyArgs.size == readOnlyParams.size && normalArgs.size == normalParams.size) {
            "Complete call to '$identifier' carries arguments outside its declared readonly+normal signature"
        }
        if (!acceptsOperandShapes(caller, normalArgs.values)) return failed()
        val errors = Project.errorCount
        val list = ArrayList<Var<*>>(readOnlyParams.size + normalParams.size)
        for (parameter in readOnlyParams) list.add(completeArgument(parameter, readOnlyArgs.getValue(parameter.identifier)))
        for (parameter in normalParams) list.add(completeArgument(parameter, normalArgs.getValue(parameter.identifier)))
        // A captured receiver is already a physical adapter over the caller's original
        // location. Reading it again would materialize a second location or command.
        return invokePrepared(list, observedArguments(list.take(readOnlyParams.size), list.drop(readOnlyParams.size)), caller, errors,
            receiverAlreadyAdapted = true)
    }

    private fun observedArguments(readonly: List<Var<*>>, normal: List<Var<*>>): List<Var<*>> {
        if (Project.config.debugInfo || !Project.config.optimization.enabled(top.mcfpp.optimization.PassIds.SAVES))
            return readonly + normal
        // A literal captured for a by-value argument has no address in the
        // source program. The native provider receives its own copy after the flush.
        return readonly + normal.filterNot { value ->
            value.isTemp && value.symbol?.isLiteral == true &&
                value.storageBinding?.let { it.place == it.data.root } == true &&
                top.mcfpp.analysis.StorageAccess.snapshot(value) != null
        }
    }

    private fun completeArgument(parameter: FunctionParam, value: Var<*>): Var<*> =
        if (parameter.type is MCFPPNotCompiledGenericType || value.type == parameter.type) value
        else value.implicitCast(parameter.type)

    private fun invokePrepared(list: List<Var<*>>, observedArguments: List<Var<*>>, caller: CanSelectMember?,
                               bindingErrors: Int, receiverAlreadyAdapted: Boolean, discardResult: Boolean = false,
                               ownedArgumentCount: Int = 0): Var<*> {
        fun failed() = UnknownVar(identifier, returnType)
        val noWrites = javaMethod.isAnnotationPresent(top.mcfpp.mni.annotation.NoExternalWrites::class.java) ||
            javaMethod.declaringClass.isAnnotationPresent(top.mcfpp.mni.annotation.NoExternalWrites::class.java)
        val writesReceiver = javaMethod.isAnnotationPresent(top.mcfpp.mni.annotation.WritesReceiver::class.java)
        // Address operators leave the descriptor intact. ReferenceAccess applies their alias barriers.
        val writesThroughAddress = top.mcfpp.mni.ReferenceData.mutatesAddress(javaMethod)
        val preliminary = top.mcfpp.analysis.EffectAnalysis.previewCall(this, caller as? Var<*>)
        val protectedBeforeRead = listOfNotNull(caller as? Var<*>) + list.take(readOnlyParams.size) +
            top.mcfpp.analysis.StorageAccess.callGlobals() +
                top.mcfpp.analysis.StorageAccess.visibleValues(currFunction.scope).filter { it.isStatic }
        if (!writesThroughAddress && !top.mcfpp.analysis.StorageAccess.checkCallWrites(identifier, preliminary, protectedBeforeRead, caller as? Var<*>)) return failed()
        val actualCaller = if (this.caller == MCFPPPrivateType.Void) null
            else if (receiverAlreadyAdapted) caller as? Var<*>
            else if (caller is top.mcfpp.core.lang.MCAny && caller !is top.mcfpp.core.lang.MCObject)
                top.mcfpp.analysis.StorageAccess.actualView(caller)
            else (caller as? Var<*>)?.let(top.mcfpp.analysis.StorageAccess::read) ?: caller
        val callEffect = top.mcfpp.analysis.EffectAnalysis.previewCall(this, actualCaller as? Var<*>)
        val protectedValues = listOfNotNull(actualCaller as? Var<*>) +
            top.mcfpp.analysis.StorageAccess.callGlobals() +
                top.mcfpp.analysis.StorageAccess.visibleValues(currFunction.scope).filter { it.isStatic }
        if (!writesThroughAddress && !top.mcfpp.analysis.StorageAccess.checkCallWrites(identifier, callEffect, protectedValues, actualCaller as? Var<*>)) return failed()
        top.mcfpp.analysis.EffectAnalysis.recordEffect(callEffect)
        val observed = if (noWrites || writesReceiver || writesThroughAddress) emptyList() else top.mcfpp.analysis.StorageAccess.visibleValues(currFunction.scope) +
            top.mcfpp.analysis.StorageAccess.callGlobals() + observedArguments + listOfNotNull(actualCaller as? Var<*>)
        val receiver = if (this.caller == MCFPPPrivateType.Void) null else {
            if (actualCaller !is Var<*>) {
                LogProcessor.error("Native function '$identifier' requires a receiver")
                return UnknownVar(identifier, returnType)
            }
            actualCaller
        }
        if (Project.errorCount != bindingErrors || list.any { it.isError } || receiver?.isError == true)
            return failed()
        top.mcfpp.core.lang.ref.ReferenceAccess.invalidateNarrowedArguments(list.subList(readOnlyParams.size, list.size))
        top.mcfpp.analysis.StorageAccess.flush(observed)
        val contexts = try { top.mcfpp.core.lang.context.ContextParameters.resolve(this) }
        catch (failure: top.mcfpp.core.lang.context.ContextAccessException) {
            LogProcessor.error(failure.message.orEmpty()); return failed()
        }
        val arguments = list.mapIndexed { index, value ->
            if (index < readOnlyParams.size) return@mapIndexed value
            val owned = index - readOnlyParams.size < ownedArgumentCount && value.isTemp &&
                value.storageBinding?.let { it.place == it.data.root && it.view == null } == true
            (if (owned) value else top.mcfpp.analysis.StorageAccess.capture(value)).also { copy ->
                if (!copy.isError) {
                    val binding = top.mcfpp.analysis.StorageAccess.ensure(copy)
                    copy.type = value.type
                    binding.data.types[value.type.typeId] = value.type
                    val declaration = binding.data.declarations.getValue(binding.place).copy(
                        declaredType = value.type.typeId, mutable = true, readonly = false, isLiteral = false)
                    copy.isConst = false
                    copy.symbol = declaration
                    binding.data.declarations[binding.place] = declaration
                }
            }
        }
        if (arguments.any { it.isError }) return failed()
        val resultType = if (returnType is top.mcfpp.type.UnresolvedType ||
            readOnlyParams.isNotEmpty() && (returnType is MCFPPTypeWithGeneric || returnType is top.mcfpp.type.MCFPPGenericParamType)) {
            val supplied = arguments.take(readOnlyParams.size).map {
                top.mcfpp.analysis.DeclarationBinding.Bound(ParameterMatcher.argumentType(it),
                    top.mcfpp.analysis.StorageAccess.snapshot(it), descriptors = top.mcfpp.analysis.StorageAccess.boundTypes(it))
            }
            SpecializationPolicy.resolveDeclaredSignature(this, readOnlyParams, supplied)?.returnType
                ?: run {
                    LogProcessor.error("Cannot resolve the result type for native function '$identifier'")
                    return failed()
                }
        } else returnType
        val context = NativeCallContext(Function.currFunction, receiver, arguments, resultType, contexts,
            discardResult = discardResult)
        val errors = Project.errorCount
        try {
            top.mcfpp.core.lang.context.ContextParameters.inNative(contexts.values) {
                javaMethod.invoke(null, context)
            }
        } catch (e: InvocationTargetException) {
            // 被调用方法内部抛出异常
            val target = e.targetException
            LogProcessor.error("Error when invoking native function: ${this.identifier}, caused by: ${target::class.java.name}: ${target.message}", target)
        } catch (e: Exception) {
            LogProcessor.error("Error when invoking native function: ${this.identifier}", e)
        } finally {
            if (!writesReceiver || Project.errorCount == errors)
                top.mcfpp.analysis.StorageAccess.applyEffect(observed, callEffect)
        }
        if (Project.errorCount != errors)
            return UnknownVar(identifier, returnType)
        if (context.omittedResult) return top.mcfpp.core.lang.Void
        if (resultType == MCFPPPrivateType.Void) return returnVar
        val result = context.resultAdapter()
        if (result == null) {
            LogProcessor.error("Native function '$identifier' did not publish its result")
            return failed()
        }
        if (!ParameterMatcher.accepts(result, resultType)) {
            LogProcessor.error("Native function '$identifier' produced ${result.type}, expected $resultType")
            return failed()
        }
        returnVar = if (result.type == resultType || resultType is MCFPPNotCompiledGenericType) result else result.implicitCast(resultType)
        return returnVar
    }

    override fun buildParamVar() {
        for (param in normalParams) {
            if (param.type !is MCFPPNotCompiledGenericType) scope.putVar(param.identifier, param.buildVar())
        }
    }

    private fun argPass(readOnlyArgs: List<Var<*>>, normalArgs: List<Var<*>>, receiver: CanSelectMember?): ArrayList<Var<*>>{
        val list = ArrayList<Var<*>>()
        for (index in readOnlyParams.indices){
            val param = readOnlyParams[index]
            val bindings=readOnlyParams.take(index).mapIndexed { previous,parameter -> parameter.identifier to list[previous] }.toMap()
            val arg = if (index < readOnlyArgs.size) readOnlyArgs[index] else readonlyDefault(param,bindings)
                ?: UnknownVar(param.identifier)
            list.add(if (param.type is MCFPPNotCompiledGenericType) arg else arg.implicitCast(param.type))

        }
        val provided=LinkedHashMap<String,Var<*>>()
        normalArgs.forEachIndexed { index,value -> provided[normalParams[index].identifier]=value }
        val readonly=readOnlyParams.mapIndexed { index,param -> param.identifier to list[index] }.toMap()
        val completed=completeDefaultValue(provided,receiver,readonly)
        for (index in normalParams.indices){
            if(normalParams[index].type is MCFPPNotCompiledGenericType){
                list.add(completed.getValue(normalParams[index].identifier))
                continue
            }
            list.add(completed.getValue(normalParams[index].identifier).implicitCast(normalParams[index].type))
        }
        return list
    }

    fun appendReadOnlyParam(type: MCFPPType, identifier: String) : NativeFunction {
        readOnlyParams.add(FunctionParam(type, identifier, this))
        return this
    }

    fun replaceGenericParams(genericParams: Map<String, MCFPPType>): NativeFunction =
        replaceGenericParams(genericParams, preserveReadonlyParameters = false)

    internal fun replaceGenericParams(
        genericParams: Map<String, MCFPPType>, preserveReadonlyParameters: Boolean,
    ): NativeFunction {
        librarySessionGuard?.invoke()
        val n = NativeFunction(this.identifier, this.namespace, this.javaMethod)
        n.librarySessionGuard = librarySessionGuard
        n.structuredSignatureBindings = structuredSignatureBindings
        n.declarationFile = declarationFile
        n.declarationEnvironment = declarationEnvironment
        n.scope.parent.clear()
        n.scope.parent.addAll(scope.parent)
        genericParams.forEach { (name, type) -> n.scope.putType(name, type, true) }
        val readonly = genericParams.mapValues { (_, type) -> ClosedReadonlyBinding(top.mcfpp.type.MCFPPConcreteType.Type,
            top.mcfpp.analysis.CompilerValue.Typed(top.mcfpp.type.MCFPPConcreteType.Type.typeId,
                top.mcfpp.analysis.CompilerValue.TypeValue(type.typeId)), mapOf(type.typeId to type)) }
        fun replace(type: MCFPPType): MCFPPType {
            val retained = if (structuredSignatureBindings == null) type
                else SpecializationPolicy.structuredType(this, type, readonly) ?: type
            if (retained !is MCFPPTypeWithGeneric) return retained
            val substitutions = LinkedHashMap(genericParams)
            fun keepUnbound(value: MCFPPType) {
                if (value is top.mcfpp.type.MCFPPGenericParamType) substitutions.putIfAbsent(value.identifier, value)
                (value as? MCFPPTypeWithGeneric)?.generic?.forEach(::keepUnbound)
            }
            if (structuredSignatureBindings != null) keepUnbound(retained)
            return retained.replaceGenericParam(substitutions)
        }
        n.returnsConstWhenArgsConst = returnsConstWhenArgsConst
        n.caller = replace(this.caller)
        n.owner = this.owner
        n.accessModifier = this.accessModifier
        n.returnType = replace(this.returnType)
        for(np in normalParams){
            val type = replace(np.type)
            val p = FunctionParam(type, np.identifier, n, np.hasDefault, np.isReadOnly, np.nullable)
            p.resourceKind = np.resourceKind
            p.defaultValue = np.defaultValue
            p.defaultTypes = np.defaultTypes
            p.defaultContext = np.defaultContext
            p.defaultBodyHandle = np.defaultBodyHandle
            n.appendNormalParam(p)
            n.scope.putVar(p.identifier, p.buildVar())
        }
        for(rp in readOnlyParams){
            if (!preserveReadonlyParameters && rp.identifier in genericParams) continue
            val type = replace(rp.type)
            val p = FunctionParam(type, rp.identifier, n, rp.hasDefault, true)
            p.defaultValue = rp.defaultValue
            p.defaultTypes = rp.defaultTypes
            p.defaultContext = rp.defaultContext
            p.defaultBodyHandle = rp.defaultBodyHandle
            n.readOnlyParams.add(p)
        }
        return n
    }

    @Override
    override fun toString(): String {
        return super.toString() + "->" + javaMethodName
    }

    fun isSelf(key: String, readOnlyParams: List<MCFPPType>, normalParams: List<MCFPPType>) : Boolean{
        if (this.identifier == key && this.readOnlyParams.size == readOnlyParams.size && this.normalParams.size == normalParams.size) {
            if (normalParams.isEmpty() && readOnlyParams.isEmpty()) {
                return true
            }
            var hasFoundFunc = true
            //参数比对
            for (i in normalParams.indices) {
                if (!FunctionParam.isSubOf(normalParams[i],this.normalParams[i].type)) {
                    hasFoundFunc = false
                    break
                }
            }
            for (i in readOnlyParams.indices) {
                if (!FunctionParam.isSubOf(readOnlyParams[i],this.readOnlyParams[i].type)) {
                    hasFoundFunc = false
                    break
                }
            }
            return hasFoundFunc
        }else{
            return false
        }
    }

    override fun addParamsFromContext(ctx: mcfppParser.FunctionParamsContext) {
        val r = ctx.readOnlyParams()?.readOnlyParameterList()
        val n = ctx.normalParams().parameterList()
        if(r == null && n == null) return
        for (param in r?.readOnlyParameter()?:ArrayList()){
            val (p,v) = parseParam(param)
            readOnlyParams.add(p)
            scope.putVar(p.identifier, v)
            if (p.type == top.mcfpp.type.MCFPPConcreteType.Type)
                scope.putType(p.identifier, top.mcfpp.type.MCFPPGenericParamType(p.identifier, arrayListOf()))
        }
        hasDefaultValue = false
        for (param in n?.parameter().orEmpty()) {
            val (p,v) = parseParam(param)
            normalParams.add(p)
            scope.putVar(p.identifier, v)
        }
    }

    override fun paramCount(): Int {
        return normalParams.size + readOnlyParams.size
    }

    override fun hashCode(): Int {
        var result = super.hashCode()
        result = 31 * result + javaMethod.hashCode()
        result = 31 * result + javaMethodName.hashCode()
        result = 31 * result + readOnlyParams.hashCode()
        result = 31 * result + caller.hashCode()
        return result
    }

    companion object {

        // JVM reflection also works in the shaded CLI, where Kotlin callable metadata may be absent.
        private val defaultNativeMethod: Method by lazy {
            Companion::class.java.declaredMethods.single {
                it.name.substringBefore('$') == "defaultNativeFunction" &&
                    it.parameterTypes.contentEquals(arrayOf(NativeCallContext::class.java))
            }
        }

        private val primitiveTypes = listOf(Boolean::class.java, Byte::class.java, Char::class.java,
            Short::class.java, Int::class.java, Long::class.java, Float::class.java, Double::class.java, Void.TYPE)
            .associateBy { it.name }

        @Suppress("UNUSED_PARAMETER")
        internal fun defaultNativeFunction(context: NativeCallContext){
            LogProcessor.error("A nativeFunction hadn't linked to a java method.")
        }

        fun methodToString(method: Method): String =
            method.declaringClass.name + "#" + method.name + method.parameterTypes.joinToString(",", "(", ")") { it.name }

        fun stringToMethod(methodString: String): Method {
            val (className, signature) = methodString.split('#', limit = 2)
            val loader = Project.classLoader
            val owner = loader.loadClass(className)
            val parameters = signature.substringAfter('(').removeSuffix(")")
            val types = if (parameters.isEmpty()) emptyArray() else parameters.split(',').map {
                primitiveTypes[it] ?: Class.forName(it, false, loader)
            }.toTypedArray()
            return owner.getMethod(signature.substringBefore('('), *types)
        }

    }

}
