package top.mcfpp.model.compound

import top.mcfpp.analysis.SpecializationKey
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.core.lang.Var
import top.mcfpp.model.function.DataTemplateConstructor
import top.mcfpp.model.property.FunctionAccessor
import top.mcfpp.model.property.FunctionMutator
import top.mcfpp.model.property.NativeAccessor
import top.mcfpp.model.property.NativeMutator
import top.mcfpp.model.property.Property
import top.mcfpp.model.property.SimpleAccessor
import top.mcfpp.model.property.SimpleMutator
import top.mcfpp.model.scope.CompoundDataScope
import top.mcfpp.type.TypeId

/** Bounded relation capture shared by template completion and generic header hooks. */
internal class TemplatePrivateCapture(previous: List<Any>) {
    enum class ListRole { REFERENCES, ORIGINS, ANNOTATIONS, CONSTRUCTORS, READONLY_PARAMETERS, TYPE_IDS }
    enum class MapRole { FIELD_REQUIREMENTS, RESTORED_EFFECTS, INITIALIZERS, DEFERRED_FIELDS, PENDING_ANNOTATIONS, IMPORTS, COMPILED_TEMPLATES }
    enum class SetRole { PARENTS, STRINGS }

    private val identities = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
    private val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
    // Erased aliases must satisfy every consuming field's role. State restoration remains
    // unique per physical container, and recapture retains all previously observed roles.
    private val listRoles = java.util.IdentityHashMap<List<*>, MutableSet<ListRole>>()
    private val mapRoles = java.util.IdentityHashMap<Map<*, *>, MutableSet<MapRole>>()
    private val setRoles = java.util.IdentityHashMap<Set<*>, MutableSet<SetRole>>()
    private val saved = arrayListOf<Any>()
    private val restores = arrayListOf<() -> Unit>()
    private val preparation = arrayListOf<RawPreparationFact>()
    val roots = arrayListOf<(TemplatePrivateCapture) -> Unit>()
    val elements: List<Any> get() = saved

    init {
        previous.forEach(::element)
    }
    fun element(value: Any) {
        if (identities.add(value)) saved.add(value)
    }
    fun restore() {
        restores.forEach { it() }
    }
    fun state(identity: Any, capture: (TemplatePrivateCapture) -> Unit) {
        element(identity)
        if (!visited.add(identity)) return
        roots.add { it.state(identity, capture) }
        capture(this)
    }
    fun restoreWith(action: () -> Unit) {
        restores.add(action)
    }
    fun preparationFact(name: String, vararg values: RawPreparationFact) {
        preparation.add(RawPreparationFact.row(RawPreparationFact.scalar(name), *values))
    }
    fun preparationRelations(): RawPreparationFact = RawPreparationFact.unordered(preparation)

    fun list(items: List<*>, role: ListRole, visit: (TemplatePrivateCapture, Any?) -> Unit) {
        if (!listRoles.getOrPut(items) { hashSetOf() }.add(role)) return
        val shape = items.javaClass
        val resizable = shape in listClasses
        val fixed = shape == fixedListClass
        check(resizable || fixed || shape in immutableListClasses) {
            "Template checkpoint cannot capture list ${shape.name}"
        }
        val contents = items.toList()
        contents.forEach { validateListElement(role, it) }
        preparationFact(
            "list.${role.name}",
            RawPreparationFact.identity(items),
            RawPreparationFact.sequence(
                contents.map {
                    if (role == ListRole.TYPE_IDS) RawPreparationFact.closed(it) else RawPreparationFact.identity(it)
                }
            )
        )
        roots.add { it.list(items, role, visit) }
        element(items)
        contents.forEach { visit(this, it) }
        if (visited.add(items) && (resizable || fixed)) {
            @Suppress("UNCHECKED_CAST")
            val target = items as MutableList<Any?>
            restores.add {
                if (resizable) {
                    target.clear()
                    target.addAll(contents)
                } else contents.forEachIndexed { index, value -> target[index] = value }
            }
        }
    }

    fun stringMap(items: Map<*, *>, role: MapRole, visit: (TemplatePrivateCapture, Any?) -> Unit) = map(items, role, { check(it is String) }, visit)

    fun map(items: Map<*, *>, role: MapRole, key: (Any?) -> Unit, visit: (TemplatePrivateCapture, Any?) -> Unit) {
        if (!mapRoles.getOrPut(items) { hashSetOf() }.add(role)) return
        val mutable = items.javaClass in mapClasses
        check(mutable || items.javaClass in immutableMapClasses) {
            "Template checkpoint cannot capture map ${items.javaClass.name}"
        }
        // A list of entries avoids hashing a key before its entire supported shape is checked.
        val contents = items.entries.map { it.key to it.value }
        contents.forEach { (name, value) ->
            validateMapEntry(role, name, value)
            key(name)
        }
        preparationFact(
            "map.${role.name}",
            RawPreparationFact.identity(items),
            RawPreparationFact.unordered(
                contents.map { (name, value) ->
                    RawPreparationFact.row(
                        if (role == MapRole.COMPILED_TEMPLATES) RawPreparationFact.identity(name)
                        else RawPreparationFact.scalar(name),
                        if (role == MapRole.IMPORTS) RawPreparationFact.scalar(value)
                        else RawPreparationFact.identity(value)
                    )
                }
            )
        )
        contents.forEach { (_, value) -> visit(this, value) }
        roots.add { it.map(items, role, key, visit) }
        element(items)
        if (visited.add(items) && mutable) {
            @Suppress("UNCHECKED_CAST")
            val target = items as MutableMap<Any?, Any?>
            restores.add {
                target.clear()
                contents.forEach { (name, value) -> target[name] = value }
            }
        }
    }

    fun set(items: Set<*>, role: SetRole, visit: (TemplatePrivateCapture, Any?) -> Unit) {
        if (!setRoles.getOrPut(items) { hashSetOf() }.add(role)) return
        check(items.javaClass in setClasses) { "Template checkpoint cannot capture set ${items.javaClass.name}" }
        val contents = items.toList()
        contents.forEach { validateSetElement(role, it) }
        preparationFact(
            "set.${role.name}",
            RawPreparationFact.identity(items),
            RawPreparationFact.unordered(
                contents.map {
                    if (role == SetRole.STRINGS) RawPreparationFact.scalar(it) else RawPreparationFact.identity(it)
                }
            )
        )
        contents.forEach { visit(this, it) }
        roots.add { it.set(items, role, visit) }
        element(items)
        if (!visited.add(items)) return
        @Suppress("UNCHECKED_CAST")
        val target = items as MutableSet<Any?>
        restores.add {
            target.clear()
            target.addAll(contents)
        }
    }

    private fun validateListElement(role: ListRole, value: Any?) {
        val valid = when (role) {
            ListRole.REFERENCES -> value is DataTemplate
            ListRole.ORIGINS -> value is CompoundDataScope.FieldOrigin
            ListRole.ANNOTATIONS -> value is top.mcfpp.model.annotation.Annotation
            ListRole.CONSTRUCTORS -> value is DataTemplateConstructor
            ListRole.READONLY_PARAMETERS -> value is DataTemplateParam
            ListRole.TYPE_IDS -> value is TypeId
        }
        check(valid) {
            if (role == ListRole.CONSTRUCTORS) "Template checkpoint found an invalid constructor"
            else "Template checkpoint found an invalid $role list element"
        }
    }

    private fun validateMapEntry(role: MapRole, key: Any?, value: Any?) {
        val validKey = if (role == MapRole.COMPILED_TEMPLATES) key is SpecializationKey else key is String
        val validValue = when (role) {
            MapRole.FIELD_REQUIREMENTS, MapRole.PENDING_ANNOTATIONS -> value is List<*>
            MapRole.RESTORED_EFFECTS -> value is DataTemplate.CompletedInheritedField
            MapRole.INITIALIZERS -> value is mcfppParser.ExpressionContext
            MapRole.DEFERRED_FIELDS -> value is DataTemplate.DeferredFieldDeclaration
            MapRole.IMPORTS -> value is String
            MapRole.COMPILED_TEMPLATES -> value is CompiledGenericDataTemplate
        }
        check(validKey) { "Template checkpoint found an invalid $role map key" }
        check(validValue) { "Template checkpoint found an invalid $role map value" }
    }

    private fun validateSetElement(role: SetRole, value: Any?) {
        val valid = when (role) {
            SetRole.PARENTS -> value is CompoundData
            SetRole.STRINGS -> value is String
        }
        check(valid) { "Template checkpoint found an invalid $role set element" }
    }

    fun variable(value: Var<*>) = state(value) { graph ->
        // This final adapter slot is safe to read without consulting its open computed type getter.
        graph.list(value.annotations, ListRole.ANNOTATIONS) { g, item -> g.element(item as top.mcfpp.model.annotation.Annotation) }
    }

    fun origin(value: CompoundDataScope.FieldOrigin) {
        element(value)
        element(value.owner)
        element(value.typeId)
        variable(value.field)
        preparationFact(
            "origin", RawPreparationFact.identity(value), RawPreparationFact.identity(value.owner),
            RawPreparationFact.identity(value.field), RawPreparationFact.identity(value.property),
            RawPreparationFact.closed(value.typeId), RawPreparationFact.scalar(value.nullable),
            RawPreparationFact.scalar(value.isStatic), RawPreparationFact.scalar(value.isConst),
            RawPreparationFact.scalar(value.access.name), RawPreparationFact.scalar(value.isFinal)
        )
        value.property?.let(::property)
    }

    fun property(value: Property) = state(value) { graph ->
        graph.preparationFact(
            "property", RawPreparationFact.identity(value), RawPreparationFact.scalar(value.identifier),
            RawPreparationFact.identity(value.parent), RawPreparationFact.identity(value.declaredParentTemplate),
            RawPreparationFact.identity(value.accessor), RawPreparationFact.identity(value.mutator),
            RawPreparationFact.scalar(value.accessModifier.name), RawPreparationFact.scalar(value.isStatic),
            RawPreparationFact.scalar(value.isFinal), RawPreparationFact.scalar(value.isInherited)
        )
        value.parent?.let(graph::variable)
        value.declaredParentTemplate?.let(graph::element)
        value.accessor?.let { accessor ->
            graph.element(accessor)
            when (accessor.javaClass) {
                FunctionAccessor::class.java -> graph.element((accessor as FunctionAccessor).function)
                NativeAccessor::class.java -> graph.element((accessor as NativeAccessor).function)
                SimpleAccessor::class.java -> Unit
                else -> error("Template checkpoint cannot capture getter ${accessor.javaClass.name}")
            }
        }
        value.mutator?.let { mutator ->
            graph.element(mutator)
            when (mutator.javaClass) {
                FunctionMutator::class.java -> graph.element((mutator as FunctionMutator).function)
                NativeMutator::class.java -> graph.element((mutator as NativeMutator).function)
                SimpleMutator::class.java, top.mcfpp.model.property.AnonymousNativeMutator::class.java -> Unit
                else -> error("Template checkpoint cannot capture setter ${mutator.javaClass.name}")
            }
        }
    }

    companion object {
        private val listClasses: Set<Class<*>> = setOf(java.util.ArrayList::class.java, java.util.LinkedList::class.java)
        private val fixedListClass = java.util.Arrays.asList(1, 2).javaClass
        private val immutableListClasses: Set<Class<*>> = setOf(
            emptyList<Any>().javaClass,
            listOf(1).javaClass,
            java.util.Collections.emptyList<Any>().javaClass,
            java.util.List.of(1).javaClass,
            java.util.List.of(1, 2, 3).javaClass
        )
        private val mapClasses: Set<Class<*>> = setOf(java.util.HashMap::class.java, java.util.LinkedHashMap::class.java)
        private val immutableMapClasses: Set<Class<*>> = setOf(
            emptyMap<Any, Any>().javaClass,
            mapOf(1 to 2).javaClass,
            java.util.Collections.emptyMap<Any, Any>().javaClass,
            java.util.Map.of(1, 2).javaClass,
            java.util.Map.of(1, 2, 3, 4).javaClass
        )
        private val setClasses: Set<Class<*>> = setOf(
            java.util.HashSet::class.java,
            java.util.LinkedHashSet::class.java,
            java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>()).javaClass
        )
    }
}
