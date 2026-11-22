package top.mcfpp.library.api

import top.mcfpp.model.annotation.Annotation
import top.mcfpp.library.compiler.*
import top.mcfpp.library.format.*
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import top.mcfpp.model.Namespace
import top.mcfpp.model.compound.*
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.*
import java.util.IdentityHashMap

internal class NamespaceContents(namespace: Namespace) {
    val functions = HashMap(namespace.scope.functions.mapValues { ArrayList(it.value) })
    val templates = HashMap(namespace.scope.template)
    val objects = ArrayList(namespace.scope.objects)
    val enums = ArrayList(namespace.scope.enums)
    val aliases = HashMap(namespace.scope.journalTypeAliases)
    val variables = HashMap(namespace.scope.vars)
    val annotations = HashMap(namespace.scope.annotations)
    fun install(namespace: Namespace) {
        namespace.scope.functions = functions
        namespace.scope.template = templates
        namespace.scope.objects = objects
        namespace.scope.enums = enums
        namespace.scope.journalTypeAliases = aliases
        namespace.scope.vars.clear(); namespace.scope.vars.putAll(variables)
        namespace.scope.annotations = annotations
    }
}

internal fun LibraryStagingIndex.commit() = guarded {
    top.mcfpp.Project.invalidateTemplateInheritanceHeaders()
    check(state == LibraryImportState.BOUND) { "bindAll must succeed before commit" }
    val changes = preflight()
    val extensions = units.values.flatMap { it.extensions() }
    extensions.forEachIndexed { index, function ->
        val existing = requireNotNull(function.owner).scope.getFunctionCandidates(function.identifier)
        if (existing.any { ParameterMatcher.sameSignature(it, function) } || extensions.take(index).any {
            it.owner === function.owner && it.identifier == function.identifier && ParameterMatcher.sameSignature(it, function)
        }) problem("LIB_DECL_CONFLICT", "Extension conflicts with a receiver member: ${function.identifier}")
    }
    val registries = changes.keys.associateWith(::publicationRegistry)
    val oldNamespaces = changes.keys.associateWith { registries.getValue(it)[it] }
    val oldMaps = changes.keys.mapNotNull { name -> oldNamespaces[name]?.let { name to NamespaceContents(it) } }.toMap()
    val compilerJournal = top.mcfpp.compiler.CompilationSession.currentState.checkpoint(ArrayList<Any>().apply {
        addAll(ownedFunctions())
        units.values.forEach { unit -> addAll(unit.ownedTemplates()) }
    })
    try {
        changes.forEach { (name, contents) ->
            val registry = registries.getValue(name)
            val namespace = registry[name] ?: namespaces.getValue(name)
            contents.install(namespace)
            registry[name] = namespace
            published[name] = namespace
        }
        units.values.forEach { unit -> unit.enums().forEach { enumeration ->
            previousScoreboards[enumeration.namespaceID] = GlobalScope.scoreboards[enumeration.namespaceID]
            GlobalScope.scoreboards[enumeration.namespaceID] = enumeration.sbObject
        } }
        helperLease = nativeDirectory?.installReferenceHelpersOwned()
        extensions.forEach { requireNotNull(it.owner).scope.addFunction(it, false) }
        units.values.flatMap { it.anonymousParents() }.forEach { template ->
            if (top.mcfpp.Project.journalState().anonymous.none { it === template }) {
                top.mcfpp.Project.registerAnonymousTemplate(template)
                registeredAnonymous.add(template)
            }
        }
        units.values.forEach(ImportedUnit::applyPendingAnnotations)
        state = LibraryImportState.COMMITTED
        publicationBefore.putAll(oldMaps)
        publicationRegistries.putAll(registries)
    } catch (failure: Exception) {
        helperLease?.close(); helperLease = null
        compilerJournal.restore()
        changes.keys.forEach { name ->
            val previous = oldNamespaces[name]
            val registry = registries.getValue(name)
            if (previous == null) registry.remove(name)
            else { oldMaps.getValue(name).install(previous); registry[name] = previous }
        }
        restoreScoreboards()
        published.clear()
        registeredAnonymous.clear()
        throw failure
    }
}

internal fun LibraryStagingIndex.publicationRegistry(name: String): MutableMap<String, Namespace> =
    if (name in GlobalScope.stdNamespaces || name in top.mcfpp.Project.config.stdNamespace) GlobalScope.stdNamespaces else GlobalScope.libNamespaces

internal fun LibraryStagingIndex.preflight(): Map<String, NamespaceContents> {
    return namespaces.mapValues { (name, incomingNamespace) ->
        val scopes = listOfNotNull(GlobalScope.localNamespaces[name], GlobalScope.libNamespaces[name], GlobalScope.stdNamespaces[name])
        val incoming = incomingNamespace.scope.functions.flatMap { (key, functions) -> functions.filter { !it.actualCallBody }.map { key to it } }
        val previousByName = hashMapOf<String, MutableList<Function>>()
        incoming.forEach { (key, function) ->
            if (scopes.any { it.scope.getFunctionCandidates(key).any { previous -> ParameterMatcher.sameSignature(previous, function) } } ||
                previousByName[key].orEmpty().any { ParameterMatcher.sameSignature(it, function) })
                problem("LIB_DECL_CONFLICT", "Function conflicts in namespace $name: $key")
            previousByName.getOrPut(key) { arrayListOf() }.add(function)
        }
        val contents = NamespaceContents(publicationRegistry(name)[name] ?: Namespace(name))
        incoming.forEach { (key, function) -> contents.functions.getOrPut(key) { arrayListOf() }.add(function) }
        incomingNamespace.scope.template.forEach { (key, template) ->
            if (scopes.any { it.scope.hasTemplate(key) || it.scope.hasEnum(key) || it.scope.hasObject(key) || key in it.scope.journalTypeAliases })
                problem("LIB_DECL_CONFLICT", "Template conflicts in namespace $name: $key")
            contents.templates[key] = template
        }
        incomingNamespace.scope.objects.forEach { value ->
            if (scopes.any { it.scope.hasObject(value.identifier) || it.scope.containType(value.identifier) })
                problem("LIB_DECL_CONFLICT", "Object conflicts in namespace $name: ${value.identifier}")
            contents.objects.add(value)
        }
        incomingNamespace.scope.enums.forEach { value ->
            if (scopes.any { it.scope.containType(value.identifier) || it.scope.hasObject(value.identifier) })
                problem("LIB_DECL_CONFLICT", "Enum conflicts in namespace $name: ${value.identifier}")
            contents.enums.add(value)
        }
        incomingNamespace.scope.journalTypeAliases.forEach { (key, value) ->
            if (scopes.any { it.scope.containType(key) || it.scope.hasObject(key) })
                problem("LIB_DECL_CONFLICT", "Alias conflicts in namespace $name: $key")
            contents.aliases[key] = value
        }
        incomingNamespace.scope.vars.forEach { (key, value) ->
            if (scopes.any { it.scope.vars.containsKey(key) }) problem("LIB_DECL_CONFLICT", "Global variable conflicts in namespace $name: $key")
            contents.variables[key] = value
        }
        incomingNamespace.scope.annotations.forEach { (key, value) ->
            if (scopes.any { it.scope.annotations[key]?.let { previous -> previous !== value } == true })
                problem("LIB_DECL_CONFLICT", "Annotation provider alias conflicts in namespace $name: $key")
            contents.annotations[key] = value
        }
        contents
    }
}

internal fun LibraryStagingIndex.close() {
    if (state == LibraryImportState.CLOSED) return
    val imported = ownedFunctions()
    val owned = java.util.Collections.newSetFromMap(IdentityHashMap<Function, Boolean>()).apply { addAll(imported) }
    val templates = java.util.Collections.newSetFromMap(IdentityHashMap<DataTemplate, Boolean>()).apply { units.values.forEach { addAll(it.ownedTemplates()) } }
    top.mcfpp.Project.journalState().let { project ->
        project.anonymous.removeAll { it in registeredAnonymous }
        project.pending.removeAll { it in templates }
        val identities = templates.map { it.inheritanceIdentity }.toSet()
        project.boundParents.removeAll(identities); project.invalidHeaders.removeAll(identities)
    }
    registeredAnonymous.clear()
    units.values.flatMap { it.extensions() }.forEach { function -> function.owner?.scope?.functions?.entries?.removeIf { entry ->
        entry.value.removeAll { it === function }; entry.value.isEmpty()
    } }
    helperLease?.close(); helperLease = null
    GlobalScope.functionTags.values.forEach { tag -> tag.functions.removeAll { it in owned } }
    GlobalScope.localNamespaces.values.forEach { namespace -> namespace.scope.functions.entries.removeIf { entry ->
        entry.value.removeAll { it in owned }; entry.value.isEmpty()
    } }
    published.forEach { (name, namespace) ->
        val registry = publicationRegistries.getValue(name)
        if (registry[name] === namespace) {
            namespace.scope.functions.entries.removeIf { entry -> entry.value.removeAll(owned); entry.value.isEmpty() }
            val incoming = namespaces.getValue(name)
            namespace.scope.template.entries.removeIf { entry -> incoming.scope.template[entry.key] === entry.value }
            namespace.scope.objects.removeAll { value -> incoming.scope.objects.any { it === value } }
            namespace.scope.enums.removeAll { value -> incoming.scope.enums.any { it === value } }
            namespace.scope.journalTypeAliases.entries.removeIf { entry -> incoming.scope.journalTypeAliases[entry.key] === entry.value }
            namespace.scope.vars.entries.removeIf { entry -> incoming.scope.vars[entry.key] === entry.value }
            namespace.scope.annotations.entries.removeIf { entry -> incoming.scope.annotations[entry.key] === entry.value &&
                publicationBefore[name]?.annotations?.get(entry.key) !== entry.value }
            if (namespace === incoming && namespace.scope.functions.isEmpty() && namespace.scope.template.isEmpty() &&
                namespace.scope.objects.isEmpty() && namespace.scope.enums.isEmpty() && namespace.scope.journalTypeAliases.isEmpty() && namespace.scope.vars.isEmpty() && namespace.scope.annotations.isEmpty()) registry.remove(name)
        }
    }
    restoreScoreboards()
    repository.close()
    functionTargets.close()
    nativeDirectory?.close(); nativeDirectory = null
    units.values.forEach(ImportedUnit::clear)
    units.clear(); namespaces.clear(); published.clear()
    publicationBefore.clear()
    publicationRegistries.clear()
    identities.clear()
    registeredTypes.clear(); nominalViews.clear()
    codecs.close(); sourceProviders.clear()
    state = LibraryImportState.CLOSED
}

internal fun LibraryStagingIndex.restoreScoreboards() {
    previousScoreboards.forEach { (name, previous) ->
        if (units.values.any { unit -> unit.enums().any { it.namespaceID == name && GlobalScope.scoreboards[name] === it.sbObject } }) {
            if (previous == null) GlobalScope.scoreboards.remove(name) else GlobalScope.scoreboards[name] = previous
        }
    }
    previousScoreboards.clear()
}
