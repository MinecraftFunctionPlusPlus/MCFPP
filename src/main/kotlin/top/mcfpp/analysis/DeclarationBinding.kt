package top.mcfpp.analysis

import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.context.ContextCallbacks
import top.mcfpp.library.syntax.DeclarationId
import top.mcfpp.model.Generic
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.*

/** Type binding uses declaration signatures, never an executable value visitor. */
internal class DeclarationBinding private constructor(
    internal val declarationFunction: Function?,
    internal val fields: Map<String, MCFPPType>,
    internal val values: Map<String, Bound>,
    internal val typeBindings: Map<String, MCFPPType>,
    internal val declarationScope: top.mcfpp.model.scope.IScopeWithType?,
    private val captureValues: Boolean,
    private val literalDefaultsOnly: Boolean,
    internal val preparation: DeclarationPreparationContext?,
    internal val preparedCalls: Map<Parser.FunctionCallContext, ParameterMatcher.PreparedCallFacts> = emptyMap(),
    internal val contextPlans: MutableList<ContextCallbacks.Plan> = arrayListOf(),
    internal val ambientExecutorFacts: top.mcfpp.lib.EntityFacts? =
        top.mcfpp.core.lang.context.ContextBorrowing.currentContext?.takeIf {
            top.mcfpp.core.lang.context.ContextParameters.currentExecutorKnown }?.executorFacts,
    internal val contextDeclarations: Map<DeclarationId, Bound> = emptyMap(),
    internal val ambientContextType: MCFPPType = top.mcfpp.core.lang.context.ContextParameters.currentFrameType
) {
    constructor(function: Function, fields: Map<String, MCFPPType>, values: Map<String, Bound> = emptyMap(),
                typeBindings: Map<String, MCFPPType> = emptyMap(),
                lookupScope: top.mcfpp.model.scope.IScopeWithType = function.scope,
                captureValues: Boolean = false, literalDefaultsOnly: Boolean = false,
                contextDeclarations: Map<DeclarationId, Bound> = emptyMap()) :
        this(function, fields, values, typeBindings, lookupScope, captureValues, literalDefaultsOnly, null,
            contextDeclarations = contextDeclarations)

    constructor(preparation: DeclarationPreparationContext) :
        this(null, emptyMap(), emptyMap(), emptyMap(), null, false, false, preparation)

    /** Identity-keyed source calls retain independent readonly specializations in the same tree. */
    constructor(preparation: DeclarationPreparationContext,
                preparedCalls: Map<Parser.FunctionCallContext, ParameterMatcher.PreparedCallFacts>) :
        this(null, emptyMap(), emptyMap(), emptyMap(), null, false, false, preparation,
            java.util.Collections.unmodifiableMap(java.util.IdentityHashMap(preparedCalls)))

    internal val function: Function get() = checkNotNull(declarationFunction) { "Pure binding cannot enter legacy function lookup" }

    internal fun bindingSpan(site: ParserRuleContext) = top.mcfpp.mni.expand.StructuredSourceFacts.span(site)

    internal fun preparedLocal(declaration: top.mcfpp.library.syntax.DeclarationId, site: ParserRuleContext): Bound {
        val context = checkNotNull(preparation)
        val directory = StructuredBodyContexts.bindings(site) as? StructuredSessionBindings
            ?: throw Failure("LIB_BODY_UNSUPPORTED: Pure local has no author directory")
        val parameter = directory.formal(declaration)
            ?: throw Failure("LIB_BODY_UNSUPPORTED: Pure local $declaration has no formal identity")
        val formal = context.lexical.formals.singleOrNull { it.identity === parameter }
            ?: throw Failure("LIB_BODY_UNSUPPORTED: Pure local $declaration belongs to another declaration")
        return context.variable(formal.name, site)
    }

    internal val lookupScope: top.mcfpp.model.scope.IScopeWithType get() =
        checkNotNull(declarationScope) { "Pure binding cannot enter legacy scope lookup" }

    data class Bound(val type: MCFPPType, val constant: CompilerValue? = null,
                     val dependencies: Set<String> = emptySet(), val declaredTypeText: String? = null,
                     val descriptors: Map<TypeId, MCFPPType> = emptyMap(),
                     val superOwner: DataTemplate? = null,
                     val headerReceiver: PreparedTemplateReservation? = null,
                     val entityFacts: top.mcfpp.lib.EntityFacts? = null,
                     val entityAddress: Boolean = false)

    class Failure(message: String) : RuntimeException(message)

    internal val template = declarationFunction?.owner as? DataTemplate

    internal val readonly = ((template as? top.mcfpp.model.compound.CompiledGenericDataTemplate)?.originTemplate?.readOnlyParams
        ?.map { it.identifier }.orEmpty() + ((declarationFunction as? Generic<*>)?.readOnlyParams
        ?: (declarationFunction as? NativeFunction)?.readOnlyParams.orEmpty()).map { it.identifier }).toSet()

    fun expression(context: Parser.ExpressionContext): Bound = preparationGuard(context) { bind(context) }

    /** Read-only type/constant facts for a consumer that can lower a scalar expression directly. */
    internal fun subexpression(context: ParserRuleContext): Bound = preparationGuard(context) { bind(context) }

    /** Target-directed binding for initializers whose declared type is already known. */
    internal fun expression(context: Parser.ExpressionContext, expected: MCFPPType?): Bound =
        preparationGuard(context) { bind(context, expected) }

    internal fun syntax(context: ParserRuleContext, expected: MCFPPType? = null): Bound =
        preparationGuard(context) { bind(context, expected) }

    internal fun selectedType(receiver: MCFPPType, selector: Parser.SelectorContext, trailing: Parser.InlineLambdaContext? = null): MCFPPType {
        memberMacroType(receiver, selector, trailing)?.let { return it }
        val collection = top.mcfpp.analysis.lambda.LambdaCollections.selector(selector, trailing)
        if (collection != null && top.mcfpp.analysis.lambda.LambdaCollections.supports(receiver, collection.name))
            return collectionPlan(receiver, collection).result
        return selector.`var`()?.let { member(Bound(receiver), it).type }
            ?: bindSelector(Bound(receiver), selector).type
    }

    internal fun memberMacroType(receiver: MCFPPType, selector: Parser.SelectorContext,
                                 trailing: Parser.InlineLambdaContext? = selector.inlineLambda()): MCFPPType? {
        if (preparation != null) return null
        val selection = top.mcfpp.mni.expand.MemberMacroSyntax.selection(selector, trailing) ?: return null
        if (trailing == null) top.mcfpp.mni.expand.CollectionRuntimeCall.contextual(receiver,
            selection.selector().last().`var`().functionCall(), this)?.let { return it.second.result }
        return top.mcfpp.mni.expand.MacroCallPipeline.declaredMemberResultType(selection, receiver, function, values, contextDeclarations, trailing)
    }

    internal fun value(context: Parser.ValueContext): Bound = preparationGuard(context) { literal(context) }

    internal fun value(context: Parser.ValueContext, expected: MCFPPType?): Bound = preparationGuard(context) { literal(context, expected) }

    internal inline fun <T> preparationGuard(site: ParserRuleContext, action: () -> T): T = try {
        preparation?.requireCurrentReader(site)
        action()
    }
        catch (failure: Failure) {
            if (preparation == null) throw failure
            throw PreparationFactFailure(PreparationFactCode.NON_CLOSED_VALUE, bindingSpan(site), failure.message.orEmpty())
        } catch (failure: NumberFormatException) {
            if (preparation == null) throw failure
            throw PreparationFactFailure(PreparationFactCode.NON_CLOSED_VALUE, bindingSpan(site), "Invalid closed numeric value")
        }

    internal fun readonly(context: Parser.ExpressionContext, expected: MCFPPType? = null): Bound =
        preparationGuard(context) { requireClosed(readonlyObjectType(context, expected) ?: bind(context), context) }

    internal fun readonlyValue(context: Parser.ValueContext): Bound = requireClosed(value(context), context)

    private fun requireClosed(bound: Bound, site: ParserRuleContext): Bound {
        if (bound.constant == null) throw PreparationFactFailure(PreparationFactCode.NON_CLOSED_VALUE,
            bindingSpan(site), "Readonly value is not closed; dynamic composite values require runtime binding")
        return bound
    }

    internal fun unsupported(site: ParserRuleContext, message: String): Nothing =
        throw PreparationFactFailure(PreparationFactCode.UNSUPPORTED_EXPRESSION, bindingSpan(site), message)

    internal fun closedValue(argument: Bound): top.mcfpp.core.lang.Var<*> {
        val snapshot = argument.constant ?: throw Failure("Readonly declaration arguments require a complete value")
        val types = argument.descriptors.toMutableMap().apply { put(argument.type.typeId, argument.type) }
        MCFPPType.registerSnapshotTypes(snapshot, types)
        return StorageAccess.restore(argument.type, snapshot, "readonly", types)
            ?: throw Failure("Readonly declaration argument '${argument.type}' has no closed layout")
    }

    internal fun constrain(value: Bound, target: MCFPPType, declaration: String? = null): Bound {
        val literalTargetProof = if (target is MCFPPLiteralType && value.constant != null) {
            val sourceLiteral = value.type as? MCFPPLiteralType
                ?: TypeCompositions.literalOrNull(value.type, value.constant)
            if (sourceLiteral?.typeId == target.typeId) CompilerValue.Typed(target.typeId, target.value) else null
        } else null
        if (preparation != null) {
            val proof = when {
                value.type.typeId == target.typeId -> value.constant
                literalTargetProof != null -> literalTargetProof
                value.type is MCFPPLiteralType && target.typeId == value.type.primitive.typeId && value.constant != null ->
                    CompilerValue.Typed(target.typeId, value.type.value)
                else -> top.mcfpp.mni.expand.SourceConstantFacts.compilerConvert(value.constant, value.type.typeId, target.typeId)
                    ?.let { CompilerValue.Typed(target.typeId, it) }
            }
            return value.copy(type = target, constant = proof, declaredTypeText = declaration ?: value.declaredTypeText)
        }
        val snapshot = when {
            value.type == target -> value.constant
            literalTargetProof != null -> literalTargetProof
            target == MCFPPBaseType.Any || target == MCFPPBaseType.Object ->
                value.constant?.let { CompilerValue.Typed(target.typeId, it) }
            value.type is MCFPPLiteralType && TypeRelations.isSubtype(value.type, target) ->
                value.constant?.let { CompilerValue.Typed(target.typeId, (it as? CompilerValue.Typed)?.payload ?: it) }
            target is MCFPPUnionType && target.types.any { value.type.isSubOf(it) } -> value.constant
            TypeCompositions.objectShape(value.type) != null && TypeCompositions.objectShape(target) != null &&
                TypeRelations.isSubtype(value.type, target) -> value.constant?.let {
                    CompilerValue.Typed(target.typeId, (it as? CompilerValue.Typed)?.payload ?: it)
                }
            target is MCFPPDataTemplateType && value.type is MCFPPDataTemplateType && value.type.isSubOf(target) -> value.constant
            target == MCFPPBaseType.Float && value.type == MCFPPBaseType.Int ->
                ((value.constant as? CompilerValue.Typed)?.payload as? CompilerValue.Integral)?.let {
                    CompilerValue.Typed(target.typeId, CompilerValue.FloatBits(it.value.toInt().toFloat().toRawBits()))
                }
            else -> null
        }
        return value.copy(type = target, constant = snapshot, declaredTypeText = declaration ?: value.declaredTypeText)
    }

    internal fun compoundLiteral(node: ParserRuleContext, expected: MCFPPType?): Bound =
        compoundLiteralImpl(node, expected)

    internal fun ambiguousObjectLiteral(syntax: Parser.InlineLambdaContext, expected: MCFPPType?): Bound =
        ambiguousObjectLiteralImpl(syntax, expected)

    internal fun lambdaEnvironment(): top.mcfpp.analysis.lambda.LambdaBinding.Environment =
        lambdaEnvironmentImpl()

    internal fun variable(name: String, site: ParserRuleContext? = null, ignoreStructured: Boolean = false): Bound {
        if (!ignoreStructured && site != null && StructuredBindings.isBound(site)) {
            val binding = StructuredBindings.name(site, declarationFunction)
            if (binding is StructuredNameBinding.Frame) contextDeclarations[binding.declaration]?.let { return it }
            if (preparation != null && binding is StructuredNameBinding.Frame)
                return preparedLocal(binding.declaration, site)
            if (binding is StructuredNameBinding.Type) return Bound(MCFPPConcreteType.Type,
                CompilerValue.Typed(MCFPPConcreteType.Type.typeId, CompilerValue.TypeValue(binding.type.typeId)),
                descriptors = mapOf(binding.type.typeId to binding.type))
            if (preparation != null) throw Failure("LIB_BODY_UNSUPPORTED: Pure bound value requires immutable declaration facts")
            if (literalDefaultsOnly) throw Failure("Default depends on a runtime declaration")
            val value = StructuredBindings.variable(site, function) ?: throw Failure("Bound name '$name' is not a value")
            val ordinaryParameter = binding is StructuredNameBinding.Frame &&
                StructuredBindings.frame(function).normalParams.any { it.identifier == binding.identifier }
            return Bound(value.type, if (captureValues || !ordinaryParameter) ConstantBinding.semanticSnapshot(value) else null,
                dependencies = if (name in readonly) setOf(name) else emptySet(),
                descriptors = StorageAccess.boundTypes(value))
        }
        preparation?.let { return it.variable(name, checkNotNull(site)) }
        if (literalDefaultsOnly && (name == "this" || name == "field" || name == "value" ||
                name in fields || values.containsKey(name) || lookupVariable(name) != null ||
                function.normalParams.any { it.identifier == name }))
            throw Failure("Default depends on a runtime declaration")
        values[name]?.let { return it }
        function.normalParams.firstOrNull { it.identifier == name }?.takeUnless { captureValues }?.let {
            val declaration = generateSequence(function.ast?.parent) { it.parent }.firstOrNull {
                it is Parser.TemplateConstructorDeclarationContext || it is Parser.FunctionDeclarationPartContext
            }
            val params = when (declaration) {
                is Parser.TemplateConstructorDeclarationContext -> declaration.normalParams()
                is Parser.FunctionDeclarationPartContext -> declaration.functionParams().normalParams()
                else -> null
            }
            val text = params?.parameterList()?.parameter()?.firstOrNull { it.Identifier()?.text == name }?.type()?.text
            return Bound(it.type, declaredTypeText = text ?: it.typeName, entityFacts = lookupVariable(name)?.let(::entityFacts))
        }
        if (name in readonly) lookupVariable(name)?.let { value ->
            return Bound(value.type, ConstantBinding.semanticSnapshot(value), setOf(name), descriptors = StorageAccess.boundTypes(value), entityFacts = entityFacts(value))
        }
        fields[name]?.let { return Bound(it, declaredTypeText = fieldDeclarationText(name)) }
        val value = lookupVariable(name)
        if (value != null) return Bound(value.type, ConstantBinding.semanticSnapshot(value),
            if (name in readonly) setOf(name) else emptySet(), descriptors = StorageAccess.boundTypes(value), entityFacts = entityFacts(value))
        GlobalScope.getObject(null, name)?.let { return Bound(it.getType()) }
        (lookupScope.getType(name) ?: GlobalScope.getTemplate(null, name)?.getType() ?: GlobalScope.getEnum(null, name)?.let { MCFPPEnumType(it) }
            ?: EntityTypes.named(name))?.let { type ->
            return Bound(MCFPPConcreteType.Type, CompilerValue.Typed(MCFPPConcreteType.Type.typeId,
                CompilerValue.TypeValue(type.typeId)), descriptors = mapOf(type.typeId to type))
        }
        throw Failure("Cannot bind declaration name '$name'")
    }

    internal fun entityFacts(value: Var<*>): top.mcfpp.lib.EntityFacts? {
        val borrow = top.mcfpp.core.lang.context.ContextBorrowing.payload(value)
        return when (borrow) {
            is top.mcfpp.core.lang.context.ContextBorrowPayload.Executor -> borrow.binding.facts
            is top.mcfpp.core.lang.context.ContextBorrowPayload.Context -> borrow.owner.executorFacts
            else -> (value as? top.mcfpp.core.lang.entity.EntityTargetAccess)?.entityFacts
                ?: (value as? top.mcfpp.core.lang.context.ExecutionContextVar)?.context?.executorFacts
        }
    }

    internal fun lookupVariable(name: String): Var<*>? {
        val (value, accessible) = when (val scope = lookupScope) {
            is top.mcfpp.model.scope.FunctionScope -> scope.getVar(name, function)
            is top.mcfpp.model.scope.CompoundDataScope -> {
                val value = scope.getVar(name)
                val property = scope.getProperty(name)
                val owner = property?.declaredParentTemplate ?: value?.declaredParentTemplate
                val access = property?.accessModifier ?: value?.accessModifier
                value to (owner == null || access == null || function.accessTo(owner) >= access)
            }
            else -> (scope as? top.mcfpp.model.scope.IScopeWithVar)?.getVar(name) to true
        }
        if (!accessible) throw Failure("Cannot access declaration name '$name'")
        return value
    }

    internal fun bind(node: ParseTree): Bound = bind(node, null)

    internal fun collectionPlan(receiver: MCFPPType, call: top.mcfpp.analysis.lambda.LambdaCollections.Call) =
        collectionPlanImpl(receiver, call)

    internal fun entityReadPlan(reference: MCFPPType, call: top.mcfpp.core.lang.entity.EntityReadCallbacks.Call): top.mcfpp.analysis.lambda.LambdaBinding.BoundLambda =
        entityReadPlanImpl(reference, call)

    /** Binds a controlled callback without creating a persistent function-value environment. */
    internal fun contextPlan(receiver: MCFPPType, call: ContextCallbacks.Call,
                             receiverFacts: top.mcfpp.lib.EntityFacts? = null): ContextCallbacks.Plan =
        contextPlanImpl(receiver, call, receiverFacts)

    internal fun withContextValues(extra: Map<String, Bound>, plans: MutableList<ContextCallbacks.Plan> = contextPlans,
                                  ambient: top.mcfpp.lib.EntityFacts? = ambientExecutorFacts,
                                  declarations: Map<DeclarationId, Bound> = emptyMap(),
                                  ambientType: MCFPPType = ambientContextType) =
        DeclarationBinding(declarationFunction, fields, values + extra, typeBindings, declarationScope,
            captureValues, literalDefaultsOnly, preparation, preparedCalls, plans, ambient, contextDeclarations + declarations, ambientType)

    internal fun type(context: Parser.TypeContext): MCFPPType =
        typeImpl(context)

    internal fun declaredType(type: MCFPPType): MCFPPType =
        declaredTypeImpl(type)

    /** Signature preparation never invokes an open replaceGenericParam implementation. */
    internal fun preparedDeclaredType(declared: MCFPPType, source: top.mcfpp.mni.api.SourceSpan,
                                      maxDepth: Int = 128): MCFPPType =
        preparedDeclaredTypeImpl(declared, source, maxDepth)

    internal fun nbtLiteral(value: Parser.NbtValueContext, expected: MCFPPType? = null): Bound =
        nbtLiteralImpl(value, expected)
}
