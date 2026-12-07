package top.mcfpp.analysis

import top.mcfpp.antlr.fieldName

import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import top.mcfpp.antlr.mcfppLexer
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.model.function.*
import top.mcfpp.type.*
import top.mcfpp.analysis.DeclarationBinding.Failure

internal fun DeclarationBinding.typeImpl(context: Parser.TypeContext): MCFPPType {
    StructuredBindings.type(context, declarationFunction, if (preparation == null) null else { declaration ->
        val value = preparedLocal(declaration, context)
        val payload = (value.constant as? CompilerValue.Typed)?.payload ?: value.constant
        (payload as? CompilerValue.TypeValue)?.let { value.descriptors[it.id] }
    })?.let { return preparation?.exportType(it, context, bindingSpan(context)) ?: it }
    // The shared syntax context owns template admission and its session's canonical queue.
    val pureContext: DeclarationPreparationContext? = preparation
    if (pureContext != null) return pureContext.exportType(TypeSyntaxResolver.resolve(context, pureContext.syntax())
        ?: unsupported(context, "Unknown declaration type '${context.text}'"), context)
    val syntax = object : LegacyTypeSyntaxContext(lookupScope, function) {
        override fun known(body: Parser.TypeBodyContext): MCFPPType? =
            typeBindings[body.text] ?: super.known(body)

        override fun invalid(site: ParserRuleContext, message: String): MCFPPType? = throw Failure(message)

        override fun specialize(head: top.mcfpp.model.compound.GenericDataTemplate,
                                arguments: List<Parser.ExpressionContext>, site: Parser.TypeBodyContext): MCFPPType? {
            // Bare legacy generic names retain their existing empty-argument preparation.
            if (site.readOnlyArgs() == null) return super.specialize(head, arguments, site)
            return head.compile(arguments.mapIndexed { index, argument ->
                readonly(argument, head.readOnlyParams.getOrNull(index)?.type)
            }.map(::closedValue))?.getType()
                ?: throw Failure("Cannot bind readonly type arguments for '${head.identifier}'")
        }
    }
    return TypeSyntaxResolver.resolve(context, syntax)
        ?: throw Failure("Invalid declaration type '${context.text}'")
}

internal fun DeclarationBinding.declaredTypeImpl(type: MCFPPType): MCFPPType {
    val readonlyFacts = values.mapNotNull { (name, value) -> value.constant?.let {
        name to ClosedReadonlyBinding(value.type, it, value.descriptors)
    } }.toMap()
    declarationFunction?.let { owner ->
        SpecializationPolicy.structuredType(owner, type, readonlyFacts)?.let { return it }
    }
    return when (type) {
    is UnresolvedType -> {
        val handle = function.bodyHandle
        if (handle != null) {
            val bindings = handle.repository.body(handle).bindings as? StructuredSessionBindings
            bindings?.dependentType(type, function)
                ?: throw Failure("LIB_TYPE_UNSUPPORTED: Imported dependent type has no structural session binding")
        } else type(Parser(CommonTokenStream(mcfppLexer(CharStreams.fromString(type.originalTypeString)))).type())
    }
    else -> if (preparation == null) SpecializationPolicy.bind(type, typeBindings) else type
    }
}

internal fun DeclarationBinding.preparedDeclaredTypeImpl(declared: MCFPPType, source: top.mcfpp.mni.api.SourceSpan,
                                  maxDepth: Int = 128): MCFPPType {
    val context = checkNotNull(preparation) { "Prepared types require a pure declaration context" }
    val active = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MCFPPType, Boolean>())
    fun reject(message: String): Nothing = throw PreparationFactFailure(PreparationFactCode.UNPREPARED_TYPE, source, message)
    fun syntax(text: String): MCFPPType {
        val body = sourceTypeBody(text) ?: throw PreparationFactFailure(PreparationFactCode.UNKNOWN_NAME,
            source, "Invalid declared type syntax '$text'")
        return try {
            context.preparedType(TypeSyntaxResolver.resolve(body.parent as Parser.TypeContext, context.syntax(source))
                ?: reject("Type requires prepared declaration facts"), body, source)
        } catch (failure: PreparationFactFailure) {
            throw PreparationFactFailure(failure.code, source, failure.message.orEmpty(), failure.completion)
        } catch (failure: TypeSyntaxFailure) {
            reject(failure.message.orEmpty())
        }
    }
    fun visit(value: MCFPPType, depth: Int): MCFPPType {
        if (depth > maxDepth || !active.add(value)) reject("Declared type exceeds the preparation depth or contains a cycle")
        try {
            // Check exact shapes before accessing open type properties or generic collections.
            return when (value.javaClass) {
                UnresolvedType::class.java -> visit(syntax((value as UnresolvedType).originalTypeString), depth + 1)
                MCFPPGenericParamType::class.java -> visit(syntax((value as MCFPPGenericParamType).identifier), depth + 1)
                MCFPPListType::class.java -> MCFPPListType(visit((value as MCFPPListType).generic.single(), depth + 1))
                MCFPPImmutableListType::class.java -> MCFPPImmutableListType(visit((value as MCFPPImmutableListType).generic.single(), depth + 1))
                MCFPPCompoundType::class.java -> MCFPPCompoundType(visit((value as MCFPPCompoundType).generic.single(), depth + 1))
                MCFPPDictType::class.java -> MCFPPDictType(visit((value as MCFPPDictType).generic.single(), depth + 1))
                MCFPPMapType::class.java -> MCFPPMapType(visit((value as MCFPPMapType).generic.single(), depth + 1))
                MCFPPUnionType::class.java -> MCFPPUnionType(*(value as MCFPPUnionType).types.map { visit(it, depth + 1) }.toTypedArray())
                MCFPPObjectType::class.java -> MCFPPObjectType((value as MCFPPObjectType).fields.map { field ->
                    ObjectFieldContract(field.name, visit(field.type, depth + 1), field.optional, field.kind, field.origins,
                        field.readable, field.writable)
                })
                MCFPPLiteralType::class.java -> (value as MCFPPLiteralType).let {
                    MCFPPLiteralType(visit(it.primitive, depth + 1), it.value)
                }
                MCFPPIntersectionType::class.java -> TypeCompositions.intersection(*(value as MCFPPIntersectionType)
                    .components.map { visit(it, depth + 1) }.toTypedArray())
                MCFPPNeverType::class.java -> MCFPPNeverType
                MCFPPEntityType::class.java -> (value as MCFPPEntityType).let { selector ->
                    MCFPPEntityType(selector.limit, selector.types?.let {
                        java.util.Collections.unmodifiableList(ArrayList(it))
                    }, selector.isName)
                }
                else -> {
                    // The accepted leaf classes and template/alias boundary are owned by H02.
                    val site = Parser(CommonTokenStream(mcfppLexer(CharStreams.fromString("int")))).type()
                    context.preparedType(value, site, source)
                }
            }
        } finally { active.remove(value) }
    }
    return visit(declared, 0)
}

internal fun DeclarationBinding.dependencies(node: ParseTree): Set<String> = if (node.childCount == 0) {
    if (node.text in readonly) setOf(node.text) else emptySet()
} else (0 until node.childCount).flatMap { dependencies(node.getChild(it)) }.toSet()

internal fun DeclarationBinding.fieldDeclarationText(name: String): String? {
    val origin = (template as? top.mcfpp.model.compound.CompiledGenericDataTemplate)?.originTemplate ?: return null
    return origin.ctx.templateMemberDeclaration().firstNotNullOfOrNull {
        it.templateMember().templateFieldDeclaration()?.takeIf { field -> field.fieldName == name }
            ?.templateType()?.singleTemplateFieldType()?.type()?.text
    }
}
