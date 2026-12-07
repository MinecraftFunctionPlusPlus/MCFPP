package top.mcfpp.antlr

import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.Project
import top.mcfpp.annotations.MNIFunction
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.model.Namespace
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.function.bindReturnType
import top.mcfpp.mni.NativeSignatureValidator
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor

/** Keeps native header handling out of the already size-capped field visitor. */
internal object NativeFunctionDeclarationBinder {
    fun bind(ctx: P.NativeFuncDeclarationContext): Any? {
        val header = ctx.functionDeclarationPart()
        val memberHeader = ctx.receiverNativeFunctionDeclarationPart()
        val identifier = header?.Identifier()?.canonicalName ?: memberHeader!!.let { it.Identifier()?.canonicalName ?: it.MAP().text }
        val parameters = header?.functionParams() ?: memberHeader!!.functionParams()
        val declaredReturn = header?.functionReturnType() ?: memberHeader?.functionReturnType()
        val nf = NativeFunction(identifier, Project.currNamespace)
        nf.sourceDeclarationContext = header ?: memberHeader
        nf.document = top.mcfpp.doc.SourceDocumentation.document(ctx)
        try {
            val refer = ctx.javaRefer().text
            val clsName = refer.substring(0, refer.lastIndexOf('.'))
            val methodName = refer.substringAfterLast('.')
            val clazz = Project.classLoader.loadClass(clsName)
            val methods = (clazz.methods.asList() + clazz.declaredMethods.asList()).distinct()
                .filter { it.name == methodName && !it.isBridge && !it.isSynthetic }
            val namespace = GlobalScope.localNamespaces.getValue(nf.namespace)
            val inferredReceiverParameters = if (memberHeader != null && methods.any {
                    it.isAnnotationPresent(top.mcfpp.annotations.MNIMacro::class.java)
                }) top.mcfpp.mni.expand.SourceMacroDeclaration.prepareReceiver(memberHeader, nf) else emptyList()
            nf.addParamsFromContext(parameters)
            nf.contextParams
            nf.bindReturnType(declaredReturn, header?.typePredicate())
            if (top.mcfpp.mni.expand.SourceMacroDeclaration.bind(ctx, nf, methods, namespace, inferredReceiverParameters)) return null
            if (memberHeader != null) {
                LogProcessor.error("Receiver-qualified native declarations require an @MNIMacro implementation")
                return null
            }
            var hasFind = false
            for (method in methods) {
                if (method.name != methodName) continue
                val metadata = method.getAnnotation(MNIFunction::class.java) ?: continue
                val readonly = metadata.readOnlyParams.map { MCFPPType.parseFromString(it.trim(), Namespace.currNamespaceField) }
                val normal = metadata.normalParams.map { MCFPPType.parseFromString(it.trim(), Namespace.currNamespaceField) }
                fun matches(declared: MCFPPType, registered: MCFPPType?): Boolean = declared == registered ||
                    registered is MCFPPNotCompiledGenericType && registered.type.isInstance(declared) &&
                    declared is MCFPPTypeWithGeneric && declared.generic.singleOrNull() === MCFPPPrivateType.Wildcard
                if (nf.readOnlyParams.map { it.type } == readonly && nf.normalParams.size == normal.size &&
                    nf.normalParams.zip(normal).all { (parameter, registered) -> matches(parameter.type, registered) }) {
                    nf.javaMethod = method
                    if (!NativeSignatureValidator.validate(nf)) return null
                    hasFind = true
                    nf.normalParams.zip(normal).forEach { (parameter, registered) ->
                        if (registered is MCFPPNotCompiledGenericType && parameter.type != registered) {
                            parameter.type = registered
                            nf.scope.removeVar(parameter.identifier)
                        }
                    }
                    break
                }
            }
            if (!hasFind) throw NoSuchMethodException("Cannot find method $identifier with correct parameters in class $clsName")
        } catch (failure: ClassNotFoundException) {
            LogProcessor.error("Cannot find java class: ${failure.message}")
            LogProcessor.captureStackTrace(failure)
            return null
        }
        val namespace = GlobalScope.localNamespaces[nf.namespace]!!
        nf.ownerType = Function.Companion.OwnerType.NONE
        if (!namespace.scope.hasFunction(nf, true)) namespace.scope.addFunction(nf, false)
        else {
            LogProcessor.error("Already defined function:$identifier")
            Function.currFunction = Function.nullFunction
        }
        return nf
    }
}
