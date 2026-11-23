package top.mcfpp.optimization

import top.mcfpp.optimization.mir.*

/** Send a private callback's one-use float directly to its callee's parameter. */
internal object StaticFloatArguments {
    private val floatCompute = listOf("set", "compute", "default", "float")

    fun run(program: LinkedMirProgram, callbacks: Set<String>, floatParameters: Map<String, Set<String>>) {
        if (callbacks.isEmpty() || floatParameters.isEmpty()) return
        val bodies = program.legacyBodies()
        val analysis = program.analysis
        val parents = mutableMapOf<String, String>()
        for ((parent, body) in bodies) for (command in body) {
            val call = command as? MinecraftInstruction.Call ?: continue
            if (!call.returning && call.arguments.isEmpty() && call.target in callbacks) parents[call.target] = parent
        }

        run {
            for (id in callbacks) {
                val original = bodies[id] ?: continue
                val parent = parents[id] ?: continue
                if (!analysis.exactlyCalls(id, 1)) continue
                val body = original.toMutableList()
                var index = 3
                while (index < body.size) {
                    val argument = argument(body, index, floatParameters)
                    if (argument != null) {
                        val rewritten = body.toMutableList()
                        rewritten.removeAt(index - 3)
                        rewritten[index - 2] = argument.write
                        // The caller opens and closes the frame, and all transitively called
                        // functions must leave the removed slot unobserved.
                        if (analysis.checkFrameIsolation(parent, framedTarget = id, unusedMember = argument.member,
                                replacements = mapOf(id to program.legacy.raiseAll(rewritten)))) {
                            body.clear()
                            body.addAll(rewritten)
                            continue
                        }
                    }
                    index++
                }
                if (body != original) {
                    program.replace(id, program.legacy.raiseAll(body))
                }
            }
        }
    }

    private data class Argument(val member: String, val write: MinecraftInstruction.Data)

    private fun argument(body: List<MinecraftInstruction>, index: Int,
                         parameters: Map<String, Set<String>>): Argument? {
        val call = body[index] as? MinecraftInstruction.Call ?: return null
        if (call.returning || call.arguments.isNotEmpty()) return null
        val fields = parameters[call.target] ?: return null
        val reset = body[index - 2] as? MinecraftInstruction.Data ?: return null
        val frame = reset.target as? MinecraftLocation.Nbt ?: return null
        if (frame.kind != "storage" || frame.target != "mcfpp:frames" || frame.path != "\"${call.target}\"" ||
            reset.operation != "modify" || reset.suffix != listOf("set", "value", "{}")) return null
        val copy = body[index - 1] as? MinecraftInstruction.Data ?: return null
        val slot = copy.target as? MinecraftLocation.Nbt ?: return null
        if (slot.kind != frame.kind || slot.target != frame.target || !slot.path.startsWith("${frame.path}.") ||
            slot.path.removePrefix("${frame.path}.") !in fields || copy.operation != "modify") return null
        val producer = body[index - 3] as? MinecraftInstruction.Data ?: return null
        val local = producer.target as? MinecraftLocation.FrameSlot ?: return null
        val member = NbtPathParser.parse(local.path.removePrefix("."))?.fixedFieldChain()?.singleOrNull() ?: return null
        if (local.frame != 0 ||
            copy.suffix != listOf("set", "from") + MinecraftLowering.tokens(local.render()) ||
            producer.operation != "modify" || producer.suffix.size != 5 || producer.suffix.take(4) != floatCompute ||
            !independentProvider(producer.suffix.last(), frame.target)) return null

        return Argument(member, producer.copy(target = slot))
    }
    private fun independentProvider(expression: String, storage: String): Boolean {
        val node = MirJsonInspectors.parse(expression)
        return MirJsonInspectors.isContextFreeProvider(node) &&
            MirJsonInspectors.references(node).storage.none { it.target == MirLocation.NbtTarget.Storage(storage) }
    }
}
