package top.mcfpp.compiler

import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.requireCompilerIdentity
import top.mcfpp.core.lang.Var
import top.mcfpp.io.MCFPPFile
import top.mcfpp.mni.expand.PreparedCompilerCommit
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.collection.IntArrayTag
import top.mcfpp.type.TypeId
import top.mcfpp.util.MCUUID
import top.mcfpp.util.Module
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Project relationships, phase state and temporary-name allocation only.
 * [elements] enrolls declarations, functions, adapters and files in the composing deep journals.
 * ASTs, token streams, callbacks, paths and class loaders are retained input/service references;
 * this capability never executes them or promises to restore edits inside those host objects.
 */
internal class ProjectSavepoint private constructor(
    private val owner: CompilerState,
    private val retained: List<Root>,
    private val restores: List<() -> Unit>,
    val elements: List<Any>
) {
    fun restore() {
        owner.requireActive()
        restores.forEach { it() }
    }
    fun captureCurrent(): ProjectSavepoint = capture(owner, retained)

    fun prepare(action: () -> Unit): PreparedCompilerCommit =
        prepareCheckpoint(owner, ::restore) {
            action()
            captureCurrent()::restore
        }

    private class Root(val target: Any, val read: (Capture) -> Unit)
    private enum class Items { STRING, MODULE, PACKAGE, TEMPLATE, FILE, CONTEXT, CALLBACK }
    private enum class Keys { CONSTANT, FILE, STRING, PACKAGE, OBJECT_BODY, OBJECT_DEPENDENCY }

    companion object {
        fun checkpoint(owner: CompilerState = CompilationSession.currentState): ProjectSavepoint =
            capture(owner, emptyList())

        private fun capture(owner: CompilerState, retained: List<Root>): ProjectSavepoint {
            owner.requireActive()
            val capture = Capture()
            capture.project(owner)
            retained.forEach { it.read(capture) }
            return ProjectSavepoint(
                owner,
                capture.retained.toList(),
                capture.restores.toList(),
                Collections.unmodifiableList(capture.elements.toList())
            )
        }

        private val fixedSizeListClass: Class<*> = java.util.Arrays.asList("").javaClass
        private val immutableLists = setOf(
            "kotlin.collections.EmptyList",
            "java.util.Collections\$EmptyList",
            "java.util.Collections\$SingletonList",
            "java.util.ImmutableCollections\$List12",
            "java.util.ImmutableCollections\$ListN"
        )
    }

    private class Capture {
        val retained = arrayListOf<Root>()
        val restores = arrayListOf<() -> Unit>()
        val elements = arrayListOf<Any>()
        private val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        private val published = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

        private fun retain(target: Any, read: (Capture) -> Unit, snapshot: () -> Unit) {
            if (!seen.add(target)) return
            retained.add(Root(target, read))
            snapshot()
        }
        private fun publish(value: Any?) {
            if (value is Var<*> || value is Function || value is DataTemplate || value is MCFPPFile) {
                if (published.add(value)) {
                    elements.add(value)
                    retain(value, { it.publish(value) }) { }
                }
            }
        }

        fun project(owner: CompilerState) {
            val project = owner.project
            val state = Project.declarationRelationships(project)
            // The state also owns the compilation-unit budget slot. Restoring the owner keeps
            // already consumed node/depth allocations; only a newer Project.init replaces it.
            restores.add { state.restore() }
            list(state.anonymous, Items.TEMPLATE)
            list(state.pending, Items.TEMPLATE)
            typeSet(state.headers)
            typeSet(state.invalidHeaders)
            typeSet(state.boundParents)
            objectSet(state.preparedObjects)
            map(state.initializerBodies, Keys.OBJECT_BODY)
            map(state.initializerDependencies, Keys.OBJECT_DEPENDENCY)
            list(state.activeObjects, Items.TEMPLATE)
            list(state.sourceFiles, Items.FILE)
            state.entryFunctions.forEach(::publish)
            publish(project.systemTick)

            val config = project.config
            val modules = project.modules
            val trees = project.trees
            val tokens = project.tokens
            val currentFile = owner.currentFile
            val namespace = project.currNamespace
            val stage = project.compileStage
            val loader = project.classLoader
            val errors = project.errorCount
            val warnings = project.warningCount
            val processors = project.stageProcessor.copyOf()
            val names = owner.temporaries.copy()
            restores.add {
                project.config = config
                project.modules = modules
                project.trees = trees
                project.tokens = tokens
                owner.currentFile = currentFile
                project.currNamespace = namespace
                project.compileStage = stage
                project.classLoader = loader
                project.errorCount = errors
                project.warningCount = warnings
                processors.copyInto(project.stageProcessor)
                owner.temporaries = names.copy()
            }
            this.config(config)
            list(modules, Items.MODULE)
            map(trees, Keys.FILE)
            map(tokens, Keys.FILE)
            publish(currentFile)
            list(project.ctx, Items.CONTEXT)
            map(project.constants, Keys.CONSTANT)
            map(project.macroFunction, Keys.STRING)
            processors.forEach { list(it, Items.CALLBACK) }
        }

        private fun item(value: Any?, kind: Items) {
            val valid = when (kind) {
                Items.STRING -> value is String
                Items.MODULE -> value?.javaClass == Module::class.java
                Items.PACKAGE -> value?.javaClass == Module.Companion.Package::class.java
                Items.TEMPLATE -> value is DataTemplate
                Items.FILE -> value is MCFPPFile
                Items.CONTEXT -> value is org.antlr.v4.runtime.ParserRuleContext
                Items.CALLBACK -> value is Function0<*>
            }
            check(valid) { "Project journal cannot capture $kind element" }
        }

        private fun follow(value: Any?, kind: Items) {
            when (kind) {
                Items.MODULE -> module(value as Module)
                Items.PACKAGE -> pack(value as Module.Companion.Package)
                else -> publish(value)
            }
        }

        private fun list(target: List<*>, kind: Items) {
            check(
                target.javaClass in setOf<Class<*>>(
                    ArrayList::class.java,
                    java.util.LinkedList::class.java,
                    ArrayDeque::class.java,
                    fixedSizeListClass
                ) ||
                    target.javaClass.name in immutableLists
            ) {
                "Project journal cannot capture list ${target.javaClass.name}"
            }
            // Validate before casting generic elements, traversing children or installing a restore.
            val items = target.toList()
            items.forEach { item(it, kind) }
            retain(target, { it.list(target, kind) }) {
                if (target.javaClass.name !in immutableLists) {
                    restores.add(listRestoration(target, items, fixedSize = target.javaClass == fixedSizeListClass))
                }
                items.forEach { follow(it, kind) }
            }
        }

        private fun map(target: Map<*, *>, kind: Keys) {
            check(
                target.javaClass in setOf<Class<*>>(
                    HashMap::class.java,
                    LinkedHashMap::class.java,
                    IdentityHashMap::class.java
                )
            ) { "Project journal cannot capture map ${target.javaClass.name}" }
            val entries = target.entries.map { it.key to it.value }
            entries.forEach { (key, value) ->
                when (kind) {
                    Keys.CONSTANT -> {
                        safeKey(key)
                        check(value is Var<*>)
                    }
                    Keys.FILE -> check(key is MCFPPFile)
                    Keys.STRING -> check(key is String && value is String)
                    Keys.PACKAGE -> check(key?.javaClass == Module.Companion.Package::class.java && value is Boolean)
                    Keys.OBJECT_BODY -> check(key is DataTemplate && value is Function)
                    Keys.OBJECT_DEPENDENCY -> check(key is DataTemplate && value is Set<*>)
                }
            }
            retain(target, { it.map(target, kind) }) {
                restores.add(mapRestoration(target, entries))
                entries.forEach { (key, value) ->
                    publish(key)
                    publish(value)
                    if (kind == Keys.PACKAGE) pack(key as Module.Companion.Package)
                    if (kind == Keys.OBJECT_DEPENDENCY) objectSet(value as Set<*>)
                }
            }
        }

        /** These identity sets are private compiler-created initializer relationships. */
        private fun objectSet(target: Set<*>) {
            check(target.javaClass == Project.InitializerSet::class.java) {
                "Project journal requires a compiler identity initializer set"
            }
            val items = target.toList()
            check(items.all { it is DataTemplate }) { "Project journal requires template initializer elements" }
            retain(target, { it.objectSet(target) }) {
                restores.add(setRestoration(target, items))
                items.forEach(::publish)
            }
        }

        private fun typeSet(target: Set<*>) {
            check(
                target.javaClass in setOf<Class<*>>(HashSet::class.java, LinkedHashSet::class.java) ||
                    target.javaClass.name in setOf("kotlin.collections.EmptySet", "java.util.Collections\$EmptySet")
            ) {
                "Project journal cannot capture header set ${target.javaClass.name}"
            }
            val items = target.toList()
            items.forEach {
                check(it is TypeId)
                safeKey(it)
            }
            retain(target, { it.typeSet(target) }) {
                if (target.javaClass == HashSet::class.java || target.javaClass == LinkedHashSet::class.java) {
                    restores.add(setRestoration(target, items))
                }
            }
        }

        private fun config(target: ProjectConfig) {
            check(target.javaClass == ProjectConfig::class.java) { "Project journal requires the compiler ProjectConfig shape" }
            retain(target, { it.config(target) }) {
                val version = target.version
                val namespace = target.rootNamespace
                val output = target.targetPath
                val comment = target.commentLevel
                val root = target.root
                val name = target.name
                val description = target.description
                val includes = target.includes
                val jars = target.jars
                val source = target.sourcePath
                val noDatapack = target.noDatapack
                val copyImport = target.copyImport
                val uuid = target.tempItemEntityUUID
                val noMcLib = target.noMcLib
                val data = target.dataPath
                val macroExpansion = target.macroExpansion
                val library = target.library
                val irOutput = target.irOutputPath
                val optimization = target.optimization
                restores.add {
                    target.version = version
                    target.rootNamespace = namespace
                    target.targetPath = output
                    target.commentLevel = comment
                    target.root = root
                    target.name = name
                    target.description = description
                    target.includes = includes
                    target.jars = jars
                    target.sourcePath = source
                    target.noDatapack = noDatapack
                    target.copyImport = copyImport
                    target.tempItemEntityUUID = uuid
                    target.noMcLib = noMcLib
                    target.dataPath = data
                    target.macroExpansion = macroExpansion
                    target.library = library
                    target.irOutputPath = irOutput
                    target.optimization = optimization
                }
                list(target.stdLib, Items.STRING)
                list(target.stdNamespace, Items.STRING)
                list(includes, Items.STRING)
                list(jars, Items.STRING)
                this.uuid(uuid)
            }
        }

        private fun module(target: Module) {
            retain(target, { it.module(target) }) {
                val id = target.id
                val base = target.base
                val packages = target.packages
                val type = target.type
                val path = target.resourcePath
                val resources = target.resourceSnapshot
                restores.add {
                    target.id = id
                    target.base = base
                    target.packages = packages
                    target.type = type
                    target.resourcePath = path
                    target.resourceSnapshot = resources
                }
                list(base, Items.PACKAGE)
                map(packages, Keys.PACKAGE)
            }
        }

        private fun pack(target: Module.Companion.Package) {
            retain(target, { it.pack(target) }) {
                val id = target.id
                val depends = target.depends
                val conflict = target.conflict
                val provides = target.provides
                restores.add {
                    target.id = id
                    target.depends = depends
                    target.conflict = conflict
                    target.provides = provides
                }
                list(depends, Items.STRING)
                list(conflict, Items.STRING)
                list(provides, Items.STRING)
            }
        }

        private fun uuid(target: MCUUID) {
            retain(target, { it.uuid(target) }) {
                val tag = target.uuidNBT
                check(tag.javaClass == IntArrayTag::class.java) { "Project journal requires an ordinary UUID int-array tag" }
                val array = tag.value
                restores.add { tag.value = array }
                intArray(array)
            }
        }

        private fun intArray(target: IntArray) {
            retain(target, { it.intArray(target) }) {
                val content = target.clone()
                restores.add { content.copyInto(target) }
            }
        }

        /** HashMap/HashSet restoration may hash keys, so recursively preflight their immutable payloads. */
        private fun safeKey(value: Any?) {
            when (value) {
                null, is String, is Int, is Long, is Short, is Byte, is Boolean, is Char, is Float, is Double,
                is java.util.UUID -> Unit
                is Pair<*, *> -> {
                    safeKey(value.first)
                    safeKey(value.second)
                }
                is TypeId, is CompilerValue -> requireCompilerIdentity(value)
                else -> error("Project journal cannot hash an unsupported constant/header key")
            }
        }
    }
}
