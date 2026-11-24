package top.mcfpp.analysis

import top.mcfpp.Project
import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.analysis.PrimitiveTypes.bool
import top.mcfpp.analysis.PrimitiveTypes.int
import top.mcfpp.analysis.PrimitiveTypes.types
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.core.lang.MCAny
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.io.MCFPPFile
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.mni.expand.MemberMacroBinder
import top.mcfpp.optimization.OptimizationPipeline
import top.mcfpp.type.*

/**
 * 绑定标量、擦除值和集合源码，建立调用图并完成 Typed IR 的分析与验证。
 * 命令生成接收 [PrimitiveBackendBindings]，不再保留完整的语法 lowering 对象。
 */
object PrimitiveCompiler {
    internal data class InitializerBinding(val inferredTypes: Map<String, MCFPPType>, val diagnostics: List<String>)

    /** Declaration-only binding: all IR and facts remain local, and no function is compiled or invoked. */
    internal fun prepareInitializers(constructor: Function, initializers: LinkedHashMap<String, Parser.ExpressionContext>,
                                     declaredFields: Map<String, MCFPPType>): InitializerBinding? {
        val file = (constructor as? top.mcfpp.model.function.DataTemplateConstructor)?.file?.field
            ?: top.mcfpp.io.MCFPPFile.currFile?.field
        val fields = PrimitiveInitializerFields(initializers, declaredFields, file)
        val (prepared, _) = try {
            preparePrimitiveBodies(null, constructor, fields)
        } catch (_: PrimitiveUnsupported) {
            return null
        }
        val root = prepared.first { it.function === constructor }
        return InitializerBinding(root.lowering.inferredFields.toMap(), prepared.flatMap { it.diagnostics }.distinct())
    }

    fun tryCompile(context: Parser.CurlBlockContext, function: Function): Boolean {
        receiverMacroCall(context, function)?.let { return PrimitiveFallbackTelemetry.record(function, Fallback.MACRO_CALL, it) }
        val (prepared, graph, effects, module, specializations, generatedFunctions) = try {
            preparePrimitiveBodies(context, function)
        } catch (failure: PrimitiveUnsupported) {
            return PrimitiveFallbackTelemetry.record(function, failure.reason, failure.site ?: context)
        }
        // Legacy lowering materializes captured locals for commands that may observe their frame.
        if (prepared.any { entry ->
                val id = entry.function.declarationId
                entry.lowering.readsClosedCapture && (effects[id] == Effect.Unknown ||
                    graph.getValue(id).blocks.any { block -> block.instructions.any { it is Instruction.RawCommand } })
            }) return PrimitiveFallbackTelemetry.record(function, Fallback.CAPTURED_RUNTIME_EFFECT, context)
        for (entry in prepared) {
            entry.lowering.publishReceiver()
            entry.lowering.publishRuntimeCaptures()
            entry.function.typedIR = graph.getValue(entry.function.declarationId)
            entry.function.typedCallTargets = java.util.Map.copyOf(entry.lowering.calls)
            entry.function.runtimeEffect = effects.getValue(entry.function.declarationId)
        }
        for (specialization in specializations) {
            val prototype = specialization.prototype
            specialization.function.identifier = "${prototype.identifier}-${prototype.compiledFunctions.size}"
            specialization.prototype.compiledFunctions[specialization.key] = specialization.function
        }
        generatedFunctions.forEach { GlobalScope.getOrCreateNamespace(it.namespace).scope.addFunction(it, false) }
        prepared.flatMap { it.lowering.staticTargets.values + it.lowering.staticFieldOwners }
            .distinct().forEach(Project::prepareObjectInitializer)
        OptimizationPipeline.conventions(module, prepared.map { it.function })
        // Publish the backend's parameter locations for the whole graph before recursive
        // calls consume them. This establishes layout, not an initialized value.
        for (entry in prepared) for (parameter in entry.function.normalParams) {
            val symbol = entry.lowering.symbols[parameter.identifier] ?: continue
            if (symbol.declaredType != int && symbol.declaredType != bool) continue
            val adapter = entry.function.scope.getVar(parameter.identifier) ?: continue
            adapter.symbol = symbol
            val binding = StorageAccess.ensure(adapter)
            val layout = StorageLayout.Scoreboard(
                top.mcfpp.optimization.OptimizationPipeline.scoreName(entry.function, symbol.name, symbol),
                if (symbol.declaredType == int) "mcfpp_default" else "mcfpp_boolean")
            when (adapter) {
                is MCInt -> adapter.name = layout.player
                is ScoreBool -> adapter.name = layout.player
            }
            if (binding.place == binding.data.root) {
                binding.data.layout = layout
                binding.data.refreshWriter(StorageAccess.scoreWriter(binding.path, layout.player, layout.objective,
                    if (symbol.declaredType == bool) "byte" else "int"))
            }
            else binding.data.registerLayout(binding.place, layout)
        }
        for (entry in prepared) entry.function.runInFunction {
            generatePrimitiveBody(entry, module)
            entry.function.bodyCompiled = true
        }
        // Context encoders can request ancestor preservation while the surrounding
        // region is gathering its captures. Emit the scoped body before it closes.
        if (top.mcfpp.core.lang.context.ContextBorrowing.currentContext != null) {
            function.pendingBackend?.let { generate ->
                function.pendingBackend = null
                generate()
            }
        }
        return true
    }

    private fun receiverMacroCall(context: Parser.CurlBlockContext, function: Function): Parser.FunctionCallContext? {
        val file = function.declarationFile as? MCFPPFile
        val names = linkedSetOf(function.namespace)
        function.declarationEnvironment?.let { names.addAll(it.imports.keys) }
        file?.field?.importedNamespaceField?.values?.forEach { names.add(it.identifier) }
        file?.field?.importField?.values?.forEach { names.add(it.identifier) }
        names.addAll(GlobalScope.stdNamespaces.keys)
        val namespaces = names.flatMap { name -> listOfNotNull(
            GlobalScope.localNamespaces[name], GlobalScope.importedLibNamespaces[name],
            GlobalScope.libNamespaces[name], GlobalScope.stdNamespaces[name]
        ) }.distinct()
        fun find(node: org.antlr.v4.runtime.tree.ParseTree): Parser.FunctionCallContext? {
            if (node is Parser.FunctionCallContext && node.namespaceID().namespacePath() == null) {
                val variable = node.parent as? Parser.VarContext
                val selector = variable?.parent as? Parser.SelectorContext
                val syntax = selector?.parent as? Parser.VarWithSelectorContext
                if (syntax != null && syntax.selector().lastOrNull() === selector) {
                    val name = node.namespaceID().text
                    if (namespaces.any { namespace -> namespace.macroDeclarations().any { macro ->
                            macro.receiverType != null && (macro.identifier.ifEmpty { macro.methodName } == name ||
                                MemberMacroBinder.importedAlias(function, namespace.identifier,
                                    macro.identifier.ifEmpty { macro.methodName }, name))
                        } }) return node
                }
            }
            for (index in 0 until node.childCount) find(node.getChild(index))?.let { return it }
            return null
        }
        return find(context)
    }

    /** Call-specific type knowledge from semantic IR. */
    fun returnKnowledge(function: Function, arguments: Map<String, Var<*>>): TypeKnowledge {
        val types = function.normalParams.map { parameter ->
            val argument = arguments[parameter.identifier]
            if (argument is MCAny) argument.typeKnowledge else argument?.let { TypeKnowledge.Exact(it.type.typeId) } ?: TypeKnowledge.Unknown
        }
        val body = function.typedIR ?: return TypeKnowledge.Unknown
        val graph = reachableTypedBodies(mapOf(function.declarationId to body), function.typedCallTargets.toMutableMap())
        return ReturnTypeAnalysis.knowledge(function.declarationId, graph, types)
    }

    internal fun constantCall(function: Function, arguments: Map<String, Var<*>>, receiver: DataTemplateObject?): Var<*>? {
        if (!top.mcfpp.optimization.OptimizationPipeline.canEvaluateConstantCalls() || function.backendValid != true) return null
        val body = function.typedIR ?: return null
        val closedReceiver = receiver?.let {
            val root = body.externalRoots.singleOrNull() ?: return null
            if (it.isError || it.symbol?.forceRuntime == true ||
                body.declarations[root]?.declaredType != it.type.typeId) return null
            root to (StorageAccess.snapshot(it) ?: return null)
        }
        val inputs = function.normalParams.map { parameter ->
            val argument = arguments[parameter.identifier]?.takeUnless { it.isError || it.symbol?.forceRuntime == true } ?: return null
            StorageAccess.snapshot(argument) ?: return null
        }
        val targets = function.typedCallTargets.toMutableMap()
        val evaluator = top.mcfpp.optimization.ScalarCallEvaluator({ declaration ->
            if (declaration == function.declarationId) body
            else targets[declaration]?.takeIf { it.backendValid == true }?.let {
                targets.putAll(it.typedCallTargets)
                it.typedIR
            }
        }, targets::get)
        val result = evaluator.evaluate(function.declarationId, inputs, function.returnType.typeId, closedReceiver) ?: return null
        return StorageAccess.literal(function.returnType, result, types = body.boundTypes)
    }
}
