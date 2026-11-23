package top.mcfpp.optimization

import com.alibaba.fastjson2.JSON
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.StringTag

/** Remove local transport slots when all consumers can read the same source. */
internal object TemporaryNbtCopies {
    private val temporary = Regex("\\.temp_[0-9]+")
    val framePath = Regex("stack_frame\\[([0-9]+)](.*)")
    private const val quoted = """"(?:[^"\\]|\\.)*""""
    private const val member = """(?:$quoted|[^.\s"'{}\[\]]+)"""
    val singleStoragePath = Regex("""$member(?:\.$member|\[-?[0-9]+])*""")
    val listInsertions = setOf("append", "prepend")

    fun run(
        input: List<MinecraftInstruction>,
        externallyObserved: Set<String> = emptySet(),
        storageIndependentCalls: Set<String>? = null,
    ): List<MinecraftInstruction> {
        val commands = input.toMutableList()
        val textCache = java.util.IdentityHashMap<MinecraftInstruction, String>()
        var index = 0
        while (index < commands.size) {
            val copy = commands[index] as? MinecraftInstruction.Data
            val slot = copy?.target as? MinecraftLocation.FrameSlot
            if (copy?.operation != "modify" || slot == null || slot.path in externallyObserved || !temporary.matches(slot.path) ||
                copy.suffix.take(3) != listOf("set", "from", "storage") || copy.suffix.size != 5) { index++; continue }
            val destination = slot.render().split(' ')
            val mentions = commands.indices.filter { candidate -> candidate != index &&
                mentionsSlot(textCache.getOrPut(commands[candidate]) { commands[candidate].render() }, slot) }
            if (mentions.isEmpty() || mentions.first() <= index) { index++; continue }
            if (mentions.size > 1) {
                val rewrites = storageIndependentCalls?.let { guardedReads(commands, index, mentions, slot, copy.suffix.drop(2), it) }
                if (rewrites == null) { index++; continue }
                rewrites.forEach { (position, command) -> commands[position] = command }
                commands.removeAt(index)
                if (index > 0) index--
                continue
            }
            val use = mentions.single()
            var source = copy.suffix.drop(2)
            var frames = 0
            var safe = true
            for (between in commands.subList(index + 1, use)) {
                if (between == MinecraftInstruction.Frame(true) && frames == 0) {
                    frames++
                    if (source.take(2) == listOf("storage", "mcfpp:system")) framePath.matchEntire(source[2])?.let { match ->
                        source = source.take(2) + "stack_frame[${match.groupValues[1].toInt() + 1}]${match.groupValues[2]}"
                    }
                }
                else if (!independent(between, source)) { safe = false; break }
            }
            if (!safe) { index++; continue }
            val actualDestination = if (frames == 0) destination else listOf("storage", "mcfpp:system", "stack_frame[${slot.frame + 1}]${slot.path}")
            val rewritten = replaceRead(commands[use], actualDestination, source)
            if (rewritten == null) { index++; continue }
            commands[use] = rewritten
            commands.removeAt(index)
            // A collapsed chain can now be folded into its following consumer.
            if (index > 0) index--
        }
        return commands
    }

    private fun mentionsSlot(text: String, slot: MinecraftLocation.FrameSlot): Boolean =
        text.contains("stack_frame[${slot.frame}]${slot.path}") || text.contains("stack_frame[${slot.frame + 1}]${slot.path}")

    private fun guardedReads(
        commands: List<MinecraftInstruction>,
        copyIndex: Int,
        uses: List<Int>,
        slot: MinecraftLocation.FrameSlot,
        source: List<String>,
        storageIndependentCalls: Set<String>,
    ): Map<Int, MinecraftInstruction>? {
        val guard = commands.getOrNull(copyIndex - 1) as? MinecraftInstruction.Execute ?: return null
        val path = source.last()
        val element = framePath.matchEntire(path) ?: return null
        if (source[1] != "mcfpp:system" || element.groupValues[1].toIntOrNull() != slot.frame ||
            !element.groupValues[2].startsWith('.') || !path.endsWith(']') || !singleStoragePath.matches(path) ||
            guard.clauses != listOf("unless", "data") + source ||
            guard.body != MinecraftInstruction.Opaque("return 0")) return null
        // The guard ensures that the copy would succeed. Every intervening command must preserve its source.
        for (position in copyIndex + 1 until uses.last()) when (val instruction = commands[position]) {
            is MinecraftInstruction.Comment, is MinecraftInstruction.ScoreSet, is MinecraftInstruction.ScoreOperation -> Unit
            is MinecraftInstruction.Execute -> if (position !in uses || !instruction.loadsStorageScore()) return null
            is MinecraftInstruction.Call -> if (instruction.returning || instruction.arguments.isNotEmpty() ||
                instruction.target !in storageIndependentCalls) return null
            else -> return null
        }
        val last = commands[uses.last()]
        if (last is MinecraftInstruction.Execute && !last.loadsStorageScore()) {
            // A fork could execute several writes before reading the same source again.
            val condition = last.clauses
            if (condition.size != 6 || condition[0] !in setOf("if", "unless") || condition[1] != "score" ||
                condition[4] != "matches" || last.body !is MinecraftInstruction.Data) return null
        }
        val from = MinecraftLowering.tokens(slot.render())
        return uses.associateWith { position ->
            replaceRead(commands[position], from, source)?.takeUnless { mentionsSlot(it.render(), slot) } ?: return null
        }
    }

    private fun tokens(command: MinecraftInstruction): List<String> = MinecraftLowering.tokens(command.render())

    private fun independent(command: MinecraftInstruction, source: List<String>): Boolean = when (command) {
        is MinecraftInstruction.Comment, is MinecraftInstruction.ScoreSet, is MinecraftInstruction.ScoreOperation -> true
        is MinecraftInstruction.Data -> command.operation == "get" || command.target.render().let { target ->
            val address = source.joinToString(" ")
            !(target == address || target.startsWith("$address.") || target.startsWith("$address[") ||
                address.startsWith("$target.") || address.startsWith("$target["))
        }
        is MinecraftInstruction.Execute -> command.clauses.take(3) == listOf("store", "result", "score") &&
            (command.body as? MinecraftInstruction.Data)?.operation == "get"
        else -> false
    }

    fun replaceRead(
        command: MinecraftInstruction, from: List<String>, to: List<String>, direct: Boolean = true,
    ): MinecraftInstruction? = when (command) {
        is MinecraftInstruction.Data -> when {
            command.operation == "modify" && command.suffix == listOf("set", "from") + from -> command.copy(suffix = listOf("set", "from") + to)
            direct && command.operation == "modify" && command.suffix == listOf("set", "string") + from && singleStoragePath.matches(to.last()) ->
                command.copy(suffix = listOf("set", "string") + to)
            // A list insertion reads every matched tag, while the temporary holds only one.
            command.operation == "modify" && command.suffix.firstOrNull() in listInsertions &&
                command.suffix.drop(1) == listOf("from") + from && singleStoragePath.matches(to.last()) ->
                command.copy(suffix = command.suffix.take(2) + to)
            direct && command.operation == "modify" && command.suffix.firstOrNull() in listInsertions &&
                command.suffix.dropLast(1).drop(1) == listOf("from") + from.dropLast(1) &&
                command.suffix.last() == "${from.last()}[]" && singleStoragePath.matches(to.last()) ->
                command.copy(suffix = command.suffix.take(2) + to.dropLast(1) + "${to.last()}[]")
            command.operation == "get" && command.target.render().split(' ') == from -> MinecraftLowering.lower((listOf("data", "get") + to + command.suffix).joinToString(" "))
            else -> null
        }
        is MinecraftInstruction.Execute -> if (command.clauses.none { it in from })
            replaceRead(command.body, from, to, direct = false)?.let { command.copy(body = it) } else null
        is MinecraftInstruction.Opaque -> forwardTellraw(command, from, to)
        else -> null
    }

    private fun forwardTellraw(command: MinecraftInstruction.Opaque, from: List<String>, to: List<String>): MinecraftInstruction.Opaque? {
        if (!command.text.startsWith("tellraw ") || !singleStoragePath.matches(to.last())) return null
        val parts = tokens(command)
        if (parts.size != 3) return null
        val text = runCatching { JSON.parseObject(parts[2]) }.getOrNull() ?: return null
        val mode = when (text.keys) {
            setOf("type", "storage", "nbt", "interpret") -> text["interpret"] is Boolean
            setOf("type", "storage", "nbt", "plain") -> text["plain"] == true
            else -> false
        }
        if (!mode || text["type"] != "nbt" || text["storage"] != from[1] || text["nbt"] != from.last()) return null
        text["storage"] = to[1]
        text["nbt"] = to.last()
        return MinecraftInstruction.Opaque("tellraw ${parts[1]} ${JSON.toJSONString(text)}")
    }

    /** Write a private converted text leaf directly into the new component list that consumes it. */
    fun inlineTextConversions(body: List<MinecraftInstruction>, shared: Set<String>): List<MinecraftInstruction> = buildList {
        var position = 0
        while (position < body.size) {
            val fused = inlineTextConversion(body, position, shared)
            if (fused == null) add(body[position++]) else {
                addAll(fused)
                position += 4
            }
        }
    }

    private fun inlineTextConversion(
        body: List<MinecraftInstruction>, start: Int, shared: Set<String>,
    ): List<MinecraftInstruction>? {
        val initial = body[start] as? MinecraftInstruction.Data ?: return null
        val leaf = initial.target as? MinecraftLocation.FrameSlot ?: return null
        if (leaf.path in shared || !temporary.matches(leaf.path) || initial.operation != "modify" ||
            initial.suffix.take(2) != listOf("set", "value") || initial.suffix.size != 3) return null
        val convert = body.getOrNull(start + 1) as? MinecraftInstruction.Data ?: return null
        if (convert.operation != "modify" || convert.target != leaf.copy(path = "${leaf.path}[0].text") ||
            convert.suffix.take(3) != listOf("set", "string", "storage") || convert.suffix.size != 5 ||
            !singleStoragePath.matches(convert.suffix.last()) || mentionsSlot(convert.suffix.last(), leaf)) return null
        val seed = body.getOrNull(start + 2) as? MinecraftInstruction.Data ?: return null
        val result = seed.target as? MinecraftLocation.FrameSlot ?: return null
        if (leaf == result || result.frame != leaf.frame || !temporary.matches(result.path) || seed.operation != "modify" ||
            seed.suffix.take(2) != listOf("set", "value") || seed.suffix.size != 3 || !independent(seed, convert.suffix.drop(2))) return null
        val append = body.getOrNull(start + 3) as? MinecraftInstruction.Data ?: return null
        val insertion = append.suffix.firstOrNull() ?: return null
        if (append.operation != "modify" || append.target != result.copy(path = "${result.path}[0].extra") ||
            insertion !in listInsertions || append.suffix.drop(1) != listOf("from", "storage", "mcfpp:system", "stack_frame[${leaf.frame}]${leaf.path}[]") ||
            body.count { mentionsSlot(it.render(), leaf) } != 3) return null
        val component = textRoot(initial.suffix.last())?.second ?: return null
        if ((component["type"] as? StringTag)?.value != "text" || component["text"] !is StringTag) return null
        val (list, root) = textRoot(seed.suffix.last()) ?: return null
        val original = root["extra"] as? ListTag ?: return null
        val index = if (insertion == "prepend") 0 else original.size
        root.put("extra", ListTag().apply {
            if (index == 0) add(component)
            original.forEach { add(it) }
            if (index != 0) add(component)
        })
        return listOf(seed.copy(suffix = listOf("set", "value", NbtEncoding.snbt(list))),
            convert.copy(target = result.copy(path = "${result.path}[0].extra[$index].text")))
    }

    private fun textRoot(value: String): Pair<ListTag, CompoundTag>? {
        val list = runCatching { NbtEncoding.parse(value) as? ListTag }.getOrNull() ?: return null
        val root = list.singleOrNull() as? CompoundTag ?: return null
        return list to root
    }
    private val scoreTemporary = Regex("temp_[0-9]+")
    private val scoreLoadDefinition = Regex("^execute store result score temp_[0-9]+ \\S+ run ")

    /** Conservatively count text/JSON/macro references as uses too, including number providers. */
    fun deadLoads(functions: Map<String, List<MinecraftInstruction>>, macros: Collection<String>): Map<String, List<MinecraftInstruction>> {
        val observed = (functions.values.flatten().map { scoreLoadDefinition.replaceFirst(it.render(), "") } + macros)
            .flatMap { scoreTemporary.findAll(it).map { match -> match.value }.toList() }.toSet()
        return functions.mapValues { (_, body) -> body.filterNot { command ->
            command is MinecraftInstruction.Execute && command.clauses.size == 5 &&
                command.clauses.take(3) == listOf("store", "result", "score") &&
                command.clauses[3].matches(scoreTemporary) &&
                command.clauses[3] !in observed &&
                (command.body as? MinecraftInstruction.Data)?.operation == "get"
        } }
    }

    private val temporaryFramePath = Regex("stack_frame\\[[0-9]+](\\.temp_[0-9]+)")

    fun sharedSlots(functions: Map<String, List<MinecraftInstruction>>, macros: Collection<String>): Set<String> {
        val owners = hashMapOf<String, MutableSet<String>>()
        for ((owner, body) in functions) for (command in body) for (match in temporaryFramePath.findAll(command.render()))
            owners.getOrPut(match.groupValues[1]) { hashSetOf() }.add(owner)
        for (macro in macros) for (match in temporaryFramePath.findAll(macro))
            owners.getOrPut(match.groupValues[1]) { hashSetOf() }.add("(macro)")
        return owners.filterValues { it.size > 1 || "(macro)" in it }.keys
    }

}
