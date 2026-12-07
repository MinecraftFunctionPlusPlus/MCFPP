package top.mcfpp.optimization.mir

import top.mcfpp.core.lang.context.ContextComponents
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope

/** Provenance survives the release of lexical context borrows after compilation. */
internal data class ContextRegionInfo(
    val body: String,
    val parent: ContextComponents,
    val child: ContextComponents,
    val capturesValues: Boolean,
    val localReturn: Boolean,
)

internal object MirContextRegionFusion {
    private val setup = setOf(
        "data modify storage mcfpp:context frames prepend value {}",
        "data remove storage mcfpp:context frames[0]",
    ).mapTo(hashSetOf()) { MirCodec.parse(it).op }

    fun run(functions: List<Function>, program: LinkedMirProgram, frames: Boolean) {
        val regions = functions.mapNotNull { f -> f.contextRegion?.let { f.namespaceID.toString() to it } }.toMap()
        if (regions.isEmpty()) return
        val contextObserved = program.analysis.frameObservers("mcfpp:context") { it in setup }
        val systemIndependent = program.analysis.frameIndependentCalls()
        val planned = program.bodies.mapValues { (id, body) ->
            val region = regions[id]
            if (!frames || region == null) body else body.filterNot {
                id !in contextObserved && it.op in setup ||
                    id in systemIndependent && !region.capturesValues && it.op is MirInstruction.Frame
            }
        }
        val output = linkedMapOf<String, List<MirStatement>>()
        val active = hashSetOf<String>()
        lateinit var optimize: (String) -> List<MirStatement>
        fun fuse(op: MirInstruction, macro: Boolean = false, forked: Boolean = false): MirInstruction = when (op) {
            is MirInstruction.Execute -> {
                val body = fuse(op.body, macro, forked || op.clauses.any(::canFork))
                when {
                    body is MirInstruction.Execute && body.body != MirInstruction.ConditionResult &&
                        op.clauses.none { it is ExecuteClause.StoreScore || it is ExecuteClause.StoreNbt ||
                            it is ExecuteClause.OpaqueClause && it.tokens.firstOrNull() == "store" } ->
                        MirInstruction.Execute(op.clauses + body.clauses, body.body)
                    body === op.body -> op
                    else -> op.copy(body = body)
                }
            }
            is MirInstruction.Call -> {
                val region = regions[op.target]
                if (!frames || op.withClause != null || op.returning || region == null || region.capturesValues ||
                    region.body !in planned || region.body in active || op.target in contextObserved || op.target !in systemIndependent) op
                else {
                    val body = optimize(region.body).filterNot { it.op is MirInstruction.Comment }
                    val direct = body.singleOrNull()?.op
                    if (!region.localReturn && direct != null && !direct.returns() &&
                        !(forked && direct is MirInstruction.Execute && direct.clauses.any(::isCondition)) &&
                        (!macro || "$(" !in MirCodec.render(direct))) direct
                    else MirInstruction.Call(region.body)
                }
            }
            is MirInstruction.Opaque -> {
                val plain = op.macroBody
                val rewritten = plain?.takeUnless { it is MirInstruction.Opaque }?.let { fuse(it, macro = true) }
                if (rewritten == null || rewritten === plain) op else MirInstruction.Opaque("$" + MirCodec.render(rewritten), true)
            }
            else -> op
        }
        optimize = { id ->
            output[id] ?: planned.getValue(id).let { body ->
                if (!active.add(id)) body
                else body.map { statement ->
                    val op = fuse(statement.op)
                    if (op === statement.op) statement else statement.copy(op = op)
                }.also { active.remove(id); output[id] = it }
            }
        }
        program.ids.forEach { optimize(it) }
        program.replaceAll(output)
    }

    private fun canFork(clause: ExecuteClause): Boolean = when (clause) {
        is ExecuteClause.As -> clause.target.startsWith('@') && !clause.target.startsWith("@s") || "$(" in clause.target
        is ExecuteClause.OpaqueClause -> when (clause.tokens.firstOrNull()) {
            "on" -> clause.tokens.getOrNull(1) == "passengers"
            "at" -> true
            "positioned", "rotated" -> clause.tokens.getOrNull(1) == "as"
            else -> false
        }
        else -> false
    }

    // Moving a condition across a function boundary into a fork can evaluate it before earlier
    // branches mutate the world. Keep each branch's condition at its original evaluation point.
    private fun isCondition(clause: ExecuteClause): Boolean = when (clause) {
        is ExecuteClause.IfScoreCompare, is ExecuteClause.IfScoreMatches, is ExecuteClause.IfData,
        is ExecuteClause.IfPredicate, is ExecuteClause.IfEntity -> true
        is ExecuteClause.OpaqueClause -> clause.tokens.firstOrNull() in setOf("if", "unless")
        else -> false
    }

    /** Only explicitly marked compiler helpers may disappear. */
    fun prune(functions: List<Function>, program: LinkedMirProgram) {
        val candidates = functions.filter { it.contextGenerated }.associateBy { it.namespaceID.toString() }
        if (candidates.isEmpty()) return
        val analysis = program.analysis
        val calls = analysis.instructionEffects.mapValues { (_, effects) -> effects.flatMapTo(linkedSetOf()) { it.calledTargets } }
        val live = program.ids.filterTo(hashSetOf()) { it !in candidates }
        candidates.keys.filterTo(live) { analysis.mayCallDynamically(it) }
        val pending = ArrayDeque(live)
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            analysis.referencesFrom(id).forEach { if (it in candidates && live.add(it)) pending.add(it) }
        }

        val removed = candidates.filterKeys { it !in live }
        val removedFunctions = removed.values.toSet()
        val namespaces = GlobalScope.localNamespaces.values + GlobalScope.stdNamespaces.values + GlobalScope.libNamespaces.values
        removed.forEach { (id, f) ->
            namespaces.forEach { it.scope.removeFunction(f) }
            program.remove(id)
        }
        functions.forEach { f ->
            f.parent.removeAll(removedFunctions)
            f.child.removeAll(removedFunctions)
            f.innerFunction.removeAll(removedFunctions)
        }
        val kept = candidates.filterKeys { it in live }
        val macroIds = top.mcfpp.Project.macroFunction.keys.mapTo(hashSetOf()) { top.mcfpp.command.macroResourceId(it) }
        functions.filterNot { it in removedFunctions }.forEach { f ->
            val visited = hashSetOf<String>()
            fun connect(target: String) {
                if (!visited.add(target)) return
                val child = kept[target]
                if (child != null) {
                    if (child !in f.child) f.child.add(child)
                    if (f !in child.parent) child.parent.add(f)
                } else if (target in macroIds) calls[target].orEmpty().forEach(::connect)
            }
            calls[f.namespaceID.toString()].orEmpty().forEach(::connect)
        }
    }
}

internal fun MirInstruction.returns(): Boolean = when (this) {
    is MirInstruction.Call -> returning
    is MirInstruction.Tellraw -> returning
    is MirInstruction.Execute -> body.returns()
    is MirInstruction.Return, is MirInstruction.ReturnRun -> true
    is MirInstruction.Opaque -> MirCodec.tokenize(text).firstOrNull() in setOf("return", "minecraft:return")
    else -> false
}
