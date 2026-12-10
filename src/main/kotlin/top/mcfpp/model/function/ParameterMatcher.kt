package top.mcfpp.model.function

import org.antlr.v4.runtime.CharStreams
import top.mcfpp.analysis.CallableDeclarationId
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.ConstantBinding
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.DeclarationPreparationContext
import top.mcfpp.analysis.PreparedCompilerSignature
import top.mcfpp.analysis.PreparedDeclarations
import top.mcfpp.analysis.PreparedExpressionFact
import top.mcfpp.analysis.SignaturePreparationRequest
import top.mcfpp.analysis.SpecializationKeys
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.core.lang.MCAny
import top.mcfpp.core.lang.MCObject
import top.mcfpp.core.lang.Var
import top.mcfpp.model.Generic
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor

/** Single source-to-parameter query shared by ordinary, generic, and native functions. */
private data class BoundCallable(val function: Function, val signature: SpecializationPolicy.DeclaredSignature? = null)
private typealias Match = RankedOverload<BoundCallable, MCFPPType>

object ParameterMatcher {
    private fun readonlyParameters(function: Function): List<FunctionParam> = (function as? Generic<*>)?.readOnlyParams ?: (function as? NativeFunction)?.readOnlyParams.orEmpty()

    fun sameSignature(a: Function, b: Function): Boolean =
        a.identifier == b.identifier && sameParameterTypes(a, b)

    internal fun sameParameterTypes(a: Function, b: Function): Boolean {
        fun signature(function: Function): List<Any> {
            val readonly = readonlyParameters(function)
            val names = readonly.mapIndexed { index, param -> param.identifier to "#readonly$index" }.toMap()
            fun identity(type: MCFPPType): Any {
                if (type is MCFPPGenericParamType && type.identifier in names) return names.getValue(type.identifier)
                if (type is MCFPPObjectType) return listOf("object", type.fields.map {
                    listOf(it.name, it.optional, identity(it.type))
                })
                if (type is MCFPPLiteralType) return listOf("literal", identity(type.primitive), type.value)
                if (type is MCFPPIntersectionType) return listOf("intersection", type.components.map(::identity).sortedBy { it.toString() })
                if (type is MCFPPUnionType) return listOf("union", type.types.map(::identity).sortedBy { it.toString() })
                if (type is MCFPPTypeWithGeneric && type.generic.isNotEmpty()) {
                    val id = type.typeId
                    if (id is TypeId.Applied) return id.constructor to type.generic.map(::identity)
                }
                if (type !is UnresolvedType) return type.typeId
                val lexer = mcfppLexer(CharStreams.fromString(type.originalTypeString))
                return lexer.allTokens.joinToString("") { token ->
                    if (token.type == mcfppLexer.Identifier) names[token.text] ?: token.text else token.text
                }
            }
            return (readonly + function.normalParams).map { identity(it.type) }
        }
        return readonlyParameters(a).size == readonlyParameters(b).size &&
            signature(a) == signature(b)
    }

    fun argumentType(value: Var<*>): MCFPPType = when {
        value is MCObject -> value.type
        value is MCAny -> value.inferredType ?: MCFPPBaseType.Any
        else -> value.type
    }

    fun accepts(value: Var<*>, target: MCFPPType): Boolean {
        val source = argumentType(value)
        return conversion(source, target) != null ||
            TypeCompositions.matchingLiteral(source, target) { ConstantBinding.literalSnapshot(value) } != null
    }

    internal fun accepts(source: MCFPPType, target: MCFPPType, constant: CompilerValue?): Boolean =
        conversion(source, target) != null || TypeCompositions.matchingLiteral(source, target) { constant } != null

    private fun conversion(source: MCFPPType, target: MCFPPType, constant: CompilerValue? = null): TypeRelations.Conversion? {
        // Bare native container signatures denote a constructor pattern, not a wildcard value.
        if (target is MCFPPNotCompiledGenericType && target.type.isInstance(source)) return TypeRelations.Conversion.EXACT
        // Rank every applicable formal against the same singleton when the argument is a language constant.
        val literal = if (source is MCFPPLiteralType) null else constant?.let { ConstantBinding.literalType(source, it) }
        return literal?.let { TypeRelations.resolveImplicitConversion(it, target) }
            ?: TypeRelations.resolveImplicitConversion(source, target)
    }

    fun accepts(function: Function, key: String, readonly: List<Var<*>>, normal: List<Var<*>>, defaults: Boolean): Boolean = match(function, key, readonly, normal, defaults) != null


    private fun match(function: Function, key: String?, readonly: List<Var<*>>, normal: List<Var<*>>, defaults: Boolean,
                      expectedResult: MCFPPType? = null): Match? {
        if (readonly.any { !SpecializationKeys.isConstant(it) }) return null
        return declaredMatch(function, key, readonly.map(::declarationArgument), normal.map(::argumentType), defaults,
            normalConstants = normal.map(ConstantBinding::literalSnapshot), expectedResult = expectedResult)
    }

    private fun declarationArgument(value: Var<*>) = DeclarationBinding.Bound(
        argumentType(value),
        StorageAccess.snapshot(value),
        descriptors = StorageAccess.boundTypes(value)
    )

    fun select(functions: List<Function>, key: String, readonly: List<Var<*>>, normal: List<Var<*>>, receiver: MCFPPType? = null): top.mcfpp.model.MemberLookup<Function> =
        memberResult(key, selectValues(functions, key, readonly, normal, receiver))

    internal fun selectMember(functions: List<Function>, key: String, readonly: List<Var<*>>, normal: List<Var<*>>,
                              receiver: MCFPPType?, access: top.mcfpp.model.Member.AccessModifier): top.mcfpp.model.MemberLookup<Function> {
        return memberResult(key, selectValues(functions, key, readonly, normal, receiver)) { access >= it.accessModifier }
    }

    internal fun memberResult(key: String, selection: TypeSelection, accessible: (Function) -> Boolean = { true }): top.mcfpp.model.MemberLookup<Function> {
        return when (selection) {
            TypeSelection.Missing -> top.mcfpp.model.MemberLookup.Missing
            is TypeSelection.Selected -> top.mcfpp.model.MemberLookup.of(selection.function, accessible(selection.function))
            is TypeSelection.Ambiguous -> {
                LogProcessor.error(ambiguity(key, selection.functions))
                top.mcfpp.model.MemberLookup.Ambiguous(selection.functions)
            }
        }
    }

    internal fun selectValues(functions: List<Function>, key: String?, readonly: List<Var<*>>, normal: List<Var<*>>,
                              receiver: MCFPPType? = null, expectedResult: MCFPPType? = null): TypeSelection = typeSelection(functions.mapNotNull { function ->
        match(function, key, readonly, normal, true, expectedResult)?.let { withReceiver(it, receiver) }
    })

    internal fun collectionMember(owner: top.mcfpp.model.compound.CompoundData, receiver: MCFPPType, element: MCFPPType,
                                  key: String, readonly: List<Var<*>>, normal: List<Var<*>>,
                                  access: top.mcfpp.model.Member.AccessModifier): top.mcfpp.model.MemberLookup<Function> {
        owner.scope.ensureMembers()
        val candidates = owner.scope.functions[key].orEmpty().map {
            if (it is NativeFunction) it.replaceGenericParams(mapOf("E" to element)) else it
        }
        var selection = selectValues(candidates, key, readonly, normal, receiver)
        if (selection == TypeSelection.Missing) for (parent in owner.parent) {
            selection = parent.resolveFunction(key, readonly, normal, receiver)
            if (selection != TypeSelection.Missing) break
        }
        return memberResult(key, selection) { access >= it.accessModifier }
    }
    private fun withReceiver(match: Match, receiver: MCFPPType?): Match? {
        val function = match.declaration.function
        if (receiver == null || function.isStatic) return match
        val declaredReceiver = (function as? NativeFunction)?.caller?.takeUnless { it == MCFPPPrivateType.Void }
            ?: (function.owner as? top.mcfpp.model.compound.DataTemplate)?.getType() ?: return match
        val receiverTarget = if (function.isEntityMember && receiver is MCFPPEntityRefType &&
            declaredReceiver is MCFPPDataTemplateType) MCFPPEntityRefType(declaredReceiver) else declaredReceiver
        val element = (receiver as? MCFPPTypeWithGeneric)?.generic?.firstOrNull()
        val formal = if (receiverTarget is MCFPPCompoundType && element != null)
            receiverTarget.replaceGenericParam(mapOf("E" to element)) else receiverTarget
        val rank = conversion(receiver, formal)?.rank ?: return null
        return match.copy(ranks = listOf(rank) + match.ranks, targets = listOf(formal) + match.targets)
    }

    internal fun ambiguity(key: String, functions: List<Function>): String = "Ambiguous overload '$key': ${functions.joinToString { function ->
        val owner = function.owner
        if (owner == null) function.toString() else "${function} [owner ${owner.inheritanceIdentity}]"
    }}"

    sealed interface TypeSelection {
        class Selected internal constructor(val function: Function,
                                            internal val signature: SpecializationPolicy.DeclaredSignature?) : TypeSelection {
            constructor(function: Function) : this(function, null)
        }
        data class Ambiguous(val functions: List<Function>) : TypeSelection
        object Missing : TypeSelection
    }

    fun selectConstructor(constructors: List<DataTemplateConstructor>, arguments: List<Var<*>>): TypeSelection = typeSelection(constructors.mapNotNull { match(it, it.identifier, emptyList(), arguments, true) })

    fun selectFactory(factories: List<TemplateFactory>, arguments: List<Var<*>>): TypeSelection =
        typeSelection(factories.mapNotNull { match(it, "new", emptyList(), arguments, true) })

    fun selectOperatorTypes(candidates: List<Pair<MCFPPType?, Function>>, actual: MCFPPType?): TypeSelection {
        val matches = candidates.mapNotNull { (formal, function) ->
            when {
                formal == actual -> Match(BoundCallable(function), listOf(0), listOfNotNull(formal), 0)
                formal != null && actual != null && actual.isSubOf(formal) -> Match(BoundCallable(function), listOf(1), listOf(formal), 0)
                else -> null
            }
        }
        return typeSelection(matches)
    }

    internal fun operatorResult(identifier: String, selection: TypeSelection): top.mcfpp.model.MemberLookup<Function> = when (selection) {
        is TypeSelection.Selected -> top.mcfpp.model.MemberLookup.Found(selection.function)
        is TypeSelection.Ambiguous -> {
            LogProcessor.error("Ambiguous operator '$identifier'")
            top.mcfpp.model.MemberLookup.Ambiguous(selection.functions)
        }
        TypeSelection.Missing -> top.mcfpp.model.MemberLookup.Missing
    }

    /** Preliminary type-only binding; value requirements remain the responsibility of the IR boundary. */
    fun selectTypes(functions: List<Function>, key: String?, normal: List<MCFPPType>): TypeSelection = selectTypes(functions, key, emptyList(), normal)

    /** Declaration binding never manufactures ordinary argument values. */
    internal fun selectTypes(functions: List<Function>, key: String?, suppliedReadonly: List<Var<*>>, normal: List<MCFPPType>): TypeSelection {
        if (suppliedReadonly.any { !SpecializationKeys.isConstant(it) }) return TypeSelection.Missing
        return selectDeclaredTypes(functions, key, suppliedReadonly.map(::declarationArgument), normal)
    }

    private fun best(matches: List<Match>): List<Match> =
        OverloadOrdering.best(matches, TypeRelations::isSubtype)

    internal fun selectDeclaredTypes(
        functions: List<Function>,
        key: String?,
        readonlyArguments: List<DeclarationBinding.Bound>,
        normal: List<MCFPPType>,
        receiverTypes: Map<String, MCFPPType> = emptyMap(),
        receiver: MCFPPType? = null,
        normalConstants: List<CompilerValue?> = emptyList(),
        expectedResult: MCFPPType? = null
    ): TypeSelection {
        return typeSelection(functions.mapNotNull { function ->
            declaredMatch(function, key, readonlyArguments, normal, true, receiverTypes, normalConstants, expectedResult)
                ?.let { withReceiver(it, receiver) }
        })
    }

    internal sealed interface PreparedTypeSelection {
        class Selected(val signature: PreparedCompilerSignature) : PreparedTypeSelection
        class Ambiguous(signatures: List<PreparedCompilerSignature>) : PreparedTypeSelection {
            val signatures = java.util.Collections.unmodifiableList(ArrayList(signatures))
        }
        object Missing : PreparedTypeSelection
    }

    /** Preserve the explicit/default boundary of the actual H03 request, not just its completed values. */
    internal class PreparedCallFacts(val request: SignaturePreparationRequest, val declarations: PreparedDeclarations)

    /** Only consumes H03 results. Declaration resolution and specialization are deliberately absent. */
    internal fun selectPreparedTypes(
        facts: PreparedCallFacts,
        key: String,
        readonly: List<PreparedExpressionFact>,
        normal: List<MCFPPType>,
        declarations: Set<CallableDeclarationId>? = null,
        normalConstants: List<CompilerValue?> = emptyList()
    ): PreparedTypeSelection {
        if (readonly.size != facts.request.explicitReadonly.size ||
            readonly.zip(facts.request.explicitReadonly).any { (actual, prepared) ->
                actual.type.typeId != prepared.type.typeId || actual.value != prepared.value
            }
        ) return PreparedTypeSelection.Missing
        val signatures = facts.declarations.signatures.filter {
            it.stamp.name == key &&
                (declarations == null || it.declaration in declarations)
        }
        val matches = signatures.mapNotNull { signature ->
            if (readonly.size > signature.readonly.size ||
                normal.size > signature.normal.size ||
                signature.readonly.drop(readonly.size).any { !it.hasDefault } ||
                signature.normal.drop(normal.size).any { !it.hasDefault }
            ) return@mapNotNull null
            val binder = DeclarationBinding(DeclarationPreparationContext(signature.lexical))
            // A prepared specialization belongs to its closed readonly values, not merely their types.
            for ((index, argument) in readonly.withIndex()) {
                val target = signature.readonly[index].type
                val constrained = if (target == MCFPPBaseType.Any || target == MCFPPBaseType.Object)
                    argument.bound.copy(type = target, constant = CompilerValue.Typed(target.typeId, argument.value))
                else binder.constrain(argument.bound, target)
                if (constrained.constant == null || constrained.constant != signature.readonlyArguments[index].value)
                    return@mapNotNull null
            }
            val targets = signature.readonly.take(readonly.size).map { it.type } +
                signature.normal.take(normal.size).map { it.type }
            val sources = readonly.map { it.type } + normal
            val ranks = sources.zip(targets).mapIndexed { index, (source, target) ->
                conversion(source, target, normalConstants.getOrNull(index - readonly.size))?.rank ?: return@mapNotNull null
            }
            RankedOverload(
                signature,
                ranks,
                targets,
                signature.readonly.size + signature.normal.size - readonly.size - normal.size
            )
        }
        // Share exactly the same dominance/default comparison used by ordinary/native calls.
        val selected = OverloadOrdering.best(matches, TypeRelations::isSubtype).map { it.declaration }
        return when (selected.size) {
            0 -> PreparedTypeSelection.Missing
            1 -> PreparedTypeSelection.Selected(selected.single())
            else -> PreparedTypeSelection.Ambiguous(selected)
        }
    }

    /** Both entry points query immutable argument knowledge and rank exactly the supplied parameters. */
    private fun declaredMatch(
        function: Function,
        key: String?,
        readonlyArguments: List<DeclarationBinding.Bound>,
        normal: List<MCFPPType>,
        defaults: Boolean,
        receiverTypes: Map<String, MCFPPType> = emptyMap(),
        normalConstants: List<CompilerValue?> = emptyList(),
        expectedResult: MCFPPType? = null
    ): Match? {
        val readonly = readonlyParameters(function)
        if (key != null && function.identifier != key && !(key.isEmpty() && function is DataTemplateConstructor)) return null
        if (readonlyArguments.size > readonly.size || normal.size > function.normalParams.size) return null
        if (!defaults && (readonlyArguments.size != readonly.size || normal.size != function.normalParams.size)) return null
        if (function.normalParams.drop(normal.size).any { !it.hasDefault }) return null
        val resolve = resolve@{
            val signature = SpecializationPolicy.resolveDeclaredSignature(function, readonly, readonlyArguments, receiverTypes,
                normalTypes = normal, expectedResult = expectedResult)
                ?: return@resolve null
            val values = linkedMapOf<String, DeclarationBinding.Bound>()
            val bindings = receiverTypes.toMutableMap()
            val readonlyTargets = arrayListOf<MCFPPType>()
            for ((parameter, argument) in readonly.zip(readonlyArguments)) {
                val binder = DeclarationBinding(function, emptyMap(), values, bindings)
                val target = binder.declaredType(parameter.type)
                readonlyTargets.add(target)
                val bound = binder.constrain(argument, target)
                values[parameter.identifier] = bound
                val payload = (bound.constant as? CompilerValue.Typed)?.payload
                if (payload is CompilerValue.TypeValue)
                    bindings[parameter.identifier] = bound.descriptors[payload.id] ?: MCFPPType.resolveTypeId(payload.id)
                        ?: return@resolve null
            }
            val targets = readonlyTargets + signature.normalTypes.take(normal.size)
            val sources = readonlyArguments.map { it.type } + normal
            val ranks = sources.zip(targets).mapIndexed { index, (source, target) ->
                val normalIndex = index - readonlyArguments.size
                if (normalIndex >= 0 && source == MCFPPPrivateType.Null && function.normalParams[normalIndex].nullable) 0
                else conversion(source, target, normalConstants.getOrNull(normalIndex))?.rank ?: return@resolve null
            }
            Match(BoundCallable(function, signature), ranks, targets,
                readonly.size + function.normalParams.size - readonlyArguments.size - normal.size)
        }
        return try {
            val file = function.restoreDeclarationEnvironment()
            if (file == null) resolve() else file.withDeclarationContext(resolve)
        } catch (_: DeclarationBinding.Failure) {
            null
        }
    }

    private fun typeSelection(matches: List<Match>): TypeSelection {
        val selected = best(matches)
        return when (selected.size) {
            0 -> TypeSelection.Missing
            1 -> selected.single().declaration.let { TypeSelection.Selected(it.function, it.signature) }
            else -> TypeSelection.Ambiguous(selected.map { it.declaration.function })
        }
    }
}
