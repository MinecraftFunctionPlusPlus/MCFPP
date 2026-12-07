package top.mcfpp.type

/** Shape compatibility affects the warning for `as`, never ordinary subtyping. */
object ReinterpretationCompatibility {
    sealed interface Result {
        object Compatible : Result
        data class Unproven(val reason: String) : Result
    }

    private val query = TypeRelationQuery(LiveTypeRelationModel)

    fun check(source: MCFPPType, target: MCFPPType): Result = query.reinterpretation(source, target)
}
