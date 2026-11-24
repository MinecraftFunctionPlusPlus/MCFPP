package top.mcfpp.mni.expand

import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.lambda.LambdaBinding
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.mni.api.*
import top.mcfpp.io.info.MacroLoadingSnapshot
import top.mcfpp.io.info.MacroFunctionInfo
import top.mcfpp.model.Namespace
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.function.SpecializationPolicy
import top.mcfpp.io.MCFPPFile
import top.mcfpp.Project
import top.mcfpp.type.*

/** Call-site specialization for explicit receiver macros. It only binds source types. */
internal object MemberMacroBinder {
    internal data class Call(val syntax: P.FunctionCallContext, val receiver: MCFPPType, val site: SourceSpan,
                             val trailing: P.InlineLambdaContext?)
    internal data class Prepared(val snapshot: MacroLoadingSnapshot,
                                 val bySite: Map<SourceSpan, List<Pair<Specialization, MacroFunction>>>)

    fun prepare(namespaces: List<Namespace>, completeTypes: Collection<MCFPPType>,
                typeNames: Map<String, Map<String, MCFPPType>>,
                fields: Collection<SourceFieldDeclaration>, fieldViews: Collection<SourceFieldView>,
                schemas: Map<TypeId, SourceConstantSchema>, callbacks: Collection<SourceCallbackSignature>,
                directory: PreparedNativeDirectory?, calls: List<Call>, binding: DeclarationBinding,
                visible: (String, String) -> Boolean, collectType: (MCFPPType) -> Unit,
                report: (top.mcfpp.io.info.MacroLoadingDiagnostic) -> Unit,
                callNameMatches: (MacroFunction, String) -> Boolean = { macro, name -> macro.identifier == name }): Prepared {
        fun snapshot(types: Collection<MCFPPType>, callbackTypes: Collection<SourceCallbackSignature>,
                     onDiagnostic: (top.mcfpp.io.info.MacroLoadingDiagnostic) -> Unit) =
            MacroLoadingSnapshot.prepare(namespaces, types, preparedNamespaceTypeNames = typeNames,
                report = onDiagnostic, fields = fields, fieldViews = fieldViews,
                constantSchemas = schemas, callbacks = callbackTypes)
        val initial = PreparedMacroCatalog(snapshot(completeTypes, callbacks) {}, directory)
        val candidates = initial.namespaces.values.flatMap { it.functions }
            .filter { it.receiverType != null && visible(it.namespace, it.identifier) }
        val specializations = inferAll(calls, binding, initial.types, candidates, callNameMatches)
        specializations.values.flatten().forEach { it.collect(collectType) }
        val finalSnapshot = snapshot(completeTypes, callbacks + specializations.values.flatten().flatMap { it.callbacks }, report)
        val finalCatalog = PreparedMacroCatalog(finalSnapshot, directory)
        val bound = specializations.mapValues { (_, values) -> values.map { specialization ->
            val base = finalCatalog.namespaces[specialization.base.namespace]?.functions?.singleOrNull {
                it.javaMethod == specialization.base.javaMethod && it.identifier == specialization.base.identifier &&
                    it.prepared.receiverType == specialization.base.prepared.receiverType &&
                    it.prepared.genericParameters == specialization.base.prepared.genericParameters
            } ?: throw SourceBindingFailure(specialization.site, "Member macro changed during type preparation")
            specialization to specialization.bind(base, finalSnapshot.types)
        } }
        return Prepared(finalSnapshot, bound)
    }

    internal class Specialization(
        val base: MacroFunction,
        val site: SourceSpan,
        val callName: String,
        val receiver: MCFPPType,
        val generics: Map<String, MCFPPType>,
        val parameters: List<MCFPPType>,
        val result: MCFPPType,
        val callbacks: List<SourceCallbackSignature>
    ) {
        fun collect(collectType: (MCFPPType) -> Unit) {
            (listOf(receiver, result) + parameters).forEach { type ->
                collectType(type)
                if (type is MCFPPTypeWithGeneric) type.generic.forEach(collectType)
            }
            generics.values.forEach(collectType)
        }

        fun bind(base: MacroFunction, catalog: SourceTypeCatalog): MacroFunction {
            fun typeRef(source: MCFPPType): TypeRef<*> = if (source is MCFPPFunctionType) {
                val params = source.parameters.mapIndexed { index, parameter ->
                    ParameterView.of("p$index", catalog.ref(parameter), ParamMode.VALUE)
                }
                catalog.inlineType(FunctionSignature.of(params, catalog.ref(source.result)))
                    ?: throw IllegalArgumentException("Callback specialization is outside the prepared catalog")
            } else catalog.ref(source)
            fun specialize(original: TypeRef<*>): TypeRef<*> {
                val inline = original.inlineSignature() ?: return catalog.ref(
                    SpecializationPolicy.bind(catalog.source(original), generics)
                )
                val parameters = inline.parameters().map { parameter ->
                    val parameterType = specialize(parameter.type())
                    val nested = parameter.inlineSignature()?.let { signature ->
                        FunctionSignature.of(signature.parameters().map { nestedParameter ->
                            ParameterView.of(nestedParameter.name(), specialize(nestedParameter.type()), nestedParameter.mode())
                        }, specialize(signature.returnType()))
                    }
                    if (nested == null) ParameterView.of(parameter.name(), parameterType, parameter.mode())
                    else ParameterView.of(parameter.name(), parameterType, parameter.mode(), nested)
                }
                val signature = FunctionSignature.of(parameters, specialize(inline.returnType()))
                return catalog.inlineType(signature)
                    ?: throw IllegalArgumentException("Callback specialization is outside the prepared catalog")
            }
            val parameters = base.parameters.map { parameter ->
                val type = specialize(parameter.type())
                val signature = parameter.inlineSignature()?.let { inline ->
                    FunctionSignature.of(inline.parameters().map { nested ->
                        ParameterView.of(nested.name(), specialize(nested.type()), nested.mode())
                    }, specialize(inline.returnType()))
                }
                if (signature == null) ParameterView.of(parameter.name(), type, parameter.mode())
                else ParameterView.of(parameter.name(), type, parameter.mode(), signature)
            }
            val resultType = typeRef(result)
            val original = base.reference as ImmutableFunctionRef<*>
            val bindingKey = generics.entries.sortedBy { it.key }.joinToString { (name, type) -> "$name=${type.typeId}" }
            val key = FunctionKey(original.key.universe, "${original.key.declaration}#member<$bindingKey>")
            val reference = ImmutableFunctionRef(key, original.name(), FunctionSignature.of(parameters, resultType), FunctionKind.MACRO,
                runtimeTraversal = base.identifier.takeIf {
                    base.javaMethod.declaringClass == top.mcfpp.mni.CollectionMacros::class.java
                })
            return MacroFunction(base.namespace, base.identifier, base.javaMethod, reference,
                resultType.sameType(catalog.ref(MCFPPPrivateType.Void)), base.prepared,
                catalog.ref(receiver), generics.mapValues { catalog.ref(it.value) })
        }
    }

    fun infer(
        syntax: P.FunctionCallContext,
        site: SourceSpan,
        receiver: MCFPPType,
        binding: DeclarationBinding,
        catalog: SourceTypeCatalog,
        candidates: Collection<MacroFunction>,
        callNameMatches: (MacroFunction, String) -> Boolean = { macro, name -> macro.identifier == name },
        trailing: P.InlineLambdaContext? = null
    ): List<Specialization> {
        val diagnostics = arrayListOf<String>()
        val matches = candidates.mapNotNull { macro ->
            if (macro.receiverType == null || !callNameMatches(macro, syntax.namespaceID().text)) return@mapNotNull null
            val bindings = linkedMapOf<String, MCFPPType>()
            val patternReceiver = sourceType(macro.receiverType, catalog) ?: return@mapNotNull null
            if (!unify(patternReceiver, receiver, macro.genericTypes.keys, bindings)) return@mapNotNull null
            val arguments = arguments(syntax) + listOfNotNull(trailing)
            if (arguments.size != macro.parameters.size) return@mapNotNull null
            val callbacks = arrayListOf<Pair<MCFPPFunctionType, P.InlineLambdaContext>>()
            for ((index, argument) in arguments.withIndex()) {
                val pattern = sourceType(macro.parameters[index].type(), catalog) ?: return@mapNotNull null
                val lambda = lambda(argument)
                if (lambda != null) {
                    val callback = pattern as? MCFPPFunctionType ?: return@mapNotNull null
                    callbacks.add(callback to lambda)
                } else {
                    val expression = expression(argument) ?: return@mapNotNull null
                    val actual = try { argumentType(binding, expression, pattern, bindings) ?: return@mapNotNull null }
                        catch (_: DeclarationBinding.Failure) { return@mapNotNull null }
                        catch (_: IllegalArgumentException) { return@mapNotNull null }
                    if (!unify(pattern, actual, macro.genericTypes.keys, bindings)) return@mapNotNull null
                }
            }
            for ((callback, lambda) in callbacks) {
                val inputTypes = callback.parameters.map { SpecializationPolicy.bind(it, bindings) }
                if (inputTypes.any { containsGeneric(it, macro.genericTypes.keys) }) return@mapNotNull null
                val expected = SpecializationPolicy.bind(callback.result, bindings)
                val environment = binding.lambdaEnvironment()
                val bound = when (val result = if (containsGeneric(expected, macro.genericTypes.keys))
                    LambdaBinding.bindWithParameterTypes(lambda, inputTypes, environment)
                else LambdaBinding.bind(lambda, MCFPPFunctionType(inputTypes, expected), environment)) {
                    is LambdaBinding.Result.Bound -> result.value
                    is LambdaBinding.Result.Rejected -> {
                        diagnostics += result.diagnostic.render()
                        return@mapNotNull null
                    }
                }
                if (macro.javaMethod.declaringClass == top.mcfpp.mni.CollectionMacros::class.java &&
                    bound.resultType == MCFPPPrivateType.Void) {
                    diagnostics += "${macro.identifier} callback must produce a value"
                    return@mapNotNull null
                }
                if (!unify(expected, bound.resultType,
                        macro.genericTypes.keys, bindings)) return@mapNotNull null
            }
            if (bindings.keys != macro.genericTypes.keys) return@mapNotNull null
            val concreteReceiver = SpecializationPolicy.bind(patternReceiver, bindings)
            val concreteParameters = macro.parameters.map { parameter ->
                SpecializationPolicy.bind(sourceType(parameter.type(), catalog) ?: return@mapNotNull null, bindings)
            }
            val concreteResult = SpecializationPolicy.bind(sourceType(macro.returnType, catalog) ?: return@mapNotNull null, bindings)
            if (listOf(concreteReceiver, concreteResult).plus(concreteParameters)
                    .any { containsGeneric(it, macro.genericTypes.keys) }) return@mapNotNull null
            Specialization(macro, site, syntax.namespaceID().text, concreteReceiver, bindings.toMap(), concreteParameters, concreteResult,
                macro.parameters.mapNotNull { callbackShape(it.type(), catalog, bindings) })
        }
        if (matches.isEmpty() && diagnostics.isNotEmpty()) throw SourceBindingFailure(site, diagnostics.first())
        return matches
    }

    fun inferAll(calls: List<Call>, binding: DeclarationBinding, catalog: SourceTypeCatalog,
                 candidates: Collection<MacroFunction>,
                 callNameMatches: (MacroFunction, String) -> Boolean = { macro, name -> macro.identifier == name }): Map<SourceSpan, List<Specialization>> =
        calls.associate { call -> call.site to infer(call.syntax, call.site, call.receiver, binding, catalog, candidates, callNameMatches, call.trailing) }

    private fun argumentType(binding: DeclarationBinding, expression: P.ExpressionContext, pattern: MCFPPType,
                             generics: Map<String, MCFPPType>): MCFPPType? {
        if (pattern !is MCFPPFunctionType) return binding.expression(expression).type
        val environment = binding.lambdaEnvironment()
        val name = top.mcfpp.analysis.lambda.LambdaCollections.functionReference(expression)
        if (name == null || name in environment.symbolTypes) return binding.expression(expression).type
        val inputs = pattern.parameters.map { SpecializationPolicy.bind(it, generics) }
        return environment.functions(name).mapNotNull(LambdaBinding::functionType).filter { candidate ->
            candidate.contexts.isEmpty() && candidate.executionCategory == MCFPPFunctionType.ExecutionCategory.NORMAL &&
                candidate.parameters.map { it.typeId } == inputs.map { it.typeId }
        }.distinctBy { it.typeId }.singleOrNull()
    }

    fun register(sites: Map<SourceSpan, List<Pair<Specialization, MacroFunction>>>, catalog: SourceTypeCatalog,
                 members: MutableMap<Pair<TypeId, String>, MutableList<SourceFunction>>): Map<SourceSpan, List<SourceFunction>> =
        sites.mapValues { (_, candidates) -> candidates.map { (specialization, macro) ->
            val source = SourceFunction(specialization.callName, macro.reference, declaredReceiver = catalog.ref(specialization.receiver))
            val key = catalog.facts(catalog.ref(specialization.receiver)).id to specialization.callName
            members.getOrPut(key) { arrayListOf() }.add(source)
            source
        } }

    fun importedAlias(caller: Function, namespace: String, identifier: String, callName: String): Boolean {
        val file = caller.declarationFile as? MCFPPFile ?: return false
        val unit = Project.trees[file] as? P.CompilationUnitContext ?: return false
        return unit.importDeclaration().any { declaration ->
            val imported = declaration.importType()
            val importedNamespace = imported.namespacePath().text
            val importedName = imported.Identifier()?.text ?: imported.MAP()?.text
            if (importedNamespace != namespace || importedName != identifier || declaration.AS() == null) return@any false
            val aliasIndex = declaration.children.indexOf(declaration.AS()) + 1
            declaration.getChild(aliasIndex)?.text == callName
        }
    }

    fun receiverMatches(receiver: MCFPPType, namespace: Namespace, macro: MacroFunctionInfo): Boolean {
        val pattern = macro.receiverType ?: return false
        val declaration = NativeFunction(macro.identifier, namespace.identifier)
        declaration.scope.parent.add(namespace.scope)
        macro.genericParameters.forEach { name ->
            declaration.scope.putType(name, MCFPPGenericParamType(name, arrayListOf(MCFPPBaseType.Any)), true)
        }
        val declaredType = MCFPPType.parseFromString(pattern, declaration.scope, declaration) ?: return false
        return unify(declaredType, receiver, macro.genericParameters.toSet(), linkedMapOf())
    }

    internal fun sourceType(type: TypeRef<*>, catalog: SourceTypeCatalog): MCFPPType? {
        val signature = type.inlineSignature() ?: return try { catalog.source(type) } catch (_: IllegalArgumentException) { null }
        val parameters = signature.parameters().map { sourceType(it.type(), catalog) ?: return null }
        val result = sourceType(signature.returnType(), catalog) ?: return null
        return MCFPPFunctionType(parameters, result)
    }

    private fun callbackShape(type: TypeRef<*>, catalog: SourceTypeCatalog,
                              bindings: Map<String, MCFPPType>): SourceCallbackSignature? {
        val signature = type.inlineSignature() ?: return null
        fun describe(value: TypeRef<*>): SourceCallbackType {
            val nested = value.inlineSignature()
            if (nested != null) return SourceCallbackType.Callback(callbackShape(value, catalog, bindings)!!)
            val concrete = SpecializationPolicy.bind(catalog.source(value), bindings)
            return SourceCallbackType.Declared(concrete.typeId)
        }
        return SourceCallbackSignature(signature.parameters().map { parameter ->
            SourceCallbackParameter(describe(parameter.type()), parameter.mode())
        }, describe(signature.returnType()))
    }

    private fun unify(pattern: MCFPPType, actual: MCFPPType, names: Set<String>, bindings: MutableMap<String, MCFPPType>): Boolean {
        if (pattern is MCFPPGenericParamType && pattern.identifier in names) {
            val previous = bindings.putIfAbsent(pattern.identifier, actual)
            return previous == null || previous.typeId == actual.typeId
        }
        if (pattern is MCFPPFunctionType && actual is MCFPPFunctionType) {
            return pattern.contexts == actual.contexts && pattern.executionCategory == actual.executionCategory &&
                pattern.parameters.size == actual.parameters.size && pattern.parameters.zip(actual.parameters).all { (a, b) ->
                unify(a, b, names, bindings)
            } && unify(pattern.result, actual.result, names, bindings)
        }
        if (pattern is MCFPPTypeWithGeneric && actual is MCFPPTypeWithGeneric &&
            pattern.typeName == actual.typeName && pattern.generic.size == actual.generic.size) {
            return pattern.generic.zip(actual.generic).all { (a, b) -> unify(a, b, names, bindings) }
        }
        return pattern.typeId == actual.typeId || TypeRelations.isSubtype(actual, pattern)
    }

    private fun containsGeneric(type: MCFPPType, names: Set<String>): Boolean = when (type) {
        is MCFPPGenericParamType -> type.identifier in names
        is MCFPPTypeWithGeneric -> type.generic.any { containsGeneric(it, names) }
        else -> false
    }

    private fun arguments(call: P.FunctionCallContext): List<org.antlr.v4.runtime.ParserRuleContext> {
        val normal = call.arguments().normalArgs()
        return normal.callArgumentList()?.callArgument()?.map { it as org.antlr.v4.runtime.ParserRuleContext }
            ?: normal.expressionList()?.expression()?.map { it as org.antlr.v4.runtime.ParserRuleContext }.orEmpty()
    }

    private fun lambda(argument: org.antlr.v4.runtime.ParserRuleContext): P.InlineLambdaContext? =
        top.mcfpp.analysis.lambda.LambdaCollections.inlineLambda(argument)

    private fun expression(argument: org.antlr.v4.runtime.ParserRuleContext): P.ExpressionContext? = when (argument) {
        is P.CallArgumentContext -> argument.expression()
        is P.ExpressionContext -> argument
        else -> null
    }
}
