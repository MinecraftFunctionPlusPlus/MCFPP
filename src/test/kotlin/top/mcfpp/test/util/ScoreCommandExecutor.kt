package top.mcfpp.test.util

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import com.alibaba.fastjson2.JSONReader
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.primitive.ByteTag
import top.mcfpp.nbt.tags.primitive.IntTag
import top.mcfpp.nbt.tags.primitive.ShortTag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.collection.ByteArrayTag
import top.mcfpp.nbt.tags.collection.IntArrayTag
import top.mcfpp.nbt.tags.collection.LongArrayTag
import top.mcfpp.nbt.tags.primitive.LongTag
import top.mcfpp.nbt.tags.primitive.FloatTag
import top.mcfpp.nbt.tags.primitive.DoubleTag

internal fun matchStoragePattern(snbt: String, read: (String) -> Tag<*>): Boolean {
    val pattern = top.mcfpp.backend.NbtEncoding.parse(snbt) as CompoundTag
    fun match(value: CompoundTag, prefix: String): Boolean = value.value.all { (key, expected) ->
        val member = if (key.matches(Regex("[A-Za-z0-9_+-]+"))) key else top.mcfpp.analysis.StorageAccess.quotedKey(key)
        val path = prefix + member
        if (expected is CompoundTag) match(expected, "$path.") else read(path) == expected
    }
    return match(pattern, "")
}

/** Strict executor for the scoreboard and control-flow command subset covered by these tests. */
class ScoreCommandExecutor(commands: List<String>, functions: Map<String, List<String>> = emptyMap(), targetVersion: String = "26.3",
                           initialScores: Map<String, Int> = emptyMap(), commandBudget: Int = 10000) {
    val values = initialScores.toMutableMap()
    val objectives = linkedSetOf<String>()
    val bootstrapMarkers = mutableListOf<CompoundTag>()
    val messages = mutableListOf<String>()
    val failedScoreOperations = mutableListOf<String>()
    val branchGuards = mutableListOf<Int>()
    var stackDepth = 0
        private set
    var executedCommands = 0
        private set
    var stackOperations = 0
        private set
    private val frames = mutableListOf<MutableMap<String, Tag<*>>>()
    private var completedRootFrame: Map<String, Tag<*>>? = null
    private val storage = mutableMapOf<String, MutableMap<String, Tag<*>>>()
    val failedComputations = mutableListOf<String>()
    private data class Segment(val name: String?, val index: Int?, val end: Int, val predicate: CompoundTag? = null,
                               val allElements: Boolean = false)
    private class MissingNbt(message: String) : IllegalStateException(message)
    private fun literalTag(snbt: String): Tag<*> = top.mcfpp.backend.NbtEncoding.parse(snbt)
    private fun segments(path: String): List<Segment> {
        val result = mutableListOf<Segment>()
        var cursor = 0
        while (cursor < path.length) {
            when (path[cursor]) {
                '.' -> cursor++
                '[' -> {
                    var end = cursor + 1
                    var quote: Char? = null
                    var escaped = false
                    var depth = 0
                    while (end < path.length) {
                        val char = path[end]
                        if (quote != null) {
                            if (char == quote && !escaped) quote = null
                            escaped = char == '\\' && !escaped
                        } else when (char) {
                            '"', '\'' -> { quote = char; escaped = false }
                            '[' -> depth++
                            ']' -> if (depth == 0) break else depth--
                        }
                        end++
                    }
                    check(end > cursor) { "Invalid NBT path $path" }
                    val selector = path.substring(cursor + 1, end)
                    result += when {
                        selector.isEmpty() -> Segment(null, null, end + 1, allElements = true)
                        selector.startsWith("{") -> Segment(null, null, end + 1, Tag.toNBT(selector) as CompoundTag)
                        else -> Segment(null, selector.toInt(), end + 1)
                    }
                    cursor = end + 1
                }
                '"', '\'' -> {
                    val quote = path[cursor]
                    val start = cursor++
                    var escaped = false
                    while (cursor < path.length) {
                        val char = path[cursor++]
                        if (char == quote && !escaped) break
                        escaped = char == '\\' && !escaped
                    }
                    result += Segment((Tag.toNBT(path.substring(start, cursor)) as StringTag).value, null, cursor)
                }
                else -> {
                    val start = cursor
                    while (cursor < path.length && path[cursor] != '.' && path[cursor] != '[') cursor++
                    result += Segment(path.substring(start, cursor), null, cursor)
                }
            }
        }
        return result
    }
    private fun matches(value: Tag<*>, predicate: CompoundTag) = value is CompoundTag &&
        predicate.value.all { (key, part) -> value[key] == part }
    private fun element(value: Tag<*>, segment: Segment): Tag<*> = when {
        segment.name != null -> (value as CompoundTag)[segment.name] ?: throw MissingNbt("Missing NBT member ${segment.name}")
        segment.predicate != null -> (value as ListTag).filter { matches(it, segment.predicate) }.singleOrNull()
            ?: error("NBT predicate must select one entry")
        else -> {
            val index = segment.index!!
            when (value) {
                is ListTag -> value[if (index < 0) value.size + index else index]
                is ByteArrayTag -> value.value.let { ByteTag(it[if (index < 0) it.size + index else index]) }
                is IntArrayTag -> value.value.let { IntTag(it[if (index < 0) it.size + index else index]) }
                is LongArrayTag -> value.value.let { LongTag(it[if (index < 0) it.size + index else index]) }
                else -> error("Cannot index NBT $value")
            }
        }
    }
    private fun writeElement(parent: Tag<*>, index: Int, value: Tag<*>) {
        when (parent) {
            is ListTag -> parent[if (index < 0) parent.size + index else index] = value
            is ByteArrayTag -> parent.value.let { it[if (index < 0) it.size + index else index] = (value as ByteTag).value }
            is IntArrayTag -> parent.value.let { it[if (index < 0) it.size + index else index] = (value as IntTag).value }
            is LongArrayTag -> parent.value.let { it[if (index < 0) it.size + index else index] = (value as LongTag).value }
            else -> error("Cannot write an NBT index in $parent")
        }
    }
    private fun address(source: String, path: String): Pair<MutableMap<String, Tag<*>>, String> {
        val frame = Regex("stack_frame\\[(\\d+)]\\.(.*)").matchEntire(path)
        return if (source == "mcfpp:system" && frame != null) frames[frame.groupValues[1].toInt()] to frame.groupValues[2]
            else storage.getOrPut(source) { mutableMapOf() } to path
    }
    fun readNbt(source: String, path: String): Tag<*> {
        Regex("stack_frame\\[(\\d+)]").matchEntire(path)?.let { frame ->
            if (source == "mcfpp:system") return CompoundTag().apply {
                frames[frame.groupValues[1].toInt()].forEach { (key, value) -> put(key, value) }
            }
        }
        val (root, key) = address(source, path)
        return getNbt(root, key, "$source $path")
    }

    private fun testNbtPath(source: String, path: String): Boolean = try {
        val predicate = path.indexOf('{')
        when {
            predicate < 0 -> { readNbt(source, path); true }
            predicate == 0 -> matchStoragePattern(path) { readNbt(source, it) }
            else -> matches(readNbt(source, path.substring(0, predicate)),
                Tag.toNBT(path.substring(predicate)) as CompoundTag)
        }
    } catch (_: IllegalStateException) {
        false
    } catch (_: IndexOutOfBoundsException) {
        false
    }
    private fun insertionList(source: String, path: String): ListTag {
        val existing = try { readNbt(source, path) } catch (_: IllegalStateException) { null }
        return (existing ?: ListTag().also { writeNbt(source, path, it) }) as ListTag
    }

    private fun getNbt(root: Map<String, Tag<*>>, key: String, description: String = key): Tag<*> {
        root[key]?.let { return it }
        val parts = segments(key)
        for (size in parts.size - 1 downTo 1) {
            var value = root[key.substring(0, parts[size - 1].end)] ?: continue
            for (part in parts.drop(size)) value = element(value, part)
            return value
        }
        throw MissingNbt("Missing NBT $description")
    }
    private fun writeNbt(source: String, path: String, value: Tag<*>) {
        val (root, key) = address(source, path)
        val parts = segments(key)
        val all = parts.firstOrNull { it.allElements }
        if (all != null) {
            val end = path.length - key.length + all.end
            val start = end - 2
            val list = readNbt(source, path.substring(0, start)) as ListTag
            for (index in list.value.indices)
                writeNbt(source, path.replaceRange(start, end, "[$index]"), value.copy())
            return
        }
        for (size in parts.size - 1 downTo 1) {
            var parent = root[key.substring(0, parts[size - 1].end)] ?: continue
            for (part in parts.drop(size).dropLast(1)) {
                val compound = parent as? CompoundTag
                val name = part.name
                parent = if (compound != null && name != null)
                    compound[name] ?: CompoundTag().also { compound.put(name, it) }
                else element(parent, part)
            }
            val last = parts.last()
            if (last.name != null) (parent as CompoundTag).put(last.name, value)
            else if (last.predicate != null) (parent as ListTag).value.indices.filter { matches(parent[it], last.predicate) }.forEach { parent[it] = value.copy() }
            else writeElement(parent, last.index!!, value)
            return
        }
        check(parts.none { it.index != null || it.predicate != null }) { "Cannot write an index without an existing list: $path" }
        root.keys.removeAll { it.startsWith("$key.") || it.startsWith("$key[") }
        root[key] = value
    }
    private fun removeNbt(source: String, path: String) {
        val (root, key) = address(source, path)
        if (root.remove(key) != null) return
        val parts = segments(key)
        for (size in parts.size - 1 downTo 1) {
            var parent = root[key.substring(0, parts[size - 1].end)] ?: continue
            for (part in parts.drop(size).dropLast(1)) parent = element(parent, part)
            val last = parts.last()
            if (last.name != null) (parent as CompoundTag).value.remove(last.name)
            else if (last.predicate != null) (parent as ListTag).value.removeAll { matches(it, last.predicate) }
            else (parent as ListTag).value.removeAt(if (last.index!! < 0) parent.size + last.index else last.index)
            return
        }
    }
    private fun mergeNbt(destination: CompoundTag, source: CompoundTag) {
        for ((name, value) in source.value) {
            val old = destination[name]
            if (old is CompoundTag && value is CompoundTag) mergeNbt(old, value)
            else destination.put(name, value.copy())
        }
    }
    private fun provider(source: Any): Float {
        if (source is Number) return source.toFloat()
        val value = source as JSONObject
        fun input(name: String) = provider(value[name]!!)
        return when (value.getString("type")) {
            "minecraft:storage" -> (readNbt(value.getString("storage"), value.getString("path")).value as Number).toFloat()
            "minecraft:score" -> values.getValue("${value.getJSONObject("target").getString("name")} ${value.getString("score")}").toFloat()
            "minecraft:from_int" -> integerProvider(value["input"]!!).toFloat()
            "minecraft:from_float" -> input("input").toInt().toFloat()
            "minecraft:add" -> value.getJSONArray("inputs").map(::provider).fold(0f, Float::plus)
            "minecraft:mul" -> value.getJSONArray("inputs").map(::provider).fold(1f, Float::times)
            "minecraft:sub" -> input("left") - input("right")
            "minecraft:div" -> input("left") / input("right")
            "minecraft:mod" -> input("left") % input("right")
            "minecraft:negate" -> -input("input")
            "minecraft:abs" -> kotlin.math.abs(input("input"))
            "minecraft:min" -> value.getJSONArray("inputs").minOf(::provider)
            "minecraft:max" -> value.getJSONArray("inputs").maxOf(::provider)
            "minecraft:floor" -> kotlin.math.floor(input("input"))
            "minecraft:ceil" -> kotlin.math.ceil(input("input"))
            "minecraft:truncate" -> input("input").let { if (it < 0) kotlin.math.ceil(it) else kotlin.math.floor(it) }
            "minecraft:round" -> kotlin.math.floor(input("input").toDouble() + 0.5).toFloat()
            "minecraft:sqrt" -> kotlin.math.sqrt(input("input"))
            "minecraft:sin" -> kotlin.math.sin(input("input"))
            "minecraft:cos" -> kotlin.math.cos(input("input"))
            "minecraft:pow" -> {
                val base = input("base")
                val exponent = input("exponent")
                if (base == 0f && exponent == 0f) Float.NaN else Math.pow(base.toDouble(), exponent.toDouble()).toFloat()
            }
            "minecraft:length" -> kotlin.math.sqrt(value.getJSONArray("inputs").map(::provider).fold(0f) { sum, x -> sum + x*x })
            "minecraft:conditional" -> if (providerCondition(value.getJSONObject("condition"))) input("on_true") else value["on_false"]?.let(::provider) ?: 0f
            "minecraft:number_dispatcher" -> dispatchedValue(value)?.let(::provider) ?: 0f
            else -> error("Unsupported float provider: $value")
        }
    }

    private fun integerProvider(source: Any): Int {
        if (source is Number) return source.toInt()
        val p = source as JSONObject
        fun input(name: String) = integerProvider(p[name]!!)
        fun checked(value: Long): Int {
            if (value !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) throw ArithmeticException("int overflow")
            return value.toInt()
        }
        return when (p.getString("type")) {
            "minecraft:score" -> values.getValue("${p.getJSONObject("target").getString("name")} ${p.getString("score")}")
            "minecraft:storage" -> (runCatching { readNbt(p.getString("storage"), p.getString("path")) }.getOrNull()?.value as? Number)
                ?.toInt() ?: p["fallback"]?.let(::integerProvider) ?: 0
            "minecraft:add" -> checked(p.getJSONArray("inputs").sumOf { integerProvider(it).toLong() })
            "minecraft:sub" -> Math.subtractExact(input("left"), input("right"))
            "minecraft:conditional" -> if (providerCondition(p.getJSONObject("condition"))) input("on_true")
                else p["on_false"]?.let(::integerProvider) ?: 0
            "minecraft:number_dispatcher" -> dispatchedValue(p)?.let(::integerProvider) ?: 0
            "minecraft:from_float" -> {
                val f = provider(p["input"]!!)
                if (!f.isFinite() || f.toDouble() < Int.MIN_VALUE || f.toDouble() >= 2147483648.0) throw ArithmeticException("float outside int range")
                f.toInt()
            }
            "minecraft:abs" -> Math.absExact(input("input"))
            "minecraft:min" -> p.getJSONArray("inputs").minOf(::integerProvider)
            "minecraft:max" -> p.getJSONArray("inputs").maxOf(::integerProvider)
            "minecraft:mod" -> input("left") % input("right")
            "minecraft:floor_mod" -> Math.floorMod(input("left"), input("right"))
            "minecraft:floor_div" -> checked(Math.floorDiv(input("left").toLong(), input("right").toLong()))
            "minecraft:pow" -> {
                var base = input("base")
                var exponent = input("exponent")
                if (exponent < 0 || base == 0 && exponent == 0) throw ArithmeticException("invalid power")
                var result = 1
                while (exponent > 0) {
                    if (exponent % 2 != 0) result = Math.multiplyExact(result, base)
                    exponent /= 2
                    if (exponent > 0) base = Math.multiplyExact(base, base)
                }
                result
            }
            else -> error("Unsupported integer provider: $p")
        }
    }

    private fun dispatchedValue(provider: JSONObject): Any? = provider.getJSONArray("cases").asSequence()
        .map { it as JSONObject }
        .firstOrNull { providerCondition(it.getJSONObject("condition")) }
        ?.get("value") ?: provider["default"]

    private fun providerCondition(p: JSONObject): Boolean = when (p.getString("type")) {
        "minecraft:all_of" -> p.getJSONArray("terms").all { providerCondition(it as JSONObject) }
        "minecraft:any_of" -> p.getJSONArray("terms").any { providerCondition(it as JSONObject) }
        "minecraft:inverted" -> !providerCondition(p.getJSONObject("term"))
        "minecraft:int_value_check", "minecraft:float_value_check" -> {
            val integer = p.getString("type") == "minecraft:int_value_check"
            fun number(x: Any) = if (integer) integerProvider(x).toDouble() else provider(x).toDouble()
            val actual = number(p["value"]!!)
            val test = p["test"]!!
            if (test is JSONObject && !test.containsKey("type"))
                (!test.containsKey("min") || actual >= number(test["min"]!!)) &&
                    (!test.containsKey("max") || actual <= number(test["max"]!!))
            else actual == number(test)
        }
        else -> error("Unsupported provider condition: $p")
    }
    init {
        val nbtPath = """(?:"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[^\s"'])+"""
        val set = Regex("scoreboard players set (\\S+ \\S+) (-?\\d+)")
        val reset = Regex("scoreboard players reset (\\S+)(?: (\\S+))?")
        val add = Regex("scoreboard players (add|remove) (\\S+ \\S+) (\\d+)")
        val operation = Regex("scoreboard players operation (\\S+ \\S+) (=|\\+=|-=|\\*=|/=|%=|><|<|>) (\\S+ \\S+)")
        val compare = Regex("execute (if|unless) score (\\S+ \\S+) (=|<|>|<=|>=) (\\S+ \\S+) (?:run (.*)|((?:if|unless) (?:score|data|function) .*))")
        val matches = Regex("execute (if|unless) score (\\S+ \\S+) matches (-?\\d+|(?:-?\\d+)?\\.\\.(?:-?\\d+)?) (?:run (.*)|((?:(?:if|unless) (?:score|data|function)|store) .*))")
        val storedOperation = Regex("execute ((?:store result score \\S+ \\S+ )+)run (scoreboard players operation .*)")
        val storedDestination = Regex("store result score (\\S+ \\S+)")
        val functionCondition = Regex("execute (if|unless) function (\\S+) (?:run (.*)|((?:if|unless) (?:score|function) .*))")
        val asIdentity = Regex("execute as (\\S+) run (.*)")
        val guardStore = Regex("execute store result storage mcfpp:system ir_branch_stack\\[0]\\.guard\\.condition byte 1 run scoreboard players get (\\S+ \\S+)")
        val guardTest = Regex("execute (if|unless) data storage mcfpp:system ir_branch_stack\\[0]\\.guard\\{condition:1b} run (.*)")
        val save = Regex("execute store result storage (\\S+) ($nbtPath) (int|byte|short|long|double) 1 run scoreboard players get (\\S+ \\S+)")
        val saveSuccess = Regex("execute store success storage (\\S+) ($nbtPath) byte 1 run (.*)")
        val saveOperation = Regex("execute store result storage (\\S+) ($nbtPath) int 1 run (scoreboard players operation (\\S+ \\S+) = \\S+ \\S+)")
        val restore = Regex("execute store result score (\\S+ \\S+) run data get storage (\\S+) ($nbtPath)(?: 1(?:\\.0)?)?")
        val setNbt = Regex("data modify storage (\\S+) ($nbtPath) set value (.*)", RegexOption.DOT_MATCHES_ALL)
        val copyNbt = Regex("data modify storage (\\S+) ($nbtPath) set from storage (\\S+) ($nbtPath)")
        val sliceString = Regex("data modify storage (\\S+) ($nbtPath) set string storage (\\S+) ($nbtPath) (-?\\d+) (-?\\d+)")
        val computeFloat = Regex("data modify storage (\\S+) ($nbtPath) set compute default float (.*)")
        val setComputedInt = Regex("data modify storage (\\S+) ($nbtPath) set compute default integer (.*)")
        val computeInt = Regex("execute store result score (\\S+ \\S+) run compute default integer (.*)")
        val insertComputedInt = Regex("data modify storage (\\S+) ($nbtPath) (append|prepend) compute default integer (.*)")
        val floatCheck = Regex("execute store success score (\\S+ \\S+) (if|unless) predicate (.*)")
        val conditionalPredicate = Regex("execute (if|unless) predicate (\\{.*\\}) run (.*)")
        val mergeNbtValue = Regex("data modify storage (\\S+) ($nbtPath) merge value (.*)")
        val mergeNbtFrom = Regex("data modify storage (\\S+) ($nbtPath) merge from storage (\\S+) ($nbtPath)")
        val clearCompound = Regex("data modify storage mcfpp:system stack_frame\\[(\\d+)]\\.(\\S+) set value \\{\\}")
        val storedScoreConditions = Regex("execute store success score (\\S+ \\S+) ((?:if|unless) score .*)")
        val storedNbtConditions = Regex("execute store success storage (\\S+) ($nbtPath) byte 1 ((?:if|unless) score .*)")
        val scoreCondition = Regex("(if|unless) score (\\S+ \\S+) (?:(=|<|>|<=|>=) (\\S+ \\S+)|matches (-?\\d+|(?:-?\\d+)?\\.\\.(?:-?\\d+)?))(?: ((?:if|unless) score .*))?")
        val storedFunctionResult = Regex("execute store result score (\\S+ \\S+) run function (\\S+)")
        val conditionalStoredFunctionResult = Regex("execute ((?:if|unless) score .*) store result score (\\S+ \\S+) run function (\\S+)")
        val insertNbt = Regex("data modify storage (\\S+) ($nbtPath) (append|prepend|insert -?\\d+) from storage (\\S+) ($nbtPath)")
        val insertNbtValue = Regex("data modify storage (\\S+) ($nbtPath) (append|prepend) value (.*)")
        val compareNbt = Regex("execute store success score (\\S+ \\S+) run data modify storage (\\S+) ($nbtPath) set from storage (\\S+) ($nbtPath)")
        val compareNbtValue = Regex("execute store success score (\\S+ \\S+) run data modify storage (\\S+) ($nbtPath) set value (.*)", RegexOption.DOT_MATCHES_ALL)
        val removeNbt = Regex("data remove storage (\\S+) ($nbtPath)")
        val testNbt = Regex("execute store success score (\\S+ \\S+) (?:run execute )?(if|unless) data storage (\\S+) ($nbtPath)")
        val conditionalNbt = Regex("execute (if|unless) data storage (\\S+) ($nbtPath) (?:run (.*)|((?:if|unless) (?:score|data|function) .*))")
        val macroCall = Regex("function (\\S+) with storage (\\S+) ($nbtPath)")
        var steps = 0
        val recentCommands = ArrayDeque<String>()
        var branchStackInitialized = false
        var identity: String? = null
        fun scoreKey(key: String): String {
            val player = key.substringBefore(' ')
            if (!player.startsWith("@")) return key
            check(player == "@s") { "Unsupported score selector: $player" }
            return "${identity ?: error("@s needs an executor identity")} ${key.substringAfter(' ')}"
        }
        fun storeScoreResult(match: MatchResult, value: Int) {
            val tag = when (match.groupValues[3]) {
                "byte" -> ByteTag(value.toByte())
                "short" -> ShortTag(value.toShort())
                "long" -> LongTag(value.toLong())
                "double" -> DoubleTag(value.toDouble())
                else -> IntTag(value)
            }
            writeNbt(match.groupValues[1], match.groupValues[2], tag)
        }
        fun scoreComparison(leftKey: String, operator: String, rightKey: String): Boolean {
            val left = values[scoreKey(leftKey)] ?: return false
            val right = values[scoreKey(rightKey)] ?: return false
            return when (operator) {
                "=" -> left == right
                "<" -> left < right
                ">" -> left > right
                "<=" -> left <= right
                ">=" -> left >= right
                else -> error(operator)
            }
        }
        fun scoreMatches(key: String, range: String): Boolean {
            val value = values[scoreKey(key)] ?: return false
            val bounds = range.split("..")
            return if (bounds.size == 1) value == range.toInt() else
                (bounds[0].isEmpty() || value >= bounds[0].toInt()) && (bounds[1].isEmpty() || value <= bounds[1].toInt())
        }
        fun testScoreConditions(conditions: String): Boolean {
            var remaining = conditions
            while (remaining.isNotEmpty()) {
                val condition = scoreCondition.matchEntire(remaining) ?: error("Unsupported score conditions: $remaining")
                val match = if (condition.groupValues[3].isNotEmpty()) {
                    scoreComparison(condition.groupValues[2], condition.groupValues[3], condition.groupValues[4])
                } else {
                    scoreMatches(condition.groupValues[2], condition.groupValues[5])
                }
                if (match != (condition.groupValues[1] == "if")) return false
                remaining = condition.groupValues[6]
            }
            return true
        }
        lateinit var execute: (String) -> Boolean
        var returnedValue = 0
        fun run(body: List<String>): Int {
            val outerValue = returnedValue
            returnedValue = 0
            try {
                for (command in body.map(String::trim).filterNot { it.isEmpty() || it.startsWith("#") }) if (execute(command)) break
                return returnedValue
            } finally {
                returnedValue = outerValue
            }
        }
        execute = command@{ command ->
            executedCommands++
            recentCommands.addLast(command)
            if (recentCommands.size > 24) recentCommands.removeFirst()
            check(++steps < commandBudget) {
                "Command execution did not terminate: target=$targetVersion steps=$steps frameDepth=$stackDepth\n" +
                    recentCommands.joinToString("\n")
            }
            storedNbtConditions.matchEntire(command)?.let {
                writeNbt(it.groupValues[1], it.groupValues[2], ByteTag(if (testScoreConditions(it.groupValues[3])) 1 else 0))
                return@command false
            }
            Regex("scoreboard objectives add (\\S+) (\\S+)(?: (.+))?").matchEntire(command)?.let {
                check(objectives.add(it.groupValues[1])) { "Objective already exists: ${it.groupValues[1]}" }
                return@command false
            }
            if (command.startsWith("summon ")) {
                check(command.startsWith("summon item 0 0 0 ")) { "Unsupported summon: $command" }
                val marker = Tag.toNBT(command.removePrefix("summon item 0 0 0 ")) as? CompoundTag
                    ?: error("Invalid bootstrap marker")
                val tags = marker.value["Tags"] as? ListTag ?: error("Missing bootstrap tags")
                check(tags.value.size == 1 && (tags.value.single() as? StringTag)?.value == "mcfpp_ptr_marker")
                check((marker.value["UUID"] as? IntArrayTag)?.value?.size == 4)
                check((marker.value["Age"]?.value as? Number)?.toInt() == -32768)
                check((marker.value["NoGravity"] as? ByteTag)?.value?.toInt() == 1)
                check((marker.value["Invulnerable"] as? ByteTag)?.value?.toInt() == 1)
                check(((marker.value["Item"] as? CompoundTag)?.value?.get("id") as? StringTag)?.value == "stone")
                bootstrapMarkers.add(marker.copy() as CompoundTag)
                return@command false
            }
            asIdentity.matchEntire(command)?.let {
                val next = it.groupValues[1]
                check(!next.startsWith("@")) { "Only one explicit executor identity is supported" }
                val previous = identity
                identity = next
                try { return@command execute(it.groupValues[2]) } finally { identity = previous }
            }
            val pushFrame = "data modify storage mcfpp:system stack_frame prepend value "
            if (command.startsWith(pushFrame)) {
                val payload = literalTag(command.removePrefix(pushFrame)) as CompoundTag
                stackOperations++
                stackDepth++
                frames.add(0, payload.value.toMutableMap())
                return@command false
            }
            if (command == "data remove storage mcfpp:system stack_frame[0]") {
                stackOperations++
                stackDepth--; check(stackDepth >= 0)
                val removed = frames.removeAt(0)
                if (frames.isEmpty()) completedRootFrame = removed.mapValues { it.value.copy() }
                return@command false
            }
            if (command == "execute unless data storage mcfpp:system ir_branch_stack run data modify storage mcfpp:system ir_branch_stack set value []") {
                if (!branchStackInitialized) { branchGuards.clear(); branchStackInitialized = true }
                return@command false
            }
            if (command == "data modify storage mcfpp:system ir_branch_stack set value []") { branchGuards.clear(); branchStackInitialized = true; return@command false }
            if (command == "data modify storage mcfpp:system ir_branch_stack prepend value {guard:{condition:0b}}") { branchGuards.add(0, 0); return@command false }
            if (command == "data remove storage mcfpp:system ir_branch_stack[0]") { branchGuards.removeAt(0); return@command false }
            guardStore.matchEntire(command)?.let { branchGuards[0] = values.getValue(scoreKey(it.groupValues[1])); return@command false }
            guardTest.matchEntire(command)?.let {
                if ((branchGuards[0] == 1) == (it.groupValues[1] == "if")) return@command execute(it.groupValues[2])
                return@command false
            }
            conditionalPredicate.matchEntire(command)?.let {
                val predicate = JSON.parseObject(it.groupValues[2], JSONReader.Feature.AllowUnQuotedFieldNames)
                if (providerCondition(predicate) == (it.groupValues[1] == "if")) return@command execute(it.groupValues[3])
                return@command false
            }
            if (Regex("return -?\\d+").matches(command)) {
                returnedValue = command.removePrefix("return ").toInt()
                return@command true
            }
            macroCall.matchEntire(command.removePrefix("return run "))?.let { call ->
                val arguments = readNbt(call.groupValues[2], call.groupValues[3]) as CompoundTag
                val replacements = arguments.value.mapValues { (_, value) ->
                    when (value) {
                        is StringTag -> value.value
                        is CompoundTag -> top.mcfpp.backend.NbtEncoding.snbt(value)
                        is FloatTag, is DoubleTag -> java.text.DecimalFormat("#", java.text.DecimalFormatSymbols(java.util.Locale.ROOT))
                            .apply { maximumFractionDigits = 15 }.format(value.value as Number)
                        else -> value.value.toString()
                    }
                }
                val body = functions.getValue(call.groupValues[1]).map { line ->
                    if (!line.startsWith("$")) line else Regex("\\$\\(([^)]+)\\)").replace(line.removePrefix("$")) { parameter ->
                        replacements.getValue(parameter.groupValues[1])
                    }
                }
                val result = run(body)
                if (command.startsWith("return run ")) {
                    returnedValue = result
                    return@command true
                }
                return@command false
            }
            if (command.startsWith("return run function ")) {
                returnedValue = run(functions.getValue(command.removePrefix("return run function ")))
                return@command true
            }
            if (command.startsWith("function ")) {
                run(functions.getValue(command.removePrefix("function ")))
                return@command false
            }
            set.matchEntire(command)?.let { values[scoreKey(it.groupValues[1])] = it.groupValues[2].toInt(); return@command false }
            reset.matchEntire(command)?.let {
                val objective = it.groupValues[2]
                if (objective.isEmpty()) {
                    val player = scoreKey("${it.groupValues[1]} __all__").substringBefore(' ')
                    values.keys.removeIf { key -> key.substringBefore(' ') == player }
                } else values.remove(scoreKey("${it.groupValues[1]} $objective"))
                return@command false
            }
            saveOperation.matchEntire(command)?.let {
                execute(it.groupValues[3])
                writeNbt(it.groupValues[1], it.groupValues[2], IntTag(values.getValue(scoreKey(it.groupValues[4]))))
                return@command false
            }
            add.matchEntire(command)?.let {
                val target = scoreKey(it.groupValues[2])
                val delta = it.groupValues[3].toInt() * if (it.groupValues[1] == "add") 1 else -1
                values[target] = values.getValue(target) + delta
                return@command false
            }
            saveSuccess.matchEntire(command)?.let { outer ->
                val nested = save.matchEntire(outer.groupValues[3]) ?: error("Unsupported nested score store: $command")
                val value = values[scoreKey(nested.groupValues[4])]
                storeScoreResult(nested, value ?: 0)
                writeNbt(outer.groupValues[1], outer.groupValues[2], ByteTag((if (value != null) 1 else 0).toByte()))
                return@command false
            }
            save.matchEntire(command)?.let {
                storeScoreResult(it, values.getValue(scoreKey(it.groupValues[4])))
                return@command false
            }
            clearCompound.matchEntire(command)?.let {
                val prefix = it.groupValues[2] + "."
                frames[it.groupValues[1].toInt()].keys.removeAll { key -> key.startsWith(prefix) }
                writeNbt("mcfpp:system", "stack_frame[${it.groupValues[1]}].${it.groupValues[2]}", CompoundTag())
                return@command false
            }
            restore.matchEntire(command)?.let {
                val value = readNbt(it.groupValues[2], it.groupValues[3])
                values[scoreKey(it.groupValues[1])] = when (value) {
                    is ListTag -> value.size
                    is ByteArrayTag -> value.value.size
                    is IntArrayTag -> value.value.size
                    is LongArrayTag -> value.value.size
                    is StringTag -> value.value.length
                    else -> {
                        val number=(value.value as Number).toDouble()
                        if(targetVersion in listOf("1.20.1","1.20.2")) {
                            val truncated=number.toInt()
                            if(number<truncated.toDouble()) truncated-1 else truncated
                        } else kotlin.math.floor(number).toInt()
                    }
                }
                return@command false
            }
            setNbt.matchEntire(command)?.let {
                writeNbt(it.groupValues[1], it.groupValues[2], literalTag(it.groupValues[3])); return@command false
            }
            sliceString.matchEntire(command)?.let {
                val value = (readNbt(it.groupValues[3], it.groupValues[4]) as StringTag).value
                fun position(raw: String): Int = raw.toInt().let { if (it < 0) value.length + it else it }
                val start = position(it.groupValues[5])
                val end = position(it.groupValues[6])
                check(start in 0..value.length && end in start..value.length)
                writeNbt(it.groupValues[1], it.groupValues[2], StringTag(value.substring(start, end)))
                return@command false
            }
            computeFloat.matchEntire(command)?.let {
                val expression = JSON.parse(it.groupValues[3], JSONReader.Feature.AllowUnQuotedFieldNames)
                val result = provider(expression)
                writeNbt(it.groupValues[1], it.groupValues[2], FloatTag(if (result.isFinite()) result else 0f))
                return@command false
            }
            computeInt.matchEntire(command)?.let {
                val expression = JSON.parseObject(it.groupValues[2], JSONReader.Feature.AllowUnQuotedFieldNames)
                values[scoreKey(it.groupValues[1])] = try { integerProvider(expression) }
                    catch (_: ArithmeticException) { failedComputations.add(command); 0 }
                return@command false
            }
            setComputedInt.matchEntire(command)?.let {
                val expression = JSON.parse(it.groupValues[3], JSONReader.Feature.AllowUnQuotedFieldNames)
                try {
                    writeNbt(it.groupValues[1], it.groupValues[2], IntTag(integerProvider(expression)))
                } catch (_: ArithmeticException) {
                    failedComputations.add(command)
                }
                return@command false
            }
            insertComputedInt.matchEntire(command)?.let {
                val expression = JSON.parse(it.groupValues[4], JSONReader.Feature.AllowUnQuotedFieldNames)
                val result = try { integerProvider(expression) } catch (_: ArithmeticException) {
                    failedComputations.add(command)
                    return@command false
                }
                val list = insertionList(it.groupValues[1], it.groupValues[2])
                list.value.add(if (it.groupValues[3] == "append") list.size else 0, IntTag(result))
                return@command false
            }
            floatCheck.matchEntire(command)?.let {
                val predicate = JSON.parseObject(it.groupValues[3], JSONReader.Feature.AllowUnQuotedFieldNames)
                check(predicate.getString("type") == "minecraft:float_value_check")
                val actual = provider(predicate["value"]!!)
                val test = predicate["test"]!!
                val matched = if (test is JSONObject && !test.containsKey("type"))
                    (!test.containsKey("min") || actual >= provider(test["min"]!!)) &&
                    (!test.containsKey("max") || actual <= provider(test["max"]!!)) else actual == provider(test)
                values[scoreKey(it.groupValues[1])] = if (matched == (it.groupValues[2] == "if")) 1 else 0
                return@command false
            }
            copyNbt.matchEntire(command)?.let {
                val value = try {
                    readNbt(it.groupValues[3], it.groupValues[4])
                } catch (_: MissingNbt) {
                    return@command false
                }
                writeNbt(it.groupValues[1], it.groupValues[2], value.copy()); return@command false
            }
            mergeNbtValue.matchEntire(command)?.let {
                mergeNbt(readNbt(it.groupValues[1], it.groupValues[2]) as CompoundTag, Tag.toNBT(it.groupValues[3]) as CompoundTag)
                return@command false
            }
            mergeNbtFrom.matchEntire(command)?.let {
                val source = readNbt(it.groupValues[3], it.groupValues[4]).copy() as CompoundTag
                mergeNbt(readNbt(it.groupValues[1], it.groupValues[2]) as CompoundTag, source)
                return@command false
            }
            compareNbt.matchEntire(command)?.let {
                val value = readNbt(it.groupValues[4], it.groupValues[5])
                val changed = readNbt(it.groupValues[2], it.groupValues[3]) != value
                writeNbt(it.groupValues[2], it.groupValues[3], value.copy())
                values[scoreKey(it.groupValues[1])] = if (changed) 1 else 0
                return@command false
            }
            compareNbtValue.matchEntire(command)?.let {
                val value = literalTag(it.groupValues[4])
                val old = runCatching { readNbt(it.groupValues[2], it.groupValues[3]) }.getOrNull()
                writeNbt(it.groupValues[2], it.groupValues[3], value.copy())
                values[scoreKey(it.groupValues[1])] = if (old != value) 1 else 0
                return@command false
            }
            insertNbtValue.matchEntire(command)?.let {
                val list = insertionList(it.groupValues[1], it.groupValues[2])
                val value = Tag.toNBT(it.groupValues[4])
                list.value.add(if (it.groupValues[3] == "append") list.size else 0, value)
                return@command false
            }
            insertNbt.matchEntire(command)?.let {
                val path = it.groupValues[5]
                val value = readNbt(it.groupValues[4], path.removeSuffix("[]"))
                val elements = if (path.endsWith("[]")) (value as ListTag).value.map { tag -> tag.copy() } else listOf(value.copy())
                val list = insertionList(it.groupValues[1], it.groupValues[2])
                val position = when (it.groupValues[3]) {
                    "append" -> list.size
                    "prepend" -> 0
                    else -> it.groupValues[3].removePrefix("insert ").toInt().let { index -> if (index < 0) list.size + index + 1 else index }
                }
                if (position in 0..list.size) list.value.addAll(position, elements)
                return@command false
            }
            removeNbt.matchEntire(command)?.let {
                removeNbt(it.groupValues[1], it.groupValues[2])
                return@command false
            }
            conditionalNbt.matchEntire(command)?.let {
                val present = testNbtPath(it.groupValues[2], it.groupValues[3])
                if (present == (it.groupValues[1] == "if")) return@command execute(
                    if (it.groupValues[5].isNotEmpty()) "execute ${it.groupValues[5]}" else it.groupValues[4])
                return@command false
            }
            testNbt.matchEntire(command)?.let {
                val matches = testNbtPath(it.groupValues[3], it.groupValues[4])
                values[scoreKey(it.groupValues[1])] = if (matches == (it.groupValues[2] == "if")) 1 else 0
                return@command false
            }
            storedScoreConditions.matchEntire(command)?.let {
                values[scoreKey(it.groupValues[1])] = if (testScoreConditions(it.groupValues[2])) 1 else 0
                return@command false
            }
            storedFunctionResult.matchEntire(command)?.let {
                values[scoreKey(it.groupValues[1])] = run(functions.getValue(it.groupValues[2]))
                return@command false
            }
            conditionalStoredFunctionResult.matchEntire(command)?.let {
                if (testScoreConditions(it.groupValues[1])) {
                    values[scoreKey(it.groupValues[2])] = run(functions.getValue(it.groupValues[3]))
                }
                return@command false
            }
            operation.matchEntire(command)?.let {
                val target = scoreKey(it.groupValues[1])
                val right = values.getValue(scoreKey(it.groupValues[3]))
                if (it.groupValues[2] == "><") {
                    val source = scoreKey(it.groupValues[3])
                    val left = values.getValue(target)
                    values[target] = right
                    values[source] = left
                    return@command false
                }
                if (it.groupValues[2] in setOf("/=", "%=") && right == 0) {
                    failedScoreOperations.add(command)
                    return@command false
                }
                values[target] = when (it.groupValues[2]) {
                    "=" -> right
                    "+=" -> values.getValue(target) + right
                    "-=" -> values.getValue(target) - right
                    "*=" -> values.getValue(target) * right
                    "/=" -> Math.floorDiv(values.getValue(target), right)
                    "%=" -> Math.floorMod(values.getValue(target), right)
                    "<" -> minOf(values.getValue(target), right)
                    ">" -> maxOf(values.getValue(target), right)
                    else -> error(command)
                }
                return@command false
            }
            storedOperation.matchEntire(command)?.let {
                val body = it.groupValues[2]
                val target = operation.matchEntire(body)?.groupValues?.get(1) ?: error(body)
                val failures = failedScoreOperations.size
                execute(body)
                val result = if (failedScoreOperations.size > failures) 0 else values.getValue(scoreKey(target))
                storedDestination.findAll(it.groupValues[1]).forEach { destination ->
                    values[scoreKey(destination.groupValues[1])] = result
                }
                return@command false
            }
            compare.matchEntire(command)?.let {
                val condition = scoreComparison(it.groupValues[2], it.groupValues[3], it.groupValues[4])
                if (condition == (it.groupValues[1] == "if")) return@command execute(
                    if (it.groupValues[6].isNotEmpty()) "execute ${it.groupValues[6]}" else it.groupValues[5])
                return@command false
            }
            matches.matchEntire(command)?.let {
                val match = scoreMatches(it.groupValues[2], it.groupValues[3])
                if (match == (it.groupValues[1] == "if")) return@command execute(
                    if (it.groupValues[5].isNotEmpty()) "execute ${it.groupValues[5]}" else it.groupValues[4])
                return@command false
            }
            functionCondition.matchEntire(command)?.let {
                val nonzero = run(functions.getValue(it.groupValues[2])) != 0
                if (nonzero == (it.groupValues[1] == "if")) return@command execute(
                    if (it.groupValues[4].isNotEmpty()) "execute ${it.groupValues[4]}" else it.groupValues[3])
                return@command false
            }
            if (command.startsWith("say ")) { messages.add(command.removePrefix("say ")); return@command false }
            if (command.startsWith("tellraw @a ")) {
                messages.add(literalCommandText(command.removePrefix("tellraw @a ")) { source, path, plain ->
                    val tag = readNbt(source, path)
                    val value = tag.value
                    when {
                        value is String -> value
                        plain && value is Number -> value.toString()
                        else -> Tag.toSNBT(tag)
                    }
                })
                return@command false
            }
            if (command.startsWith("say ")) {
                messages.add(command.removePrefix("say "))
                return@command false
            }
            error("Unsupported command: $command")
        }
        run(commands)
    }
    private fun readProduced(value: top.mcfpp.core.lang.Var<*>, register: String): Int {
        val binding = requireNotNull(value.storageBinding) { "No producer location for '$register'" }
        val layout = binding.data.layoutAt(binding.place)
        if (layout is top.mcfpp.analysis.StorageLayout.Scoreboard)
            return values.getValue("${layout.player} ${layout.objective}")
        val address = binding.path.toCommandPart().analyze()
        val match = Regex("storage (\\S+) (.+)").matchEntire(address)
            ?: error("Unsupported produced address: $address")
        val source = match.groupValues[1]
        val path = match.groupValues[2]
        val completedPath = Regex("stack_frame\\[0]\\.(.+)").matchEntire(path)
        val tag = if (source == "mcfpp:system" && frames.isEmpty() && completedPath != null) {
            val completed = requireNotNull(completedRootFrame) { "No completed root frame for $address" }
            getNbt(completed, completedPath.groupValues[1])
        } else readNbt(source, path)
        return when (tag) {
            is IntTag -> tag.value
            is ByteTag -> tag.value.toInt()
            is ShortTag -> tag.value.toInt()
            else -> error("Expected an int/byte producer at $address, got $tag")
        }
    }
    fun read(value: MCInt) = readProduced(value, "${value.name} ${value.sbObject}")
    fun read(value: ScoreBool) = readProduced(value, "${value.name} ${value.boolObject}")
}
