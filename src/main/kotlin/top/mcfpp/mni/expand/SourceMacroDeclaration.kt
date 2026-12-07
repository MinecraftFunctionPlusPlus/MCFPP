package top.mcfpp.mni.expand

import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.annotations.MNIMacro
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.io.info.MacroFunctionInfo
import top.mcfpp.model.Namespace
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.syntax.DeclaredTypeSyntax.unqualifiedTypeName
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPGenericParamType
import top.mcfpp.util.LogProcessor
import java.lang.reflect.Method

/** Bind a source `func ... = Owner.method` declaration without executing provider code. */
internal object SourceMacroDeclaration {
    fun prepareReceiver(header: mcfppParser.ReceiverNativeFunctionDeclarationPartContext,
                        declaration: NativeFunction): List<String> {
        val explicit = header.functionParams().readOnlyParams()?.readOnlyParameterList()
            ?.readOnlyParameter().orEmpty().mapTo(hashSetOf()) { it.Identifier().canonicalName }
        val inferred = linkedSetOf<String>()
        fun visit(tree: org.antlr.v4.runtime.tree.ParseTree) {
            if (tree is mcfppParser.TypeContext && tree !== header.type()) {
                val name = unqualifiedTypeName(tree.typeBody())?.canonicalName
                if (name != null && name !in explicit && name !in inferred &&
                    MCFPPType.parseFromContext(tree, declaration.scope, declaration) == null) {
                    declaration.scope.putType(name, MCFPPGenericParamType(name, arrayListOf()), true)
                    inferred += name
                }
            }
            for (index in 0 until tree.childCount) visit(tree.getChild(index))
        }
        visit(header.type())
        return inferred.toList()
    }

    fun bind(syntax: mcfppParser.NativeFuncDeclarationContext, declaration: NativeFunction,
             methods: List<Method>, namespace: Namespace, inferredReceiverParameters: List<String>): Boolean {
        val receiver = syntax.receiverNativeFunctionDeclarationPart()
        val receiverText = receiver?.type()?.text
        val candidates = methods.filter { it.isAnnotationPresent(MNIMacro::class.java) }
        if (candidates.isEmpty()) return false
        if (declaration.contextParams.isNotEmpty()) {
            LogProcessor.error("Macro '${declaration.identifier}' cannot declare runtime context parameters")
            return true
        }
        if (receiver == null && declaration.readOnlyParams.isNotEmpty()) {
            LogProcessor.error("Namespace macro '${declaration.identifier}' does not accept readonly parameters")
            return true
        }
        if (declaration.normalParams.any { it.hasDefault } || declaration.readOnlyParams.any { it.hasDefault }) {
            LogProcessor.error("Macro '${declaration.identifier}' does not accept default arguments")
            return true
        }
        if (receiver != null && MCFPPType.parseFromContext(receiver.type(), declaration.scope, declaration) == null) {
            LogProcessor.error("Cannot resolve receiver type '${receiver.type().text}' for macro '${declaration.identifier}'")
            return true
        }
        val genericParameters = inferredReceiverParameters + declaration.readOnlyParams.map { it.identifier }
        val failures = arrayListOf<String>()
        val matches = candidates.mapNotNull { method ->
            try {
                val signature = MacroSignatureParser.prepare(method, sourceIdentifier = declaration.identifier,
                    receiverType = receiverText, genericParameters = genericParameters) ?: return@mapNotNull null
                val metadata = method.getAnnotation(MNIMacro::class.java)
                fun type(text: String) = MCFPPType.parseFromString(text, declaration.scope, declaration)
                if (metadata.normalParams.size != declaration.normalParams.size ||
                    metadata.normalParams.zip(declaration.normalParams).any { (text, parameter) -> type(text)?.typeId != parameter.type.typeId } ||
                    type(metadata.returnType)?.typeId != declaration.returnType.typeId ||
                    signature.genericParameters != genericParameters) return@mapNotNull null
                if (receiver != null && type(receiverText.orEmpty())?.typeId !=
                    MCFPPType.parseFromContext(receiver.type(), declaration.scope, declaration)?.typeId) return@mapNotNull null
                val info = if (receiver == null) MacroFunctionInfo.from(method)
                    else MacroFunctionInfo.fromMember(method, receiverText.orEmpty(), genericParameters)
                requireNotNull(info).declaredAs(declaration.identifier, declaration.normalParams.map { it.identifier },
                    declaration.document.toSource(), top.mcfpp.io.MCFPPFile.currFile?.path, syntax.start.line,
                    resourceKinds = declaration.normalParams.map { it.resourceKind })
            } catch (failure: MacroSignatureException) {
                failures.add(failure.message.orEmpty())
                null
            }
        }
        if (matches.size != 1) {
            val reason = if (matches.isEmpty()) "no implementation matches the declared parameter and return types" else "ambiguous JVM implementations"
            LogProcessor.error("Cannot bind macro '${declaration.identifier}' to ${syntax.javaRefer().text}: $reason" +
                failures.takeIf { it.isNotEmpty() }?.joinToString("; ", " (", ")").orEmpty())
            return true
        }
        val descriptor = matches.single()
        val duplicate = namespace.macroDeclarations().any { previous ->
            previous.identifier == descriptor.identifier && previous.receiverType == descriptor.receiverType &&
                previous.parameters.size == descriptor.parameters.size && previous.parameters.zip(declaration.normalParams).all { (parameter, source) ->
                    MCFPPType.parseFromString(parameter.type, declaration.scope, declaration)?.typeId == source.type.typeId
                }
        }
        if (duplicate) LogProcessor.error("Already defined macro: ${namespace.identifier}:${declaration.identifier}")
        else namespace.restoreMacroDeclarations(listOf(descriptor))
        return true
    }
}
