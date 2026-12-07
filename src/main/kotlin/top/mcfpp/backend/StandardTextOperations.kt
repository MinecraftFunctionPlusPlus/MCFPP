package top.mcfpp.backend

import com.alibaba.fastjson2.JSON
import top.mcfpp.Project
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.TextStyle
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.TargetCapabilities
import top.mcfpp.core.lang.JsonText
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.nbt.MCString
import top.mcfpp.lib.NBTPath
import top.mcfpp.mni.NativeCallContext
import top.mcfpp.mni.JsonTextData
import top.mcfpp.mni.TextData
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.ByteTag
import top.mcfpp.nbt.tags.primitive.IntTag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.NBTUtil.toJava

/** Value builders copy NBT fields rather than interpolate user strings into command syntax. */
object StandardTextOperations {
    val modernEvents: Boolean get() = TargetCapabilities.forVersion(Project.config.version)?.let {
        it.packFormat != null || (it.legacyPackFormat ?: 0) >= 71
    } == true

    private fun copy(tag: Tag<*>): Tag<*> = NbtEncoding.parse(NbtEncoding.snbt(tag))
    private fun snapshot(root: Tag<*>): CompilerValue.Nbt =
        CompilerValue.Nbt(NbtEncoding.snbt(if (root is ListTag) root else ListTag().apply { add(root) }))
    private fun literal(root: Tag<*>): JsonText = StorageAccess.literal(MCFPPBaseType.JsonText, snapshot(root)) as JsonText
    private fun leaf(value: String = "") = CompoundTag("type" to StringTag("text"), "text" to StringTag(value))
    fun plain(value: String): JsonText = literal(leaf(value))
    fun empty(): JsonText = plain("")
    private fun emit(command: Command) = Function.addCommands(command.buildMacroFunction())
    private fun field(result: JsonText, name: String) = StorageAccess.ensure(result).path.intIndex(0).memberIndex(name)
    private fun payload(value: CompilerValue?): CompilerValue? = if (value is CompilerValue.Typed) payload(value.payload) else value
    private fun knownString(value: Var<*>) = (payload(StorageAccess.snapshot(value)) as? CompilerValue.Text)?.value
    private fun scalarText(value: CompilerValue?): String? = when (val known = payload(value)) {
        is CompilerValue.Text -> known.value
        is CompilerValue.Integral -> known.value.toString()
        is CompilerValue.Bool -> known.value.toString()
        else -> null
    }

    /** Only these native builders reduce to closed text without running a provider. */
    internal fun foldKnown(method: java.lang.reflect.Method, receiver: CompilerValue?,
                           arguments: List<CompilerValue>): CompilerValue? {
        if (method.declaringClass == TextData::class.java && receiver == null) {
            return when (method.name) {
                "empty" -> if (arguments.isEmpty()) snapshot(leaf()) else null
                "ofString", "ofInt", "ofBool" -> scalarText(arguments.singleOrNull())?.let { snapshot(leaf(it)) }
                "fromJson" -> scalarText(arguments.singleOrNull())?.let { runCatching { snapshot(parseJson(it)) }.getOrNull() }
                else -> foldComponent(method.name, arguments)
            }
        }
        if (method.declaringClass != JsonTextData::class.java) return null
        val source = closedText(receiver) ?: return null
        val argument = arguments.singleOrNull()
        val result = when (method.name) {
            "toText" -> return snapshot(source)
            "toJson" -> return CompilerValue.Text(json(source))
            "color" -> {
                val color = (payload(argument) as? CompilerValue.Text)?.value ?: return null
                if (!validColor(color) || color.startsWith("#") && beforeMinecraft116()) return null
                styled(source, "color", StringTag(color))
            }
            "colorRgb" -> {
                val rgb = (payload(argument) as? CompilerValue.Integral)?.value ?: return null
                if (rgb !in 0..0xffffff || beforeMinecraft116()) return null
                styled(source, "color", StringTag("#${rgb.toString(16).padStart(6, '0')}"))
            }
            "font", "insertion" -> {
                val value = (payload(argument) as? CompilerValue.Text)?.value ?: return null
                if (method.name == "font" && beforeMinecraft116()) return null
                styled(source, method.name, StringTag(value))
            }
            "bold", "italic", "underlined", "strikethrough", "obfuscated" ->
                if (arguments.isEmpty()) styled(source, method.name, ByteTag(1)) else return null
            "boldValue", "italicValue", "underlinedValue", "strikethroughValue", "obfuscatedValue" -> {
                val flag = (payload(argument) as? CompilerValue.Bool)?.value ?: return null
                styled(source, method.name.removeSuffix("Value"), ByteTag(if (flag) 1 else 0))
            }
            "append", "plusText" -> joined(source, closedText(argument) ?: return null)
            "appendString", "plusString" -> {
                val value = (payload(argument) as? CompilerValue.Text)?.value ?: return null
                joined(source, ListTag().apply { add(leaf(value)) })
            }
            "hover" -> styled(source, hoverProperty(), textEvent("show_text", hoverValueKey(), closedText(argument) ?: return null))
            "suggestCommand", "runCommand", "openUrl", "copyToClipboard", "changePage" -> {
                val action = when (method.name) {
                    "suggestCommand" -> "suggest_command"
                    "runCommand" -> "run_command"
                    "openUrl" -> "open_url"
                    "copyToClipboard" -> "copy_to_clipboard"
                    else -> "change_page"
                }
                val value = if (action == "change_page") {
                    val page = (payload(argument) as? CompilerValue.Integral)?.value ?: return null
                    if (page !in 1..Int.MAX_VALUE.toLong()) return null
                    if (modernEvents) IntTag(page.toInt()) else StringTag(page.toString())
                } else {
                    val string = (payload(argument) as? CompilerValue.Text)?.value ?: return null
                    if (!validClickArgument(action, string)) return null
                    StringTag(string)
                }
                styled(source, clickProperty(), textEvent(action, clickValueKey(action), value))
            }
            else -> return null
        }
        return snapshot(result)
    }

    private fun foldComponent(name: String, arguments: List<CompilerValue>): CompilerValue? {
        val (kind, fields) = when (name) {
            "keybind" -> "keybind" to listOf("keybind")
            "translateKey" -> "translatable" to listOf("translate")
            "translateArgs" -> "translatable" to listOf("translate", "with")
            "translateFallback" -> "translatable" to listOf("translate", "with", "fallback")
            "selector" -> "selector" to listOf("selector")
            "selectorSeparator" -> "selector" to listOf("selector", "separator")
            "score" -> "score" to listOf("name", "objective")
            "nbtStorage" -> "nbt" to listOf("storage", "nbt", "interpret")
            else -> return null
        }
        if (fields.size != arguments.size) return null
        val component = CompoundTag("type" to StringTag(kind))
        val destination = if (kind == "score") CompoundTag().also { component.put("score", it) } else component
        for ((key, value) in fields.zip(arguments)) {
            val tag = when (key) {
                "with" -> {
                    val type = top.mcfpp.type.MCFPPListType(MCFPPBaseType.JsonText)
                    StorageAccess.snapshotTag(value, type.typeId, mapOf(type.typeId to type))
                }
                "separator" -> closedText(value)
                "interpret" -> (payload(value) as? CompilerValue.Bool)?.let { ByteTag(if (it.value) 1 else 0) }
                else -> (payload(value) as? CompilerValue.Text)?.let { StringTag(it.value) }
            } ?: return null
            destination.put(key, tag)
        }
        return snapshot(component)
    }

    private fun closedText(value: CompilerValue?): ListTag? {
        val nbt = payload(value) as? CompilerValue.Nbt ?: return null
        return (NbtEncoding.parse(nbt.snbt) as? ListTag)?.takeIf { it.all { child -> child is CompoundTag } }
    }

    fun json(tag: Tag<*>): String {
        val flags = setOf("bold", "italic", "underlined", "strikethrough", "obfuscated", "interpret", "plain")
        fun value(tag: Tag<*>, key: String? = null): Any = when (tag) {
            is CompoundTag -> tag.value.mapValues { (name, child) -> value(child, name) }
            is ListTag -> tag.map { value(it) }
            else -> tag.toJava().let { if (key in flags && it is Number) it.toInt() != 0 else it }
        }
        return JSON.toJSONString(value(tag))
    }

    fun toJson(context: NativeCallContext) = context.withAdapters { receiver, _ ->
        val tag = StorageAccess.constantEncoding(receiver)
        if (tag == null) LogProcessor.error("text.toJson requires compile-time text; runtime text is already stored as structured NBT")
        else context.publishResult(MCString(StringTag(json(tag))))
    }

    fun of(context: NativeCallContext) = context.withArguments { args ->
        ofScalar(args[0])?.let(context::publishResult)
    }

    internal fun ofScalar(value: Var<*>): JsonText? {
        val text = scalarText(StorageAccess.snapshot(value))
        if (text != null) return literal(leaf(text))
        val result = empty()
        StorageAccess.materialize(result)
        when (value.type) {
            MCFPPBaseType.String -> StorageAccess.encodeTo(field(result, "text"), value)
            MCFPPBaseType.Bool -> {
                val score = StorageAccess.booleanRegister(value as ScoreBool)
                emit(Commands.dataSetValue(field(result, "text"), StringTag("false")))
                emit(Command("execute if score ${score.player} ${score.objective} matches 1 run")
                    .build(Commands.dataSetValue(field(result, "text"), StringTag("true"))))
            }
            MCFPPBaseType.Int -> {
                val target = TargetCapabilities.forVersion(Project.config.version)
                if (target == null || target.legacyPackFormat?.let { it < 12 } == true) {
                    LogProcessor.error("Text.of(runtime int) requires Minecraft 1.19.4 or newer; use Text.score for a live score component")
                    return null
                }
                val scratch = NBTPath.stack.intIndex(0).memberIndex(top.mcfpp.util.TempPool.getVarIdentify())
                StorageAccess.encodeTo(scratch, value)
                emit(Command("data modify").build(field(result, "text").toCommandPart()).build("set string").build(scratch.toCommandPart()))
            }
            else -> error("Unsupported Text.of type")
        }
        return StorageAccess.publishNbt(result)
    }

    fun component(context: NativeCallContext, kind: String, names: List<String>) = context.withArguments { args ->
        val base = CompoundTag("type" to StringTag(kind))
        if (args.indices.all { StorageAccess.constantEncoding(args[it]) != null }) {
            names.forEachIndexed { index, key -> base.put(key, copy(StorageAccess.constantEncoding(args[index])!!)) }
            context.publishResult(literal(base)); return@withArguments
        }
        val result = literal(base)
        StorageAccess.materialize(result)
        names.forEachIndexed { index, key -> StorageAccess.encodeTo(field(result, key), args[index]) }
        StorageAccess.publishNbt(result); context.publishResult(result)
    }

    fun score(context: NativeCallContext) = nestedComponent(context, "score", "score", listOf("name", "objective"))
    fun nbtStorage(context: NativeCallContext) = component(context, "nbt", listOf("storage", "nbt", "interpret"))
    private fun nestedComponent(context: NativeCallContext, kind: String, key: String, names: List<String>) = context.withArguments { args ->
        if (args.all { StorageAccess.constantEncoding(it) != null }) {
            val fields = CompoundTag()
            names.forEachIndexed { index, name -> fields.put(name, copy(StorageAccess.constantEncoding(args[index])!!)) }
            context.publishResult(literal(CompoundTag("type" to StringTag(kind), key to fields)))
            return@withArguments
        }
        val result = literal(CompoundTag("type" to StringTag(kind), key to CompoundTag()))
        StorageAccess.materialize(result)
        names.forEachIndexed { index, name -> StorageAccess.encodeTo(field(result, key).memberIndex(name), args[index]) }
        StorageAccess.publishNbt(result); context.publishResult(result)
    }

    fun style(context: NativeCallContext, key: String, enabled: Boolean? = null) = context.withAdapters { receiver, args ->
        val value = if (enabled != null) ScoreBool(enabled) else args[0]
        if (key == "color") {
            val color = knownString(value)
            if (color == null || !validColor(color)) {
                LogProcessor.error("text.color requires a compile-time Minecraft color name or #RRGGBB")
                return@withAdapters
            }
        }
        if (key == "font" && beforeMinecraft116()) {
            LogProcessor.error("text.font requires Minecraft 1.16 or newer"); return@withAdapters
        }
        context.publishResult(withField(receiver as JsonText, key, value))
    }

    fun colorRgb(context: NativeCallContext) = context.withAdapters { receiver, args ->
        val rgb = (payload(StorageAccess.snapshot(args[0])) as? CompilerValue.Integral)?.value
        if (rgb == null || rgb !in 0..0xffffff) { LogProcessor.error("text.color requires a compile-time RGB integer in 0..0xffffff"); return@withAdapters }
        context.publishResult(withField(receiver as JsonText, "color", MCString(StringTag("#${rgb.toString(16).padStart(6, '0')}"))))
    }

    private val colors = setOf("black", "dark_blue", "dark_green", "dark_aqua", "dark_red", "dark_purple", "gold", "gray",
        "dark_gray", "blue", "green", "aqua", "red", "light_purple", "yellow", "white")
    private val rgbColor = Regex("#[0-9a-fA-F]{6}")
    internal fun validColor(value: String) = value in colors || rgbColor.matches(value)

    fun readStyle(source: JsonText, style: TextStyle): Var<*> {
        val fallback = StorageAccess.literal(style.type, style.default)
        val components = StorageAccess.constantEncoding(source) as? ListTag
        if (components != null) {
            return style.read(components)?.let { StorageAccess.literal(style.type, it) } ?: fallback
        }
        StorageAccess.materialize(source)
        val path = field(source, style.key)
        if (fallback is ScoreBool) {
            Function.addCommand("scoreboard players set ${fallback.name} ${fallback.boolObject} 0")
            emit(Command("execute if data").build(path.toCommandPart()).build("store result score ${fallback.name} ${fallback.boolObject} run data get")
                .build(path.toCommandPart()))
            StorageAccess.publishBoolean(fallback, top.mcfpp.analysis.StorageLayout.Scoreboard(fallback.name, fallback.boolObject.toString()))
        } else {
            StorageAccess.materialize(fallback)
            emit(Command("execute if data").build(path.toCommandPart()).build("run")
                .build(Commands.dataSetFrom(StorageAccess.ensure(fallback).path, path)))
            StorageAccess.publishNbt(fallback)
        }
        return fallback
    }

    fun withField(source: JsonText, key: String, value: Var<*>): JsonText {
        if (key == "color" && knownString(value)?.let(::validColor) != true) {
            LogProcessor.error("text.color requires a compile-time Minecraft color name or #RRGGBB")
            return empty().apply { isError = true }
        }
        if ((key == "font" || key == "color" && knownString(value)?.startsWith("#") == true) && beforeMinecraft116()) {
            LogProcessor.error("Custom fonts and RGB text colors require Minecraft 1.16 or newer")
            return empty().apply { isError = true }
        }
        val original = StorageAccess.constantEncoding(source) as? ListTag
        val encoded = StorageAccess.constantEncoding(value)
        if (original != null && encoded != null) return literal(styled(original, key, encoded))
        val result = StorageAccess.capture(source) as JsonText
        StorageAccess.materialize(result)
        StorageAccess.encodeTo( StorageAccess.ensure(result).path.iteratorIndex().memberIndex(key), value)
        StorageAccess.publishNbt(result)
        return result
    }

    private fun styled(original: ListTag, key: String, encoded: Tag<*>): ListTag = (copy(original) as ListTag).apply {
        forEach { (it as CompoundTag).put(key, copy(encoded)) }
    }

    private fun beforeMinecraft116() = listOf("1.13", "1.14", "1.15").any { Project.config.version.startsWith(it) }
    private fun clickProperty() = if (modernEvents) "click_event" else "clickEvent"
    private fun clickValueKey(action: String) = if (!modernEvents) "value" else when (action) {
        "open_url" -> "url"
        "run_command", "suggest_command" -> "command"
        "change_page" -> "page"
        else -> "value"
    }
    private fun validClickCommand(value: String) = value.none { it.code < 32 || it == '\u007f' || it == '\u00a7' }
    private fun validClickArgument(action: String, value: String): Boolean = when (action) {
        "open_url" -> runCatching { java.net.URI(value) }.getOrNull()?.let {
            it.scheme?.lowercase() in setOf("http", "https") && !it.host.isNullOrEmpty()
        } == true
        "suggest_command", "run_command" -> validClickCommand(value)
        "copy_to_clipboard" -> TargetCapabilities.forVersion(Project.config.version)?.legacyPackFormat != 4
        else -> true
    }
    private fun textEvent(action: String, key: String, value: Tag<*>) = CompoundTag("action" to StringTag(action), key to value)

    fun click(context: NativeCallContext, action: String) = context.withAdapters { receiver, args ->
        val property = clickProperty()
        val valueKey = clickValueKey(action)
        knownString(args[0])?.let { value ->
            if (action == "open_url") {
                if (!validClickArgument(action, value)) {
                    LogProcessor.error("text.openUrl requires an http or https URL"); return@withAdapters
                }
            }
            if (action in setOf("run_command", "suggest_command") && !validClickCommand(value)) {
                LogProcessor.error("Text click commands cannot contain control or formatting characters"); return@withAdapters
            }
        }
        if (action == "copy_to_clipboard" && TargetCapabilities.forVersion(Project.config.version)?.legacyPackFormat == 4) {
            LogProcessor.error("copy_to_clipboard requires Minecraft 1.15 or newer")
            return@withAdapters
        }
        if (action == "change_page") {
            val page = (payload(StorageAccess.snapshot(args[0])) as? CompilerValue.Integral)?.value
            if (page == null || page < 1) { LogProcessor.error("text.changePage requires a positive compile-time page number"); return@withAdapters }
        }
        StorageAccess.constantEncoding(args[0])?.let { argument ->
            val tag = if (action == "change_page" && !modernEvents) StringTag((payload(StorageAccess.snapshot(args[0])) as CompilerValue.Integral).value.toString()) else argument
            val event = StorageAccess.literal(top.mcfpp.type.MCFPPNBTType.NBT, CompilerValue.Nbt(NbtEncoding.snbt(
                textEvent(action, valueKey, tag))))
            context.publishResult(withField(receiver as JsonText, property, event))
            return@withAdapters
        }
        val event = StorageAccess.literal(top.mcfpp.type.MCFPPNBTType.NBT, CompilerValue.Nbt(
            NbtEncoding.snbt(CompoundTag("action" to StringTag(action)))))
        StorageAccess.materialize(event)
        val path = StorageAccess.ensure(event).path.memberIndex(valueKey)
        if (action == "change_page" && !modernEvents) {
            val page = (payload(StorageAccess.snapshot(args[0])) as? CompilerValue.Integral)?.value
            if (page == null || page < 1) { LogProcessor.error("text.changePage requires a positive compile-time page number"); return@withAdapters }
            emit(Commands.dataSetValue(path, StringTag(page.toString())))
        } else StorageAccess.encodeTo(path, args[0])
        StorageAccess.publishNbt(event)
        context.publishResult(withField(receiver as JsonText, property, event))
    }

    private fun hoverProperty() = if (modernEvents) "hover_event" else "hoverEvent"
    private fun hoverValueKey() = if (modernEvents || beforeMinecraft116()) "value" else "contents"

    fun hover(context: NativeCallContext) = context.withAdapters { receiver, args ->
        val property = hoverProperty()
        val valueKey = hoverValueKey()
        StorageAccess.constantEncoding(args[0])?.let { argument ->
            val event = StorageAccess.literal(top.mcfpp.type.MCFPPNBTType.NBT, CompilerValue.Nbt(NbtEncoding.snbt(
                textEvent("show_text", valueKey, argument))))
            context.publishResult(withField(receiver as JsonText, property, event)); return@withAdapters
        }
        val event = StorageAccess.literal(top.mcfpp.type.MCFPPNBTType.NBT, CompilerValue.Nbt("{action:\"show_text\"}"))
        StorageAccess.materialize(event)
        StorageAccess.encodeTo(StorageAccess.ensure(event).path.memberIndex(valueKey), args[0])
        StorageAccess.publishNbt(event)
        context.publishResult(withField(receiver as JsonText, property, event))
    }

    private fun joined(first: ListTag?, second: ListTag?): CompoundTag {
        val extra = ListTag().apply {
            first?.forEach { add(copy(it)) }
            second?.forEach { add(copy(it)) }
        }
        return CompoundTag("type" to StringTag("text"), "text" to StringTag(""), "extra" to extra)
    }

    fun concatenate(left: JsonText, right: JsonText): JsonText {
        val first = StorageAccess.constantEncoding(left) as? ListTag
        val second = StorageAccess.constantEncoding(right) as? ListTag
        val result = literal(joined(first, second))
        if (first != null && second != null) return result
        StorageAccess.materialize(result)
        fun insert(part: JsonText, operation: String) {
            StorageAccess.materialize(part)
            emit(Command("data modify").build(field(result, "extra").toCommandPart()).build("$operation from")
                .build(StorageAccess.ensure(part).path.iteratorIndex().toCommandPart()))
        }
        if (first == null) insert(left, if (second == null) "append" else "prepend")
        if (second == null) insert(right, "append")
        StorageAccess.publishNbt(result)
        return result
    }

    fun fromJson(context: NativeCallContext) = context.withArguments { args ->
        val source = knownString(args[0])
        if (source == null) { LogProcessor.error("Text.fromJson requires compile-time JSON; use Text.of for runtime strings"); return@withArguments }
        try {
            context.publishResult(literal(parseJson(source)))
        } catch (failure: IllegalArgumentException) { LogProcessor.error("Text.fromJson: ${failure.message}") }
    }

    private fun parseJson(source: String): Tag<*> {
            require(JSON.isValid(source)) { "invalid JSON syntax" }
            fun component(value: Any?): MutableMap<String, Any?> = when (value) {
                is String -> linkedMapOf("type" to "text", "text" to value)
                is List<*> -> {
                    if (value.isEmpty()) linkedMapOf("type" to "text", "text" to "") else component(value.first()).apply {
                        val existing = (get("extra") as? List<*>)?.map { component(it) }.orEmpty()
                        if (value.size > 1) put("extra", existing + value.drop(1).map { component(it) })
                    }
                }
                is Map<*, *> -> value.entries.associateTo(linkedMapOf()) { it.key.toString() to it.value }.apply {
                    require(keys.count { it in setOf("text", "translate", "score", "selector", "keybind", "nbt") } == 1) { "each component requires exactly one content field" }
                    for (flag in listOf("bold", "italic", "underlined", "strikethrough", "obfuscated", "interpret"))
                        require(flag !in this || get(flag) is Boolean) { "$flag must be a boolean" }
                    get("color")?.let { require(it is String && validColor(it)) { "invalid color" } }
                    require((if (modernEvents) "clickEvent" else "click_event") !in this &&
                        (if (modernEvents) "hoverEvent" else "hover_event") !in this) { "event fields do not match the target version" }
                    get("score")?.let { require(it is Map<*, *> && it["name"] is String && it["objective"] is String) { "score requires name and objective strings" } }
                    if ("nbt" in this) require(listOf("storage", "entity", "block").count { get(it) is String } == 1) { "nbt requires one storage, entity or block source" }
                    get("extra")?.let { require(it is List<*>) { "extra must be an array" }; put("extra", it.map { item -> component(item) }) }
                    get("with")?.let { require(it is List<*>) { "with must be an array" }; put("with", it.map { item -> component(item) }) }
                    for (key in listOf("text", "translate", "selector", "keybind", "nbt"))
                        require(key !in this || get(key) is String) { "$key must be a string" }
                }
                else -> throw IllegalArgumentException("a component must be a string, object or array")
            }
            val root = component(JSON.parse(source))
            return NbtEncoding.parse(JSON.toJSONString(root))
    }
}
