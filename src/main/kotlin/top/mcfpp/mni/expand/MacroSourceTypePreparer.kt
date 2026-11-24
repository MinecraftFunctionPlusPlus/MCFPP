package top.mcfpp.mni.expand

import top.mcfpp.Project
import top.mcfpp.model.Namespace
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.type.*

/** Resolves macro metadata in its own generic scope before the shared type graph is frozen. */
internal object MacroSourceTypePreparer {
    fun prepare(
        namespace: Namespace,
        names: MutableMap<String, MCFPPType>,
        collectType: (MCFPPType) -> Unit
    ) {
        namespace.macroDeclarations().forEach { descriptor ->
            val signature = descriptor.prepare(descriptor.method(Project.classLoader))
            val scope = NativeFunction("__macro_metadata__", namespace.identifier)
            scope.scope.parent.add(namespace.scope)
            descriptor.genericParameters.forEach { name ->
                val type = names.getOrPut(name) {
                    MCFPPGenericParamType(name, arrayListOf(MCFPPBaseType.Any))
                }
                collectType(type)
                scope.scope.putType(name, type, true)
            }
            fun describe(type: PreparedMacroType, returnPosition: Boolean = false) {
                when (type) {
                    is PreparedMacroType.Source -> if (type.expression !in names) {
                        val parsed = if (returnPosition && type.expression == "void") MCFPPPrivateType.Void
                        else MCFPPType.parseFromString(type.expression, scope.scope, scope)
                            ?: UnresolvedType(type.expression)
                        names[type.expression] = parsed
                        collectType(parsed)
                    }
                    is PreparedMacroType.Callback -> {
                        type.signature.parameters.forEach { describe(it.type) }
                        describe(type.signature.returnType, returnPosition = true)
                    }
                }
            }
            signature.receiverType?.let { describe(it) }
            signature.parameters.forEach { describe(it.type) }
            describe(signature.returnType, returnPosition = true)
        }
    }
}
