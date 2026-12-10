package top.mcfpp.compiler

import java.util.Collections

/** Collection implementations whose contents can be inspected by a compiler savepoint. */
internal object CompilerCollectionShapes {
    // Do not use instanceof for these mutable containers: host subclasses can run code on iteration or restore.
    val arrayList: Class<*> = ArrayList::class.java
    val mutableLists: Set<Class<*>> = setOf(arrayList, java.util.LinkedList::class.java)
    val fixedList: Class<*> = java.util.Arrays.asList(1, 2).javaClass
    val emptyOrSingletonLists: Set<Class<*>> = setOf(
        emptyList<Any>().javaClass, listOf(1).javaClass, Collections.emptyList<Any>().javaClass
    )
    val immutableLists = emptyOrSingletonLists + setOf(
        java.util.List.of(1).javaClass,
        java.util.List.of(1, 2, 3).javaClass
    )
    val lists = mutableLists + fixedList + immutableLists
    val mutableMaps: Set<Class<*>> = setOf(HashMap::class.java, LinkedHashMap::class.java)
    val mutableSets: Set<Class<*>> = setOf(HashSet::class.java, LinkedHashSet::class.java)
    val immutableMaps = setOf(emptyMap<Any, Any>().javaClass, mapOf(1 to 2).javaClass,
        Collections.emptyMap<Any, Any>().javaClass)
    val emptySets = setOf(emptySet<Any>().javaClass, Collections.emptySet<Any>().javaClass)
    val maps = mutableMaps + immutableMaps
    val sets = mutableSets + emptySets + setOf(1).javaClass
    val jdkImmutableMaps = setOf(java.util.Map.of(1, 2).javaClass, java.util.Map.of(1, 2, 3, 4).javaClass)
    val jdkImmutableSets = setOf(java.util.Set.of(1).javaClass, java.util.Set.of(1, 2, 3).javaClass)
}
