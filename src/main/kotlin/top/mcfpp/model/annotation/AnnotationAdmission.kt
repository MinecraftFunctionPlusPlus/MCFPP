package top.mcfpp.model.annotation

import top.mcfpp.mni.expand.ManagedAnnotationAdmission
import top.mcfpp.model.scope.GlobalScope

/** One declaration capture owns the admitted provider classes for its entire reachable graph. */
internal class AnnotationAdmission {
    private val registered by lazy(LazyThreadSafetyMode.NONE) {
        buildSet<Class<*>> {
            for (registry in listOf(GlobalScope.localNamespaces, GlobalScope.importedLibNamespaces,
                GlobalScope.libNamespaces, GlobalScope.stdNamespaces)) {
                for (candidate in registry.values) {
                    for (target in candidate.scope.annotations.values) {
                        add(target)
                    }
                }
            }
        }
    }

    fun contains(type: Class<out Annotation>): Boolean =
        BuiltinAnnotationDefinitions.contains(type) || ManagedAnnotationAdmission.contains(type) || type in registered
}
