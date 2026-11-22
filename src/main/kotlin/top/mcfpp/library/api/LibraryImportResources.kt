package top.mcfpp.library.api

import top.mcfpp.library.compiler.*
import top.mcfpp.library.format.*
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import top.mcfpp.model.compound.*
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.*
import java.util.IdentityHashMap

internal fun LibraryStagingIndex.suppressedResourcePaths(): Set<String> {
    requireBound()
    return units.values.flatMap { unit -> unit.model.runtime.filterIsInstance<RuntimeRecord.FunctionBinding>().filter {
        it.policy == RuntimePolicy.REANALYZABLE_FALLBACK && unit.retainsBody(it.declaration)
    }.map { it.resourcePath } }.toSet()
}
/** Returns copies of bound static resource bytes, after removing paths replaced by recompiled bodies. */

internal fun LibraryStagingIndex.resources(): Map<String, ByteArray> {
    requireBound()
    val suppressed = suppressedResourcePaths()
    val result = linkedMapOf<String, ByteArray>()
    inventory().forEach { unit -> unit.resourceBytes.forEach { (path, bytes) -> if (path !in suppressed) {
        val previous = result[path]
        require(previous == null || previous.contentEquals(bytes)) { "Conflicting library resource $path" }
        result[path] = bytes.copyOf()
    } } }
    return result
}
/** Returns runtime records from all bound libraries in reproducible package order. */

internal fun LibraryStagingIndex.runtime(): List<RuntimeRecord> { requireBound(); return inventory().flatMap { it.model.runtime } }
/** Returns function tag contributions with each member resolved to its compiler function. */

internal fun LibraryStagingIndex.tagContributions(): List<BoundLibraryTag> {
    requireBound()
    return inventory().flatMap { unit -> unit.model.runtime.filterIsInstance<RuntimeRecord.TagContribution>().map { record ->
        BoundLibraryTag(record.tag, record.members.map { reference -> val (owner, id) = resolve(unit, reference); owner.callable(id) }, record.replace)
    } }
}
/** Compiles initializer and tag functions after commit, then registers initialization in dependency order. Returns the prepared functions. */

internal fun LibraryStagingIndex.prepareInitializers(): List<Function> = guarded {
    check(state == LibraryImportState.COMMITTED) { "Initializers require a committed directory" }
    val ordered = arrayListOf<ImportedUnit>()
    val visiting = hashSetOf<LibraryIdentity>()
    val visited = hashSetOf<LibraryIdentity>()
    fun visit(unit: ImportedUnit) {
        if (unit.identity in visited) return
        check(visiting.add(unit.identity)) { "Cyclic initialization dependencies" }
        unit.model.manifest.dependencies.map { units.getValue(LibraryIdentity(it.library, it.classifier)) }
            .sortedWith { a, b -> compareImportedNames(a.identity.library.coordinate + "/" + a.identity.classifier, b.identity.library.coordinate + "/" + b.identity.classifier) }.forEach(::visit)
        visiting.remove(unit.identity); visited.add(unit.identity); ordered.add(unit)
    }
    inventory().forEach(::visit)
    val initializers = ordered.flatMap { unit -> unit.model.runtime.filterIsInstance<RuntimeRecord.Initialization>().sortedBy { it.order }.map {
        val (owner, id) = resolve(unit, it.declaration); owner.callable(id)
    } }
    val contributions = tagContributions()
    val targets = (initializers + contributions.flatMap { it.members }).distinctBy { it.declarationId }
    // Compile every target before changing published tag membership or order.
    targets.forEach { if (!it.bodyCompiled && it.hasBody) it.compileBody() }
    initializers.forEach { function ->
        if (FunctionTag.LOAD.functions.none { it === function }) function.addTag("minecraft", "load")
    }
    contributions.forEach { record -> record.members.forEach { function ->
        val tag = GlobalScope.functionTags["${record.tag.namespace}:${record.tag.name}"]
        if (tag?.functions?.none { it === function } != false) function.addTag(record.tag.namespace, record.tag.name)
    } }
    val owned = java.util.Collections.newSetFromMap(IdentityHashMap<Function, Boolean>()).apply { addAll(ownedFunctions()) }
    val seen = java.util.Collections.newSetFromMap(IdentityHashMap<Function, Boolean>())
    val orderedMembers = (initializers + FunctionTag.LOAD.functions.filter { it in owned }).filter(seen::add)
    val replacement = orderedMembers.iterator()
    val load = FunctionTag.LOAD.functions.mapNotNull { function ->
        if (function !in owned) function else if (replacement.hasNext()) replacement.next() else null
    }
    check(!replacement.hasNext()) { "Initializer is outside the session's LOAD membership" }
    FunctionTag.LOAD.functions.clear(); FunctionTag.LOAD.functions.addAll(load)
    targets
}
/** Returns whether the imported annotation's declaration effect is pending or completed. */
