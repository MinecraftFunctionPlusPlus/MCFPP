package top.mcfpp.optimization

import top.mcfpp.antlr.positionalArguments
import top.mcfpp.antlr.mixedArguments
import top.mcfpp.antlr.inlineLambda

import top.mcfpp.library.syntax.lookupName
import top.mcfpp.library.syntax.canonicalName
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.Token
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.IntegralLiteralSyntax
import top.mcfpp.analysis.PrimitiveEvaluation
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.lambda.LambdaCollections
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.library.syntax.ScalarTypeLiteral
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.ParameterMatcher
import top.mcfpp.model.function.TemplateFactory
import top.mcfpp.model.function.usesStandardCallBody
import top.mcfpp.model.property.SimpleAccessor
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.MCFPPImmutableListType
import top.mcfpp.type.MCFPPListType
import top.mcfpp.type.MCFPPObjectType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.TypeCompositions
import top.mcfpp.type.TypeId

/** Evaluate closed calls over owned lists and records, including data template factories. */
internal object ClosedCallEvaluator {
    fun fold(function: Function, arguments: Map<String, Var<*>>, receiver: DataTemplateObject?): Var<*>? {
        if (!OptimizationPipeline.canEvaluateConstantCalls() || !canEvaluate(function) || function.typedIR != null) return null
        if (receiver == null && function.ownerType != Function.Companion.OwnerType.NONE && function !is TemplateFactory) return null
        val result = Evaluation().invoke(function, arguments, receiver) ?: return null
        return StorageAccess.literal(function.returnType, preserveListElementTypes(function.returnType, result))
    }

    /** IR callers already have independent argument snapshots and need no temporary Var adapters. */
    fun foldKnown(function: Function, arguments: List<CompilerValue>): CompilerValue? {
        if (!canEvaluate(function) || function.typedIR != null || function.ownerType != Function.Companion.OwnerType.NONE ||
            function.normalParams.size != arguments.size
        ) return null
        return Evaluation().invokeKnown(function, arguments)?.let { preserveListElementTypes(function.returnType, it) }
    }

    private fun preserveListElementTypes(type: MCFPPType, value: CompilerValue): CompilerValue {
        val sequence = value as? CompilerValue.Sequence ?: return value
        val element = when (type) {
            is MCFPPListType -> type.generic.single()
            is MCFPPImmutableListType -> type.generic.single()
            else -> return value
        }
        return CompilerValue.Sequence(sequence.elements.map { CompilerValue.Typed(element.typeId, it) })
    }

    private fun canEvaluate(function: Function): Boolean =
        (function.usesStandardCallBody || function is TemplateFactory) && function.bodyCompiled && !function.bodyBeingCompiled &&
            function.backendValid != false && function.bodyHandle == null &&
            function.accessorField == null && function.contextParams.isEmpty()

    private object NotClosed : RuntimeException(null, null, false, false)
    private fun unsupported(): Nothing = throw NotClosed

    private class Evaluation {
        private var remaining = 4096
        private var depth = 0
        private var readOwnedValue = false
        private val templates = hashMapOf<TypeId, MCFPPDataTemplateType>()
        private val emittedCalls = java.util.IdentityHashMap<Function, Set<String>>()
        private lateinit var lexical: Function

        fun invoke(function: Function, arguments: Map<String, Var<*>>, receiver: DataTemplateObject?): CompilerValue? =
            invoke(function, receiver) { _, name, type -> snapshot(type, arguments[name] ?: unsupported()) }

        fun invokeKnown(function: Function, arguments: List<CompilerValue>): CompilerValue? =
            invoke(function, null) { index, _, type -> normalize(type, arguments[index]) }

        private fun invoke(
            function: Function, receiver: DataTemplateObject?, argument: (Int, String, MCFPPType) -> CompilerValue,
        ): CompilerValue? = try {
            val locals = linkedMapOf<String, CompilerValue>()
            for ((index, parameter) in function.normalParams.withIndex()) {
                locals[parameter.identifier] = argument(index, parameter.identifier, parameter.type)
            }
            receiver?.let { bindReceiver(function, snapshot(it.type, it), locals) }
            lexical = function
            val result = body(function, locals)
            if (function is TemplateFactory) factoryResult(function, result)
            else result.takeIf { readOwnedValue && matches(function.returnType, it) }
        } catch (_: NotClosed) {
            null
        } catch (_: DeclarationBinding.Failure) {
            null
        }

        private fun charge() {
            if (--remaining < 0) unsupported()
        }

        private fun body(function: Function, locals: MutableMap<String, CompilerValue>): CompilerValue {
            val syntax = function.bodyContext() ?: unsupported()
            return sequence(syntax.statement(), null, locals)
        }

        private fun snapshot(type: MCFPPType, value: Var<*>): CompilerValue {
            if (value.isError || value.symbol?.forceRuntime == true) unsupported()
            val snapshot = StorageAccess.snapshot(value) ?: unsupported()
            if (type !is MCFPPDataTemplateType) return normalize(type, snapshot)
            if (type != value.type && (type !is MCFPPObjectType || !value.type.isSubOf(type))) unsupported()
            val actual = StorageAccess.actualType(value)
            if (actual.typeId == type.typeId) return normalize(type, snapshot)
            // The producer may be a brace literal or a nominal template used through a field contract.
            if (actual !is MCFPPDataTemplateType || !supportsRecord(actual) ||
                (type !is MCFPPObjectType && actual !is MCFPPObjectType) || snapshot !is CompilerValue.Typed ||
                snapshot.type != actual.typeId || !StorageAccess.constantLayoutMatches(snapshot, type)) unsupported()
            return normalize(type, CompilerValue.Typed(type.typeId, snapshot.payload))
        }

        private fun supportsRecord(type: MCFPPDataTemplateType): Boolean =
            (type.javaClass == MCFPPDataTemplateType::class.java || type is MCFPPObjectType) &&
                !type.template.isEntityTemplate && type.hasRuntimeRepresentation

        private fun normalize(type: MCFPPType, value: CompilerValue): CompilerValue {
            if (type is MCFPPDataTemplateType) {
                charge()
                if (!supportsRecord(type) || value !is CompilerValue.Typed ||
                    value.type != type.typeId || value.payload !is CompilerValue.Record) unsupported()
                templates[type.typeId] = type
                return value
            }
            return normalize(value).takeIf { matches(type, it) } ?: unsupported()
        }

        private fun factoryResult(function: TemplateFactory, result: CompilerValue): CompilerValue {
            val type = function.returnType as? MCFPPDataTemplateType ?: unsupported()
            if (!supportsRecord(type) || function.actualCallBody || result !is CompilerValue.Record) unsupported()
            val declarations = type.instanceFields.associateBy { it.identifier }
            val fields = result.fields.mapValues { (name, value) ->
                charge()
                val field = declarations[name] ?: unsupported()
                when {
                    matches(field.type, value) -> CompilerValue.Typed(field.type.typeId, preserveListElementTypes(field.type, value))
                    value is CompilerValue.Typed && field.type is MCFPPDataTemplateType -> normalize(field.type, value)
                    else -> unsupported()
                }
            }
            val record = CompilerValue.Record(fields)
            if (!StorageAccess.constantLayoutMatches(record, type)) unsupported()
            return record
        }

        private fun normalize(value: CompilerValue): CompilerValue {
            charge()
            return when (value) {
                is CompilerValue.Typed -> normalize(value.payload)
                is CompilerValue.Sequence -> list(value.elements.map(::scalar))
                is CompilerValue.Text -> value
                else -> scalar(value)
            }
        }

        private fun scalar(value: CompilerValue): CompilerValue {
            charge()
            return when (value) {
                is CompilerValue.Typed -> scalar(value.payload)
                is CompilerValue.Bool -> value
                is CompilerValue.Integral -> value.takeIf { it.value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }
                    ?: unsupported()
                else -> unsupported()
            }
        }

        private fun matches(type: MCFPPType, value: CompilerValue): Boolean = when (type) {
            MCFPPBaseType.Int -> value is CompilerValue.Integral
            MCFPPBaseType.Bool -> value is CompilerValue.Bool
            MCFPPBaseType.String -> value is CompilerValue.Text
            is MCFPPListType -> matchesList(type.generic.single(), value)
            is MCFPPImmutableListType -> matchesList(type.generic.single(), value)
            else -> false
        }

        private fun matchesList(element: MCFPPType, value: CompilerValue): Boolean =
            element in setOf(MCFPPBaseType.Int, MCFPPBaseType.Bool) &&
                value is CompilerValue.Sequence && value.elements.all { matches(element, it) }

        private fun list(elements: List<CompilerValue>): CompilerValue.Sequence {
            val kind = elements.firstOrNull()?.let { it::class }
            if (elements.any { it::class != kind }) unsupported()
            return CompilerValue.Sequence(elements)
        }

        private fun sequence(
            statements: List<Parser.StatementContext>,
            tail: Parser.ExpressionContext?,
            locals: MutableMap<String, CompilerValue>,
        ): CompilerValue {
            for ((index, statement) in statements.withIndex()) {
                charge()
                val declaration = statement.fieldDeclaration()
                if (declaration != null) {
                    if (declaration.fieldModifier()?.let { it.CONST() == null } == true) unsupported()
                    val value = expression(declaration.expression() ?: unsupported(), locals)
                    val type = declaration.type()?.text
                    if (type != null && !matchesAnnotation(type, value)) unsupported()
                    locals[declaration.Identifier().canonicalName] = value
                    continue
                }
                val returned = statement.returnStatement()
                if (returned != null && index == statements.lastIndex && tail == null)
                    return expression(returned.expression() ?: unsupported(), locals)
                if (statement.SEMICOLON() == null) unsupported()
            }
            return expression(tail ?: unsupported(), locals)
        }

        private fun matchesAnnotation(type: String, value: CompilerValue): Boolean = when (type) {
            "int" -> matches(MCFPPBaseType.Int, value)
            "bool" -> matches(MCFPPBaseType.Bool, value)
            "string" -> matches(MCFPPBaseType.String, value)
            "list<int>", "ImmutableList<int>" -> matchesList(MCFPPBaseType.Int, value)
            "list<bool>", "ImmutableList<bool>" -> matchesList(MCFPPBaseType.Bool, value)
            else -> false
        }

        private fun expression(node: ParserRuleContext, locals: Map<String, CompilerValue>): CompilerValue {
            charge()
            if (++depth > 128) unsupported()
            return try {
                evaluateExpression(node, locals)
            } finally {
                depth--
            }
        }

        private fun evaluateExpression(node: ParserRuleContext, locals: Map<String, CompilerValue>): CompilerValue {
            if (node is Parser.UnaryExpressionContext || node is Parser.NbtValueContext) {
                val integer = IntegralLiteralSyntax.parse(node)
                if (integer is IntegralLiteralSyntax.Result.Value && integer.type == MCFPPBaseType.Int) return integer.value
            }
            return when (node) {
                is Parser.ExpressionContext -> node.lambdaCallExpression()?.let { collectionCall(it, locals) }
                    ?: expression(node.commonBinaryOperatorExpression(), locals)
                is Parser.CommonBinaryOperatorExpressionContext -> binary(node.conditionalOrExpression(), node.op, locals)
                is Parser.ConditionalOrExpressionContext -> binary(node.conditionalAndExpression(), node.op, locals)
                is Parser.ConditionalAndExpressionContext -> binary(node.equalityExpression(), node.op, locals)
                is Parser.EqualityExpressionContext -> binary(node.relationalExpression(), node.op, locals)
                is Parser.RelationalExpressionContext -> binary(node.elvisExpression(), node.op, locals)
                is Parser.ElvisExpressionContext -> coalesce(node, locals)
                is Parser.AdditiveExpressionContext -> binary(node.multiplicativeExpression(), node.op, locals)
                is Parser.MultiplicativeExpressionContext -> binary(node.castExpression(), node.op, locals)
                is Parser.CastExpressionContext -> if (node.type() == null) expression(node.unaryExpression(), locals) else unsupported()
                is Parser.UnaryExpressionContext -> node.rightVarExpression()?.let { expression(it.varWithSelector(), locals) }
                    ?: PrimitiveEvaluation.unary(node.start.text, expression(node.unaryExpression(), locals)) ?: unsupported()
                is Parser.VarWithSelectorContext -> node.selector().fold(primary(node.jvmAccessExpression(), locals)) { value, selector ->
                    applySelector(value, selector, locals)
                }
                is Parser.PrimaryContext -> if (node.THIS() != null) locals["this"] ?: unsupported()
                    else expression(node.value() ?: node.`var`() ?: unsupported(), locals)
                is Parser.VarContext -> node.bucketExpression()?.expression()?.let { expression(it, locals) }
                    ?: node.varWithSuffix()?.let { variable(it, locals) } ?: unsupported()
                is Parser.ValueContext -> node.LineString()?.let { string(it.text) }
                    ?: expression(node.nbtValue() ?: unsupported(), locals)
                is Parser.NbtValueContext -> when {
                    node.nbtBool() != null -> CompilerValue.Bool(node.nbtBool().TRUE() != null)
                    node.LineString() != null -> string(node.LineString().text)
                    node.nbtList() != null -> list(node.nbtList().expression().map { scalar(expression(it, locals)) })
                    node.nbtCompound() != null -> record(node.nbtCompound(), locals)
                    else -> unsupported()
                }
                else -> unsupported()
            }
        }

        private fun string(token: String): CompilerValue.Text {
            val value = runCatching { ScalarTypeLiteral.decodeString(token) }.getOrNull() ?: unsupported()
            return CompilerValue.Text(value)
        }

        private fun coalesce(node: Parser.ElvisExpressionContext, locals: Map<String, CompilerValue>): CompilerValue {
            var value = expression(node.additiveExpression(), locals)
            for (operand in node.elvisOperand()) {
                val fallback = operand.additiveExpression() ?: unsupported()
                if (value !== CompilerValue.NullValue) break
                value = expression(fallback, locals)
            }
            return value
        }

        private fun record(node: Parser.NbtCompoundContext, locals: Map<String, CompilerValue>): CompilerValue.Record {
            val fields = linkedMapOf<String, CompilerValue>()
            for (pair in node.nbtKeyValuePair()) {
                charge()
                val key = top.mcfpp.analysis.TemplateLiteralSupport.unquoteKey(pair.key.text)
                val value = pair.expression()?.let { expression(it, locals) } ?: locals[key] ?: unsupported()
                if (fields.put(key, value) != null) unsupported()
            }
            return CompilerValue.Record(fields)
        }

        private fun binary(nodes: List<ParserRuleContext>, operators: List<Token>, locals: Map<String, CompilerValue>): CompilerValue {
            var result = expression(nodes.first(), locals)
            for ((index, operation) in operators.withIndex()) {
                // The evaluator has no implicit conversions or user-defined operators.
                result = PrimitiveEvaluation.binary(operation.text, result, expression(nodes[index + 1], locals))
                    ?: unsupported()
            }
            return result
        }

        private fun variable(node: Parser.VarWithSuffixContext, locals: Map<String, CompilerValue>): CompilerValue {
            var value = locals[node.Identifier().canonicalName] ?: unsupported()
            for (suffix in node.identifierSuffix()) {
                val list = (value as? CompilerValue.Sequence)?.elements ?: unsupported()
                val index = (expression(suffix.expression() ?: unsupported(), locals) as? CompilerValue.Integral)
                    ?.value?.toInt() ?: unsupported()
                value = list.getOrNull(if (index < 0) list.size + index else index) ?: unsupported()
                readOwnedValue = true
            }
            return value
        }

        private fun primary(node: Parser.JvmAccessExpressionContext, locals: Map<String, CompilerValue>): CompilerValue {
            val target = node.propertyOperator()
            if (target.propertyOperatorExpression().isNotEmpty()) unsupported()
            return expression(target.primary(), locals)
        }

        private fun collectionCall(node: Parser.LambdaCallExpressionContext, locals: Map<String, CompilerValue>): CompilerValue {
            var value = primary(node.jvmAccessExpression() ?: unsupported(), locals)
            val trailing = node.inlineLambda()
            val owner = node.selector().indexOfLast { it.start.tokenIndex < trailing.start.tokenIndex }
            if (owner < 0) unsupported()
            for ((index, selector) in node.selector().withIndex())
                value = applySelector(value, selector, locals, trailing.takeIf { index == owner })
            return value
        }

        private fun applySelector(
            receiver: CompilerValue, selector: Parser.SelectorContext, locals: Map<String, CompilerValue>,
            trailing: Parser.InlineLambdaContext? = null,
        ): CompilerValue {
            charge()
            if (selector.SAFE_DOT() != null || selector.EXCL().isNotEmpty()) unsupported()
            if (receiver is CompilerValue.Typed && receiver.payload is CompilerValue.Record) {
                if (trailing != null || selector.inlineLambda() != null) unsupported()
                return templateMember(receiver, selector.`var`() ?: unsupported(), locals)
            }
            val values = (receiver as? CompilerValue.Sequence)?.elements ?: unsupported()
            val call = LambdaCollections.selector(selector, trailing) ?: unsupported()
            if (call.readonly) unsupported()
            readOwnedValue = true
            if (call.name == "sum" && call.arguments.isEmpty()) {
                return values.fold(CompilerValue.Integral(0)) { acc, value ->
                    charge()
                    PrimitiveEvaluation.binary("+", acc, value) as? CompilerValue.Integral ?: unsupported()
                }
            }
            val count = if (call.name == "fold") 2 else 1
            if (call.arguments.size != count) unsupported()
            val syntax = call.arguments.last().let {
                top.mcfpp.syntax.ExpressionShape.inlineLambda(it)
            } ?: unsupported()
            val body = syntax.lambdaBody() ?: unsupported()
            val parameters = syntax.lambdaParameterList()?.lambdaParameter()
            val names = parameters?.map { it.Identifier().canonicalName } ?: listOf("it")
            fun evaluate(vararg inputs: CompilerValue): CompilerValue {
                charge()
                if (names.size != inputs.size) unsupported()
                val frame = locals.toMutableMap()
                names.forEachIndexed { index, name ->
                    val type = parameters?.get(index)?.type()?.text
                    if (type != null && !matchesAnnotation(type, inputs[index])) unsupported()
                    frame[name] = inputs[index]
                }
                return scalar(sequence(top.mcfpp.syntax.LambdaBodySyntax.statements(body), top.mcfpp.syntax.LambdaBodySyntax.tail(body), frame))
            }
            return when (call.name) {
                "map" -> list(values.map { evaluate(it) })
                "mapIndexed" -> list(values.mapIndexed { index, item ->
                    evaluate(CompilerValue.Integral(index.toLong()), item)
                })
                "filter", "filterNot" -> list(values.filter {
                    val selected = (evaluate(it) as? CompilerValue.Bool)?.value ?: unsupported()
                    selected == (call.name == "filter")
                })
                "fold" -> values.fold(scalar(expression(call.arguments.first(), locals))) { acc, item ->
                    evaluate(acc, item).takeIf { it::class == acc::class } ?: unsupported()
                }
                else -> unsupported()
            }
        }

        private fun bindReceiver(function: Function, receiver: CompilerValue, locals: MutableMap<String, CompilerValue>) {
            val type = (receiver as? CompilerValue.Typed)?.let { templates[it.type] } ?: unsupported()
            // The method body binds this to its declaration owner. A derived receiver view
            // can require different field identities or dispatch and uses ordinary lowering.
            if (function.ownerType != Function.Companion.OwnerType.TEMPLATE || function.isStatic || function.actualCallBody ||
                function.isEntityMember || function.owner !== type.template) unsupported()
            locals["this"] = receiver
        }

        private fun templateMember(
            receiver: CompilerValue.Typed, member: Parser.VarContext, locals: Map<String, CompilerValue>,
        ): CompilerValue {
            val type = templates[receiver.type] ?: unsupported()
            val scope = (if (type is MCFPPObjectType) type.templateForRuntime() else type.template).scope
            val variable = member.varWithSuffix()
            if (variable != null) {
                if (variable.identifierSuffix().isNotEmpty()) unsupported()
                val name = variable.Identifier().canonicalName
                val field = scope.getVar(name) ?: unsupported()
                val property = scope.getProperty(name) ?: unsupported()
                if (field.isStatic || field.isEntityMember || property.accessor !is SimpleAccessor ||
                    lexical.accessTo(property.declaredParentTemplate ?: type.template) < property.accessModifier) unsupported()
                readOwnedValue = true
                val value = (receiver.payload as CompilerValue.Record).fields[name]
                    ?: return if (field.nullable) CompilerValue.NullValue else unsupported()
                return normalize(field.type, value)
            }

            val call = member.functionCall() ?: unsupported()
            val arguments = call.arguments()
            if (arguments.readOnlyArgs() != null || arguments.normalArgs().mixedArguments() != null) unsupported()
            val values = arguments.normalArgs().positionalArguments().orEmpty().map { expression(it, locals) }
            val types = values.map(::memberArgumentType)
            val name = call.namespaceID().lookupName
            val candidates = scope.getFunctionCandidates(name, lexical).filterNot { it.isEntityMember }
            // Replaying a body with closed arguments loses the source's constant provenance.
            if (candidates.any { candidate -> candidate.normalParams.any { TypeCompositions.hasLiteralConstraint(it.type) } })
                unsupported()
            val selected = ParameterMatcher.selectDeclaredTypes(candidates, name, emptyList(), types, receiver = type)
                as? ParameterMatcher.TypeSelection.Selected ?: unsupported()
            val target = selected.function
            if (!canEvaluate(target) || target.namespaceID.toString() !in callsFrom(lexical) || target.normalParams.map { it.type } != types ||
                lexical.accessTo(type.template) < target.accessModifier) unsupported()
            val frame = target.normalParams.mapIndexed { index, parameter -> parameter.identifier to values[index] }.toMap().toMutableMap()
            bindReceiver(target, receiver, frame)
            val previous = lexical
            lexical = target
            val result = try { body(target, frame) } finally { lexical = previous }
            return result.takeIf { matches(target.returnType, it) } ?: unsupported()
        }

        private fun callsFrom(function: Function): Set<String> = emittedCalls.getOrPut(function) {
            function.commands.mapNotNullTo(hashSetOf()) { command ->
                charge()
                (top.mcfpp.optimization.mir.MirCodec.parse(command.toString()).op as?
                    top.mcfpp.optimization.mir.MirInstruction.Call)?.target
            }
        }

        private fun memberArgumentType(value: CompilerValue): MCFPPType = when (value) {
            is CompilerValue.Bool -> MCFPPBaseType.Bool
            is CompilerValue.Integral -> MCFPPBaseType.Int
            is CompilerValue.Text -> MCFPPBaseType.String
            is CompilerValue.Typed -> templates[value.type] ?: unsupported()
            else -> unsupported()
        }
    }
}
