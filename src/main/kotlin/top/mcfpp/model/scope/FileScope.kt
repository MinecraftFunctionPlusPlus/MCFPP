package top.mcfpp.model.scope

import top.mcfpp.core.lang.Var
import top.mcfpp.library.model.ImportRecord
import top.mcfpp.model.annotation.Annotation
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.Enum
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPTypeAliasType
import top.mcfpp.util.LogProcessor

class FileScope(private val sourceImports: () -> List<ImportRecord> = { emptyList() }): SimpleLibScope(){

    internal fun declaredSourceImports(): List<ImportRecord> = sourceImports()

    /**
     * 此文件所在的命名空间。文件域可以访问到整个命名空间中的内容
     */
    private var namespaceFieldSlot: NamespaceScope? = null

    var namespaceField: NamespaceScope
        get() = namespaceFieldSlot
            ?: throw UninitializedPropertyAccessException("lateinit property namespaceField has not been initialized")
        set(value) {
            namespaceFieldSlot = value
            accessible = null
        }

    /** Slot identity only; namespace members are enrolled by the composing registration journal. */
    internal class NamespaceFieldCheckpoint internal constructor(
        elements: List<NamespaceScope>, private val restoreState: () -> Unit,
        private val recapture: () -> NamespaceFieldCheckpoint
    ) {
        val elements: List<NamespaceScope> = java.util.Collections.unmodifiableList(ArrayList(elements))
        fun restore() = restoreState()
        fun captureCurrent(): NamespaceFieldCheckpoint = recapture()
    }

    internal fun checkpointNamespaceField(): NamespaceFieldCheckpoint = checkpointNamespaceField(emptyList())

    private fun checkpointNamespaceField(retained: List<NamespaceScope>): NamespaceFieldCheckpoint {
        // Read the raw nullable slot, including the uninitialized state, without invoking a getter.
        val original = namespaceFieldSlot
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<NamespaceScope, Boolean>())
        val elements = (retained + listOfNotNull(original)).filter { seen.add(it) }
        return NamespaceFieldCheckpoint(elements, {
            namespaceFieldSlot = original
            accessible = null
        }, {
            checkpointNamespaceField(elements)
        })
    }

    /**
     * 此文件引用了的类，模板，函数等
     */
    val importField = HashMap<String, NamespaceScope>()

    /**
     * 此文件引用的命名空间
     */
    val importedNamespaceField = HashMap<String, NamespaceScope>()

    private fun declarations(scope: NamespaceScope): List<NamespaceScope> =
        (listOfNotNull(GlobalScope.localNamespaces[scope.identifier]?.scope,
            GlobalScope.libNamespaces[scope.identifier]?.scope, GlobalScope.stdNamespaces[scope.identifier]?.scope) + scope).distinct()

    private var accessible: AccessibleScopes? = null

    private class NamespaceLayers(val name: String) {
        val local = GlobalScope.localNamespaces[name]
        val library = GlobalScope.libNamespaces[name]
        val standard = GlobalScope.stdNamespaces[name]

        fun isCurrent(): Boolean = local === GlobalScope.localNamespaces[name] &&
            library === GlobalScope.libNamespaces[name] && standard === GlobalScope.stdNamespaces[name]
    }

    private class AccessibleScopes(
        val selected: List<NamespaceScope>,
        val wildcard: List<NamespaceScope>,
        val layers: List<NamespaceLayers>,
        val scopes: List<NamespaceScope>,
    ) {
        val byNamespace = scopes.groupBy { it.identifier }.values
    }

    private fun sameScopes(current: Collection<NamespaceScope>, cached: List<NamespaceScope>): Boolean {
        if (current.size != cached.size) return false
        var index = 0
        for (scope in current) if (scope !== cached[index++]) return false
        return true
    }

    private fun resolvedScopes(): AccessibleScopes {
        // The import maps are also edited through their collection views and by savepoints.
        // Check their ordered scope identities and the current global namespace layers.
        accessible?.let {
            if (sameScopes(importField.values, it.selected) &&
                sameScopes(importedNamespaceField.values, it.wildcard) && it.layers.all(NamespaceLayers::isCurrent)) return it
        }
        val selected = importField.values.toList()
        val wildcard = importedNamespaceField.values.toList()
        val layers = hashMapOf<String, NamespaceLayers>()
        val scopes = linkedSetOf<NamespaceScope>()
        fun append(scope: NamespaceScope) {
            val layer = layers.getOrPut(scope.identifier) { NamespaceLayers(scope.identifier) }
            layer.local?.let { scopes.add(it.scope) }
            layer.library?.let { scopes.add(it.scope) }
            layer.standard?.let { scopes.add(it.scope) }
            scopes.add(scope)
        }
        append(namespaceField)
        scopes.addAll(selected)
        wildcard.forEach(::append)
        return AccessibleScopes(selected, wildcard, layers.values.toList(), scopes.toList()).also { accessible = it }
    }

    private fun accessibleScopes(): List<NamespaceScope> = resolvedScopes().scopes

    internal fun resolveNamespaceAlias(namespace: String): String =
        sourceImports().firstOrNull { it.member == null && it.alias == namespace }?.targetNamespace ?: namespace

    private fun qualifiedScopes(namespace: String): List<NamespaceScope> {
        if (namespaceField.identifier == namespace) return declarations(namespaceField)
        val canonical = resolveNamespaceAlias(namespace)
        return importedNamespaceField[namespace]?.let(::declarations).orEmpty() + listOfNotNull(importField[canonical])
    }

    fun getAccessibleTemplate(identifier: String): DataTemplate? {
        return accessibleScopes().firstNotNullOfOrNull { nestedTemplate(it, identifier) }
    }

    fun getAccessibleTemplate(namespace:String, identifier: String): DataTemplate? {
        return qualifiedScopes(namespace).firstNotNullOfOrNull { nestedTemplate(it, identifier) }
    }

    private fun nestedTemplate(scope: NamespaceScope, identifier: String): DataTemplate? =
        scope.getTemplate(identifier) ?: identifier.takeIf { '.' in it }?.let {
            val outer = scope.getTemplate(it.substringBefore('.')) ?: scope.getObject(it.substringBefore('.'))
            outer?.let { owner -> GlobalScope.getCanonicalTemplate(owner.namespace, identifier) }
        }

    fun getAccessibleAnnotation(identifier: String): Class<out Annotation>? {
        return namespaceField.getAnnotation(identifier)
          ?: importField.values.firstNotNullOfOrNull { it.getAnnotation(identifier) }
          ?: importedNamespaceField.values.firstNotNullOfOrNull { it.getAnnotation(identifier) }
    }

    fun getAccessibleAnnotation(namespace:String, identifier: String): Class<out Annotation>? {
        if (namespaceField.identifier == namespace) {
            return namespaceField.getAnnotation(identifier)
        }
        return importedNamespaceField[namespace]?.getAnnotation(identifier)
            ?: importField[namespace]?.getAnnotation(identifier)
    }

    fun getAccessibleEnum(identifier: String): Enum? {
        return accessibleScopes().firstNotNullOfOrNull { it.getEnum(identifier) }
    }

    fun getAccessibleEnum(namespace:String, identifier: String): Enum? {
        return qualifiedScopes(namespace).firstNotNullOfOrNull { it.getEnum(identifier) }
    }

    fun getAccessibleObject(identifier: String): CompoundData? {
        return accessibleScopes().firstNotNullOfOrNull { it.getObject(identifier) }
    }

    fun getAccessibleObject(namespace:String, identifier: String): CompoundData? {
        return qualifiedScopes(namespace).firstNotNullOfOrNull { it.getObject(identifier) }
    }

    fun getAccessibleFunction(key: String, readOnlyArgs: List<Var<*>>, normalArgs: List<Var<*>>): top.mcfpp.model.MemberLookup<Function> {
        return top.mcfpp.model.function.ParameterMatcher.select(getAccessibleFunctionCandidates(key), key, readOnlyArgs, normalArgs)
    }

    fun getAccessibleFunctionByTypes(key: String, normalArgs: List<MCFPPType>): top.mcfpp.model.function.ParameterMatcher.TypeSelection {
        return top.mcfpp.model.function.ParameterMatcher.selectTypes(getAccessibleFunctionCandidates(key), key, normalArgs)
    }

    fun getAccessibleFunctionCandidates(key: String): List<Function> = buildList {
        for (scopes in resolvedScopes().byNamespace) {
            for (scope in scopes) {
                val candidates = scope.getFunctionCandidates(key)
                if (candidates.isEmpty()) continue
                addAll(candidates)
                break
            }
        }
    }

     fun getAccessibleFunction(namespace:String, key: String, readOnlyArgs: List<Var<*>>, normalArgs: List<Var<*>>): top.mcfpp.model.MemberLookup<Function> {
         val candidates=qualifiedScopes(namespace).firstNotNullOfOrNull { scope ->
             scope.getFunctionCandidates(key).takeIf { it.isNotEmpty() }
         }.orEmpty()
         return top.mcfpp.model.function.ParameterMatcher.select(candidates,key,readOnlyArgs,normalArgs)
    }

    override fun getType(key: String): MCFPPType? {
        if (super.containType(key)) return super.getType(key)
        return accessibleScopes().firstOrNull { it.containType(key) }?.getType(key)
    }

    /** Namespace declaration lookup must not follow this file back into that namespace. */
    internal fun containsLocalType(key: String): Boolean = super.containType(key)

    internal fun getLocalType(key: String): MCFPPType? = super.getType(key)

    override fun containType(id: String): Boolean = super.containType(id)
        || namespaceField.containType(id)
        || importField.values.any { it.containType(id) }
        || importedNamespaceField.values.any { it.containType(id) }

    fun checkIndex() {
        resolveTypeAliases()
        namespaceField.resolveTypeAliases()
    }

}
