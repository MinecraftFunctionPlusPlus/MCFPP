package top.mcfpp.optimization.mir

/** Finds private functions whose retained references all discard the result. */
internal class MirUnusedReturns(private val program: LinkedMirProgram) {
    private val analysis = program.analysis
    private val ignored = mutableMapOf<String, Int>()

    init {
        for (body in program.bodies.values) for (statement in body)
            ignoredTarget(statement.op)?.let { ignored.merge(it, 1, Int::plus) }
    }

    fun ignoresAllResults(id: String): Boolean =
        !analysis.mayCallDynamically(id) && ignored[id].orZero() == analysis.functionReferenceCounts[id].orZero()

    fun strip(privateHelpers: Set<String>) {
        val pending = ArrayDeque(privateHelpers)
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (!ignoresAllResults(id)) continue
            val body = program.bodies[id] ?: continue
            val last = body.indexOfLast { it.isExecutable() }
            if (last < 0) continue
            val tail = body[last]
            val replacement = strip(tail.op)
            if (replacement == tail.op) continue
            program.replace(id, body.take(last) + listOfNotNull(replacement?.let { tail.copy(op = it) }) + body.drop(last + 1))
            ignoredTarget(replacement)?.let { target ->
                ignored.merge(target, 1, Int::plus)
                if (target in privateHelpers) pending.addLast(target)
            }
        }
    }

    private fun strip(op: MirInstruction): MirInstruction? = when (op) {
        is MirInstruction.Return -> null
        is MirInstruction.ReturnRun -> op.body.takeIf { it.hasSingleContext() } ?: op
        is MirInstruction.Call -> op.copy(returning = false)
        is MirInstruction.Tellraw -> op.copy(returning = false)
        is MirInstruction.Execute -> if (op.hasSingleContext()) strip(op.body)?.let { op.copy(body = it) }
            else op
        else -> op
    }

    private fun ignoredTarget(op: MirInstruction?): String? = when (op) {
        is MirInstruction.Call -> op.takeIf(MirReferenceCalls::plainCall)?.target?.let(StorageId::normalize)
        is MirInstruction.Execute -> if (op.clauses.any { it.observesCommandResult() }) null else ignoredTarget(op.body)
        else -> null
    }

    private fun ExecuteClause.observesCommandResult(): Boolean = this is ExecuteClause.StoreScore ||
        this is ExecuteClause.StoreNbt || this is ExecuteClause.OpaqueClause && tokens.firstOrNull() == "store"

    private fun MirInstruction.hasSingleContext(): Boolean = this !is MirInstruction.Execute ||
        clauses.all {
            when (it) {
                is ExecuteClause.As -> it.target == "@s" || !it.target.startsWith('@') && "$(" !in it.target
                is ExecuteClause.OpaqueClause -> when (it.tokens.firstOrNull()) {
                    "on" -> it.tokens.getOrNull(1) == "origin"
                    "if", "unless", "summon", "in", "align", "anchored", "store" -> true
                    else -> false
                }
                else -> true
            }
        } && body.hasSingleContext()

    private fun Int?.orZero() = this ?: 0
}

internal fun MirStatement.isExecutable() = op !is MirInstruction.Comment &&
    !(op is MirInstruction.Opaque && op.text.isBlank())
