package top.mcfpp.analysis

import top.mcfpp.Project
import top.mcfpp.io.MCFPPFile
import top.mcfpp.mni.api.SourceSpan
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.GenericDataTemplate
import top.mcfpp.model.compound.GenericObjectDataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.*
import top.mcfpp.type.*
import java.util.Collections
import top.mcfpp.analysis.DeclarationLexicalSnapshot.Formal
import top.mcfpp.analysis.DeclarationLexicalSnapshot.TemplateHead
import top.mcfpp.analysis.DeclarationLexicalSnapshot.Companion.rawValue

internal object DeclarationLexicalCapture {
    internal class ScopeView(
        val namespace: String,
        val types: Map<String, MCFPPType>,
        val unresolved: Set<String>,
        val heads: Map<String, TemplateHead>,
        val values: Map<String, DeclarationBinding.Bound>,
        val valueNames: Set<String>,
        val functions: Map<String, List<Function>>,
        val aliases: Map<String, MCFPPTypeAliasType> = emptyMap()
    )
        private class CaptureGraph {
            val heads = java.util.IdentityHashMap<DataTemplate, TemplateHead>()
            val pending = java.util.ArrayDeque<TemplateHead>()
            fun head(model: DataTemplate): TemplateHead = heads[model] ?: TemplateHead(model).also {
                heads[model] = it
                if (model.javaClass == GenericDataTemplate::class.java || model.javaClass == GenericObjectDataTemplate::class.java)
                    pending.addLast(it)
            }
        }
        /** Header readers can supply original file/owner formals without allocating a Function. */
        fun capture(
            file: MCFPPFile?,
            namespace: String,
            imports: Map<String, String> = emptyMap(),
            scope: FunctionScope? = null,
            formals: List<Formal> = emptyList(),
            headers: SignaturePreparationSession? = null
        ): DeclarationLexicalSnapshot {
            val graph = CaptureGraph()
            val result = capture(file, namespace, imports, scope, formals, headers, graph)
            // Iterative capture also freezes each prototype's own imports and formal lookup. Shared
            // head records close cycles without recursive snapshot construction or executing syntax.
            while (graph.pending.isNotEmpty()) {
                val head = graph.pending.removeFirst()
                head.freezeDeclaration(
                    capture(
                        head.file,
                        head.namespace,
                        head.declarationImports,
                        null,
                        head.readonly,
                        headers,
                        graph
                    )
                )
            }
            return result
        }

        private fun capture(
            file: MCFPPFile?,
            namespace: String,
            imports: Map<String, String>,
            scope: FunctionScope?,
            formals: List<Formal>,
            headers: SignaturePreparationSession?,
            graph: CaptureGraph
        ): DeclarationLexicalSnapshot {
            val actualNamespace = file?.namespace?.identifier ?: namespace
            val declaredImports = LinkedHashMap(file?.unsolvedImports ?: imports)
            val sourceImports = file?.field?.declaredSourceImports().orEmpty()
            val qualifiedImports = sourceImports.filter { it.member == null && it.alias != null }
            fun declarations(name: String): List<NamespaceScope> = listOfNotNull(
                GlobalScope.localNamespaces[name]?.scope,
                GlobalScope.libNamespaces[name]?.scope,
                GlobalScope.stdNamespaces[name]?.scope
            )
            val references = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<TemplateHead, Boolean>())
            val domainRoots = arrayListOf<Any>()
            file?.let(domainRoots::add)
            scope?.let(domainRoots::add)
            formals.forEach {
                domainRoots.add(it.identity)
                domainRoots.add(it.type)
                domainRoots.addAll(it.defaultTypes.values)
            }
            val visitedTypes = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MCFPPType, Boolean>())
            fun reference(type: MCFPPType) {
                if (!visitedTypes.add(type)) return
                when (type.javaClass) {
                    MCFPPObjectType::class.java -> (type as MCFPPObjectType).fields.forEach { reference(it.type) }
                    MCFPPLiteralType::class.java -> reference((type as MCFPPLiteralType).primitive)
                    MCFPPIntersectionType::class.java -> (type as MCFPPIntersectionType).components.forEach(::reference)
                    MCFPPDataTemplateType::class.java, MCFPPObjectDataTemplateType::class.java,
                    MCFPPGenericDataTemplateType::class.java, MCFPPGenericObjectDataTemplateType::class.java -> {
                        val target = (type as MCFPPDataTemplateType).checkpointPrivateState().elements.single()
                        val owner = if (target.javaClass == top.mcfpp.model.compound.CompiledGenericDataTemplate::class.java ||
                            target.javaClass == top.mcfpp.model.compound.CompiledGenericObjectDataTemplate::class.java
                        )
                            (target as top.mcfpp.model.compound.CompiledGenericDataTemplate).originTemplate else target
                        references.add(graph.head(owner))
                    }
                    MCFPPListType::class.java, MCFPPImmutableListType::class.java, MCFPPCompoundType::class.java,
                    MCFPPDictType::class.java, MCFPPMapType::class.java -> (type as MCFPPTypeWithGeneric).generic.forEach(::reference)
                    MCFPPUnionType::class.java -> (type as MCFPPUnionType).types.forEach(::reference)
                }
            }
            formals.forEach {
                reference(it.type)
                it.defaultTypes.values.forEach(::reference)
            }
            fun views(source: SimpleLibScope): ScopeView {
                if (source.javaClass !in setOf(SimpleLibScope::class.java, NamespaceScope::class.java, FileScope::class.java))
                    throw PreparationFactFailure(PreparationFactCode.UNSUPPORTED_EXPRESSION, SourceSpan.unknown(), "Unknown lexical scope shape")
                domainRoots.add(source)
                val scopes = listOf(source) + (source as? NamespaceScope)?.journalFileFields.orEmpty()
                val types = linkedMapOf<String, MCFPPType>()
                val unresolved = linkedSetOf<String>()
                val aliases = linkedMapOf<String, MCFPPTypeAliasType>()
                val heads = linkedMapOf<String, TemplateHead>()
                fun head(name: String, model: DataTemplate) {
                    heads.putIfAbsent(name, graph.head(model))
                }
                val values = linkedMapOf<String, DeclarationBinding.Bound>()
                val valueNames = linkedSetOf<String>()
                val functions = linkedMapOf<String, MutableList<Function>>()
                for (part in scopes) {
                    for ((name, type) in part.journalTypeAliases) {
                        if (type.javaClass == MCFPPTypeAliasType::class.java) aliases.putIfAbsent(name, type as MCFPPTypeAliasType)
                        val target = if (type is MCFPPTypeAliasType) type.cachedTarget else type
                        if (target == null) unresolved.add(name) else {
                            types.putIfAbsent(name, target)
                            reference(target)
                        }
                    }
                    part.template.forEach { (name, model) -> head(name, model) }
                    part.genericTemplate.forEach { (key, model) -> head(key.first, model) }
                    part.enums.forEach { types.putIfAbsent(it.identifier, MCFPPEnumType(it)) }
                    part.objects.filterIsInstance<DataTemplate>().forEach { head(it.identifier, it) }
                    part.vars.forEach { (name, value) ->
                        if (valueNames.add(name)) rawValue(value)?.let { values[name] = it }
                    }
                    part.functions.forEach { (name, overloads) -> functions.getOrPut(name) { arrayListOf() }.addAll(overloads) }
                }
                return ScopeView(
                    (source as? NamespaceScope)?.identifier ?: actualNamespace,
                    frozenMap(types),
                    Collections.unmodifiableSet(unresolved),
                    frozenMap(heads),
                    frozenMap(values),
                    Collections.unmodifiableSet(valueNames),
                    frozenMap(functions.mapValues { frozenList(it.value) }),
                    frozenMap(aliases)
                )
            }
            val own = declarations(actualNamespace).map(::views)
            val qualified = linkedMapOf(actualNamespace to own)
            val selected = arrayListOf<ScopeView>()
            val wildcard = arrayListOf<ScopeView>()
            // Use actual resolved relations when available. No import registration or alias resolution.
            if (file != null) {
                file.field.importField.forEach { (name, imported) ->
                    val view = views(imported)
                    selected.add(view)
                    qualified[name] = qualified[name].orEmpty() + view
                }
                file.field.importedNamespaceField.forEach { (name, _) ->
                    val imported = declarations(name).map(::views)
                    wildcard.addAll(imported)
                    qualified[name] = qualified[name].orEmpty() + imported
                }
            }
            for (binding in qualifiedImports) {
                qualified[requireNotNull(binding.alias)] = declarations(binding.targetNamespace).map(::views)
            }
            // Persisted libraries have no file. Rebuild a view from registered declarations only.
            for ((name, member) in declaredImports) {
                if (member == "*" && qualifiedImports.any { it.targetNamespace == name } &&
                    file?.field?.importedNamespaceField?.containsKey(name) != true) continue
                if (member == "*" &&
                    file?.field?.importedNamespaceField?.containsKey(name) == true ||
                    member != "*" &&
                    file?.field?.importField?.containsKey(name) == true
                ) continue
                val imported = declarations(name).map(::views)
                if (member == "*") {
                    wildcard.addAll(imported)
                    qualified[name] = imported
                } else {
                    val filtered = imported.map { view ->
                        ScopeView(
                            view.namespace,
                            frozenMap(view.types.filterKeys { it == member }),
                            view.unresolved.filter { it == member }.toSet(),
                            frozenMap(view.heads.filterKeys { it == member }),
                            emptyMap(),
                            emptySet(),
                            emptyMap(),
                            frozenMap(view.aliases.filterKeys { it == member })
                        )
                    }
                    selected.addAll(filtered)
                    qualified[name] = qualified[name].orEmpty() + filtered
                }
            }
            val free = linkedMapOf<String, DeclarationBinding.Bound>()
            val freeNames = linkedSetOf<String>()
            val localTypes = linkedMapOf<String, MCFPPType>()
            val visited = Collections.newSetFromMap(java.util.IdentityHashMap<FunctionScope, Boolean>())
            var current = scope
            while (current != null && visited.add(current)) {
                if (current.javaClass !in setOf(FunctionScope::class.java, InternalFunctionScope::class.java, NoStackFunctionScope::class.java,
                        top.mcfpp.analysis.lambda.LambdaCaptureScope::class.java))
                    throw PreparationFactFailure(PreparationFactCode.UNSUPPORTED_EXPRESSION, SourceSpan.unknown(), "Unknown formal scope shape")
                current.types.forEach { (name, type) ->
                    localTypes.putIfAbsent(name, type)
                    reference(type)
                }
                current.allVars.forEach { value -> if (freeNames.add(value.identifier)) rawValue(value)?.let { free[value.identifier] = it } }
                current = current.parent.firstOrNull() as? FunctionScope
            }
            val localView = file?.field?.let(::views)
            localView?.let { view ->
                view.types.forEach { (name, type) -> localTypes.putIfAbsent(name, type) }
                view.valueNames.forEach { name -> if (freeNames.add(name)) view.values[name]?.let { free[name] = it } }
            }
            // File-local heads have the same priority as file-local aliases. Keep overload/value
            // lookup on the complete namespace view rather than a partial file collection.
            val localHeads = localView?.let {
                ScopeView(
                    actualNamespace,
                    emptyMap(),
                    emptySet(),
                    it.heads,
                    emptyMap(),
                    emptySet(),
                    emptyMap()
                )
            }
            if (localHeads != null) qualified[actualNamespace] = listOf(localHeads) + qualified[actualNamespace].orEmpty()
            val implicit = GlobalScope.stdNamespaces.values.mapNotNull { standard ->
                val view = views(standard.scope)
                val heads = ScopeView(
                    standard.identifier,
                    emptyMap(),
                    emptySet(),
                    view.heads,
                    emptyMap(),
                    emptySet(),
                    view.functions
                )
                qualified.putIfAbsent(standard.identifier, listOf(heads))
                heads.takeIf { file == null || standard.identifier in Project.config.stdNamespace }
            }
            return DeclarationLexicalSnapshot(
                actualNamespace, declaredImports, frozenList(listOfNotNull(localHeads) + own + selected + wildcard + implicit),
                frozenMap(qualified.mapValues { frozenList(it.value) }), localTypes, free,
                Collections.unmodifiableSet(freeNames), formals, headers, frozenList(references.toList()), frozenList(domainRoots)
            )
        }

        fun <K, V> frozenMap(values: Map<K, V>): Map<K, V> = Collections.unmodifiableMap(LinkedHashMap(values))
        fun <T> frozenList(values: List<T>): List<T> = Collections.unmodifiableList(ArrayList(values))
}
