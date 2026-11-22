package top.mcfpp.optimization

import com.alibaba.fastjson2.JSON
import top.mcfpp.analysis.EffectAnalysis
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.backend.StandardTextOperations
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.ByteTag
import top.mcfpp.nbt.tags.primitive.StringTag

/** A backend location remains distinct from command syntax until rendering. */
sealed interface MinecraftLocation {
    fun render(): String
    data class Score(val player: String, val objective: String) : MinecraftLocation {
        override fun render() = "$player $objective"
    }
    data class Nbt(val kind: String, val target: String, val path: String) : MinecraftLocation {
        override fun render() = "$kind $target $path"
    }
    data class FrameSlot(val frame: Int, val path: String) : MinecraftLocation {
        override fun render() = "storage mcfpp:system stack_frame[$frame]$path"
    }
}

sealed interface MinecraftInstruction {
    fun render(): String
    data class ScoreSet(val target: MinecraftLocation.Score, val value: String) : MinecraftInstruction {
        override fun render() = "scoreboard players set ${target.render()} $value"
    }
    data class ScoreOperation(val target: MinecraftLocation.Score, val operation: String, val source: MinecraftLocation.Score) : MinecraftInstruction {
        override fun render() = "scoreboard players operation ${target.render()} $operation ${source.render()}"
    }
    data class Data(val operation: String, val target: MinecraftLocation, val suffix: List<String>) : MinecraftInstruction {
        override fun render() = (listOf("data", operation, target.render()) + suffix).joinToString(" ")
    }
    data class Execute(val clauses: List<String>, val body: MinecraftInstruction) : MinecraftInstruction {
        override fun render() = "execute ${clauses.joinToString(" ")} run ${body.render()}"
    }
    data class Call(val target: String, val arguments: List<String> = emptyList(), val returning: Boolean = false) : MinecraftInstruction {
        override fun render() = (listOf(if (returning) "return run function" else "function", target) + arguments).joinToString(" ")
    }
    data class Frame(val enter: Boolean) : MinecraftInstruction {
        override fun render() = if (enter) "data modify storage mcfpp:system stack_frame prepend value {}"
            else "data remove storage mcfpp:system stack_frame[0]"
    }
    data class Opaque(val text: String) : MinecraftInstruction { override fun render() = text }
    data class Comment(val text: String) : MinecraftInstruction { override fun render() = text }
}

/** Compatibility boundary for producers which still use Command builders. Unknown text is opaque. */
object MinecraftLowering {
    fun tokens(text: String): List<String> {
        val tokens = mutableListOf<String>()
        var start = -1
        var quote: Char? = null
        var escaped = false
        var depth = 0
        for ((index, ch) in text.withIndex()) {
            if (start < 0 && !ch.isWhitespace()) start = index
            if (quote != null) {
                if (ch == quote && !escaped) quote = null
                escaped = ch == '\\' && !escaped
            } else when (ch) {
                '\'', '"' -> quote = ch
                '[', '{', '(' -> depth++
                ']', '}', ')' -> depth--
                else -> if (ch.isWhitespace() && depth == 0 && start >= 0) {
                    tokens.add(text.substring(start, index)); start = -1
                }
            }
        }
        if (start >= 0) tokens.add(text.substring(start))
        return tokens
    }
    private val framePath = Regex("stack_frame\\[(\\d+)](.*)")

    fun lower(text: String): MinecraftInstruction {
        val t = tokens(text)
        if (text.trimStart().startsWith('#')) return MinecraftInstruction.Comment(text)
        if (text == MinecraftInstruction.Frame(true).render()) return MinecraftInstruction.Frame(true)
        if (text == MinecraftInstruction.Frame(false).render()) return MinecraftInstruction.Frame(false)
        if (t.take(3) == listOf("scoreboard", "players", "set") && t.size == 6)
            return MinecraftInstruction.ScoreSet(MinecraftLocation.Score(t[3], t[4]), t[5])
        if (t.take(3) == listOf("scoreboard", "players", "operation") && t.size == 8)
            return MinecraftInstruction.ScoreOperation(MinecraftLocation.Score(t[3], t[4]), t[5], MinecraftLocation.Score(t[6], t[7]))
        if (t.firstOrNull() == "execute" && "run" in t) {
            val split = t.indexOf("run")
            return MinecraftInstruction.Execute(t.subList(1, split), lower(t.drop(split + 1).joinToString(" ")))
        }
        if (t.firstOrNull() == "function" && t.size >= 2) return MinecraftInstruction.Call(t[1], t.drop(2))
        if (t.take(3) == listOf("return", "run", "function") && t.size >= 4) return MinecraftInstruction.Call(t[3], t.drop(4), true)
        if (t.firstOrNull() == "data" && t.size >= 5 && t[2] in setOf("storage", "entity")) {
            val frame = framePath.matchEntire(t[4])
            val location = if (t[2] == "storage" && t[3] == "mcfpp:system" && frame != null)
                MinecraftLocation.FrameSlot(frame.groupValues[1].toInt(), frame.groupValues[2])
            else MinecraftLocation.Nbt(t[2], t[3], t[4])
            return MinecraftInstruction.Data(t[1], location, t.drop(5))
        }
        return MinecraftInstruction.Opaque(text)
    }
}

/** Shared by actual Minecraft IR and the provisional typed-IR cost provider. */
class MinecraftCostEstimator(val model: CommandCostModel) {
    private companion object {
        val macroArgument = Regex("\\$\\([^)]+\\)")
        val entityUuid = Regex("[0-9a-fA-F-]{36}")
    }

    fun cost(instructions: List<MinecraftInstruction>): Double {
        val macro = instructions.any { it.render().trimStart().startsWith('$') }
        return instructions.sumOf { instruction -> cost(instruction) +
            if (macro && instruction !is MinecraftInstruction.Comment && !instruction.render().trimStart().startsWith('$')) model.macroFunctionCommand else 0.0 }
    }
    fun cost(instruction: MinecraftInstruction): Double {
        if (instruction is MinecraftInstruction.Comment) return 0.0
        val text = instruction.render()
        if (text.trimStart().startsWith('$')) {
            val plain = MinecraftLowering.lower(text.trimStart().drop(1))
            return cost(plain) + model.macroBase + text.length * model.macroCharacter +
                macroArgument.findAll(text).count() * model.macroArgument
        }
        if (instruction is MinecraftInstruction.Execute) return maxOf(locationCost(instruction.clauses), cost(instruction.body))
        if (instruction is MinecraftInstruction.Data) return when (val location = instruction.target) {
            is MinecraftLocation.FrameSlot -> model.storage
            is MinecraftLocation.Nbt -> if (location.kind == "storage") model.storage else entityCost(location.target)
            else -> model.command
        }.coerceAtLeast(locationCost(instruction.suffix))
        if (instruction is MinecraftInstruction.Frame) return model.storage
        return maxOf(model.command, locationCost(MinecraftLowering.tokens(text).takeIf { it.firstOrNull() != "say" }.orEmpty()))
    }
    private fun entityCost(target: String) = if (target.startsWith("@a") || target.startsWith("@p") || target.startsWith("@r") ||
        !target.startsWith('@') && !entityUuid.matches(target)) model.playerNbt else model.entityNbt
    private fun locationCost(tokens: List<String>): Double {
        var cost = model.command
        for ((index, token) in tokens.withIndex()) {
            val address = index > 0 && tokens[index - 1] in setOf("data", "from", "string", "with", "result", "success")
            if (address && token == "storage") cost = maxOf(cost, model.storage)
            if (address && token == "entity" && index + 1 < tokens.size) cost = maxOf(cost, entityCost(tokens[index + 1]))
        }
        return cost
    }
}

object MinecraftCleanup {
    fun run(input: List<MinecraftInstruction>): List<MinecraftInstruction> {
        val output = mutableListOf<MinecraftInstruction>()
        for (i in input) {
            if (i is MinecraftInstruction.ScoreOperation && i.operation == "=" && i.source == i.target) continue
            if (i == output.lastOrNull() && i is MinecraftInstruction.Execute && i.loadsStorageScore()) continue
            // Only adjacent unconditional sets are safe: conditional success/result is observable.
            if (i is MinecraftInstruction.ScoreSet && output.lastOrNull() is MinecraftInstruction.ScoreSet &&
                (output.last() as MinecraftInstruction.ScoreSet).target == i.target) output.removeAt(output.lastIndex)
            output.add(TextCommandRendering.compact(i))
        }
        return output
    }

}

internal fun MinecraftInstruction.Execute.loadsStorageScore(): Boolean {
    val source = body as? MinecraftInstruction.Data ?: return false
    return clauses.size == 5 && clauses.take(3) == listOf("store", "result", "score") &&
        clauses[3] != "*" && !clauses[3].startsWith('@') &&
        source.operation == "get" && (source.target is MinecraftLocation.FrameSlot ||
            (source.target as? MinecraftLocation.Nbt)?.kind == "storage")
}

/** A source declaration can require its runtime location even when no generated command reads it. */
internal fun top.mcfpp.model.function.Function.hasRequiredFrameStorage(): Boolean =
    scope.vars.values.any { value ->
        val binding = value.storageBinding ?: return@any false
        val requiresStorage = value.symbol?.forceRuntime == true || binding.data.declarations[binding.place]?.forceRuntime == true
        requiresStorage &&
            binding.data.layoutAt(binding.place) is top.mcfpp.analysis.StorageLayout.Nbt &&
            binding.path.toCommandPart().analyze().startsWith("storage mcfpp:system stack_frame[0].")
    }

/** Legacy entry scaffolding can also be removed when its body cannot observe a frame. */
object MinecraftFramePlanning {
    private val localField = Regex("""\.[A-Za-z0-9_+-]+""")
    private val flags = setOf("bold", "italic", "underlined", "strikethrough", "obfuscated")
    private val identifier = Regex("""(?:[a-z0-9_.-]+:)?[a-z0-9_/.-]+""")
    private val scoreRelations = setOf("<", "<=", "=", ">=", ">")

    @JvmOverloads
    fun run(
        input: List<MinecraftInstruction>,
        removeLocalWrites: Boolean = false,
        inlineStoredText: Boolean = false,
    ): List<MinecraftInstruction> {
        val enter = input.indexOfFirst { it !is MinecraftInstruction.Comment }
        val exit = input.indexOfLast { it !is MinecraftInstruction.Comment }
        if (enter < 0 || exit <= enter || input[enter] != MinecraftInstruction.Frame(true) ||
            input[exit] != MinecraftInstruction.Frame(false)) return input
        val body = input.subList(enter + 1, exit)
        val planned = if (removeLocalWrites && body.any { localAssignment(it) != null }) {
            discardLocalWrites(body, inlineStoredText) ?: return input
        } else {
            if (!body.all(::independent)) return input
            body
        }
        return input.take(enter) + planned + input.drop(exit + 1)
    }

    private fun independent(instruction: MinecraftInstruction): Boolean = when (instruction) {
        is MinecraftInstruction.Comment, is MinecraftInstruction.ScoreSet, is MinecraftInstruction.ScoreOperation -> true
        is MinecraftInstruction.Execute -> instruction.clauses.none {
            it in setOf("stack_frame", "mcfpp:system", "function", "predicate") || it.startsWith("stack_frame[")
        } && independent(instruction.body)
        is MinecraftInstruction.Opaque -> literalOutput(instruction.text) || instruction.text.startsWith("scoreboard objectives ") ||
            listOf("tp ", "teleport ", "summon ").any { instruction.text.startsWith(it) }
        else -> false
    }

    private fun localAssignment(instruction: MinecraftInstruction): Pair<String, String>? {
        val write = instruction as? MinecraftInstruction.Data ?: return null
        val slot = write.target as? MinecraftLocation.FrameSlot ?: return null
        if (slot.frame != 0 || !localField.matches(slot.path) || write.operation != "modify" ||
            write.suffix.size != 3 || write.suffix.take(2) != listOf("set", "value")) return null
        return "stack_frame[0]${slot.path}" to write.suffix.last()
    }

    private fun discardLocalWrites(body: List<MinecraftInstruction>, inlineStoredText: Boolean): List<MinecraftInstruction>? {
        val locals = hashMapOf<String, String>()
        return buildList {
            for (instruction in body) {
                val assignment = localAssignment(instruction)
                if (assignment != null) locals[assignment.first] = assignment.second
                else add(withoutLocalReads(instruction, locals, inlineStoredText) ?: return null)
            }
        }
    }

    private fun withoutLocalReads(
        instruction: MinecraftInstruction, locals: Map<String, String>, inlineStoredText: Boolean,
    ): MinecraftInstruction? = when (instruction) {
        is MinecraftInstruction.Comment, is MinecraftInstruction.ScoreSet, is MinecraftInstruction.ScoreOperation -> instruction
        is MinecraftInstruction.Execute -> {
            val clauses = instruction.clauses
            val comparison = clauses.getOrNull(4)
            if (clauses.firstOrNull() in setOf("if", "unless") && clauses.getOrNull(1) == "score" &&
                (comparison == "matches" && clauses.size == 6 || comparison in scoreRelations && clauses.size == 7)) {
                withoutLocalReads(instruction.body, locals, inlineStoredText)?.let { instruction.copy(body = it) }
            } else null
        }
        is MinecraftInstruction.Opaque -> when {
            literalOutput(instruction.text) || EffectAnalysis.createsLiteralScoreObjective(instruction.text) -> instruction
            inlineStoredText -> inlineText(instruction.text, locals)
            else -> null
        }
        else -> null
    }

    private fun literalOutput(command: String): Boolean {
        if (command == "say" || command.startsWith("say ")) return true
        val parts = tellrawParts(command) ?: return false
        return runCatching { literalText(NbtEncoding.parse(parts[2])) }.getOrDefault(false)
    }

    private fun inlineText(command: String, locals: Map<String, String>): MinecraftInstruction? {
        val parts = tellrawParts(command) ?: return null
        val wrapper = runCatching { JSON.parseObject(parts[2]) }.getOrNull() ?: return null
        if (wrapper.keys != setOf("type", "nbt", "storage", "interpret") || wrapper["type"] != "nbt" ||
            wrapper["storage"] != "mcfpp:system" || wrapper["interpret"] != true) return null
        val value = locals[wrapper["nbt"] as? String] ?: return null
        if (!runCatching { literalText(NbtEncoding.parse(value)) }.getOrDefault(false)) return null
        return MinecraftInstruction.Opaque("tellraw ${parts[1]} $value")
    }

    private fun tellrawParts(command: String): List<String>? =
        if (command.startsWith("tellraw ")) MinecraftLowering.tokens(command).takeIf { it.size == 3 } else null

    private fun literalText(tag: Tag<*>, depth: Int = 0): Boolean {
        if (depth > 16) return false
        fun text(value: Tag<*>) = literalText(value, depth + 1)
        fun list(value: Tag<*>) = value is ListTag && value.isNotEmpty() && value.all(::text)
        if (tag is StringTag) return true
        if (tag is ListTag) return list(tag)
        if (tag !is CompoundTag) return false
        val content = when {
            tag["text"] is StringTag -> "text" to "text"
            tag["keybind"] is StringTag -> "keybind" to "keybind"
            tag["translate"] is StringTag -> "translate" to "translatable"
            else -> return false
        }
        return tag.value.all { (key, value) ->
            when (key) {
                content.first -> true
                "type" -> (value as? StringTag)?.value == content.second
                "extra" -> list(value)
                "with" -> content.first == "translate" && list(value)
                "fallback" -> content.first == "translate" && value is StringTag
                in flags -> value is ByteTag && value.value.toInt() in 0..1
                "insertion" -> value is StringTag
                "font" -> value is StringTag && identifier.matches(value.value)
                "color" -> value is StringTag && StandardTextOperations.validColor(value.value)
                "click_event" -> literalClick(value)
                "hover_event" -> value is CompoundTag && value.value.keys == setOf("action", "value") &&
                    (value["action"] as? StringTag)?.value == "show_text" && value["value"]?.let(::text) == true
                else -> false
            }
        }
    }

    private fun literalClick(value: Tag<*>): Boolean {
        if (value !is CompoundTag || value.value.keys != setOf("action", "command")) return false
        val action = (value["action"] as? StringTag)?.value
        val command = (value["command"] as? StringTag)?.value ?: return false
        return action in setOf("suggest_command", "run_command") && command.none { it.code < 32 || it == '\u007f' || it == '\u00a7' }
    }
}
