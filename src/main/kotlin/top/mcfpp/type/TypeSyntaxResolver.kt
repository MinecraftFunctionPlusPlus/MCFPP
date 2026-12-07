package top.mcfpp.type

import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.library.syntax.canonicalLocalName
import org.antlr.v4.runtime.BaseErrorListener
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.RecognitionException
import org.antlr.v4.runtime.Recognizer
import org.antlr.v4.runtime.Token
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.antlr.EnumEvaluation
import top.mcfpp.antlr.MCFPPFieldVisitor
import top.mcfpp.antlr.MCFPPReadonlyExprVisitor
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.library.syntax.ConstantValue
import top.mcfpp.library.syntax.ScalarTypeLiteral
import top.mcfpp.mni.api.SourceSpan
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.GenericDataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.model.scope.IScopeWithType
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TextTranslator
import top.mcfpp.util.TextTranslator.translate

/** The walker owns syntax; the context owns lookup and declaration preparation policy. */
internal abstract class TypeSyntaxContext {
    open fun known(body: Parser.TypeBodyContext): MCFPPType? = null
    abstract fun named(namespace: String?, identifier: String, site: Parser.TypeBodyContext): MCFPPType?

    protected fun enumMember(site: Parser.TypeBodyContext, qualifier: (String) -> MCFPPType?): MCFPPType? {
        val path = site.className() ?: return null
        val name = path.nestedClassName().singleOrNull()?.Identifier()?.canonicalName ?: return null
        val type = qualifier(path.classWithoutNamespace().Identifier().canonicalName) as? MCFPPEnumType ?: return null
        return when {
            site.readOnlyArgs() != null -> invalid(site, "Enum member types do not accept readonly arguments")
            !EnumEvaluation.current.declaresMember(type.enum, name) ->
                invalid(site, "Unknown enum member '${type.enum.identifier}.$name'")
            else -> MCFPPLiteralType(type, CompilerValue.Text(name))
        }
    }

    open fun specialize(head: GenericDataTemplate, arguments: List<Parser.ExpressionContext>,
                        site: Parser.TypeBodyContext): MCFPPType? =
        throw TypeSyntaxFailure(site, "Generic type application requires prepared declaration facts")

    open fun finishNamed(type: MCFPPType, site: Parser.TypeBodyContext): MCFPPType? {
        // Reading a generic wrapper's template property can resolve and compile it.
        if (type is MCFPPDataTemplateType || site.readOnlyArgs() != null)
            throw TypeSyntaxFailure(site, "Template types require prepared declaration facts")
        return type
    }

    open fun intersect(types: List<MCFPPType>, site: Parser.UnionTemplateTypeContext): MCFPPType? =
        throw TypeSyntaxFailure(site, "Template intersections require prepared declaration facts")

    open fun anonymous(site: Parser.AnonymousTemplateTypeContext): MCFPPType? =
        throw TypeSyntaxFailure(site, "Anonymous template types require declaration preparation")

    open fun invalid(site: ParserRuleContext, message: String): MCFPPType? =
        throw TypeSyntaxFailure(site, message)
}

internal class TypeSyntaxFailure(site: ParserRuleContext, message: String) : RuntimeException(message) {
    val source: SourceSpan = site.let {
        val first = it.start
        val last = it.stop ?: first
        val start = first.startIndex.coerceAtLeast(0)
        val end = (last.stopIndex + 1).coerceAtLeast(start)
        val text = last.text.orEmpty()
        val lines = text.split('\n')
        SourceSpan(first.tokenSource?.sourceName?.takeIf(String::isNotBlank) ?: "<type>", start, end,
            first.line.coerceAtLeast(1), first.charPositionInLine + 1,
            last.line.coerceAtLeast(first.line) + lines.size - 1,
            if (lines.size == 1) last.charPositionInLine + text.length + 1 else lines.last().length + 1)
    }
}

internal object TypeSyntaxResolver {
    fun parseSyntax(text: String): Parser.TypeContext? {
        var invalid = false
        val errors = object : BaseErrorListener() {
            override fun syntaxError(recognizer: Recognizer<*, *>?, offendingSymbol: Any?, line: Int,
                                     charPositionInLine: Int, msg: String?, e: RecognitionException?) {
                invalid = true
            }
        }
        val lexer = mcfppLexer(CharStreams.fromString(text)).apply {
            removeErrorListeners()
            addErrorListener(errors)
        }
        val tokens = CommonTokenStream(lexer)
        val parser = Parser(tokens).apply { removeErrorListeners() }
        val parsed = parser.type()
        return parsed.takeIf { tokens.LA(1) == Token.EOF && !invalid && parser.numberOfSyntaxErrors == 0 }
    }

    fun resolve(type: Parser.TypeContext, context: TypeSyntaxContext): MCFPPType? = resolve(type.typeBody(), context)

    private fun resolve(body: Parser.TypeBodyContext, context: TypeSyntaxContext): MCFPPType? {
        context.known(body)?.let { return it }
        body.literalType()?.let { literal ->
            val scalar = try {
                ScalarTypeLiteral.parse(literal)
            } catch (failure: IllegalArgumentException) {
                return context.invalid(literal, failure.message ?: "Invalid literal type '${literal.text}'")
            }
            val primitive = checkNotNull(MCFPPType.cachedSyntaxType(scalar.primitiveKey))
            val value = when (val constant = scalar.constant) {
                is ConstantValue.Integral -> CompilerValue.Integral(constant.value)
                is ConstantValue.FloatBits -> CompilerValue.FloatBits(constant.bits)
                is ConstantValue.DoubleBits -> CompilerValue.DoubleBits(constant.bits)
                is ConstantValue.Bool -> CompilerValue.Bool(constant.value)
                is ConstantValue.Text -> CompilerValue.Text(constant.value)
                else -> error("Unexpected scalar literal payload: $constant")
            }
            return MCFPPLiteralType(primitive, value)
        }
        body.normalType()?.let { normal ->
            val builtin = when {
                normal.OBJECT() != null -> MCFPPBaseType.Object
                normal.INT() != null -> MCFPPBaseType.Int
                normal.ENTITY() != null -> MCFPPEntityType.NormalSelector
                normal.BOOL() != null -> MCFPPBaseType.Bool
                normal.BYTE() != null -> MCFPPNBTType.Byte
                normal.SHORT() != null -> MCFPPNBTType.Short
                normal.LONG() != null -> MCFPPNBTType.Long
                normal.FLOAT() != null -> MCFPPBaseType.Float
                normal.DOUBLE() != null -> MCFPPNBTType.Double
                normal.STRING() != null -> MCFPPBaseType.String
                normal.JTEXT() != null -> MCFPPBaseType.JsonText
                normal.NBT() != null -> MCFPPNBTType.NBT
                normal.TYPE() != null -> MCFPPConcreteType.Type
                normal.ANY() != null -> MCFPPBaseType.Any
                normal.BYTEARRAY() != null -> MCFPPNBTType.ByteArray
                normal.INTARRAY() != null -> MCFPPNBTType.IntArray
                normal.LONGARRAY() != null -> MCFPPNBTType.LongArray
                else -> null
            }
            if (builtin != null) return builtin
        }
        body.functionType()?.let { syntax ->
            val parameters = syntax.type().map { parameter ->
                resolve(parameter, context)
                    ?: context.invalid(parameter, TextTranslator.INVALID_TYPE_ERROR.translate(parameter.text))
                    ?: MCFPPBaseType.Any
            }
            val declaredResult = syntax.functionReturnType()
            val result = when {
                declaredResult == null -> MCFPPPrivateType.Void
                declaredResult.VOID() != null -> MCFPPPrivateType.Void
                else -> {
                    val resultSyntax = declaredResult.type()
                    resolve(resultSyntax, context)
                        ?: context.invalid(resultSyntax, TextTranslator.INVALID_TYPE_ERROR.translate(resultSyntax.text))
                        ?: MCFPPBaseType.Any
                }
            }
            val contexts = syntax.contextTypeParameters()?.type().orEmpty().map {
                resolve(it, context) ?: return context.invalid(it, "Unknown context type '${it.text}'")
            }
            if (contexts.any { it !is top.mcfpp.core.lang.context.MCFPPExecutionContextType })
                return context.invalid(syntax, "Function contexts require named Context types")
            return MCFPPFunctionType(parameters, result, contexts = contexts)
        }
        body.VecType()?.let {
            val vector = MCFPPVectorType.fromSpelling(it.text)
                ?: return context.invalid(body, "Vector dimension must be a positive int")
            if (vector.floating && !top.mcfpp.command.FloatProviders.enabled)
                return context.invalid(body, "Floating point vectors require Minecraft 26.3 or later")
            return vector
        }
        if (body.LIST() != null || body.IMMUTABLE_LIST() != null || body.DICT() != null || body.MAP() != null) {
            val element = body.type()?.let {
                resolve(it, context) ?: context.invalid(it, TextTranslator.INVALID_TYPE_ERROR.translate(it.text))
                    ?: MCFPPBaseType.Any
            } ?: MCFPPPrivateType.Wildcard
            return when {
                body.LIST() != null -> MCFPPListType(element)
                body.IMMUTABLE_LIST() != null -> MCFPPImmutableListType(element)
                body.DICT() != null -> MCFPPDictType(element)
                else -> MCFPPMapType(element)
            }
        }
        body.unionTemplateType()?.let { union ->
            val alternatives = arrayListOf<MCFPPType>()
            for (syntax in union.type()) {
                val type = resolve(syntax, context)
                    ?: context.invalid(syntax, TextTranslator.INVALID_TYPE_ERROR.translate(syntax.text))
                    ?: MCFPPBaseType.Any
                alternatives.add(type)
            }
            return context.intersect(alternatives, union)
        }
        body.unionType()?.let { union ->
            val alternatives = arrayListOf<MCFPPType>()
            for (syntax in union.type()) {
                val type = resolve(syntax, context)
                    ?: return context.invalid(syntax, TextTranslator.INVALID_TYPE_ERROR.translate(syntax.text))
                alternatives.add(type)
            }
            return if (top.mcfpp.Project.shouldDeferTypeCompositions) TypeCompositions.deferUnion(alternatives)
                else TypeCompositions.union(alternatives)
        }
        body.literalObjectType()?.let { objectSyntax ->
            val fields = linkedMapOf<String, ObjectFieldContract>()
            for (field in objectSyntax.literalObjectTypeField()) {
                val name = field.Identifier().canonicalName
                if (name in fields) return context.invalid(field, "Duplicate field '$name' in object type")
                val type = resolve(field.type(), context) ?: return context.invalid(field, "Unknown field type '${field.type().text}'")
                fields[name] = ObjectFieldContract(name, type)
            }
            return MCFPPObjectType(fields.values)
        }
        body.anonymousTemplateType()?.let { return context.anonymous(it) }
        val className = body.className()
        val namespace = className?.namespacePath()?.text
        val identifier = className?.canonicalLocalName ?: body.Identifier()?.canonicalName ?: body.text
        if (namespace == null && identifier == "ScoreRef") {
            if (body.readOnlyArgs() != null) return context.invalid(body, "ScoreRef does not accept type arguments")
            return MCFPPScoreRefType
        }
        if (namespace == null && identifier in setOf("NBTRef", "NBTView", "EntityRef")) {
            val arguments = body.readOnlyArgs()?.expressionList()?.expression().orEmpty()
            if (arguments.size != 1) return context.invalid(body, "$identifier requires exactly one type argument")
            val expression = arguments.single()
            fun originalType(node: org.antlr.v4.runtime.tree.ParseTree): Parser.TypeContext? {
                if (node is Parser.TypeContext && node.text == expression.text) return node
                for (index in 0 until node.childCount) originalType(node.getChild(index))?.let { return it }
                return null
            }
            // Primitive/nested type values already have original type syntax. A named type
            // may parse as an identifier expression, so only that ambiguity needs reparsing.
            val argument = originalType(expression) ?: parseSyntax(expression.text)
                ?: return context.invalid(body, "$identifier requires a type argument")
            val stored = resolve(argument, context) ?: return context.invalid(body, "Unknown $identifier type argument")
            if (identifier == "EntityRef") {
                if (stored is MCFPPGenericParamType) return MCFPPEntityRefType(stored)
                val entity = stored as? MCFPPDataTemplateType
                entity?.tryResolve()
                if (entity?.template?.isEntityTemplate != true)
                    return context.invalid(body, "EntityRef requires an entity template type")
                return MCFPPEntityRefType(entity)
            }
            return try { if (identifier == "NBTView") MCFPPNBTViewType(stored) else MCFPPNBTRefType(stored) } catch (failure: IllegalArgumentException) {
                context.invalid(body, failure.message ?: "NBTRef requires a runtime storage type")
            }
        }
        val type = context.named(namespace, identifier, body)
            ?: return null
        return context.finishNamed(type, body)
    }
}

/** Actual legacy adapter. Preparation contexts never inherit its execution policy implicitly. */
internal open class LegacyTypeSyntaxContext(
    private val scope: IScopeWithType,
    private val caller: Function? = null
) : TypeSyntaxContext() {
    override fun known(body: Parser.TypeBodyContext): MCFPPType? = MCFPPType.cachedSyntaxType(body.text)

    override fun named(namespace: String?, identifier: String, site: Parser.TypeBodyContext): MCFPPType? {
        fun lookup(name: String): MCFPPType? {
            if (namespace == null && scope.containType(name)) return scope.getType(name)
            val template = GlobalScope.getTemplate(namespace, name)
                ?: (GlobalScope.getObject(namespace, name) as? DataTemplate)
            return template?.getType() ?: GlobalScope.getEnum(namespace, name)?.getType()
        }
        return lookup(identifier) ?: enumMember(site, ::lookup)
    }

    override fun specialize(head: GenericDataTemplate, arguments: List<Parser.ExpressionContext>,
                            site: Parser.TypeBodyContext): MCFPPType? {
        val values = arrayListOf<Var<*>>()
        for ((index, syntax) in arguments.withIndex()) {
            val value = MCFPPReadonlyExprVisitor(lookupTypeScope = scope, lexicalCaller = caller,
                expectedType = head.readOnlyParams.getOrNull(index)?.type).visit(syntax) ?: return null
            if (value.isError || value is UnknownVar) return null
            values.add(value)
        }
        return head.compile(values)?.getType()
    }

    override fun finishNamed(type: MCFPPType, site: Parser.TypeBodyContext): MCFPPType? {
        val template = (type as? MCFPPDataTemplateType)?.template
        if (template is GenericDataTemplate)
            return specialize(template, site.readOnlyArgs()?.expressionList()?.expression().orEmpty(), site)
        if (template != null && site.readOnlyArgs() != null)
            return invalid(site, "Ordinary template '${template.identifier}' does not accept readonly arguments")
        return type
    }

    override fun intersect(types: List<MCFPPType>, site: Parser.UnionTemplateTypeContext): MCFPPType {
        types.forEach { it.tryResolve() }
        return if (top.mcfpp.Project.shouldDeferTypeCompositions) TypeCompositions.deferIntersection(types)
            else TypeCompositions.intersection(types)
    }

    override fun anonymous(site: Parser.AnonymousTemplateTypeContext): MCFPPType =
        (MCFPPFieldVisitor().visitAnonymousTemplateType(site) as DataTemplate).getType()

    override fun invalid(site: ParserRuleContext, message: String): MCFPPType? {
        LogProcessor.error(message)
        return null
    }
}
