package top.mcfpp.antlr

import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.analysis.ConstantBinding
import top.mcfpp.analysis.ControlFlowNarrowing
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.analysis.Place
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageConversions
import top.mcfpp.analysis.StructuredBindings
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.core.lang.Var
import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.mni.expand.MacroCallPipeline
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.FunctionTypePredicate
import top.mcfpp.type.MCFPPEnumType
import top.mcfpp.type.MCFPPLiteralType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.TypeCompositions

/** Source guards and the lexical read facts used by the statement emitter. */
internal object BranchNarrowing {
    private val current: Scope?
        get() = CompilationSession.currentState.branchNarrowing?.takeIf { it.owner === Function.currBaseFunction }
    val hasFacts: Boolean get() = current?.let { it.facts.isNotEmpty() || it.conditionWrites != null } == true

    fun <T> inScope(action: () -> T): T {
        if (current != null) return action()
        val state = CompilationSession.currentState
        val previous = state.branchNarrowing
        state.branchNarrowing = Scope(Function.currBaseFunction)
        return try { action() } finally { state.branchNarrowing = previous }
    }

    internal class Scope(val owner: Function) {
        var facts: Map<Place, MCFPPType> = emptyMap()
        var conditionWrites: MutableSet<Place>? = null
        var predicates: MutableMap<Parser.FunctionCallContext, ControlFlowNarrowing.Facts<Place>>? = null
        val joins = arrayListOf<Join>()
    }

    internal class Join(val first: Parser.StatementContext, var entry: Map<Place, MCFPPType>)

    fun readType(value: Var<*>): MCFPPType? = value.storageBinding?.place?.let { current?.facts?.get(it) }

    fun read(value: Var<*>): Var<*> {
        val read = StorageAccess.read(value)
        val type = readType(value) ?: return read
        return if (read.type == type) read else StorageConversions.view(read, type, diagnose = false)
    }

    fun invalidate(value: Var<*>) { value.storageBinding?.place?.let(::invalidate) }

    fun invalidate(place: Place) {
        val scope = current ?: return
        scope.conditionWrites?.add(place)
        if (scope.facts.isNotEmpty()) scope.facts = scope.facts.filterKeys { !it.overlaps(place) }
    }

    fun beforeStatement(statement: Parser.StatementContext) {
        val scope = current ?: return
        for (join in scope.joins.asReversed()) {
            if (join.first === statement) scope.facts = join.entry.filterKeys(scope.facts::containsKey)
        }
    }

    fun invalidateLoop(loop: ParseTree) {
        val scope = current ?: return
        scope.facts = scope.facts - mutatedPlaces(loop, scope.facts.keys)
    }

    class Paths(syntax: Parser.IfStatementContext, following: Parser.StatementContext?) {
        private val scope = current
        private val entry = scope?.facts.orEmpty()
        private var next = entry
        private val fallthroughs = (listOf(syntax.block()) + syntax.elseIfStatement().map { it.block() } +
            listOf(syntax.elseStatement()?.block())).filter { it == null || !definitelyExits(it) }
        private val join = following?.takeIf { fallthroughs.size > 1 }?.let {
            Join(it, surviving(entry))
        }
        private var seenFallthrough = false

        init { if (join != null) scope?.joins?.add(join) }

        fun <T> split(predicate: ParseTree?, block: Parser.BlockContext, emit: () -> T): T {
            val scope = scope ?: return emit()
            val impacted = hashSetOf<Place>()
            val previous = scope.conditionWrites
            val predicates = hashMapOf<Parser.FunctionCallContext, ControlFlowNarrowing.Facts<Place>>()
            val previousPredicates = scope.predicates
            scope.conditionWrites = impacted
            scope.predicates = predicates
            val result = try { emit() } finally {
                scope.conditionWrites = previous
                scope.predicates = previousPredicates
            }
            previous?.addAll(impacted)
            if (predicate == null) return result
            val assumed = condition(predicate, { predicates[it] ?: ControlFlowNarrowing.Facts() }, ::compare).representable()
            val before = scope.facts
            fun unaffected(facts: Map<Place, MCFPPType>) = facts.filterKeys { place -> impacted.none(place::overlaps) }
            next = before + unaffected(assumed.whenFalse)
            scope.facts = before + unaffected(assumed.whenTrue)
            if (join != null && !seenFallthrough) {
                if (block in fallthroughs) seenFallthrough = true
                else join.entry = surviving(next)
            }
            return result
        }

        private fun surviving(facts: Map<Place, MCFPPType>): Map<Place, MCFPPType> =
            facts - fallthroughs.filterNotNull().flatMap { mutatedPlaces(it, facts.keys) }.toSet()

        fun next() { scope?.facts = next }

        fun resume() { scope?.facts = join?.entry ?: entry }

        fun close() {
            scope?.facts = entry
            if (join != null) scope?.joins?.remove(join)
        }
    }

    private fun compare(left: ParseTree, right: ParseTree, equality: Boolean): ControlFlowNarrowing.Facts<Place> {
        val function = Function.currFunction
        val binding = DeclarationBinding(function, emptyMap(), captureValues = true)
        fun facts(subject: ParseTree, target: ParseTree): ControlFlowNarrowing.Facts<Place> {
            val variable = bareVariable(subject)?.let { liveVariable(it, function) }?.takeUnless { it.nullable }
                ?: return ControlFlowNarrowing.Facts()
            val location = variable.storageBinding ?: return ControlFlowNarrowing.Facts()
            val type = readType(variable) ?: variable.type
            val operand = target as? ParserRuleContext ?: return ControlFlowNarrowing.Facts()
            val literal = try {
                val bound = binding.syntax(operand, TypeCompositions.runtimeBase(type) as? MCFPPEnumType)
                bound.type as? MCFPPLiteralType ?: bound.literalConstant?.let { ConstantBinding.literalType(bound.type, it) }
            } catch (_: DeclarationBinding.Failure) { null }
            return if (literal == null) ControlFlowNarrowing.Facts()
            else ControlFlowNarrowing.comparison(location.place, type, literal, equality, top.mcfpp.command.FloatProviders.enabled)
        }
        val first = facts(left, right)
        val second = facts(right, left)
        return ControlFlowNarrowing.Facts(first.whenTrue + second.whenTrue, first.whenFalse + second.whenFalse)
    }

    private fun liveVariable(syntax: Parser.VarWithSuffixContext, function: Function): Var<*>? =
        if (StructuredBindings.isBound(syntax)) StructuredBindings.variable(syntax, function)
        else function.scope.getVar(syntax.Identifier().canonicalName, function).takeIf { it.accessible }?.candidate

    fun recordPredicate(site: Parser.FunctionCallContext, predicate: FunctionTypePredicate) {
        val predicates = current?.predicates ?: return
        val subject = predicateSubject(site, predicate.parameter) ?: return
        val value = liveVariable(subject, Function.currFunction)?.takeUnless { it.nullable } ?: return
        val place = value.storageBinding?.place ?: return
        predicates[site] = ControlFlowNarrowing.typePredicate(place, readType(value) ?: value.type, predicate.target)
    }

    val recordsPredicates: Boolean get() = current?.predicates != null

    fun predicateSubject(site: Parser.FunctionCallContext, index: Int): Parser.VarWithSuffixContext? {
        val arguments = site.arguments()?.normalArgs() ?: return null
        val expressions = arguments.expressionList()?.expression()
            ?: arguments.callArgumentList()?.callArgument().orEmpty().filter { it.ASSIGNMENT() == null }.map { it.expression() }
        return expressions.getOrNull(index)?.let(::bareVariable)
    }

    private fun mutatedPlaces(syntax: ParseTree, places: Set<Place>): Set<Place> {
        if (places.isEmpty()) return emptySet()
        val visible = StorageAccess.visibleValues(Function.currFunction.scope).mapNotNull { variable ->
            variable.storageBinding?.place?.takeIf { it in places }?.let { variable.identifier to it }
        }.toMap()
        return mutations(syntax, visible.keys).mapTo(hashSetOf()) { visible.getValue(it) }
    }

    private fun referenceArguments(call: Parser.FunctionCallContext): Collection<Parser.ExpressionContext> {
        val positions = MacroCallPipeline.internalReferences(call)
        if (positions.isEmpty()) return emptyList()
        val normal = call.arguments()?.normalArgs() ?: return emptyList()
        val arguments = normal.expressionList()?.expression() ?: normal.callArgumentList()?.callArgument()
            .orEmpty().map { it.expression() }
        return positions.mapNotNull { arguments.getOrNull(it) }
    }

    fun mutations(
        syntax: ParseTree,
        candidates: Set<String>,
        referenceArguments: (Parser.FunctionCallContext) -> Collection<Parser.ExpressionContext> = ::referenceArguments,
    ): Set<String> {
        if (candidates.isEmpty()) return emptySet()
        val result = hashSetOf<String>()
        fun recordTarget(target: ParseTree, visible: Set<String>) {
            val selection = target as? Parser.VarWithSelectorContext
                ?: (target as? ParserRuleContext)?.let { singleExpression<Parser.VarWithSelectorContext>(it) }
            val name = selection?.jvmAccessExpression()?.propertyOperator()?.primary()?.`var`()
                ?.varWithSuffix()?.Identifier()?.canonicalName
            if (name != null && name in visible) result.add(name)
        }
        walkLexicalScope(syntax, candidates) { node, visible ->
            when (node) {
                is Parser.StatementExpressionContext -> node.varWithSelector()?.let { recordTarget(it, visible) }
                is Parser.TryStoreStatementContext -> node.Identifier()?.canonicalName?.takeIf { it in visible }?.let(result::add)
                is Parser.FunctionCallContext -> referenceArguments(node).forEach { recordTarget(it, visible) }
            }
        }
        return result
    }

    /** Count unshadowed lexical references to [name] within [syntax]. */
    fun countUnshadowedReads(syntax: ParseTree, name: String): Int {
        var count = 0
        walkLexicalScope(syntax, setOf(name)) { node, visible ->
            if (name !in visible) return@walkLexicalScope
            when (node) {
                is Parser.VarWithSuffixContext -> {
                    val varNode = node.parent as? Parser.VarContext
                    if (varNode?.parent is Parser.PrimaryContext && node.Identifier().canonicalName == name) count++
                }
                is Parser.TryStoreStatementContext -> if (node.Identifier()?.canonicalName == name) count++
            }
        }
        return count
    }

    private fun walkLexicalScope(
        syntax: ParseTree,
        candidates: Set<String>,
        onNode: (ParserRuleContext, Set<String>) -> Unit,
    ) {
        fun scan(node: ParseTree, visible: Set<String>) {
            if (visible.isEmpty()) return
            when (node) {
                is Parser.CurlBlockContext -> {
                    var locals = visible - blockParameterNames(node)
                    for (child in rules(node)) {
                        scan(child, locals)
                        if (child is Parser.StatementContext) {
                            child.fieldDeclaration()?.let { locals = locals - it.Identifier().canonicalName }
                        }
                    }
                }
                is Parser.LambdaBodyContext -> {
                    var locals = visible
                    for (child in rules(node)) {
                        scan(child, locals)
                        if (child is Parser.StatementContext) {
                            child.fieldDeclaration()?.let { locals = locals - it.Identifier().canonicalName }
                        }
                    }
                }
                is Parser.ForeachStatementContext -> {
                    scan(node.expression(), visible)
                    scan(node.block(), visible - node.Identifier().canonicalName)
                }
                is Parser.InlineLambdaContext -> scan(
                    node.lambdaBody(),
                    visible - node.lambdaParameterList()?.lambdaParameter()
                        .orEmpty().map { it.Identifier().canonicalName }.toSet(),
                )
                else -> {
                    if (node is ParserRuleContext) onNode(node, visible)
                    for (child in rules(node)) scan(child, visible)
                }
            }
        }
        scan(syntax, candidates)
    }

    private fun blockParameterNames(block: Parser.CurlBlockContext): Set<String> {
        val owner = block.parent as? ParserRuleContext ?: return emptySet()
        val header = owner.getRuleContext(Parser.FunctionDeclarationPartContext::class.java, 0) ?: owner
        val parameters = header.getRuleContext(Parser.FunctionParamsContext::class.java, 0)
        val normal = parameters?.normalParams() ?: header.getRuleContext(Parser.NormalParamsContext::class.java, 0)
        val context = header.getRuleContext(Parser.ContextParametersContext::class.java, 0)
            ?: owner.getRuleContext(Parser.ContextParametersContext::class.java, 0)
        return buildSet {
            normal?.parameterList()?.parameter()?.mapNotNullTo(this) { it.Identifier()?.canonicalName }
            parameters?.readOnlyParams()?.readOnlyParameterList()?.readOnlyParameter()
                ?.mapNotNullTo(this) { it.Identifier()?.canonicalName }
            context?.contextParameter()?.mapNotNullTo(this) { it.Identifier()?.canonicalName }
        }
    }

    fun definitelyExits(block: Parser.BlockContext): Boolean =
        (block.curlBlock()?.statement() ?: listOfNotNull(block.statement())).any { statement ->
            statement.returnStatement() != null || statement.controlStatement() != null ||
                statement.ifStatement()?.let { nested ->
                    nested.elseStatement()?.let { definitelyExits(it.block()) } == true && definitelyExits(nested.block()) &&
                        nested.elseIfStatement().all { definitelyExits(it.block()) }
                } == true
        }

    private fun rules(node: ParseTree) = (0 until node.childCount).map(node::getChild).filterIsInstance<ParserRuleContext>()

    fun bareVariable(syntax: ParseTree): Parser.VarWithSuffixContext? {
        var node = syntax
        while (node !is Parser.VarWithSuffixContext) {
            if (node is Parser.UnaryExpressionContext && node.rightVarExpression() == null ||
                node is Parser.VarWithSelectorContext && node.selector().isNotEmpty()) return null
            node = rules(node).singleOrNull() ?: return null
        }
        return node.takeIf { it.identifierSuffix().isEmpty() }
    }

    fun <K> condition(syntax: ParseTree, predicate: (Parser.FunctionCallContext) -> ControlFlowNarrowing.Facts<K>,
                      comparison: (ParseTree, ParseTree, Boolean) -> ControlFlowNarrowing.Facts<K>): ControlFlowNarrowing.Facts<K> {
        fun visit(node: ParseTree): ControlFlowNarrowing.Facts<K> = when (node) {
            is Parser.FunctionCallContext -> predicate(node)
            is Parser.ConditionalOrExpressionContext -> node.conditionalAndExpression().map(::visit)
                .reduceOrNull { a, b -> a.or(b) } ?: ControlFlowNarrowing.Facts()
            is Parser.ConditionalAndExpressionContext -> node.equalityExpression().map(::visit)
                .reduceOrNull { a, b -> a.and(b) } ?: ControlFlowNarrowing.Facts()
            is Parser.EqualityExpressionContext -> when (node.op.singleOrNull()?.text) {
                "==" -> comparison(node.relationalExpression(0), node.relationalExpression(1), true)
                "!=" -> comparison(node.relationalExpression(0), node.relationalExpression(1), false)
                else -> rules(node).singleOrNull()?.let(::visit) ?: ControlFlowNarrowing.Facts()
            }
            is Parser.UnaryExpressionContext -> if (node.EXCL() != null) visit(node.unaryExpression()).negated()
                else node.rightVarExpression()?.let(::visit) ?: ControlFlowNarrowing.Facts()
            is Parser.VarWithSelectorContext -> if (node.selector().isEmpty()) visit(node.jvmAccessExpression())
                else node.selector().last().takeIf { it.dot?.type == Parser.DOT && it.inlineLambda() == null }
                    ?.`var`()?.functionCall()?.let(predicate) ?: ControlFlowNarrowing.Facts()
            is Parser.ConditionExpressionContext, is Parser.ExpressionContext, is Parser.CommonBinaryOperatorExpressionContext,
            is Parser.RelationalExpressionContext, is Parser.ElvisExpressionContext, is Parser.AdditiveExpressionContext,
            is Parser.MultiplicativeExpressionContext, is Parser.CastExpressionContext, is Parser.RightVarExpressionContext,
            is Parser.JvmAccessExpressionContext, is Parser.PropertyOperatorContext,
            is Parser.PrimaryContext, is Parser.VarContext, is Parser.BucketExpressionContext ->
                rules(node).singleOrNull()?.let(::visit) ?: ControlFlowNarrowing.Facts()
            else -> ControlFlowNarrowing.Facts()
        }
        return visit(syntax)
    }
}
