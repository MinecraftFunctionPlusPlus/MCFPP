package top.mcfpp.optimization.mir

import top.mcfpp.analysis.graphComponents
import top.mcfpp.command.CommandTag
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.type.MCFPPReferenceType

/** Inline frame independent bodies at call sites that discard their command result. */
internal object MirReferenceCalls {
    fun inlineStraightLineCalls(
        program: LinkedMirProgram, writable: Set<String>, privateHelpers: Set<String>, returns: MirUnusedReturns,
    ) {
        val analysis = program.analysis
        val groups = graphComponents(program.ids) { id ->
            analysis.instructionEffects.getValue(id).flatMap { it.calledTargets }
        }
        val candidates = writable.filterTo(hashSetOf(), returns::ignoresAllResults)
        val inlinable = mutableMapOf<String, List<MirStatement>>()
        for (group in groups) for (id in group) {
            if (id !in writable) continue
            val body = program.bodies.getValue(id)
            val rewritten = body.flatMap { statement ->
                val call = (statement.op as? MirInstruction.Call)?.takeIf(::plainCall)
                val inline = call?.let { inlinable[StorageId.normalize(it.target)] }
                if (inline == null) listOf(statement)
                else inline.map { it.withMetadataFrom(statement) }
            }
            program.replace(id, rewritten)
            if (id !in candidates || group.size != 1 || id in analysis.directCallers(id)) continue
            val code = rewritten.filter(MirStatement::isExecutable)
            val largerPrivateHelper = id in privateHelpers && code.size <= 8 && analysis.exactlyCalls(id, 1)
            if (code.size > 3 && !largerPrivateHelper) continue
            val relay = code.singleOrNull()?.op as? MirInstruction.Call
            if (id in privateHelpers && relay != null && !relay.returning && relay.macroTargets == null &&
                !relay.target.startsWith('#') && "$(" !in relay.target && relay.withClause?.let(MirCodec::callSource) != null) {
                inlinable[id] = code
                continue
            }
            if (code.any { it.op.returns() || it.op is MirInstruction.Frame || it.op is MirInstruction.Opaque && it.op.isMacro } ||
                !analysis.checkFrameIsolation(id, checkFrameDepth = false, allowContextModifiers = true,
                    allowKnownMacroArguments = true)) continue
            inlinable[id] = code
        }
    }

    fun simplifyGuardedCalls(program: LinkedMirProgram, writable: Set<String>, privateHelpers: Set<String>) {
        val analysis = program.analysis
        for (owner in writable) {
            val body = program.bodies[owner] ?: continue
            program.replace(owner, body.map { statement ->
                val guarded = statement.op as? MirInstruction.Execute ?: return@map statement
                if (guarded.clauses.any {
                        it is ExecuteClause.StoreScore || it is ExecuteClause.StoreNbt ||
                            it is ExecuteClause.OpaqueClause && it.tokens.firstOrNull() == "store"
                    }) return@map statement
                var call = (guarded.body as? MirInstruction.Call)?.takeIf(::plainCall) ?: return@map statement
                val visited = hashSetOf(owner)
                val carried = mutableListOf<MirStatement>()
                var op: MirInstruction = call
                while (true) {
                    val id = StorageId.normalize(call.target)
                    if (id !in privateHelpers || !visited.add(id) || !analysis.exactlyCalls(id, 1)) break
                    val single = program.bodies[id]?.singleOrNull { it.op !is MirInstruction.Comment &&
                        !(it.op is MirInstruction.Opaque && it.op.text.isBlank()) } ?: break
                    val next = single.op as? MirInstruction.Call
                    if (next != null) {
                        if (next.returning || next.target.startsWith('#') || "$(" in next.target ||
                            StorageId.normalize(next.target) in visited) break
                        carried += single
                        op = next
                        if (next.withClause != null) break
                        call = next
                        continue
                    }
                    if (guarded.clauses.none { it is ExecuteClause.OpaqueClause } &&
                        safeInline(single.op, analysis)) {
                        carried += single
                        op = single.op
                    }
                    break
                }
                if (op == guarded.body) statement else statement.copy(op = guarded.copy(body = op))
                    .withMetadataFrom(*carried.toTypedArray())
            })
        }
    }

    fun plainCall(call: MirInstruction.Call) =
        !call.returning && call.withClause == null && !call.target.startsWith('#') && "$(" !in call.target

    private fun safeInline(op: MirInstruction, analysis: MirAnalysis): Boolean {
        if (op.returns() || "$(" in MirCodec.render(MirStatement(op))) return false
        return when (op) {
            is MirInstruction.ScoreSet, is MirInstruction.ScoreAdd, is MirInstruction.ScoreOp, is MirInstruction.ScoreGet,
            is MirInstruction.DataModify, is MirInstruction.DataGet, is MirInstruction.DataRemove,
            is MirInstruction.Tellraw -> !analysis.effects(op).unknown
            else -> false
        }
    }

    fun run(program: LinkedMirProgram, functions: List<Function>) {
        for (function in functions) {
            if (!function.actualCallBody || function.returnType != MCFPPPrivateType.Void ||
                function.normalParams.none { it.type is MCFPPReferenceType }) continue
            val target = function.namespaceID.toString()
            val callee = program.bodies[target] ?: continue
            val analysis = program.analysis
            if (!analysis.exactlyCalls(target, 1) || callee.any { it.op.returns() } ||
                !analysis.checkFrameIsolation(target)) continue
            val caller = analysis.directCallers(target).singleOrNull()?.takeUnless { it == target } ?: continue
            val body = program.bodies.getValue(caller)
            val call = body.indexOfFirst { it.op == MirInstruction.Call(target) }
            if (call < 1 || body.getOrNull(call + 1)?.op != MirInstruction.Frame(false)) continue
            var start = call - 1
            val parameters = function.normalParams.mapTo(hashSetOf()) { it.identifier }
            while (start >= 0 && isLiteralArgument(body[start].op, parameters)) start--
            if (start < 0 || body[start].op != MirInstruction.Frame(true) ||
                body.subList(start, call + 2).any {
                    it.tags.any { tag -> tag != CommandTag.REFERENCE_DESCRIPTOR_ASSIGNMENT } || it.comment != null
                }) continue
            val callSources = body[call].sources
            val inlined = if (callSources.isEmpty()) callee else callee.map {
                it.copy(sources = (callSources + it.sources).distinct())
            }
            program.replace(caller, body.take(start) + inlined + body.drop(call + 2))
        }
    }

    private fun isLiteralArgument(instruction: MirInstruction, parameters: Set<String>): Boolean {
        val write = instruction as? MirInstruction.DataModify ?: return false
        val slot = write.target.frameSlot() ?: return false
        return slot.frame == 0 && slot.tail.fixedFieldChain()?.singleOrNull() in parameters &&
            write.mode == DataModifyMode.SET && write.source is DataSource.Value
    }
}
