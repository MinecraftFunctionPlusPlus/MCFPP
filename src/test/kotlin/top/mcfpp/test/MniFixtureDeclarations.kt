package top.mcfpp.test

import top.mcfpp.Project
import top.mcfpp.annotations.MNIMacro
import top.mcfpp.io.info.MacroFunctionInfo
import top.mcfpp.model.Namespace
import top.mcfpp.mni.api.Value

/** Unit fixtures explicitly install descriptors; source binding is exercised by MniExplicitDeclarationTest. */
internal fun Namespace.declareMniFixtures(provider: Class<*>) {
    injectedBy(provider)
    restoreMacroDeclarations((provider.methods.asList() + provider.declaredMethods.asList()).distinct()
        .filterNot { method ->
            val macro = method.getAnnotation(MNIMacro::class.java)
            macro != null && method.parameterCount == macro.normalParams.size + 2 &&
                method.parameterTypes.getOrNull(1) == Value::class.java
        }
        .mapNotNull { MacroFunctionInfo.from(it) })
}

internal fun Namespace.declareMniFixtures(name: String, loader: ClassLoader = Project.classLoader) =
    declareMniFixtures(Class.forName(name, false, loader))
