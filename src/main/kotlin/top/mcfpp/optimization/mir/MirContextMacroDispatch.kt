package top.mcfpp.optimization.mir

/** Let callbacks consisting of one macro read their owned environment in the caller's frame. */
internal object MirContextMacroDispatch {
    fun run(program: LinkedMirProgram, regions: Map<String, ContextRegionInfo>, writable: Set<String> = program.ids) {
        val analysis = program.analysis
        for ((entry, region) in regions) {
            if (!region.capturesValues || region.localReturn || !analysis.exactlyCalls(region.body, 1)) continue
            val wrapper = program.bodies[entry].orEmpty().filter(MirStatement::isExecutable)
            if (wrapper.size != 3 || wrapper[0].op != MirInstruction.Frame(true) ||
                wrapper[1].op != MirInstruction.Call(region.body) || wrapper[2].op != MirInstruction.Frame(false)) continue
            val body = program.bodies[region.body].orEmpty().singleOrNull(MirStatement::isExecutable) ?: continue
            val call = body.op as? MirInstruction.Call ?: continue
            if (call.returning || call.target !in writable || !analysis.exactlyCalls(call.target, 1)) continue
            val environment = call.withClause?.let(MirCodec::callSource)?.frameSlot()?.takeIf { it.frame == 1 } ?: continue
            val macro = program.bodies[call.target].orEmpty().singleOrNull(MirStatement::isExecutable) ?: continue
            val op = macro.op as? MirInstruction.Opaque ?: continue
            val direct = entityWrite(op, environment) ?: continue
            val text = rebase(op, direct, environment) ?: continue
            val caller = environment.copy(frame = 0).address().path.renderOperand()
            program.replace(call.target, listOf(macro.copy(op = op.copy(text = text))))
            val forwarded = call.copy(withClause = "with storage $SYSTEM_STORAGE $caller")
            program.replace(entry, listOf(body.copy(op = forwarded).withMetadataFrom(*wrapper.toTypedArray())))
        }
    }

    /** Reuse the original locations when a synchronous invocation only transports frame locals. */
    fun forwardFrameCaptures(program: LinkedMirProgram, writable: Set<String>, privateHelpers: Set<String>) {
        val analysis = program.analysis
        for (id in writable.intersect(program.ids)) {
            val body = program.bodies.getValue(id)
            val rewritten = buildList<MirStatement> {
                for (statement in body) {
                    val execute = statement.op as? MirInstruction.Execute
                    val call = (execute?.body ?: statement.op) as? MirInstruction.Call
                    val target = call?.target?.let(StorageId::normalize)
                    val environment = call?.withClause?.let(MirCodec::callSource)?.frameSlot()
                    if (call == null || call.returning || target == null || target !in privateHelpers ||
                        environment?.frame != 0 || !analysis.exactlyCalls(target, 1) ||
                        execute != null && !preservesCaptures(execute, analysis)) {
                        add(statement)
                        continue
                    }
                    val name = environment.tail.fixedFieldChain()?.singleOrNull()
                    val macro = program.bodies[target]?.singleOrNull(MirStatement::isExecutable)
                    val op = macro?.op as? MirInstruction.Opaque
                    val write = op?.let { entityWrite(it, environment) }
                    if (name?.isTemporaryHolder() != true || op == null || write == null) {
                        add(statement)
                        continue
                    }
                    val copies = linkedMapOf<String, MirLocation.FrameSlot>()
                    val indices = mutableListOf<Int>()
                    var index = previousExecutable()
                    while (index >= 0) {
                        val copy = this[index].op as? MirInstruction.DataModify ?: break
                        val field = copy.target.frameSlot()?.takeIf { it.frame == 0 }?.tail?.fixedFieldChain()
                        val source = (copy.source as? DataSource.From)?.location?.frameSlot()
                        if (copy.mode != DataModifyMode.SET || field?.size != 2 || field.first() != name ||
                            source?.frame != 0 || source.tail.fixedFieldChain().isNullOrEmpty() ||
                            source.tail.firstField() == name || copies.putIfAbsent(field.last(), source) != null) break
                        indices.add(index)
                        index = previousExecutable(index)
                    }
                    val seed = getOrNull(index)?.op as? MirInstruction.DataModify
                    val text = forwardCaptureWrite(op, write, environment, copies)
                    val directRead = write.source is DataSource.From
                    if (copies.isEmpty() || seed == null || seed.target.frameSlot() != environment || seed.mode != DataModifyMode.SET ||
                        seed.source != DataSource.Value("{}") || text == null ||
                        analysis.exactFrameFieldCounts[name] != copies.size + (if (directRead) 3 else 2)) {
                        add(statement)
                        continue
                    }
                    indices.add(index)
                    val removed = indices.map { removeAt(it) }.toTypedArray()
                    val root = environment.copy(tail = NbtPath(segments = emptyList()))
                    val forwarded = call.copy(withClause = "with ${root.render()}")
                    program.replace(target, program.bodies.getValue(target).map {
                        if (it === macro) it.copy(op = op.copy(text = text)) else it
                    })
                    add(statement.copy(op = execute?.copy(body = forwarded) ?: forwarded).withMetadataFrom(*removed))
                }
            }
            program.replace(id, rewritten)
        }
    }

    private val macroParameter = MirMacroParameters.placeholder

    private fun preservesCaptures(execute: MirInstruction.Execute, analysis: MirAnalysis): Boolean {
        val effects = analysis.effects(execute.copy(body = MirInstruction.ConditionResult))
        return !effects.unknown && effects.calledTargets.isEmpty() && effects.nbtWrites.isEmpty()
    }

    private fun forwardCaptureWrite(
        macro: MirInstruction.Opaque, write: MirInstruction.DataModify, environment: MirLocation.FrameSlot,
        captures: Map<String, MirLocation.FrameSlot>,
    ): String? {
        val source = (write.source as? DataSource.From)?.location?.frameSlot()
        val text = if (source == null) {
            if (write.source !is DataSource.Value) return null
            macro.text
        } else {
            val tail = source.tail.segments
            val root = environment.tail.segments
            if (source.frame != environment.frame || tail.take(root.size) != root) return null
            val key = (tail.getOrNull(root.size) as? NbtSegment.Field)?.name ?: return null
            val captured = captures[key] ?: return null
            val replacement = captured.copy(tail = captured.tail.copy(segments = captured.tail.segments + tail.drop(root.size + 1)))
            val old = " set from ${source.render()}"
            if (!macro.text.endsWith(old)) return null
            macro.text.removeSuffix(old) + " set from ${replacement.render()}"
        }
        val parameters = macroParameter.findAll(text).toList()
        if (parameters.isEmpty() || "$(" in macroParameter.replace(text, "")) return null
        val names = mutableMapOf<String, String>()
        for (parameter in parameters) {
            val key = parameter.groupValues[1]
            val field = captures[key]?.tail?.fixedFieldChain()?.singleOrNull() ?: return null
            if (field.isEmpty() || field.any { it !in 'a'..'z' && it !in 'A'..'Z' && it !in '0'..'9' && it != '_' }) return null
            names[key] = field
        }
        return macroParameter.replace(text) { "\$(${names.getValue(it.groupValues[1])})" }
    }

    private fun entityWrite(macro: MirInstruction.Opaque, environment: MirLocation.FrameSlot): MirInstruction.DataModify? {
        if (!macro.isMacro) return null
        val known = macro.macroBody as? MirInstruction.DataModify
        if (known != null) return known.takeIf {
            it.target.nbtAddress()?.target == MirLocation.NbtTarget.Entity("@s")
        }
        // A complete path from the owned macro input is opaque to the ordinary NBT path parser.
        val tokens = MirCodec.tokenize(macro.text)
        if (tokens.take(4) != listOf("\$data", "modify", "entity", "@s") || tokens.getOrNull(5) != "set") return null
        val operand = tokens[4]
        if (!operand.startsWith("\$(") || !operand.endsWith(')')) return null
        val key = operand.substring(2, operand.lastIndex)
        if (key.isEmpty() || !key.all { it.isLetterOrDigit() || it == '_' } ||
            environment.tail.fixedFieldChain()?.size != 1 || tokens.drop(5).any { "\$(" in it }) return null
        val parseable = tokens.toMutableList().apply { this[0] = "data"; this[4] = "field" }
        return MirCodec.parse(parseable.joinToString(" ")).op as? MirInstruction.DataModify
    }

    private fun rebase(macro: MirInstruction.Opaque, write: MirInstruction.DataModify,
                       environment: MirLocation.FrameSlot): String? {
        val input = (write.source as? DataSource.From)?.location?.frameSlot()
        if (input == null)
            return macro.text.takeIf { write.source is DataSource.Value && "stack_frame" !in it }
        if (input.frame != 1 || input.tail.segments.take(environment.tail.segments.size) != environment.tail.segments) return null
        val prior = input.address().path.renderOperand()
        val caller = input.copy(frame = 0).address().path.renderOperand()
        if (!macro.text.endsWith(" set from storage $SYSTEM_STORAGE $prior")) return null
        val prefix = macro.text.removeSuffix(prior)
        if ("stack_frame" in prefix) return null
        return prefix + caller
    }
}
