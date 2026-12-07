package top.mcfpp.model.annotation

import top.mcfpp.mni.annotation.*

internal class BuiltinAnnotationDefinition<A : Annotation>(
    val type: Class<A>,
    val constructorParameters: List<String> = emptyList(),
    val shell: () -> A,
)

/** Canonical provider directory for admission, annotation copying and library codecs. */
internal object BuiltinAnnotationDefinitions {
    val entries = listOf(
        BuiltinAnnotationDefinition(ConcreteOnly::class.java) { ConcreteOnly.restorePortable() },
        BuiltinAnnotationDefinition(DataOnly::class.java) { DataOnly() },
        BuiltinAnnotationDefinition(Dynamic::class.java) { Dynamic() },
        BuiltinAnnotationDefinition(Load::class.java) { Load() },
        BuiltinAnnotationDefinition(Run::class.java) { Run() },
        BuiltinAnnotationDefinition(Tick::class.java) { Tick() },
        BuiltinAnnotationDefinition(MCFPPEntity::class.java) { MCFPPEntity.restorePortable() },
        BuiltinAnnotationDefinition(NoInstance::class.java) { NoInstance.restorePortable() },
        BuiltinAnnotationDefinition(From::class.java, listOf("java.lang.String")) { From("") },
    )
    private val byClass = entries.associateBy { it.type }
    fun contains(type: Class<out Annotation>) = type in byClass
    fun shell(type: Class<out Annotation>): Annotation? = byClass[type]?.shell?.invoke()
}
