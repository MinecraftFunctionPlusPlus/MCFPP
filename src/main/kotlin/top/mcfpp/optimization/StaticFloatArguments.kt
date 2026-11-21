package top.mcfpp.optimization

/** Send a private callback's one-use float directly to its callee's parameter. */
internal object StaticFloatArguments {
    private val floatCompute = listOf("set", "compute", "default", "float")

    fun replacements(resources: Map<String, ByteArray>, callbacks: Set<String>,
                     floatParameters: Map<String, Set<String>>): Map<String, ByteArray> {
        if (callbacks.isEmpty() || floatParameters.isEmpty()) return emptyMap()
        val text = resources.filterKeys { it.endsWith(".mcfunction") || it.endsWith(".json") }
            .mapValues { (_, bytes) -> bytes.decodeToString() }
        val bodies = text.filterKeys { "/function/" in it && it.endsWith(".mcfunction") }.mapKeys { (path, _) ->
            path.substringBefore("/function/") + ":" + path.substringAfter("/function/").removeSuffix(".mcfunction")
        }.mapValues { (_, code) -> code.trimEnd().lines().map(MinecraftLowering::lower) }.toMutableMap()
        val references = LinkedFunctionReferences(text)
        val parents = mutableMapOf<String, String>()
        for ((parent, body) in bodies) for (command in body) {
            val call = command as? MinecraftInstruction.Call ?: continue
            if (!call.returning && call.arguments.isEmpty() && call.target in callbacks) parents[call.target] = parent
        }

        return buildMap {
            for (id in callbacks) {
                val original = bodies[id] ?: continue
                val parent = parents[id] ?: continue
                if (!references.exactly(id, 1)) continue
                val body = original.toMutableList()
                var index = 3
                while (index < body.size) {
                    val argument = argument(body, index, floatParameters)
                    if (argument != null) {
                        val rewritten = body.toMutableList()
                        rewritten.removeAt(index - 3)
                        rewritten[index - 2] = argument.write
                        bodies[id] = rewritten
                        // The caller opens and closes the frame, and all transitively called
                        // functions must leave the removed slot unobserved.
                        if (FrameIsolation.check(bodies, parent, framedTarget = id, unusedMember = argument.member)) {
                            body.clear()
                            body.addAll(rewritten)
                            continue
                        }
                        bodies[id] = body.toList()
                    }
                    index++
                }
                if (body != original) {
                    put(ScalarCallbackInlining.functionPath(id), body.joinToString("\n") { it.render() }.encodeToByteArray())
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
        if (local.frame != 0 || !FrameStorageAccess.namedMember.matches(local.path) ||
            copy.suffix != listOf("set", "from") + MinecraftLowering.tokens(local.render()) ||
            producer.operation != "modify" || producer.suffix.size != 5 || producer.suffix.take(4) != floatCompute ||
            !FrameIsolation.readsOutsideStorage(producer.suffix.last(), frame.target)) return null

        return Argument(local.path.drop(1).removeSurrounding("\""), producer.copy(target = slot))
    }
}
