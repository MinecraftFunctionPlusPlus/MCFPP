package top.mcfpp.io

import top.mcfpp.Project
import top.mcfpp.api.resources.PackResources
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.model.Member
import top.mcfpp.model.function.Function
import top.mcfpp.mni.annotation.Load
import top.mcfpp.mni.annotation.Run
import top.mcfpp.mni.annotation.Tick
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.testing.AfterEach
import top.mcfpp.testing.BeforeEach
import top.mcfpp.testing.Test
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.optimization.mir.LinkedMirProgram
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.StringHelper.splitNamespaceID

/** Export through the ordinary call convention, including frame setup and cleanup. */
internal object PackEntrypoints {
    private val wrappers get() = CompilationSession.currentState.entrypoints
    internal fun functions(): Collection<Function> = wrappers.values
    internal fun reset() = wrappers.clear()

    internal fun isSourceEntry(function: Function) = !function.isDerivedImplementation &&
        function.annotations.any { it is Tick || it is Load || it is Run || it is Test }

    internal fun sourceRoots(functions: List<Function>): Map<String, String> = buildMap {
        val local = functions.filter { it.namespace in GlobalScope.localNamespaces && !it.isDerivedImplementation }
        val hooksByFile = local.filter { it.annotations.any { a -> a is BeforeEach || a is AfterEach } }
            .groupBy { it.declarationFile }
        for (function in local) {
            if (!isSourceEntry(function)) continue
            put(LinkedMirProgram.functionPath(function.namespaceID.toString()), "annotated project entrypoint")
            if (function.annotations.any { it is Test }) {
                for (hook in hooksByFile[function.declarationFile].orEmpty()) {
                    put(LinkedMirProgram.functionPath(hook.namespaceID.toString()), "hook for @Test")
                }
            }
        }
    }

    private fun manualTargets(): Map<String, Function> = buildMap {
        for (namespace in GlobalScope.localNamespaces.values) namespace.scope.forEachFunction { target ->
            if (target.annotations.any { it is Run } && Run.accepts(target)) {
                put("${target.namespace}:${target.identifier}", target)
            }
        }
    }

    private fun manualId(target: Function): String =
        "mcfpp:run/${target.namespaceID.namespace}/${target.namespaceID.identifier}"

    internal fun manualEntries(): Map<String, String> =
        manualTargets().mapValues { (_, target) -> manualId(target) }.filterValues(wrappers::containsKey)

    fun prepare() {
        wrappers.clear()
        registerSourceTags()
        for ((id, targetId) in Project.config.entrypoints) {
            val (namespace, name) = targetId.splitNamespaceID()
            if (!PackResources.validId(id) || namespace.isNullOrEmpty() || name.isEmpty()) {
                LogProcessor.error("entrypoints: expected a Minecraft resource ID and a qualified MCFPP function name: $id = $targetId")
                continue
            }
            val candidates = arrayListOf<Function>()
            GlobalScope.localNamespaces[namespace]?.scope?.forEachFunction {
                if (it.identifier == name) candidates += it
            }
            val target = candidates.singleOrNull()
            if (target == null || target.javaClass != Function::class.java ||
                target.normalParams.isNotEmpty() || target.returnType != MCFPPPrivateType.Void ||
                target.accessModifier != Member.AccessModifier.PUBLIC || !isSourceEntry(target)) {
                LogProcessor.error("entrypoints.$id: $targetId must identify one public, non-generic, parameterless void project function annotated with @Run, @Load, @Tick or @Test")
                continue
            }
            if (id == target.namespaceID.toString()) {
                LogProcessor.error("entrypoints.$id: choose an ID different from the generated function ${target.namespaceID}")
                continue
            }
            addWrapper(id, target)
        }
        if (Project.config.runInfo || Project.config.renderInfo || Project.config.debugInfo) {
            for ((sourceId, target) in manualTargets()) {
                val id = manualId(target)
                if (id in wrappers) LogProcessor.error("@Run target '$sourceId' conflicts with datapack entrypoint '$id'")
                else addWrapper(id, target)
            }
        }
    }

    private fun registerSourceTags() {
        val initializers = Project.journalState().sourceFiles.map { it.topFunction }.toSet()
        fun publish(function: Function) {
            for (tag in function.tags) {
                val registered = GlobalScope.functionTags[tag.namespaceID]
                if (registered?.functions?.any { it === function } != true)
                    function.addTag(tag.namespace, tag.identifier)
            }
        }
        for (initializer in initializers) if (initializer.commands.isNotEmpty()) publish(initializer)
        for (namespace in GlobalScope.localNamespaces.values) namespace.scope.forEachFunction { function ->
            if (function !in initializers) publish(function)
        }
    }

    private fun addWrapper(id: String, target: Function) {
        val wrapper = Function("vanilla_entry", context = null)
        // Record the normal call edge before lowering gives the wrapper its call frame.
        wrapper.recordCall(target)
        wrapper.runInFunction { target.invoke(emptyList(), null) }
        wrappers[id] = wrapper
    }

    fun mirResources(lowering: LinkedMirProgram.Lowering) = wrappers
        .mapKeys { (id, _) -> LinkedMirProgram.functionPath(id) }
        .mapValues { (_, function) -> lowering.function(function) }
}
