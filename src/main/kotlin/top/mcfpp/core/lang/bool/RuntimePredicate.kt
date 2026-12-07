package top.mcfpp.core.lang.bool

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageLayout
import top.mcfpp.command.Command
import top.mcfpp.model.function.Function

/** A condition can feed execute directly or become an owned boolean value. */
internal abstract class RuntimePredicate : ScoreBool() {
    private var score: ScoreBool? = null

    abstract fun prefix(): Command

    fun materializePredicate(): ScoreBool = score ?: ScoreBool().also { result ->
        Function.addCommand("scoreboard players set ${result.name} ${result.boolObject} 0")
        Function.addCommands(prefix().build("run scoreboard players set ${result.name} ${result.boolObject} 1")
            .buildMacroFunction())
        StorageAccess.publishBoolean(result, StorageLayout.Scoreboard(result.name, result.boolObject.toString()))
        score = result
    }

    override fun toScoreBool(replace: Boolean) = materializePredicate()
}

internal class DirectConditionBool private constructor(private val test: String, private val positive: Boolean) : RuntimePredicate() {
    constructor(condition: String) : this(condition.substringAfter(' '), condition.startsWith("if "))

    override fun prefix() = Command("execute ${if (positive) "if" else "unless"} $test")
    override fun toCommandPart() = materializePredicate().toCommandPart()
    override fun negation() = DirectConditionBool(test, !positive)
    override fun clone() = DirectConditionBool(test, positive)
}
