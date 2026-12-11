package top.mcfpp.library.compiler

import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.library.format.*
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.compound.*
import top.mcfpp.core.lang.Var
import top.mcfpp.type.*
import top.mcfpp.model.annotation.Annotation
import java.lang.reflect.Method

/** Source arenas retain declaration-time syntax; author bindings never depend on a consumer's imports. */
internal class LibraryCapture(selection: OwnedLibrarySelection) : CompoundCaptureBindings {
    private val captureState = LibraryCaptureState(selection, this)

    internal fun releaseSourceAdapters() {
        captureState.compounds.close()
        captureState.ownedCodecs?.close()
    }

    fun capture(): LibraryModel = captureState.captureLibrary()
    override fun environment(function: Function): EnvironmentId = captureState.captureEnvironment(function)
    override fun receiver(function: Function): MCFPPType? = captureState.captureReceiver(function)
    override fun key(function: Function): DeclarationKey? = captureState.captureKey(function)
    override fun declarationName(function: Function): String = captureState.captureDeclarationName(function)
    override fun origin(function: Function): AnonymousOrigin? = captureState.captureOrigin(function)
    override fun declarationOwner(function: Function): DeclarationId = captureState.captureDeclarationOwner(function)
    override fun source(function: Function): FunctionSourceSignature? = captureState.captureSource(function)
    override fun preparedBody(function: Function): Statement.Block? = captureState.capturePreparedBody(function)
    override fun reserveParameter(owner: DeclarationId, parameter: FunctionParam, readonly: Boolean, index: Int): DeclarationId =
        captureState.captureReserveParameter(owner, parameter, readonly, index)
    override fun publishParameter(id: DeclarationId, parameter: FunctionParam, readonly: Boolean, index: Int) =
        captureState.capturePublishParameter(id, parameter, readonly, index)
    override fun <T> inFunction(function: Function, owner: DeclarationId, environment: EnvironmentId, action: () -> T): T =
        captureState.captureInFunction(function, owner, environment, action)
    override fun scope(site: ParserRuleContext): ScopeId = captureState.captureScope(site)
    override fun <T> withScope(site: ParserRuleContext, owner: DeclarationId?, action: (ScopeId) -> T): T =
        captureState.captureWithScope(site, owner, action)
    override fun publishLocal(declaration: DeclarationId, name: String, site: ParserRuleContext) =
        captureState.capturePublishLocal(declaration, name, site)
    override fun reserveLocal(site: Parser.FieldDeclarationContext): DeclarationId =
        captureState.captureReserveLocal(site)
    override fun completeLocal(declaration: DeclarationId, facts: LocalDeclarationFacts) =
        captureState.captureCompleteLocal(declaration, facts)
    override fun name(name: String, namespace: String?, role: NameRole, site: ParserRuleContext): NameUse =
        captureState.captureName(name, namespace, role, site)
    override fun destination(name: String, site: Parser.TryStoreStatementContext) =
        captureState.captureDestination(name, site)
    override fun memberCandidates(receiver: Expression, name: String, site: ParserRuleContext): List<DeclarationReference>? =
        captureState.captureMemberCandidates(receiver, name, site)
    override fun builtinType(key: String, site: ParserRuleContext): TypeRef = captureState.captureBuiltinType(key, site)
    override fun resolvedType(site: ParserRuleContext): TypeRef? = captureState.captureResolvedType(site)
    override fun namedLiteralType(site: Parser.TypeBodyContext): TypeSyntax.Literal? {
        val type = captureState.resolveSourceType(site) as? MCFPPLiteralType ?: return null
        if (type.primitive !is MCFPPEnumType) return null
        val primitive = captureState.typeIdentity(type.primitive.typeId)
        captureState.actualTypes[primitive] = type.primitive
        return TypeSyntax.Literal(scope(site), primitive, constant(type.value, emptyMap()))
    }
    override fun readonlyTypeArgument(site: Parser.TypeBodyContext, argument: Parser.ExpressionContext, index: Int): Parser.TypeContext? =
        captureState.readonlyLiteralArgument(captureState.current, site, argument, index)
    override fun type(value: MCFPPType, owner: DeclarationId, declaredSyntax: NodeRef?): TypeRef =
        captureState.captureType(value, owner, declaredSyntax)
    override fun internConstant(value: ConstantValue, site: ParserRuleContext): ConstantRef =
        captureState.captureInternConstant(value, site)
    override fun constant(original: CompilerValue, types: Map<TypeId, MCFPPType>): ConstantRef =
        captureState.captureConstant(original, types)
    override fun callableConstant(target: Function, type: TypeRef): ConstantRef {
        val code = captureState.intern(ConstantValue.FunctionValue(reference(target), emptyList(), type))
        return captureState.intern(ConstantValue.Typed(type, code))
    }
    override fun storeNode(owner: DeclarationId, node: TypeSyntax): NodeRef = captureState.captureStoreNode(owner, node)
    override fun storeBody(body: SyntaxBodySource): BodyId = captureState.captureStoreBody(body)
    override fun storeExpressionNode(owner: DeclarationId, node: Expression): NodeRef =
        captureState.captureStoreExpressionNode(owner, node)
    override fun reserveIterationVariable(site: Parser.ForeachStatementContext, iterable: Expression): DeclarationId =
        captureState.captureReserveIterationVariable(site, iterable)
    override fun executePathPart(site: Parser.VarContext, capture: StatementBridge): Expression =
        captureState.captureExecutePathPart(site, capture)
    override fun reserveLambda(site: Parser.InlineLambdaContext): LambdaAllocation =
        captureState.captureReserveLambda(site)
    override fun completeLambdaParameters(allocation: LambdaAllocation, parameters: List<LambdaParameterSyntax>, explicit: Boolean) =
        captureState.captureCompleteLambdaParameters(allocation, parameters, explicit)
    override fun completeLambda(allocation: LambdaAllocation, body: LambdaBodyCapture) =
        captureState.captureCompleteLambda(allocation, body)
    override fun receiverCapture(owner: DeclarationReference): DeclarationReference? =
        captureState.captureReceiverCapture(owner)
    override fun declarationCapture(reference: DeclarationReference): DeclarationReference? =
        captureState.captureDeclarationCapture(reference)
    override fun anonymousType(site: Parser.AnonymousTemplateTypeContext, capture: ExpressionBridge): DeclarationId =
        captureState.captureAnonymousType(site, capture)
    override fun templateMember(site: Parser.TemplateMemberDeclarationContext, capture: StatementBridge): TemplateMember =
        captureState.captureTemplateMember(site, capture)
    override fun annotationConstruction(site: Parser.AnnotationContext, capture: StatementBridge): TemplateMember.AnnotationConstruction? =
        captureState.captureAnnotationConstruction(site, capture)
    override fun annotation(owner: DeclarationId, annotation: Annotation): AnnotationId =
        captureState.captureAnnotation(owner, annotation)
    override fun annotations(function: Function): List<Annotation> = portableFunctionAnnotations(function)
    override fun nativeProvider(method: Method): PackageKey? = captureState.captureNativeProvider(method)
    override fun id(value: Any, owner: DeclarationId?): DeclarationId = captureState.captureId(value, owner)
    override fun reference(value: Any): DeclarationReference = captureState.captureReference(value)
    override fun compoundKey(value: Any): DeclarationKey? = captureState.captureCompoundKey(value)
    override fun compoundOrigin(value: Any): AnonymousOrigin? = captureState.captureCompoundOrigin(value)
    override fun compoundOwner(value: Any): DeclarationId? = captureState.captureCompoundOwner(value)
    override fun compoundName(value: Any, name: String): String = captureState.captureCompoundName(value, name)
    override fun compoundEnvironment(value: Any): EnvironmentId = captureState.captureCompoundEnvironment(value)
    override fun compoundAnnotations(value: Any): List<Annotation> = captureState.captureCompoundAnnotations(value)
    override fun identity(value: TypeId): TypeRef = captureState.captureIdentity(value)
    override fun dependentType(owner: DeclarationId, syntax: NodeRef): TypeRef =
        captureState.captureDependentType(owner, syntax)
    override fun declarationContext(value: DataTemplate): ParserRuleContext? =
        captureState.captureDeclarationContext(value)
    override fun inheritedFields(value: DataTemplate): List<SourceInheritedField> =
        captureState.captureInheritedFields(value)
    override fun sourceFunction(value: Function): Function = captureState.captureSourceFunction(value)
    override fun inheritedSlot(owner: CompoundData, field: Var<*>): DeclarationReference =
        captureState.captureInheritedSlot(owner, field)
    override fun preparedParents(value: DataTemplate): List<ParentRecord>? = captureState.capturePreparedParents(value)
    override fun <T> inCompound(value: DataTemplate, owner: DeclarationId, action: () -> T): T =
        captureState.captureInCompound(value, owner, action)
    override fun storeTemplate(owner: DeclarationId, node: TemplateBody) =
        captureState.captureStoreTemplate(owner, node)
    override fun owner(site: ParserRuleContext): DeclarationReference = captureState.captureOwner(site)
}
