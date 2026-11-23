package top.mcfpp.optimization

import top.mcfpp.command.Command
import top.mcfpp.command.Comment
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NoStackFunction
import top.mcfpp.model.scope.GlobalScope

/** Track legacy loop exits while the statement visitor is still building commands. */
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
            val tokens = top.mcfpp.optimization.mir.MirCodec.tokenize(line)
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

    fun canAbsorb(body: NoStackFunction) =
        body.frameExits.isEmpty() && body.compiledFunctions.isEmpty() && body.child.none { it === body }
    fun canMove(line: String, owner: String) =
        !line.trimStart().startsWith('$') && '\n' !in line && '\r' !in line && owner !in line

    internal fun hasReturn(tokens: List<String>): Boolean = when (tokens.firstOrNull()) {
        "return" -> true
        "execute" -> executeReturnSites(tokens).isNotEmpty()
        else -> false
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
                    val tokens = top.mcfpp.optimization.mir.MirCodec.tokenize(line)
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

    fun findTail(id: String, region: NoStackFunction): NoStackFunction? {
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
