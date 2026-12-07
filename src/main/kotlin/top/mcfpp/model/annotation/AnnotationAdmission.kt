package top.mcfpp.model.annotation

import top.mcfpp.mni.expand.ManagedAnnotationAdmission
import top.mcfpp.model.Namespace
import top.mcfpp.model.scope.GlobalScope

/** One declaration capture owns the admitted provider classes for its entire reachable graph. */
internal class AnnotationAdmission {
    private val registered by lazy(LazyThreadSafetyMode.NONE) {
        buildSet<Class<*>> {
            for (registry in listOf(GlobalScope.localNamespaces, GlobalScope.importedLibNamespaces,
                GlobalScope.libNamespaces, GlobalScope.stdNamespaces)) {
                check(registry.javaClass == HashMap::class.java) { "Unsupported annotation namespace registry" }
                for ((key, candidate) in registry as Map<*, *>) {
                    check(key is String && candidate is Namespace) { "Invalid annotation namespace registration" }
                    val entries = candidate.scope.annotations
                    check(entries.javaClass == HashMap::class.java || entries.javaClass == LinkedHashMap::class.java) {
                        "Unsupported annotation registration map"
                    }
                    for ((name, target) in entries as Map<*, *>) {
                        check(name is String && target is Class<*> && Annotation::class.java.isAssignableFrom(target)) {
                            "Invalid annotation class registration"
                        }
                        add(target)
                    }
                }
            }
        }
    }

    fun contains(type: Class<out Annotation>): Boolean =
        BuiltinAnnotationDefinitions.contains(type) || ManagedAnnotationAdmission.contains(type) || type in registered
}
