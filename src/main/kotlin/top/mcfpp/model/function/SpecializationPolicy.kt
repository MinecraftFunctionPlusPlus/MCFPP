package top.mcfpp.model.function

import top.mcfpp.analysis.*
import top.mcfpp.core.lang.MCAny
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.MCFPPTypeVar
import top.mcfpp.model.Generic
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPConcreteType
import top.mcfpp.type.MCFPPGenericParamType
import top.mcfpp.type.MCFPPTypeWithGeneric
import top.mcfpp.util.LogProcessor
import top.mcfpp.model.scope.FunctionScope
import top.mcfpp.type.UnresolvedType
import top.mcfpp.type.TypeRelations
import top.mcfpp.type.MCFPPObjectType
import top.mcfpp.type.MCFPPIntersectionType
import top.mcfpp.type.MCFPPUnionType
import top.mcfpp.type.ObjectFieldContract
import top.mcfpp.type.TypeCompositions

/** Ordinary runtime constants never cause a new function body. */
object SpecializationPolicy {
    internal fun structuredType(function: Function, type: MCFPPType,
                               readonly: Map<String, ClosedReadonlyBinding>): MCFPPType? {
        val provider = function.bodyHandle?.let { it.repository.body(it).bindings }
        val head = function.structuredSignatureBindings
        if (provider == null && head == null) return null
        (provider as? StructuredFunctionSignatures)?.declaredType(type, function, readonly)?.let { return it }
        (provider as? StructuredSessionBindings)?.dependentType(type, function)?.let { return it }
        if (head !== provider) head?.declaredType(type, function, readonly)?.let { return it }
        if (type is UnresolvedType) throw DeclarationBinding.Failure("LIB_TYPE_UNSUPPORTED: Dependent signature requires structural readonly bindings")
        val types = readonly.mapNotNull { (name, binding) ->
            val value = (binding.value as? CompilerValue.Typed)?.payload ?: binding.value
            (value as? CompilerValue.TypeValue)?.let { fact ->
                (binding.descriptors[fact.id] ?: MCFPPType.resolveTypeId(fact.id))?.let { name to it }
            }
        }.toMap()
        return bind(type, types)
    }
    /** A compiler-only interpretation of an erased formal needs its static payload binding. */
    fun needsStaticErasedBindings(function: Function): Boolean {
        val erasedTypes = setOf(top.mcfpp.type.MCFPPBaseType.Any, top.mcfpp.type.MCFPPBaseType.Object)
        val erased = function.normalParams.filter { it.type in erasedTypes }.map { it.identifier }.toMutableSet()
        (function.owner as? top.mcfpp.model.compound.DataTemplate)?.scope?.allVars
            ?.filter { it.type in erasedTypes }?.forEach { erased.add(it.identifier); erased.add("this.${it.identifier}") }
        if (erased.isEmpty()) return false
        val body = function.bodyContext() ?: return false
        fun inspect(tree: org.antlr.v4.runtime.tree.ParseTree): Boolean {
            if (tree is top.mcfpp.antlr.mcfppParser.CastExpressionContext && tree.type() != null &&
                tree.unaryExpression().text.trim('(', ')') in erased) {
                val target = MCFPPType.parseFromContext(tree.type(), function.scope, function)
                if (target != null && !target.hasRuntimeRepresentation) return true
            }
            return (0 until tree.childCount).any { inspect(tree.getChild(it)) }
        }
        return inspect(body)
    }

    fun bind(type: MCFPPType, bindings: Map<String, MCFPPType>): MCFPPType = when (type) {
        is MCFPPGenericParamType -> bindings[type.identifier] ?: type
        is MCFPPObjectType -> if (bindings.isEmpty()) type else MCFPPObjectType(type.fields.map {
            ObjectFieldContract(it.name, bind(it.type, bindings), it.optional, it.kind, it.origins, it.readable, it.writable)
        })
        is MCFPPIntersectionType -> if (bindings.isEmpty()) type else {
            val components = type.components.map { bind(it, bindings) }
            if (components.any(TypeCompositions::hasUncompletedNominal)) TypeCompositions.deferIntersection(components)
            else TypeCompositions.intersection(components)
        }
        is MCFPPUnionType -> if (bindings.isEmpty()) type else {
            val alternatives = type.types.map { bind(it, bindings) }
            if (alternatives.any(TypeCompositions::hasUncompletedNominal)) TypeCompositions.deferUnion(alternatives)
            else TypeCompositions.union(alternatives)
        }
        is MCFPPTypeWithGeneric -> if (bindings.isEmpty()) type else type.replaceGenericParam(bindings)
        else -> type
    }

    data class BoundSignature(val readonlyValues: List<Var<*>>, val readonlyTypes: List<MCFPPType>,
                              val normalTypes: List<MCFPPType>, val returnType: MCFPPType) {
        internal var typePredicate: FunctionTypePredicate? = null
    }

    internal data class DeclaredSignature(val normalTypes: List<MCFPPType>, val returnType: MCFPPType,
                                         val readonlyValues: List<DeclarationBinding.Bound>,
                                         val typePredicate: FunctionTypePredicate? = null)

    /** Explicit preparation entry: never restores a caller/declaration scope or compiles a body. */
    internal fun prepareDeclaredSignature(function: Function, lexical: DeclarationLexicalSnapshot,
                                          supplied: List<PreparedExpressionFact>, source: top.mcfpp.mni.api.SourceSpan,
                                          receiverTypes: Map<String, MCFPPType> = emptyMap(), maxDepth: Int = 128,
                                          caller: Function? = null): PreparedCandidate =
        PureSignaturePreparation.prepare(function, lexical, supplied, source, receiverTypes, maxDepth, caller)

    /** Signature queries consume immutable payloads, without constructing ordinary values. */
    internal fun resolveDeclaredSignature(function: Function, readonly: List<FunctionParam>,
                                          supplied: List<DeclarationBinding.Bound>,
                                          receiverTypes: Map<String, MCFPPType> = emptyMap(),
                                          normalTypes: List<MCFPPType> = emptyList(),
                                          expectedResult: MCFPPType? = null): DeclaredSignature? {
        if (supplied.size > readonly.size) return null
        val missing = readonly.drop(supplied.size)
        val suppliedFacts = readonly.zip(supplied).mapNotNull { (parameter, argument) ->
            argument.constant?.let { parameter.identifier to ClosedReadonlyBinding(argument.type, it, argument.descriptors) }
        }.toMap()
        val inferred = inferReadonlyTypes(function, missing, normalTypes, expectedResult,
            inferFromArguments = function is Generic<*> || function is NativeFunction, supplied = suppliedFacts) ?: return null
        if (missing.any { !it.hasDefault && it.identifier !in inferred }) return null
        val resolve = resolve@ {
            val values = linkedMapOf<String, DeclarationBinding.Bound>()
            val types = linkedMapOf<String, MCFPPType>().apply { putAll(receiverTypes) }
            fun facts() = values.mapValues { (_, value) -> ClosedReadonlyBinding(value.type, requireNotNull(value.constant), value.descriptors) }
            fun declared(type: MCFPPType, binder: DeclarationBinding): MCFPPType =
                structuredType(function, type, facts()) ?: binder.declaredType(type)
            for ((index, parameter) in readonly.withIndex()) {
                val binder = DeclarationBinding(function, emptyMap(), values, types, declarationConstantsOnly = true)
                val target = declared(parameter.type, binder)
                val argument = supplied.getOrNull(index) ?: inferred[parameter.identifier]?.let { descriptor ->
                    DeclarationBinding.Bound(MCFPPConcreteType.Type,
                        CompilerValue.Typed(MCFPPConcreteType.Type.typeId, CompilerValue.TypeValue(descriptor.typeId)),
                        descriptors = mapOf(descriptor.typeId to descriptor))
                } ?: parameter.defaultVar?.let {
                    StorageAccess.snapshot(it)?.let { snapshot -> DeclarationBinding.Bound(it.type, snapshot, descriptors = StorageAccess.boundTypes(it)) }
                } ?: parameter.defaultSyntax()?.let { binder.readonly(it, target) } ?: return@resolve null
                if (TypeRelations.resolveImplicitConversion(argument.type, target) == null || argument.constant == null) return@resolve null
                val payload = (argument.constant as? CompilerValue.Typed)?.payload ?: argument.constant
                val converted = if (argument.type == top.mcfpp.type.MCFPPBaseType.Int && target == top.mcfpp.type.MCFPPBaseType.Float && payload is CompilerValue.Integral)
                    CompilerValue.FloatBits(payload.value.toFloat().toRawBits()) else payload
                val bound = argument.copy(type = target, constant = CompilerValue.Typed(target.typeId, converted))
                values[parameter.identifier] = bound
                if (converted is CompilerValue.TypeValue) types[parameter.identifier] = bound.descriptors[converted.id]
                    ?: MCFPPType.resolveTypeId(converted.id) ?: return@resolve null
            }
            val binder = DeclarationBinding(function, emptyMap(), values, types)
            val normal = function.normalParams.map { declared(it.type, binder) }
            val result = declared(function.returnType, binder)
            if ((normal + result).any { TypeUsage.ordinaryDiagnostic(it) != null }) return@resolve null
            val predicate = function.typePredicate?.let {
                it.copy(target = declared(it.target, binder)).also { bound ->
                    bound.diagnostic(normal[bound.parameter])?.let { throw DeclarationBinding.Failure(it) }
                }
            }
            DeclaredSignature(normal, result, values.values.toList(), predicate)
        }
        return try {
            val file = function.restoreDeclarationEnvironment()
            if (file == null) resolve() else file.withDeclarationContext(resolve)
        } catch (failure: DeclarationBinding.Failure) {
            LogProcessor.error(failure.message ?: "Invalid bound declaration signature")
            null
        }
    }

    fun resolveBoundSignature(function: Function, readonly: List<FunctionParam>, supplied: List<Var<*>>): BoundSignature? {
        if (supplied.size > readonly.size || readonly.drop(supplied.size).any { !it.hasDefault }) return null
        val resolve = resolve@ {
            val scope = FunctionScope(function.scope)
            val frame = Function(function).apply { this.scope = scope }
            val facts = linkedMapOf<String, ClosedReadonlyBinding>()
            val bindings = LinkedHashMap<String, MCFPPType>()
            fun resolveType(type: MCFPPType): MCFPPType? = structuredType(frame, type, facts) ?: if (type is UnresolvedType) {
                MCFPPType.parseFromString(type.originalTypeString, scope, function).also {
                    if (it == null) LogProcessor.error("Invalid bound type: ${type.originalTypeString}")
                }
            } else bind(type, bindings)
            val values = ArrayList<Var<*>>()
            val types = ArrayList<MCFPPType>()
            for ((index, param) in readonly.withIndex()) {
                val value = supplied.getOrNull(index) ?: function.readonlyDefault(param,
                    readonly.take(index).zip(values).associate { it.first.identifier to it.second }) ?: return@resolve null
                val type = resolveType(param.type) ?: return@resolve null
                if (!ParameterMatcher.accepts(value, type) || !SpecializationKeys.isConstant(value)) return@resolve null
                val cast = value.implicitCast(type)
                if (cast.isError) return@resolve null
                val frozen = StorageAccess.freezeReadonly(cast, param.identifier) ?: run {
                    LogProcessor.error("Readonly argument layout is not supported for '${param.identifier}'")
                    return@resolve null
                }
                scope.putVar(param.identifier, frozen)
                facts[param.identifier] = ClosedReadonlyBinding(frozen.type, requireNotNull(StorageAccess.snapshot(frozen)), StorageAccess.boundTypes(frozen))
                if (frozen is MCFPPTypeVar) {
                    val type = StorageAccess.resolveTypeValue(frozen) ?: return@resolve null
                    bindings[param.identifier] = type
                    scope.putType(param.identifier, type)
                }
                values.add(frozen)
                types.add(type)
            }
            val normal = function.normalParams.map { resolveType(it.type) ?: return@resolve null }
            val result = resolveType(function.returnType) ?: return@resolve null
            (normal + result).firstNotNullOfOrNull { TypeUsage.ordinaryDiagnostic(it) }?.let {
                LogProcessor.error(it)
                return@resolve null
            }
            val predicate = function.typePredicate?.let {
                val target = resolveType(it.target) ?: return@resolve null
                it.copy(target = target).also { bound ->
                    bound.diagnostic(normal[bound.parameter])?.let { message ->
                        LogProcessor.error(message)
                        return@resolve null
                    }
                }
            }
            BoundSignature(values, types, normal, result).also { it.typePredicate = predicate }
        }
        val file = function.restoreDeclarationEnvironment()
        return if (file == null) resolve() else file.withDeclarationContext(resolve)
    }

    fun compileGeneric(function: Function, readonly: List<FunctionParam>, args: LinkedHashMap<String, Var<*>>): Pair<Function, LinkedHashMap<String, Var<*>>> {
        val signature = resolveBoundSignature(function, readonly, readonly.map { args.getValue(it.identifier) })
            ?: return UnknownFunction(function.identifier) to args
        val readonlyArgs = signature.readonlyValues
        val types = signature.normalTypes
        val normalArgs = function.normalParams.mapIndexed { i, param ->
            val value = args.getValue(param.identifier)
            if (param.type is UnresolvedType && value === param.defaultVar) value.implicitCast(types[i]) else value
        }
        if (normalArgs.any { it.isError }) return UnknownFunction(function.identifier) to args
        // Only declared readonly arguments select a generic function body. Ordinary
        // compiler-only payloads are bound by its actual invocation, not its cache key.
        val normalSpecialized = List(types.size) { false }
        val allArgs = readonlyArgs + normalArgs
        val specialized = List(readonlyArgs.size) { true } + normalSpecialized
        if (allArgs.indices.any { specialized[it] && !SpecializationKeys.isConstant(allArgs[it]) }) {
            LogProcessor.error("Generic arguments require complete immutable compile-time values")
            return UnknownFunction(function.identifier) to args
        }
        val runtimeArgs = LinkedHashMap<String, Var<*>>()
        for (i in normalArgs.indices) if (!normalSpecialized[i]) runtimeArgs[function.normalParams[i].identifier] = normalArgs[i]
        val cacheKey = key(function, allArgs, specialized)
        function.compiledFunctions[cacheKey]?.let { return it to runtimeArgs }
        val compiled = genericBody(function, readonly, signature, function.identifier + "-" + function.compiledFunctions.size)
        function.compiledFunctions[cacheKey] = compiled
        top.mcfpp.compiler.CompilationSession.currentState.recordRegisteredFunction(compiled)
        if (types.all { it.hasRuntimeRepresentation } &&
            (function.owner as? top.mcfpp.model.compound.DataTemplate)?.getType()?.hasRuntimeRepresentation != false)
            function.compileBody(compiled, function.ast)
        return compiled to runtimeArgs
    }

    /** Builds the specialized declaration in a private draft scope. */
    internal fun genericBody(function: Function, readonly: List<FunctionParam>, signature: BoundSignature,
                             identifier: String): Function {
        val compiled = Function(function)
        compiled.boundReadonlyNames = readonly.map { it.identifier }.toSet()
        compiled.macroSpecialization = key(function, signature.readonlyValues, List(readonly.size) { true })
        for ((param, value) in readonly.zip(signature.readonlyValues)) {
            compiled.scope.removeVar(param.identifier)
            compiled.scope.putVar(param.identifier, value, true)
            StorageAccess.resolveTypeValue(value)?.let { compiled.scope.putType(param.identifier, it, true) }
        }
        val runtimeParams = ArrayList<FunctionParam>()
        for (i in function.normalParams.indices) {
            val original = function.normalParams[i]
            val param = FunctionParam(signature.normalTypes[i], original.identifier, compiled, original.hasDefault, original.isReadOnly, original.nullable)
            param.resourceKind = original.resourceKind
            param.defaultValue = original.defaultValue
            param.defaultTypes = original.defaultTypes
            param.defaultContext = original.defaultContext
            param.defaultBodyHandle = original.defaultBodyHandle
            val storage = param.buildVar()
            // A specialization owns the resolved parameter declaration and its storage.
            compiled.scope.removeVar(param.identifier)
            compiled.scope.putVar(param.identifier, storage, true)
            runtimeParams.add(param)
        }
        compiled.normalParams = runtimeParams
        compiled.returnType = signature.returnType
        compiled.typePredicate = signature.typePredicate
        compiled.returnVar = compiled.buildReturnVar(compiled.returnType)
        compiled.commands.clear()
        compiled.identifier = identifier
        compiled.ast = function.ast
        compiled.bodyHandle = function.bodyHandle
        return compiled
    }

    fun requiresParameter(type: MCFPPType, value: Var<*>): Boolean =
        !type.hasRuntimeRepresentation ||
            !StorageAccess.hasRuntimeRepresentation(value)

    fun key(function: Function, arguments: List<Var<*>>, specialized: List<Boolean>): SpecializationKey {
        require(arguments.size == specialized.size)
        return SpecializationKey(function.declarationId, arguments.indices.map { index ->
            if (specialized[index] || top.mcfpp.core.lang.context.ContextBorrowing.payload(arguments[index]) != null)
                SpecializationKeys.argument(arguments[index]) else SpecializationArgument.Unknown
        }, GenerationOptions(top.mcfpp.Project.config.version, top.mcfpp.CompileSettings.maxWhileInline,
            top.mcfpp.CompileSettings.foldIRConstants))
    }
}
