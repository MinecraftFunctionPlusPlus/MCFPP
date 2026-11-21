package top.mcfpp.mni.minecraft

import top.mcfpp.annotations.MNIFunction
import top.mcfpp.backend.*
import top.mcfpp.mni.NativeCallContext

/** Entity and player conveniences preserve native command results. */
object EntityConvenienceData {
    /** 用普通字符串给目标玩家显示屏幕中央的标题。 */
    @JvmStatic @MNIFunction(identifier = "title", caller = "entity", normalParams = ["string"], returnType = "mcfpp.minecraft.std:CommandResult")
    fun titleString(context: NativeCallContext) = context.withAdapters { receiver, args ->
        if (requireEntityTarget(receiver, players = true) != null) captureCommandResult(context) {
            nativeEntityCommand("title", receiver, "title", args[0].implicitCast(top.mcfpp.type.MCFPPBaseType.JsonText))
        }
    }
    /** 用普通字符串设置目标玩家的副标题。 */
    @JvmStatic @MNIFunction(identifier = "subtitle", caller = "entity", normalParams = ["string"], returnType = "mcfpp.minecraft.std:CommandResult")
    fun subtitleString(context: NativeCallContext) = context.withAdapters { receiver, args ->
        if (requireEntityTarget(receiver, players = true) != null) captureCommandResult(context) {
            nativeEntityCommand("title", receiver, "subtitle", args[0].implicitCast(top.mcfpp.type.MCFPPBaseType.JsonText))
        }
    }
    /** 用普通字符串在目标玩家的快捷栏上方显示消息。 */
    @JvmStatic @MNIFunction(identifier = "actionbar", caller = "entity", normalParams = ["string"], returnType = "mcfpp.minecraft.std:CommandResult")
    fun actionbarString(context: NativeCallContext) = context.withAdapters { receiver, args ->
        if (requireEntityTarget(receiver, players = true) != null) captureCommandResult(context) {
            nativeEntityCommand("title", receiver, "actionbar", args[0].implicitCast(top.mcfpp.type.MCFPPBaseType.JsonText))
        }
    }
    /** 对一个实体造成指定伤害。使用 minecraft:generic 伤害类型。 */
    @JvmStatic @MNIFunction(identifier = "damage", caller = "entity", normalParams = ["float"], returnType = "mcfpp.minecraft.std:CommandResult")
    fun damageDefault(context: NativeCallContext) = context.withAdapters { receiver, args ->
        if (!StandardCommandOperations.requireDamageCommand()) return@withAdapters
        if (requireEntityTarget(receiver, single = true) != null)
            captureCommandResult(context) { nativeEntityCommand("damage", receiver, args[0], "minecraft:generic") }
    }
    /** 在游戏中移除或杀死选中的实体。返回 kill 命令的结果。 */
    @JvmStatic @MNIFunction(caller = "entity", normalParams = [], returnType = "mcfpp.minecraft.std:CommandResult")
    fun kill(context: NativeCallContext) = context.withAdapters { receiver, args -> captureCommandResult(context) { nativeEntityCommand("kill", receiver) } }
    /** 用指定伤害类型对一个实体造成伤害。 */
    @JvmStatic @MNIFunction(caller = "entity", normalParams = ["float", "mcfpp.minecraft.resource:DamageType"], returnType = "mcfpp.minecraft.std:CommandResult")
    fun damage(context: NativeCallContext) = context.withAdapters { receiver, args ->
        if (!StandardCommandOperations.requireDamageCommand()) return@withAdapters
        if (requireEntityTarget(receiver, single = true) != null) captureCommandResult(context) { nativeEntityCommand("damage", receiver, args[0], args[1]) }
    }
    /** 用带样式的文本给目标玩家显示标题。 */
    @JvmStatic @MNIFunction(caller = "entity", normalParams = ["text"], returnType = "mcfpp.minecraft.std:CommandResult")
    fun title(context: NativeCallContext) = context.withAdapters { receiver, args -> if (requireEntityTarget(receiver, players = true) != null) captureCommandResult(context) { nativeEntityCommand("title", receiver, "title", args[0]) } }
    /** 用带样式的文本设置目标玩家的副标题。 */
    @JvmStatic @MNIFunction(caller = "entity", normalParams = ["text"], returnType = "mcfpp.minecraft.std:CommandResult")
    fun subtitle(context: NativeCallContext) = context.withAdapters { receiver, args -> if (requireEntityTarget(receiver, players = true) != null) captureCommandResult(context) { nativeEntityCommand("title", receiver, "subtitle", args[0]) } }
    /** 用带样式的文本在目标玩家的快捷栏上方显示消息。 */
    @JvmStatic @MNIFunction(caller = "entity", normalParams = ["text"], returnType = "mcfpp.minecraft.std:CommandResult")
    fun actionbar(context: NativeCallContext) = context.withAdapters { receiver, args -> if (requireEntityTarget(receiver, players = true) != null) captureCommandResult(context) { nativeEntityCommand("title", receiver, "actionbar", args[0]) } }
    /** 为目标玩家设置标题的淡入、停留和淡出时间。三个参数依次填写游戏刻。 */
    @JvmStatic @MNIFunction(caller = "entity", normalParams = ["int", "int", "int"], returnType = "mcfpp.minecraft.std:CommandResult")
    fun titleTimes(context: NativeCallContext) = context.withAdapters { receiver, args -> if (requireEntityTarget(receiver, players = true) != null) captureCommandResult(context) { nativeEntityCommand("title", receiver, "times", args[0], args[1], args[2]) } }
}
