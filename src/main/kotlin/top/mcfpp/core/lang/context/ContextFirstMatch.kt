package top.mcfpp.core.lang.context

import top.mcfpp.api.resources.MinecraftNames
import org.antlr.v4.runtime.tree.ParseTree
import org.antlr.v4.runtime.tree.TerminalNode
import top.mcfpp.Project
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageLayout
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.nbt.MCString
import top.mcfpp.lib.NBTPath
import top.mcfpp.lib.StorageSource
import top.mcfpp.mni.EntityInspectionData
import top.mcfpp.model.Member
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.optimization.PassIds

/** Sequential first-match traversal with a command filter for a proven entity query. */
internal object ContextFirstMatch {
    private val work get() = NBTPath(StorageSource(ContextRuntime.STORAGE)).memberIndex("first_matches")
    val predicateValue get() = work.intIndex(0).memberIndex("test").memberIndex("predicate")
    private val state get() = work.intIndex(0).toCommandPart()

    fun directCondition(predicate: ContextCallbacks.Predicate, child: ExecutionContext): Command? {
        if (Project.config.debugInfo || !Project.config.optimization.enabled(PassIds.CONTEXTS)) return null
        val statements = top.mcfpp.syntax.LambdaBodySyntax.statements(predicate.syntax.lambdaBody())
        val expression = if (statements.isEmpty()) predicate.binding.tailExpression
            else statements.singleOrNull()?.returnStatement()?.expression()
                ?.takeIf { predicate.binding.tailExpression == null }
        if (expression == null) return null
        val tokens = terminals(expression)
        val negative = tokens.firstOrNull() == "!"
        val query = if (negative) tokens.drop(1) else tokens
        val parameter = predicate.binding.parameters.single().name
        val signature = listOf(".", "hasTag", "(")
        val literal = when {
            query.size == 6 && query.take(4) == listOf("@s") + signature -> query[4]
            query.size == 8 && query.take(6) == listOf(parameter, ".", "executor") + signature -> query[6]
            else -> return null
        }
        if (query.last() != ")" || literal.length < 3 || literal.first() != '"' || literal.last() != '"') return null
        val tag = literal.substring(1, literal.lastIndex).takeIf(MinecraftNames::isSimpleName) ?: return null
        val executor = BoundExecutorVar(parameter, child.executor, ContextRuntime)
        val function = executor.getMemberFunction("hasTag", emptyList(), listOf(MCString(StringTag(tag))),
            Member.AccessModifier.PUBLIC).candidate as? NativeFunction ?: return null
        if (function.javaMethod.declaringClass != EntityInspectionData::class.java || function.javaMethod.name != "hasTag") return null
        return Command("${if (negative) "unless" else "if"} entity @s[tag=$tag]")
    }

    private fun terminals(expression: ParseTree): List<String> = buildList {
        fun visit(node: ParseTree) {
            if (node is TerminalNode) {
                if (node.symbol.type != P.NL) add(node.text)
            } else for (i in 0 until node.childCount) visit(node.getChild(i))
        }
        visit(expression)
    }

    fun emit(creator: Function, relation: Command, action: Function, predicate: Function?, guard: Command?): ScoreBool {
        val result = ScoreBool()
        val score = "${result.name} ${result.boolObject}"
        val (dispatch, _) = Commands.tempFunction("context_first", creator) { dispatcher ->
            if (guard != null) {
                val (matched, _) = Commands.tempFunction("context_match", dispatcher) { finish ->
                    Function.addCommand(Commands.function(action))
                    finish.recordCall(action)
                    Function.addCommand("return 1")
                }
                Function.addCommands(relation.build(guard).build("run return run").build(matched).buildMacroFunction())
                Function.addCommand("return 0")
            } else {
                sequential(dispatcher, relation, action, requireNotNull(predicate), score)
            }
        }
        Function.addCommand(Command("execute store result score $score run").build(dispatch))
        StorageAccess.publishBoolean(result, StorageLayout.Scoreboard(result.name, result.boolObject.toString()))
        return result
    }

    private fun sequential(dispatcher: Function, relation: Command, action: Function, predicate: Function, score: String) {
        val (evaluate, _) = Commands.tempFunction("context_first_branch", dispatcher) { branch ->
            Function.addCommand(Command("execute if data").build(state).build(".matched run return 0", false))
            Function.addCommand(Commands.function(predicate))
            branch.recordCall(predicate)
            val (matched, _) = Commands.tempFunction("context_match", branch) { finish ->
                // Mark the invocation before calling user code. Reentry gets its own list element.
                Function.addCommand(Command("data modify").build(state).build(".matched set value 1b", false))
                Function.addCommand(Commands.function(action))
                finish.recordCall(action)
            }
            Function.addCommand(Command("execute if data").build(state).build(".test{predicate:1b} run", false).build(matched))
        }
        Function.addCommand(Command("data modify").build(work.toCommandPart()).build("prepend value {test:{}}"))
        Function.addCommands(relation.build("run").build(evaluate).buildMacroFunction())
        Function.addCommand(Command("execute store success score $score if data").build(state).build(".matched", false))
        Function.addCommand(Command("data remove").build(state))
        Function.addCommand("return run scoreboard players get $score")
    }
}
