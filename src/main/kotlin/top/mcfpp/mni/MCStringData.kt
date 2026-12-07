package top.mcfpp.mni

import top.mcfpp.annotations.MNIFunction
import top.mcfpp.annotations.EditorMemberDocumentation

/** Implements conversion from an MCFPP string to a text component. */
@top.mcfpp.mni.annotation.NoExternalWrites
object MCStringData {
    /** 拼接字符串，保留所有 UTF-16 单元和转义字符。 */
    @JvmStatic @MNIFunction(caller = "string", normalParams = ["string"], returnType = "string")
    fun contact(context: NativeCallContext) = top.mcfpp.backend.StandardStringOperations.contact(context)
    @EditorMemberDocumentation("判断字符串是否包含给定子串。两个字符串都须在编译时已知。", requiresConstantReceiver = true)
    @JvmStatic @MNIFunction(caller = "string", normalParams = ["string"], returnType = "bool")
    fun contains(context: NativeCallContext) = top.mcfpp.backend.StandardStringOperations.constant(context, "contains")
    @EditorMemberDocumentation("判断字符串是否以给定前缀开头。两个字符串都须在编译时已知。", requiresConstantReceiver = true)
    @JvmStatic @MNIFunction(caller = "string", normalParams = ["string"], returnType = "bool")
    fun startsWith(context: NativeCallContext) = top.mcfpp.backend.StandardStringOperations.constant(context, "startsWith")
    @EditorMemberDocumentation("判断字符串是否以给定后缀结尾。两个字符串都须在编译时已知。", requiresConstantReceiver = true)
    @JvmStatic @MNIFunction(caller = "string", normalParams = ["string"], returnType = "bool")
    fun endsWith(context: NativeCallContext) = top.mcfpp.backend.StandardStringOperations.constant(context, "endsWith")
    @EditorMemberDocumentation("返回子串首次出现的索引，从 0 开始。找不到时返回 -1。两个字符串都须在编译时已知。", requiresConstantReceiver = true)
    @JvmStatic @MNIFunction(caller = "string", normalParams = ["string"], returnType = "int")
    fun indexOf(context: NativeCallContext) = top.mcfpp.backend.StandardStringOperations.constant(context, "indexOf")
    @EditorMemberDocumentation("把所有出现的第一个参数替换为第二个参数。字符串和参数都须在编译时已知。", requiresConstantReceiver = true)
    @JvmStatic @MNIFunction(caller = "string", normalParams = ["string", "string"], returnType = "string")
    fun replace(context: NativeCallContext) = top.mcfpp.backend.StandardStringOperations.constant(context, "replace")
    @EditorMemberDocumentation("按给定字符串分隔内容并返回列表。分隔符按字面匹配。两个字符串都须在编译时已知。", requiresConstantReceiver = true)
    @JvmStatic @MNIFunction(caller = "string", normalParams = ["string"], returnType = "list<string>")
    fun split(context: NativeCallContext) = top.mcfpp.backend.StandardStringOperations.constant(context, "split")
    @EditorMemberDocumentation("去掉字符串首尾的空白。字符串须在编译时已知。", requiresConstantReceiver = true)
    @JvmStatic @MNIFunction(caller = "string", normalParams = [], returnType = "string")
    fun trim(context: NativeCallContext) = top.mcfpp.backend.StandardStringOperations.constant(context, "trim")
    @EditorMemberDocumentation("把 ASCII 大写字母转为小写。字符串须在编译时已知。", requiresConstantReceiver = true)
    @JvmStatic @MNIFunction(caller = "string", normalParams = [], returnType = "string")
    fun lowercase(context: NativeCallContext) = top.mcfpp.backend.StandardStringOperations.constant(context, "lowercase")
    @EditorMemberDocumentation("把 ASCII 小写字母转为大写。字符串须在编译时已知。", requiresConstantReceiver = true)
    @JvmStatic @MNIFunction(caller = "string", normalParams = [], returnType = "string")
    fun uppercase(context: NativeCallContext) = top.mcfpp.backend.StandardStringOperations.constant(context, "uppercase")
    /** 返回字符串包含的 UTF-16 单元数量。 */
    @JvmStatic @MNIFunction(caller = "string", returnType = "int")
    fun length(context: NativeCallContext) = top.mcfpp.backend.StandardStringOperations.length(context)
    /** 字符串长度为零时返回 true。 */
    @JvmStatic @MNIFunction(caller = "string", returnType = "bool")
    fun isEmpty(context: NativeCallContext) = top.mcfpp.backend.StandardStringOperations.length(context, true)
    /** 字符串至少包含一个字符时返回 true。 */
    @JvmStatic @MNIFunction(caller = "string", returnType = "bool")
    fun isNotEmpty(context: NativeCallContext) = top.mcfpp.backend.StandardStringOperations.length(context, false)
    /** 截取从起始索引到结束索引之间的内容，包含起点。索引超出字符串时取最近边界。 */
    @JvmStatic @MNIFunction(caller = "string", normalParams = ["int", "int"], returnType = "string")
    fun substring(context: NativeCallContext) = top.mcfpp.backend.StandardStringOperations.substring(context)
    @JvmStatic @top.mcfpp.annotations.MNIOperator(operator = "+", paramType = "string", returnType = "string")
    fun concatenate(context: NativeCallContext) = top.mcfpp.backend.StandardStringOperations.contact(context)
    @JvmStatic @top.mcfpp.annotations.MNIOperator(operator = "==", paramType = "string", returnType = "bool")
    fun equalsString(context: NativeCallContext) = top.mcfpp.backend.StandardStringOperations.equal(context, false)
    @JvmStatic @top.mcfpp.annotations.MNIOperator(operator = "!=", paramType = "string", returnType = "bool")
    fun notEqualsString(context: NativeCallContext) = top.mcfpp.backend.StandardStringOperations.equal(context, true)

    /** Creates a text component that displays the receiver value. */
    @MNIFunction(caller = "string", returnType = "text", `override` = true)
    @JvmStatic
    fun toText(context: NativeCallContext) {
        top.mcfpp.backend.NativeTextOperations.string(context)
    }
}
