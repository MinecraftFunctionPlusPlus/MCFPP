package top.mcfpp.optimization

import top.mcfpp.command.Command
import top.mcfpp.command.Comment
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NoStackFunction
import top.mcfpp.model.scope.GlobalScope

/** Follow explicit returns and tail calls within a generated loop region. */
internal object LoopReturns {
    private val normalExit = listOf("return", "1")

    /** Inline the body only when its sole exit advances the loop. */
    fun fallthroughIteration(body: NoStackFunction): List<Command>? {
        if (!canAbsorb(body)) return null
        val bodyId = body.namespaceID.toString()
        var exit: Int? = null
        for ((index, command) in body.commands.withIndex()) {
            val line = command.toString().trim()
            if ('\n' in line || '\r' in line) return null
            if (command is Comment || line.isEmpty() || line.startsWith('#')) continue
            if (exit != null || command.isMacro || !canMove(line, bodyId)) return null
            val tokens = MinecraftLowering.tokens(line)
            if (tokens == normalExit) exit = index
            else if (hasReturn(tokens)) return null
        }
        return exit?.let { terminal -> body.commands.filterIndexed { index, _ -> index != terminal } }
    }

    fun absorb(caller: Function, absorbed: List<NoStackFunction>) {
        for (function in absorbed) {
            function.child.forEach { child ->
                if (absorbed.none { it === child }) caller.recordCall(child)
                child.parent.removeAll { it === function }
            }
            caller.innerFunction.addAll(function.innerFunction.filter { inner -> absorbed.none { it === inner } })
            function.parent.forEach { parent -> parent.child.removeAll { it === function } }
            GlobalScope.localNamespaces.getValue(function.namespace).scope.removeFunction(function)
        }
    }

    /** Fold a one-command arm after temporary copies and unused score reads have been removed. */
    fun inlineTerminalBranches(
        functions: List<Function>,
        input: Map<String, List<MinecraftInstruction>>,
        macros: Collection<String>,
    ): Map<String, List<MinecraftInstruction>> {
        val bodies = functions.filterIsInstance<NoStackFunction>().filter {
            it.identifier.startsWith("loop_body_") || it.identifier.startsWith("foreach_element_")
        }
        if (bodies.isEmpty()) return input
        val references = hashMapOf<String, Int>()
        fun countReferences(line: String) {
            resourceId.findAll(line).forEach { references.merge(it.value, 1, Int::plus) }
        }
        input.values.asSequence().flatten().filterNot { it is MinecraftInstruction.Comment }
            .forEach { countReferences(it.render()) }
        macros.forEach(::countReferences)
        GlobalScope.functionTags.values.flatMap { it.functions }.forEach { countReferences(it.namespaceID.toString()) }

        val output = input.toMutableMap()
        for (body in bodies) {
            val caller = body.parent.singleOrNull() as? NoStackFunction ?: continue
            val callerId = caller.namespaceID.toString()
            val bodyId = body.namespaceID.toString()
            val entry = output[callerId] ?: continue
            val callIndex = entry.indexOf(MinecraftInstruction.Call(bodyId))
            if (callIndex < 0 || references[bodyId] != 1 || !canAbsorb(body)) continue
            val commands = output[bodyId] ?: continue
            val code = commands.withIndex().filterNot { it.value is MinecraftInstruction.Comment }
            if (code.size < 2) continue
            val fallback = tailFunction(body, code.last().value) ?: continue
            val branch = code[code.lastIndex - 1]
            val guarded = branch.value as? MinecraftInstruction.Execute ?: continue
            val selected = tailFunction(body, guarded.body) ?: continue
            if (!singleCondition(guarded.clauses) || !canAbsorb(selected) || !canAbsorb(fallback)) continue
            val selectedId = selected.namespaceID.toString()
            val fallbackId = fallback.namespaceID.toString()
            if (references[selectedId] != 1 || references[fallbackId] != 1) continue
            val selectedCode = output[selectedId]?.filterNot { it is MinecraftInstruction.Comment } ?: continue
            val fallbackCode = output[fallbackId]?.filterNot { it is MinecraftInstruction.Comment } ?: continue
            if (fallbackCode.size != 1 || !isNormalExit(fallbackCode.single())) continue
            if (selectedCode.size != 2 || !isNormalExit(selectedCode.last())) continue
            if (!canMove(selectedCode.first().render(), selectedId) || hasReturn(tokens(selectedCode.first()))) continue
            if (code.dropLast(2).any { !canMove(it.value.render(), bodyId) || hasReturn(tokens(it.value)) }) continue

            val direct = commands.mapIndexedNotNull { index, instruction -> when (index) {
                code.last().index -> null
                branch.index -> guarded.copy(body = selectedCode.first())
                else -> instruction
            } }
            output[callerId] = entry.take(callIndex) + direct + entry.drop(callIndex + 1)
            absorb(caller, listOf(body, selected, fallback))
            output.remove(bodyId)
            output.remove(selectedId)
            output.remove(fallbackId)
        }
        return output
    }

    private val resourceId = Regex("[a-z0-9_.-]+:[a-z0-9_./-]+")
    private fun tokens(instruction: MinecraftInstruction) = MinecraftLowering.tokens(instruction.render())
    private fun isNormalExit(instruction: MinecraftInstruction) = tokens(instruction) == normalExit
    private fun canAbsorb(body: NoStackFunction) =
        body.frameExits.isEmpty() && body.compiledFunctions.isEmpty() && body.child.none { it === body }
    private fun canMove(line: String, owner: String) =
        !line.trimStart().startsWith('$') && '\n' !in line && '\r' !in line && owner !in line

    internal fun hasReturn(tokens: List<String>): Boolean = when (tokens.firstOrNull()) {
        "return" -> true
        "execute" -> executeReturnSites(tokens).isNotEmpty()
        else -> false
    }

    private fun singleCondition(clauses: List<String>): Boolean {
        if (clauses.firstOrNull() !in setOf("if", "unless")) return false
        return when (clauses.getOrNull(1)) {
            "score" -> clauses.size == 6 && clauses[4] == "matches" ||
                clauses.size == 7 && clauses[4] in setOf("=", "<", "<=", ">", ">=")
            "data" -> when (clauses.getOrNull(2)) {
                "storage", "entity" -> clauses.size == 5
                "block" -> clauses.size == 7
                else -> false
            }
            "predicate" -> clauses.size == 3
            else -> false
        }
    }

    private fun tailFunction(body: NoStackFunction, instruction: MinecraftInstruction): NoStackFunction? {
        val call = instruction as? MinecraftInstruction.Call ?: return null
        if (!call.returning || call.arguments.isNotEmpty()) return null
        return findTail(call.target, body)?.takeIf { it.parent.singleOrNull() === body }
    }

    fun possible(entry: NoStackFunction, region: NoStackFunction = entry): Set<Int>? {
        val results = linkedSetOf<Int>()
        val visited = hashSetOf<String>()
        val pending = ArrayDeque<NoStackFunction>().apply { add(entry) }
        while (pending.isNotEmpty()) {
            val function = pending.removeFirst()
            if (!visited.add(function.namespaceID.toString())) continue
            var terminal = false
            for (command in function.commands) {
                if (command is Comment) continue
                if (command.isMacro) return null
                for (line in command.toString().lineSequence()) {
                    val tokens = MinecraftLowering.tokens(line)
                    val head = tokens.firstOrNull() ?: continue
                    if (head.startsWith('$')) return null
                    val offset = when (head) {
                        "return" -> 0
                        "execute" -> {
                            val sites = executeReturnSites(tokens)
                            if (sites.isEmpty()) continue
                            sites.singleOrNull() ?: return null
                        }
                        else -> continue
                    }
                    val exit = tokens.drop(offset + 1)
                    val code = exit.singleOrNull()?.toIntOrNull()
                    if (code != null) results.add(code)
                    else if (exit.size == 3 && exit.take(2) == listOf("run", "function"))
                        pending.add(findTail(exit[2], region) ?: return null)
                    else return null
                    if (offset == 0) {
                        terminal = true
                        break
                    }
                }
                if (terminal) break
            }
            if (!terminal) return null
        }
        // A region consisting solely of tail calls has no proven result.
        return results.takeIf { it.isNotEmpty() }
    }

    // The words "run" and "return" can also be score holders or objectives.
    private fun executeReturnSites(tokens: List<String>) =
        tokens.indices.drop(1).filter { tokens[it - 1] == "run" && tokens[it] == "return" }

    private fun findTail(id: String, region: NoStackFunction): NoStackFunction? {
        val namespace = id.substringBefore(':')
        if (namespace != region.namespace) return null
        return GlobalScope.getFunctionCandidates(namespace, id.substringAfter(':'), null)
            .filterIsInstance<NoStackFunction>()
            .singleOrNull { target ->
                target.namespaceID.toString() == id &&
                    generateSequence<Function>(target) { (it as? NoStackFunction)?.parent?.singleOrNull() }
                        .any { it === region }
            }
    }
}
