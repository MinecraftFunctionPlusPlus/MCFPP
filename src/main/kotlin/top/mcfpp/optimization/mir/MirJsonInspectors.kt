package top.mcfpp.optimization.mir

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import com.alibaba.fastjson2.JSONReader
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.collection.ListTag

/** Decode component and provider addresses before comparing them with command operands. */
internal object MirJsonInspectors {
    private val styleFlags = setOf("bold", "italic", "underlined", "strikethrough", "obfuscated")
    private val dataTypes = setOf("minecraft:storage", "storage")
    private val scoreTypes = setOf("minecraft:score", "score")

    internal data class References(
        val storage: List<MirLocation.Nbt>,
        val scores: List<MirLocation.Score>,
        val strings: List<String>,
        val unresolved: Boolean,
    )

    fun parse(text: String): Any? =
        runCatching { JSON.parse(text, JSONReader.Feature.AllowUnQuotedFieldNames) }.getOrNull()
            ?: runCatching { NbtEncoding.parse(text).asValue() }.getOrNull()

    fun parseObject(text: String): JSONObject? =
        if (text.startsWith('{')) parse(text) as? JSONObject else null

    private fun Tag<*>.asValue(): Any? = when (this) {
        is CompoundTag -> JSONObject().also { objectValue ->
            value.forEach { (key, child) -> objectValue[key] = child.asValue() }
        }
        is ListTag -> map { it.asValue() }
        else -> value
    }

    fun isLiteralText(payload: String): Boolean = safeText(parse(payload), allowReferences = false)

    fun isInspectableText(payload: Any?): Boolean = safeText(payload, allowReferences = true)

    fun compactPlainText(payload: String): String? = plainText(parse(payload))?.takeUnless { '\u00a7' in it }

    fun renderProvider(value: Any?): String = when (value) {
        null -> "null"
        is String -> JSON.toJSONString(value)
        is Number, is Boolean -> value.toString()
        is Map<*, *> -> value.entries.joinToString(",", "{", "}") { (key, child) ->
            val name = key as? String ?: return@joinToString "${JSON.toJSONString(key.toString())}:${renderProvider(child)}"
            val encoded = if (name.isNotEmpty() && name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "_+-" })
                name else JSON.toJSONString(name)
            "$encoded:${renderProvider(child)}"
        }
        is List<*> -> value.joinToString(",", "[", "]", transform = ::renderProvider)
        else -> JSON.toJSONString(value)
    }

    fun extractNbtStorageRefs(payload: String): List<MirLocation.Nbt> = references(parse(payload)).storage
    fun extractScoreRefs(payload: String): List<MirLocation.Score> = references(parse(payload)).scores
    fun extractProviderStorageRefs(expr: String): List<MirLocation.Nbt> = references(parse(expr)).storage
    fun extractProviderScoreRefs(expr: String): List<MirLocation.Score> = references(parse(expr)).scores
    fun isContextFreeProvider(expr: String): Boolean = isContextFreeProvider(parse(expr))

    /** Rewrite provider addresses and retain their fallback, including references in predicates. */
    fun rebaseProviderStorage(node: Any?, from: MirLocation.Nbt, to: MirLocation.Nbt): Any? {
        val storage = to.target as? MirLocation.NbtTarget.Storage ?: return node
        fun rewrite(value: Any?): Any? = when (value) {
            is Map<*, *> -> {
                val children = value.mapValues { (_, child) -> rewrite(child) }
                val source = if (value["type"] in dataTypes && value["path"] is String) storageReference(value) else null
                if (source != null && source.target == from.target && from.path.isPrefixOf(source.path)) {
                    val projected = source.path.segments.drop(from.path.segments.size)
                    if (projected.any { it !is NbtSegment.Field && it !is NbtSegment.Index }) children
                    else children + mapOf("storage" to storage.storage,
                        "path" to to.path.copy(segments = to.path.segments + projected).renderOperand())
                } else children
            }
            is List<*> -> value.map(::rewrite)
            else -> value
        }
        return rewrite(node)
    }

    /** Rebind storage operands, including those used by local fallbacks and predicates. */
    fun substituteProviderStorage(node: Any, bind: (MirLocation.Nbt, Map<*, *>) -> Any?): Any? {
        fun visit(value: Any): Any? {
            when (value) {
                is Map<*, *> -> {
                    val children = linkedMapOf<Any?, Any?>()
                    for ((key, child) in value) children[key] = if (child == null) null else visit(child) ?: return null
                    val source = if (value["type"] in dataTypes) storageReference(value) ?: return null else return children
                    return bind(source, children)
                }
                is List<*> -> return value.map { visit(it ?: return null) ?: return null }
                else -> return value
            }
        }
        return visit(node)
    }

    fun replaceProviderScore(expr: String, from: MirLocation.Score, to: MirLocation.Score): String? {
        val parsed = parse(expr)
        fun rewrite(node: Any?): Any? = when (node) {
            is Map<*, *> -> {
                val children = node.mapValues { (_, value) -> rewrite(value) }
                if (node["type"] in scoreTypes && providerScore(node) == from) {
                    val target = if (to.player == "@s") mapOf("type" to "minecraft:context", "target" to "this")
                        else mapOf("type" to "minecraft:fixed", "name" to to.player)
                    children + mapOf("target" to target, "score" to to.objective)
                } else children
            }
            is List<*> -> node.map(::rewrite)
            else -> node
        }
        val rewritten = rewrite(parsed)
        return if (rewritten == parsed) null else renderProvider(rewritten)
    }

    internal fun references(value: Any?): References {
        val storage = mutableListOf<MirLocation.Nbt>()
        val scores = mutableListOf<MirLocation.Score>()
        val strings = mutableListOf<String>()
        var unresolved = false
        val pending = ArrayDeque<Any>()
        if (value != null) pending.addLast(value)
        while (pending.isNotEmpty()) when (val node = pending.removeLast()) {
            is Map<*, *> -> {
                val type = node["type"]
                if (type in dataTypes || node.containsKey("storage") && (node.containsKey("nbt") || node.containsKey("path"))) {
                    val ref = storageReference(node)
                    if (ref == null) unresolved = true else storage += ref
                }
                if (type in scoreTypes && node["score"] !is Map<*, *>) {
                    val ref = providerScore(node)
                    if (ref == null) unresolved = true else scores += ref
                }
                if (node["score"] is Map<*, *>) {
                    val ref = textScore(node)
                    if (ref == null) unresolved = true else scores += ref
                }
                if (node["nbt"] is String && node["interpret"] != null && !falseFlag(node["interpret"])) unresolved = true
                node.values.filterNotNullTo(pending)
            }
            is List<*> -> node.filterNotNullTo(pending)
            is String -> strings += node
        }
        return References(storage, scores, strings, unresolved)
    }

    internal fun isContextFreeProvider(node: Any?) = isInspectableProvider(node, allowExecutor = false)

    internal fun isInspectableProvider(node: Any?, allowExecutor: Boolean, depth: Int = 0): Boolean {
        if (depth > 32) return false
        if (node is Number) return true
        if (node !is Map<*, *>) return false
        fun provider(value: Any?) = isInspectableProvider(value, allowExecutor, depth + 1)
        fun predicate(value: Any?) = isInspectablePredicate(value, allowExecutor, depth + 1)
        fun fallback() = !node.containsKey("fallback") || provider(node["fallback"])
        fun optional(field: String) = !node.containsKey(field) || provider(node[field])
        return when (typeName(node["type"])) {
            "constant" -> node["value"] is Number
            "storage" -> storageReference(node) != null && fallback()
            "score" -> providerScore(node)?.let { !it.isSelectorOrWildcard || allowExecutor && it.player == "@s" } == true && fallback()
            "add", "mul", "min", "max", "length" -> when (val inputs = node["inputs"]) {
                is List<*> -> inputs.isNotEmpty() && inputs.all(::provider)
                else -> provider(inputs)
            }
            "sub", "div", "mod", "floor_div", "floor_mod" -> provider(node["left"]) && provider(node["right"])
            "from_int", "from_float", "negate", "abs", "sqrt", "sin", "cos",
            "ceil", "floor", "round", "truncate" -> provider(node["input"])
            "pow" -> provider(node["base"]) && provider(node["exponent"])
            "conditional" -> predicate(node["condition"]) && provider(node["on_true"]) && optional("on_false")
            "number_dispatcher" -> (node["cases"] as? List<*>)?.all {
                it is Map<*, *> && predicate(it["condition"]) && provider(it["value"])
            } == true && optional("default")
            else -> false
        }
    }

    internal fun isInspectablePredicate(node: Any?, allowExecutor: Boolean, depth: Int = 0): Boolean {
        if (depth > 32 || node !is Map<*, *>) return false
        fun provider(value: Any?) = isInspectableProvider(value, allowExecutor, depth + 1)
        fun predicate(value: Any?) = isInspectablePredicate(value, allowExecutor, depth + 1)
        return when (typeName(node["type"])) {
            "inverted" -> predicate(node["term"])
            "all_of", "any_of" -> (node["terms"] as? List<*>)?.all(::predicate) == true
            "int_value_check", "float_value_check" -> {
                val test = node["test"]
                provider(node["value"]) && if (test is Map<*, *> && !test.containsKey("type"))
                    test.keys.all { it == "min" || it == "max" } && test.values.all(::provider)
                else provider(test)
            }
            else -> false
        }
    }

    private fun typeName(type: Any?) = (type as? String)?.removePrefix("minecraft:")

    private fun storageReference(node: Map<*, *>): MirLocation.Nbt? {
        val storage = (node["storage"] as? String)?.takeIf { it.isNotEmpty() && "$(" !in it } ?: return null
        val path = (node["nbt"] as? String ?: node["path"] as? String)?.let(NbtPathParser::parse) ?: return null
        return MirLocation.Nbt(MirLocation.NbtTarget.Storage(StorageId.normalize(storage)), path)
    }

    private fun providerScore(node: Map<*, *>): MirLocation.Score? {
        val target = node["target"] as? Map<*, *> ?: return null
        if (typeName(target["type"]) == "context" && target["target"] == "this") return score("@s", node["score"])
        if (target["type"] != null && typeName(target["type"]) != "fixed") return null
        return score(target["name"], node["score"])
    }

    private fun textScore(node: Map<*, *>): MirLocation.Score? {
        val score = node["score"] as? Map<*, *> ?: return null
        return score(score["name"], score["objective"])
    }

    private fun score(name: Any?, objective: Any?): MirLocation.Score? {
        if (name !is String || objective !is String || "$(" in name || "$(" in objective) return null
        return MirLocation.Score(name, objective)
    }

    private fun falseFlag(value: Any?) = value == false || value == 0.toByte()

    private fun plainText(node: Any?, depth: Int = 0): String? {
        if (depth > 32) return null
        return when (node) {
            is String -> node
            is List<*> -> if (node.isEmpty()) null else buildString {
                for (child in node) append(plainText(child, depth + 1) ?: return null)
            }
            is Map<*, *> -> {
                if (node.keys.any { it !in setOf("text", "type", "extra") } ||
                    node.containsKey("type") && node["type"] != "text") return null
                val text = node["text"] as? String ?: return null
                if (!node.containsKey("extra")) return text
                val extra = node["extra"] as? List<*> ?: return null
                text + (plainText(extra, depth + 1) ?: return null)
            }
            else -> null
        }
    }

    private fun safeText(node: Any?, allowReferences: Boolean, depth: Int = 0): Boolean {
        if (depth > 32) return false
        fun text(child: Any?) = safeText(child, allowReferences, depth + 1)
        fun texts(children: Any?) = children is List<*> && children.isNotEmpty() && children.all(::text)
        if (node is String) return true
        if (node is List<*>) return texts(node)
        if (node !is Map<*, *>) return false
        val (content, type) = when {
            node["text"] is String -> "text" to "text"
            node["keybind"] is String -> "keybind" to "keybind"
            node["translate"] is String -> "translate" to "translatable"
            allowReferences && textScore(node) != null -> "score" to "score"
            allowReferences && node["nbt"] is String && storageReference(node) != null -> "nbt" to "nbt"
            else -> return false
        }
        return node.entries.all { (key, value) ->
            when (key) {
                content -> true
                "type" -> value == type
                "extra" -> texts(value)
                "with" -> content == "translate" && texts(value)
                "fallback" -> content == "translate" && value is String
                "insertion", "font", "color" -> value is String
                in styleFlags -> value is Boolean || value == 0.toByte() || value == 1.toByte()
                "storage" -> content == "nbt"
                "plain", "interpret" -> content == "nbt" && (key == "plain" || falseFlag(value))
                "separator" -> content == "nbt" && text(value)
                "hover_event", "hoverEvent" -> value is Map<*, *> && value["action"] == "show_text" &&
                    text(value["value"] ?: value["contents"])
                "click_event", "clickEvent" -> value is Map<*, *> && value["action"] in setOf("suggest_command", "run_command") &&
                    ((value["command"] ?: value["value"]) as? String)?.none { it.isISOControl() || it == '\u00a7' } == true
                else -> false
            }
        }
    }
}
