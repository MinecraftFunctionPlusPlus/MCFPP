package top.mcfpp.mni

import top.mcfpp.annotations.MNIOperator
import top.mcfpp.annotations.EditorMemberDocumentation
import top.mcfpp.annotations.MNIFunction
import top.mcfpp.backend.NativeTextOperations
import top.mcfpp.backend.StandardTextOperations as TextOps

/** Implements joining MCFPP text components and strings. */
@top.mcfpp.mni.annotation.NoExternalWrites
object JsonTextData {
    @JvmStatic @MNIFunction(caller = "text", returnType = "text", `override` = true)
    @EditorMemberDocumentation("返回已有的文本组件，保留其样式和交互。`\${表达式}` 插值会调用此方法。")
    fun toText(context: NativeCallContext) = context.withAdapters { receiver, _ ->
        context.publishResult(receiver)
    }

    @JvmStatic @MNIFunction(caller = "text", returnType = "string")
    @EditorMemberDocumentation("将编译时可知的文本组件序列化为 JSON 字符串。输出带有组件的内容、样式和事件。分数或 NBT 组件保留查询信息。")
    fun toJson(context: NativeCallContext) = TextOps.toJson(context)
    @JvmStatic @MNIFunction(caller = "text", normalParams = ["string"], returnType = "text")
    @EditorMemberDocumentation("为文本设置颜色并返回新文本。参数必须在编译时已知，可用 `gold` 等标准颜色名，或 `#RRGGBB`。RGB 要求 Minecraft 1.16 或更新版本。")
    fun color(context: NativeCallContext) = TextOps.style(context, "color")
    @JvmStatic @MNIFunction(identifier = "color", caller = "text", normalParams = ["int"], returnType = "text")
    @EditorMemberDocumentation("用 `0..0xFFFFFF` 范围内的编译期整数设置 RGB 颜色并返回新文本。要求 Minecraft 1.16 或更新版本。")
    fun colorRgb(context: NativeCallContext) = TextOps.colorRgb(context)
    @JvmStatic @MNIFunction(caller = "text", normalParams = ["string"], returnType = "text")
    @EditorMemberDocumentation("设置字体资源 ID 并返回新文本，例如 `minecraft:uniform`。客户端须有对应的新字体资源。要求 Minecraft 1.16 或更新版本。")
    fun font(context: NativeCallContext) = TextOps.style(context, "font")
    @JvmStatic @MNIFunction(caller = "text", normalParams = ["string"], returnType = "text")
    @EditorMemberDocumentation("为文本添加 Shift 点击时插入聊天输入框的字符串，并返回新文本。")
    fun insertion(context: NativeCallContext) = TextOps.style(context, "insertion")
    @JvmStatic @MNIFunction(caller = "text", returnType = "text")
    @EditorMemberDocumentation("开启粗体并返回新文本。")
    fun bold(context: NativeCallContext) = TextOps.style(context, "bold", true)
    @JvmStatic @MNIFunction(identifier = "bold", caller = "text", normalParams = ["bool"], returnType = "text")
    @EditorMemberDocumentation("根据布尔参数设置粗体并返回新文本。`false` 显式关闭粗体。")
    fun boldValue(context: NativeCallContext) = TextOps.style(context, "bold")
    @JvmStatic @MNIFunction(caller = "text", returnType = "text")
    @EditorMemberDocumentation("开启斜体并返回新文本。")
    fun italic(context: NativeCallContext) = TextOps.style(context, "italic", true)
    @JvmStatic @MNIFunction(identifier = "italic", caller = "text", normalParams = ["bool"], returnType = "text")
    @EditorMemberDocumentation("根据布尔参数设置斜体并返回新文本。`false` 显式关闭斜体。")
    fun italicValue(context: NativeCallContext) = TextOps.style(context, "italic")
    @JvmStatic @MNIFunction(caller = "text", returnType = "text")
    @EditorMemberDocumentation("开启下划线并返回新文本。")
    fun underlined(context: NativeCallContext) = TextOps.style(context, "underlined", true)
    @JvmStatic @MNIFunction(identifier = "underlined", caller = "text", normalParams = ["bool"], returnType = "text")
    @EditorMemberDocumentation("根据布尔参数设置下划线并返回新文本。`false` 显式关闭下划线。")
    fun underlinedValue(context: NativeCallContext) = TextOps.style(context, "underlined")
    @JvmStatic @MNIFunction(caller = "text", returnType = "text")
    @EditorMemberDocumentation("开启删除线并返回新文本。")
    fun strikethrough(context: NativeCallContext) = TextOps.style(context, "strikethrough", true)
    @JvmStatic @MNIFunction(identifier = "strikethrough", caller = "text", normalParams = ["bool"], returnType = "text")
    @EditorMemberDocumentation("根据布尔参数设置删除线并返回新文本。`false` 显式关闭删除线。")
    fun strikethroughValue(context: NativeCallContext) = TextOps.style(context, "strikethrough")
    @JvmStatic @MNIFunction(caller = "text", returnType = "text")
    @EditorMemberDocumentation("开启混淆字形效果并返回新文本。")
    fun obfuscated(context: NativeCallContext) = TextOps.style(context, "obfuscated", true)
    @JvmStatic @MNIFunction(identifier = "obfuscated", caller = "text", normalParams = ["bool"], returnType = "text")
    @EditorMemberDocumentation("根据布尔参数设置混淆字形效果并返回新文本。`false` 显式关闭该效果。")
    fun obfuscatedValue(context: NativeCallContext) = TextOps.style(context, "obfuscated")
    @JvmStatic @MNIFunction(caller = "text", normalParams = ["text"], returnType = "text")
    @EditorMemberDocumentation("设置鼠标悬停时显示的文本组件，并返回新文本。说明本身可保留颜色和样式。")
    fun hover(context: NativeCallContext) = TextOps.hover(context)
    @JvmStatic @MNIFunction(caller = "text", normalParams = ["string"], returnType = "text")
    @EditorMemberDocumentation("设置点击时执行的命令，并返回新文本。Minecraft 按玩家的权限决定能否执行。")
    fun runCommand(context: NativeCallContext) = TextOps.click(context, "run_command")
    @JvmStatic @MNIFunction(caller = "text", normalParams = ["string"], returnType = "text")
    @EditorMemberDocumentation("设置点击时填入聊天输入框的命令，并返回新文本。玩家可编辑命令再发送。")
    fun suggestCommand(context: NativeCallContext) = TextOps.click(context, "suggest_command")
    @JvmStatic @MNIFunction(caller = "text", normalParams = ["string"], returnType = "text")
    @EditorMemberDocumentation("设置点击时打开的 HTTP 或 HTTPS 网址，并返回新文本。")
    fun openUrl(context: NativeCallContext) = TextOps.click(context, "open_url")
    @JvmStatic @MNIFunction(caller = "text", normalParams = ["string"], returnType = "text")
    @EditorMemberDocumentation("设置点击时复制到剪贴板的字符串，并返回新文本。要求 Minecraft 1.15 或更新版本。")
    fun copyToClipboard(context: NativeCallContext) = TextOps.click(context, "copy_to_clipboard")
    @JvmStatic @MNIFunction(caller = "text", normalParams = ["int"], returnType = "text")
    @EditorMemberDocumentation("设置点击时跳转的书本页码，并返回新文本。页码从 1 开始，须是编译时已知的正整数。")
    fun changePage(context: NativeCallContext) = TextOps.click(context, "change_page")
    @JvmStatic @MNIFunction(caller = "text", normalParams = ["text"], returnType = "text")
    @EditorMemberDocumentation("将参数文本接在当前文本末尾并返回新文本，保留各段自己的样式和交互。也可以写 `left + right`。")
    fun append(context: NativeCallContext) = NativeTextOperations.plusText(context)
    @JvmStatic @MNIFunction(identifier = "append", caller = "text", normalParams = ["string"], returnType = "text")
    @EditorMemberDocumentation("将字符串作为一段普通文本接在当前文本末尾并返回新文本。需要保存运行时字符串的快照时，先用 `Text.of(value)` 转成 `text`。也可以写 `left + value`。")
    fun appendString(context: NativeCallContext) = NativeTextOperations.plusString(context)
    /** Joins the receiver text with the supplied text components. */
    @MNIOperator(paramType = "text", returnType = "text", operator = "+", returnsConstWhenArgsConst = true)
    @JvmStatic
    fun plusText(context: NativeCallContext) {
        NativeTextOperations.plusText(context)
    }

    /** Appends the supplied string to the receiver text. */
    @MNIOperator(paramType = "string", returnType = "text", operator = "+", returnsConstWhenArgsConst = true)
    @JvmStatic
    fun plusString(context: NativeCallContext) {
        NativeTextOperations.plusString(context)
    }
}
