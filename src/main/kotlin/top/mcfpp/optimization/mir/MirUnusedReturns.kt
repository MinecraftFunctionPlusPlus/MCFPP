package top.mcfpp.optimization.mir

/** Finds functions whose retained references all discard the result. */
internal class MirUnusedReturns(private val program: LinkedMirProgram, externalEntries: Set<String> = emptySet()) {
    private val observed = mutableSetOf<String>()

    init {
        val analysis = program.analysis
        val known = mutableMapOf<String, Int>()
        val forwards = mutableMapOf<String, MutableSet<String>>()
        for ((id, body) in program.bodies) for (statement in body) {
            val targets = resultTargets(statement.op)
            for (target in targets) {
                known.merge(target, 1, Int::plus)
                if (statement.op.returns()) forwards.getOrPut(id, ::mutableSetOf).add(target)
            }
        }
        // A returning call transfers its result to its caller even when it exits early.
        // Propagate observation from tags, dynamic references, and execute result consumers.
        val pending = ArrayDeque(program.ids.filter {
            it in externalEntries || analysis.mayCallDynamically(it) || known[it] != analysis.functionReferenceCounts[it]
        })
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (observed.add(id)) pending.addAll(forwards[id].orEmpty())
        }
    }

    fun ignoresAllResults(id: String): Boolean = id !in observed

    fun strip(writable: Set<String>, preserveSuccess: Set<String> = emptySet()) {
        for (id in writable) {
            if (!ignoresAllResults(id)) continue
            val body = program.bodies[id] ?: continue
            val last = body.indexOfLast { it.isExecutable() }
            if (last < 0) continue
            val tail = body[last]
            val replacement = strip(tail.op, id in preserveSuccess)
            if (replacement == tail.op) continue
            program.replace(id, body.take(last) + listOfNotNull(replacement?.let { tail.copy(op = it) }) + body.drop(last + 1))
        }
    }

    private fun strip(op: MirInstruction, preserveSuccess: Boolean): MirInstruction? = when (op) {
        is MirInstruction.Return -> op.takeIf { preserveSuccess && it.value == 1 }
        is MirInstruction.ReturnRun -> op.body.takeIf { it.hasSingleContext() } ?: op
        is MirInstruction.Call -> if (resultTargets(op).isNotEmpty())
            op.copy(returning = false) else op
        is MirInstruction.Tellraw -> op.copy(returning = false)
        is MirInstruction.Execute -> if (op.hasSingleContext() && op.clauses.none { it.observesCommandResult() })
            strip(op.body, preserveSuccess)?.let { op.copy(body = it) }
            else op
        else -> op
    }

    private fun resultTargets(op: MirInstruction): Collection<String> = when (op) {
        is MirInstruction.Call -> op.macroTargets ?: if ("$(" !in op.target && !op.target.startsWith('#'))
            listOf(StorageId.normalize(op.target)) else emptyList()
        is MirInstruction.Execute -> if (op.clauses.any { it.observesCommandResult() }) emptyList() else resultTargets(op.body)
        is MirInstruction.ReturnRun -> resultTargets(op.body)
        else -> emptyList()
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

}

internal fun MirStatement.isExecutable() = op !is MirInstruction.Comment &&
    !(op is MirInstruction.Opaque && op.text.isBlank())
