package top.mcfpp.antlr

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.ValueState
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.core.lang.Var
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPNBTType

/** Several arms can initialize one runtime NBT slot and pass it to the same continuation. */
internal object BranchContinuation {
    fun sharedSlot(branch: Parser.IfStatementContext, function: Function): Var<*>? {
        val fallback = branch.elseStatement()?.block()?.singleStatement()?.returnStatement() ?: return null
        if (fallback.expression() != null || branch.elseIfStatement().isEmpty()) return null
        val target = branch.block().assignmentTarget() ?: return null
        if (branch.elseIfStatement().any { it.block().assignmentTarget() != target }) return null
        val variable = function.scope.getVar(target) ?: return null
        if (variable.type != MCFPPNBTType.NBT || variable.nullable || variable.isConst || variable.isStatic) return null
        val symbol = variable.symbol ?: return null
        // An uninitialized local can have a declaration identity before it has any storage facts.
        val binding = variable.storageBinding ?: StorageAccess.declare(variable, symbol)
        return variable.takeIf { binding.place == binding.data.root &&
            binding.data.facts.read(binding.place)?.state == ValueState.UNINITIALIZED
        }
    }

    private fun Parser.BlockContext.singleStatement(): Parser.StatementContext? =
        statement() ?: curlBlock()?.statement()?.singleOrNull()

    private fun Parser.BlockContext.assignmentTarget(): String? {
        val assignment = singleStatement()?.statementExpression() ?: return null
        if (assignment.assignmentOperator()?.ASSIGNMENT() == null) return null
        val path = assignment.varWithSelector() ?: return null
        return BranchNarrowing.bareVariable(path)?.Identifier()?.text
    }
}
