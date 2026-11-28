package top.mcfpp.mni

import top.mcfpp.annotations.EditorMemberDocumentation
import top.mcfpp.annotations.MNIFunction
import top.mcfpp.backend.StandardTextOperations as TextOps
import top.mcfpp.mni.annotation.NoExternalWrites

/** Explicit factories distinguish value snapshots from live Minecraft text queries. */
@NoExternalWrites
object TextData {
    @JvmStatic @MNIFunction(returnType = "text")
    @EditorMemberDocumentation("创建无内容的文本组件。可作为拼接起点或 `Text.join` 的空分隔符。")
    fun empty(context: NativeCallContext) { context.publishResult(TextOps.empty()) }
    @JvmStatic @MNIFunction(identifier = "of", normalParams = ["string"], returnType = "text")
    @EditorMemberDocumentation("把字符串的当前内容复制到普通文本组件。支持运行时字符串，保留引号、反斜杠、换行和 Unicode。即使输入看起来像 JSON，它也会按普通字符显示。")
    fun ofString(context: NativeCallContext) = TextOps.of(context)
    @JvmStatic @MNIFunction(identifier = "of", normalParams = ["int"], returnType = "text")
    @EditorMemberDocumentation("把整数的当前值转成十进制文本。可以保存或从函数返回，源变量后续的变化不影响结果。运行时整数要求 Minecraft 1.19.4 或更新版本；显示记分板当前值可用 `Text.score`。")
    fun ofInt(context: NativeCallContext) = TextOps.of(context)
    @JvmStatic @MNIFunction(identifier = "of", normalParams = ["bool"], returnType = "text")
    @EditorMemberDocumentation("把布尔值的当前值转成文字 `true` 或 `false`。支持运行时布尔值。")
    fun ofBool(context: NativeCallContext) = TextOps.of(context)
    @JvmStatic @MNIFunction(normalParams = ["string"], returnType = "text")
    @EditorMemberDocumentation("从编译时可知的 Minecraft 文本组件 JSON 构造文本。支持 JSON 字符串、组件对象和组件数组，保留组件数组的首项继承规则。原始事件字段须符合目标 Minecraft 版本。")
    fun fromJson(context: NativeCallContext) = TextOps.fromJson(context)
    @JvmStatic @MNIFunction(normalParams = ["string"], returnType = "text")
    @EditorMemberDocumentation("按接收玩家的按键设置显示绑定键名。例如 `Text.keybind(\"key.jump\")` 显示该玩家的跳跃键。")
    fun keybind(context: NativeCallContext) = TextOps.component(context, "keybind", listOf("keybind"))
    @JvmStatic @MNIFunction(identifier = "translatable", normalParams = ["string"], returnType = "text")
    @EditorMemberDocumentation("创建按接收玩家语言显示的翻译组件。键可来自 Minecraft 或客户端资源包的 `assets/<命名空间>/lang/<语言>.json`。缺少译文时显示翻译键。")
    fun translateKey(context: NativeCallContext) = TextOps.component(context, "translatable", listOf("translate"))
    @JvmStatic @MNIFunction(identifier = "translatable", normalParams = ["string", "list<text>"], returnType = "text")
    @EditorMemberDocumentation("按接收玩家语言显示翻译，并用 `list<text>` 填入译文占位符。`%s` 依次取参数，`%2\$s` 取第二个参数。参数可保留自身的样式和交互。")
    fun translateArgs(context: NativeCallContext) = TextOps.component(context, "translatable", listOf("translate", "with"))
    @JvmStatic @MNIFunction(identifier = "translatable", normalParams = ["string", "list<text>", "string"], returnType = "text")
    @EditorMemberDocumentation("按接收玩家语言显示翻译。找不到译文时使用备用文案，备用文案中的占位符也使用同一参数列表。没有参数时传 `[]`。备用文案从 Minecraft 1.19.4 起支持。")
    fun translateFallback(context: NativeCallContext) = TextOps.component(context, "translatable", listOf("translate", "with", "fallback"))
    @JvmStatic @MNIFunction(identifier = "selector", normalParams = ["string"], returnType = "text")
    @EditorMemberDocumentation("在显示时查找选择器匹配的实体，显示它们的名称。传入 Minecraft 选择器字符串，例如 `\"@a\"`。")
    fun selector(context: NativeCallContext) = TextOps.component(context, "selector", listOf("selector"))
    @JvmStatic @MNIFunction(identifier = "selector", normalParams = ["string", "text"], returnType = "text")
    @EditorMemberDocumentation("在显示时查找选择器匹配的实体，并用指定的文本组件分隔多个实体的名称。分隔符可带样式。")
    fun selectorSeparator(context: NativeCallContext) = TextOps.component(context, "selector", listOf("selector", "separator"))
    @JvmStatic @MNIFunction(normalParams = ["string", "string"], returnType = "text")
    @EditorMemberDocumentation("在显示时读取持分者在指定计分项中的分数。第一个字符串是持分者名称，第二个是计分项名称。需要保存当前数字时使用 `Text.of(int)`。")
    fun score(context: NativeCallContext) = TextOps.score(context)
    @JvmStatic @MNIFunction(normalParams = ["string", "string", "bool"], returnType = "text")
    @EditorMemberDocumentation("在显示时读取命令存储中的 NBT。参数依次为存储资源 ID、NBT 路径和布尔值。布尔值为 `true` 时把读取结果解释成文本组件，为 `false` 时显示普通内容。")
    fun nbtStorage(context: NativeCallContext) = TextOps.nbtStorage(context)
}
