package top.mcfpp.model.annotation

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.compiler.CompilerCollectionShapes
import top.mcfpp.core.lang.Var
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.function.Function
import top.mcfpp.model.property.Property
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.TypeId
import java.util.IdentityHashMap

internal class AnnotationCopyException(message: String) : IllegalArgumentException(message)

/** Clone provider state while retaining shared containers and annotation identities within the copy. */
internal class AnnotationCopies {
    private val copies = IdentityHashMap<Any, Any>()

    fun copy(roots: List<Annotation>): ArrayList<Annotation> = roots.mapTo(arrayListOf(), ::annotation)

    private fun annotation(source: Annotation): Annotation {
        (copies[source] as? Annotation)?.let { return it }
        val target = source.allocateCopyShell()
        if (target === source || target.javaClass != source.javaClass ||
            target.identifier != source.identifier || target.namespace != source.namespace)
            throw AnnotationCopyException("Annotation copy shell must have the same provider class")
        copies[source] = target
        @Suppress("UNCHECKED_CAST")
        target.restorePortableContainers(value(source.params) as ArrayList<String>, value(source.parents) as ArrayList<Annotation>)
        target.recordCompilerArguments(source.compilerArguments())
        val fields = target.declaredStateFields().associateBy { it.name }
        for (field in source.declaredStateFields()) {
            val destination = fields[field.name] ?: throw AnnotationCopyException("Missing annotation state '${field.name}' in copy shell")
            destination.restorePortable(value(field.read()))
        }
        return target
    }

    private fun value(source: Any?): Any? {
        if (source == null) return null
        copies[source]?.let { return it }
        return when (source) {
            is String, is Boolean, is Byte, is Short, is Int, is Long, is Float, is Double, is Char,
            is CompilerValue, is TypeId, is MCFPPType, is CompoundData, is Function, is Var<*>, is Property, is top.mcfpp.model.Namespace -> source
            is Annotation -> annotation(source)
            is List<*> -> list(source)
            is Map<*, *> -> map(source)
            is Set<*> -> set(source)
            else -> throw AnnotationCopyException("Unsupported annotation payload ${source.javaClass.name}")
        }
    }

    private fun list(source: List<*>): List<Any?> {
        if (source.javaClass !in CompilerCollectionShapes.lists)
            throw AnnotationCopyException("Unsupported annotation list shape ${source.javaClass.name}")
        if (source.javaClass == CompilerCollectionShapes.fixedList) {
            val target = java.util.Arrays.asList(*arrayOfNulls<Any?>(source.size))
            copies[source] = target
            source.forEachIndexed { index, item -> target[index] = value(item) }
            return target
        }
        val target: MutableList<Any?> = if (source.javaClass == java.util.LinkedList::class.java) java.util.LinkedList()
            else ArrayList(source.size)
        copies[source] = target
        source.forEach { target.add(value(it)) }
        return target
    }

    private fun map(source: Map<*, *>): Map<Any?, Any?> {
        if (source.javaClass !in CompilerCollectionShapes.maps)
            throw AnnotationCopyException("Unsupported annotation map shape ${source.javaClass.name}")
        val target = LinkedHashMap<Any?, Any?>()
        copies[source] = target
        source.forEach { (key, item) -> target[scalar(key)] = value(item) }
        return target
    }

    private fun set(source: Set<*>): Set<Any?> {
        if (source.javaClass !in CompilerCollectionShapes.sets)
            throw AnnotationCopyException("Unsupported annotation set shape ${source.javaClass.name}")
        val target = LinkedHashSet<Any?>()
        copies[source] = target
        source.forEach { target.add(scalar(it)) }
        return target
    }

    private fun scalar(value: Any?): Any? = when (value) {
        null, is String, is Boolean, is Byte, is Short, is Int, is Long, is Float, is Double, is Char -> value
        else -> throw AnnotationCopyException("Annotation map keys and set elements must be scalar values")
    }
}
