package top.mcfpp.cli.repl

import com.alibaba.fastjson2.JSON
import top.mcfpp.io.MCFPPFile
import top.mcfpp.model.Member.AccessModifier.PUBLIC
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.function.ExtensionFunction
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.model.scope.SimpleLibScope
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.MCFPPType
import java.util.Collections
import java.util.IdentityHashMap

/** Detached facts from the last successful compilation. Completion never binds compiler state. */
internal data class ReplSymbols(
    val visible: Map<String, Entry> = emptyMap(),
    val namespaces: Map<String, Map<String, Entry>> = emptyMap(),
    val members: Map<String, Map<String, Entry>> = emptyMap(),
) {
    data class Entry(val name: String, val kind: String, val type: String? = null)

    companion object {
        private val internalNames = setOf("init", "load")
        fun capture(file: MCFPPFile): ReplSymbols {
            val scopes = (GlobalScope.stdNamespaces.values + GlobalScope.libNamespaces.values + GlobalScope.localNamespaces.values)
                .groupBy({ it.identifier }, { it.scope })
            val visibleScopes = (listOf(file.field, file.namespace.scope) + file.field.importField.values +
                file.field.importedNamespaceField.values + GlobalScope.stdNamespaces.values.map { it.scope }).distinct()
            val members = linkedMapOf<String, MutableMap<String, Entry>>()
            val seen = Collections.newSetFromMap(IdentityHashMap<CompoundData, Boolean>())

            fun membersOf(owner: CompoundData, static: Boolean) {
                if (!seen.add(owner)) return
                val key = (if (static) "@" else "") + owner.namespaceID
                val result = members.getOrPut(key) { linkedMapOf() }
                val parents = Collections.newSetFromMap(IdentityHashMap<CompoundData, Boolean>())
                fun collect(data: CompoundData) {
                    if (!parents.add(data)) return
                    if (data is DataTemplate && data.hasDeferredLibraryMembers) return
                    data.scope.forEachVar {
                        if (it.accessModifier == PUBLIC) result.putIfAbsent(it.identifier, Entry(it.identifier, "field", type(it.type)))
                    }
                    data.scope.forEachFunction {
                        if (it.accessModifier == PUBLIC && !it.actualCallBody && isIdentifier(it.identifier))
                            result.putIfAbsent(it.identifier, Entry(it.identifier, "method", type(it.returnType)))
                    }
                    data.parent.forEach(::collect)
                }
                collect(owner)
            }

            val local = file.field.vars.mapValues { (name, variable) ->
                (variable.type as? MCFPPDataTemplateType)?.template?.let { membersOf(it, false) }
                Entry(name, "variable", type(variable.type))
            }
            for (scope in visibleScopes + GlobalScope.localNamespaces.values.map { it.scope }) {
                scope.forEachTemplate { membersOf(it, false) }
                scope.forEachObject { membersOf(it, true) }
                scope.forEachEnum { membersOf(it, true) }
            }
            for (scope in visibleScopes) scope.forEachFunction {
                if (it is ExtensionFunction && it.accessModifier == PUBLIC) {
                    val owner = it.owner ?: return@forEachFunction null
                    val entry = Entry(it.identifier, "method", type(it.returnType))
                    for (key in listOf(owner.identifier, owner.namespaceID.toString()))
                        members.getOrPut(key) { linkedMapOf() }.putIfAbsent(entry.name, entry)
                }
            }

            val namespaces = scopes.mapValues { (_, layers) -> layers.flatMap { entries(it) }.associateBy(Entry::name) }
            val visible = (visibleScopes.flatMap { entries(it) }.asReversed() + local.values).associateBy(Entry::name)
            return ReplSymbols(visible, namespaces, members)
        }

        private fun entries(scope: SimpleLibScope): List<Entry> = buildList {
            scope.forEachFunction {
                if (it !is ExtensionFunction && it.accessModifier == PUBLIC && !it.actualCallBody &&
                    !it.isDerivedImplementation && isIdentifier(it.identifier) && it.identifier !in internalNames)
                    add(Entry(it.identifier, "function", type(it.returnType)))
            }
            scope.forEachTemplate { add(Entry(it.identifier, "type", it.namespaceID.toString())) }
            scope.genericTemplate.values.forEach { add(Entry(it.identifier, "type", it.namespaceID.toString())) }
            scope.forEachObject { add(Entry(it.identifier, "object", "@${it.namespaceID}")) }
            scope.forEachEnum { add(Entry(it.identifier, "type", "@${it.namespaceID}")) }
            scope.resolvedAliases().forEach { (name, target) -> add(Entry(name, "type", type(target))) }
        }

        private fun type(type: MCFPPType) =
            (type as? MCFPPDataTemplateType)?.template?.namespaceID?.toString() ?: type.simpleName

        private fun isIdentifier(name: String) = name.isNotEmpty() && !name.startsWith("__") &&
            name.codePoints().allMatch { it == '_'.code || Character.isLetterOrDigit(it) }
    }
}

internal class ReplBuiltinMembers {
    private val byOwner: Map<String, List<ReplSymbols.Entry>>
    private val aliases: Map<String, String>

    init {
        val catalog = javaClass.getResourceAsStream("/editor/value-members.json")?.use { JSON.parseObject(it.readBytes()) }
        aliases = catalog?.getJSONObject("receiverAliases")?.entries.orEmpty().associate { it.key to it.value.toString() }
        byOwner = catalog?.getJSONArray("members").orEmpty().filterIsInstance<Map<*, *>>()
            .groupBy({ it["caller"].toString() }, { ReplSymbols.Entry(it["name"].toString(), "method", it["returnType"] as? String) })
    }

    fun members(type: String): List<ReplSymbols.Entry> = byOwner[aliases[type] ?: type].orEmpty() + byOwner["*"].orEmpty()
}
