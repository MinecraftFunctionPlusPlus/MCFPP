@file:JvmName("StdCommands")
@file:JvmMultifileClass

package top.mcfpp.mni.minecraft

import top.mcfpp.annotations.MNIFunction
import top.mcfpp.backend.NativeStdCommandOperations
import top.mcfpp.mni.NativeCallContext

/** JVM facade shared by all standard command declarations. */
internal const val STD_COMMANDS_PROVIDER = "top.mcfpp.mni.minecraft.StdCommands"

/** 用通用伤害类型对目标造成指定伤害，返回命令结果。 */
@MNIFunction(identifier = "damageResult", normalParams = ["entity", "float"], returnType = "mcfpp.minecraft.std:CommandResult")
fun damageResultDefault(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.genericDamage(context)
/** 对目标造成通用伤害，使用指定坐标作为伤害位置。 */
@MNIFunction(identifier = "damageAtResult", normalParams = ["entity", "float", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun damageAtResultDefault(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.genericDamage(context, "at")
/** 对目标造成通用伤害，把第三个参数指定为伤害实体。 */
@MNIFunction(identifier = "damageByResult", normalParams = ["entity", "float", "entity"], returnType = "mcfpp.minecraft.std:CommandResult")
fun damageByResultDefault(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.genericDamage(context, "by")
/** 对目标造成通用伤害，分别指定直接造成伤害的实体和伤害来源。 */
@MNIFunction(identifier = "damageFromResult", normalParams = ["entity", "float", "entity", "entity"], returnType = "mcfpp.minecraft.std:CommandResult")
fun damageFromResultDefault(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.genericDamage(context, "from")
/** 把源区域复制到目标位置。替换目标方块，使用 normal 重叠规则。 */
@MNIFunction(identifier = "cloneResult", normalParams = ["Area", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun cloneResultDefault(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.cloneDefault(context)
/** 给目标的手持物品添加一级附魔。 */
@MNIFunction(identifier = "enchantResult", normalParams = ["entity", "Enchant"], returnType = "mcfpp.minecraft.std:CommandResult")
fun enchantResultDefault(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.enchantResult(context)
/** 执行 damage 并返回结果；兼容已有省略返回值的入口。 */
@MNIFunction(normalParams = ["entity", "float", "DamageType"], returnType = "mcfpp.minecraft.std:CommandResult")
fun damageResult(context: NativeCallContext) = NativeStdCommandOperations.damage(context)
/** 执行 damageBy 并返回结果；兼容已有省略返回值的入口。 */
@MNIFunction(normalParams = ["entity", "float", "entity", "DamageType"], returnType = "mcfpp.minecraft.std:CommandResult")
fun damageByResult(context: NativeCallContext) = NativeStdCommandOperations.damageBy(context)
/** 执行 damageFrom 并返回结果；兼容已有省略返回值的入口。 */
@MNIFunction(normalParams = ["entity", "float", "entity", "entity", "DamageType"], returnType = "mcfpp.minecraft.std:CommandResult")
fun damageFromResult(context: NativeCallContext) = NativeStdCommandOperations.damageFrom(context)
/** 执行 damageAt 并返回结果；兼容已有省略返回值的入口。 */
@MNIFunction(normalParams = ["entity", "float", "pos3", "DamageType"], returnType = "mcfpp.minecraft.std:CommandResult")
fun damageAtResult(context: NativeCallContext) = NativeStdCommandOperations.damageAt(context)
/** 执行 killTargets 并返回结果；兼容已有省略返回值的入口。 */
@MNIFunction(normalParams = ["entity"], returnType = "mcfpp.minecraft.std:CommandResult")
fun killResult(context: NativeCallContext) = NativeStdCommandOperations.killTargets(context)
/** 执行 cloneArea 并返回结果；兼容已有省略返回值的入口。 */
@MNIFunction(normalParams = ["Area", "pos3", "CloneMaskMode", "CloneOperation"], returnType = "mcfpp.minecraft.std:CommandResult")
fun cloneResult(context: NativeCallContext) = NativeStdCommandOperations.cloneArea(context)
/** 执行 enchant 并返回结果；兼容已有省略返回值的入口。 */
@MNIFunction(normalParams = ["entity", "Enchant", "int"], returnType = "mcfpp.minecraft.std:CommandResult")
fun enchantResult(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.enchantResult(context)
/** 执行 fillOutline，返回命令结果及成功状态。 */
@MNIFunction(identifier = "fillOutline", normalParams = ["Area", "BlockState"], returnType = "mcfpp.minecraft.std:CommandResult")
fun fillOutline(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.fillOutline(context)
/** 执行 itemReplace，返回命令结果及成功状态。 */
@MNIFunction(identifier = "itemReplace", normalParams = ["entity", "Slot", "Item"], returnType = "mcfpp.minecraft.std:CommandResult")
fun itemReplaceEntityDefault(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.itemReplaceEntity(context)
/** 把指定方块的一个物品栏槽位替换为一件物品。 */
@MNIFunction(identifier = "itemReplace", normalParams = ["pos3", "Slot", "Item"], returnType = "mcfpp.minecraft.std:CommandResult")
fun itemReplaceBlockDefault(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.itemReplaceBlock(context)
/** 把目标实体的一个物品栏槽位替换为指定数量的物品。 */
@MNIFunction(identifier = "itemReplace", normalParams = ["entity", "Slot", "Item", "int"], returnType = "mcfpp.minecraft.std:CommandResult")
fun itemReplaceEntity(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.itemReplaceEntity(context)
/** 执行 itemReplace，返回命令结果及成功状态。 */
@MNIFunction(identifier = "itemReplace", normalParams = ["pos3", "Slot", "Item", "int"], returnType = "mcfpp.minecraft.std:CommandResult")
fun itemReplaceBlock(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.itemReplaceBlock(context)
/** 执行 itemReplaceFrom，返回命令结果及成功状态。 */
@MNIFunction(identifier = "itemReplaceFrom", normalParams = ["entity", "Slot", "entity", "Slot"], returnType = "mcfpp.minecraft.std:CommandResult")
fun itemReplaceEntityFromEntity(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.itemReplaceEntityFromEntity(context)
/** 执行 itemReplaceFrom，返回命令结果及成功状态。 */
@MNIFunction(identifier = "itemReplaceFrom", normalParams = ["entity", "Slot", "pos3", "Slot"], returnType = "mcfpp.minecraft.std:CommandResult")
fun itemReplaceEntityFromBlock(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.itemReplaceEntityFromBlock(context)
/** 执行 itemReplaceFrom，返回命令结果及成功状态。 */
@MNIFunction(identifier = "itemReplaceFrom", normalParams = ["pos3", "Slot", "entity", "Slot"], returnType = "mcfpp.minecraft.std:CommandResult")
fun itemReplaceBlockFromEntity(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.itemReplaceBlockFromEntity(context)
/** 执行 itemReplaceFrom，返回命令结果及成功状态。 */
@MNIFunction(identifier = "itemReplaceFrom", normalParams = ["pos3", "Slot", "pos3", "Slot"], returnType = "mcfpp.minecraft.std:CommandResult")
fun itemReplaceBlockFromBlock(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.itemReplaceBlockFromBlock(context)
/** 执行 itemModify，返回命令结果及成功状态。 */
@MNIFunction(identifier = "itemModify", normalParams = ["entity", "Slot", "ItemModifier"], returnType = "mcfpp.minecraft.std:CommandResult")
fun itemModifyEntity(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.itemModifyEntity(context)
/** 执行 itemModify，返回命令结果及成功状态。 */
@MNIFunction(identifier = "itemModify", normalParams = ["pos3", "Slot", "ItemModifier"], returnType = "mcfpp.minecraft.std:CommandResult")
fun itemModifyBlock(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.itemModifyBlock(context)
/** 执行 titleTimes，返回命令结果及成功状态。 */
@MNIFunction(identifier = "titleTimes", normalParams = ["entity", "int", "int", "int"], returnType = "mcfpp.minecraft.std:CommandResult")
fun titleTimes(context: NativeCallContext) = top.mcfpp.backend.StandardCommandOperations.titleTimes(context)

/** Returns the MCFPP namespace imports used when registering these command implementations. */
@Suppress("unused")
fun importToMNI(): Array<String> {
    return arrayOf(
            "mcfpp.minecraft:*",
            "mcfpp.minecraft.item:*",
            "mcfpp.minecraft.other:*",
            "mcfpp.minecraft.predicates:*",
            "mcfpp.minecraft.resource:*",
            "mcfpp.math:*"
    )
}

//region clone
/** Copies a source area to the destination using the selected mask and overlap rules. */
@MNIFunction(identifier = "clone", normalParams = ["Area", "pos3", "CloneMaskMode = replace", "CloneOperation = normal"])
fun cloneArea(context: NativeCallContext) {
    NativeStdCommandOperations.cloneArea(context)
}

/** Copies a source area with the strict clone mode. */
@MNIFunction(identifier = "cloneStrict", normalParams = ["Area", "pos3", "CloneMaskMode = replace", "CloneOperation = normal"])
fun cloneStrictArea(context: NativeCallContext) {
    NativeStdCommandOperations.cloneStrictArea(context)
}

/** Copies matching source blocks to the destination. */
@MNIFunction(identifier = "clone", normalParams = ["Area", "pos3", "BlockPredicate", "CloneOperation = normal"])
fun cloneFiltered(context: NativeCallContext) {
    NativeStdCommandOperations.cloneFiltered(context)
}

/** Copies matching source blocks with the strict clone mode. */
@MNIFunction(identifier = "cloneStrict", normalParams = ["Area", "pos3", "BlockPredicate", "CloneOperation = normal"])
fun cloneStrictFiltered(context: NativeCallContext) {
    NativeStdCommandOperations.cloneStrictFiltered(context)
}
//endregion

//region damage
/** Deals the supplied amount and type of damage to the target. */
@MNIFunction(normalParams = ["entity", "float", "DamageType = GENERIC"])
fun damage(context: NativeCallContext) {
    NativeStdCommandOperations.damage(context)
}

/** Deals damage with the supplied source position. */
@MNIFunction(normalParams = ["entity", "float", "pos3", "DamageType = GENERIC"])
fun damageAt(context: NativeCallContext) {
    NativeStdCommandOperations.damageAt(context)
}

/** Deals damage attributed to the supplied source entity. */
@MNIFunction(identifier = "damage", normalParams = ["entity", "float", "entity" , "DamageType = GENERIC"])
fun damageBy(context: NativeCallContext) {
    NativeStdCommandOperations.damageBy(context)
}

/** Deals damage with separate direct and responsible source entities. */
@MNIFunction(identifier = "damage", normalParams = ["entity", "float", "entity", "entity" , "DamageType = GENERIC"])
fun damageFrom(context: NativeCallContext) {
    NativeStdCommandOperations.damageFrom(context)
}
//endregion

//region enchant
//TODO 更高等级的附魔支持
/** Applies an enchantment and level to the selected equipment slot. */
@MNIFunction(normalParams = ["entity", "Enchant", "int = 1", "Slot = weapon_mainhand"])
fun enchant(context: NativeCallContext) {
    NativeStdCommandOperations.enchant(context)
}
//endregion

//region fill
/** Fills air blocks in the supplied area. Publishes the command result and success status through context. */
@MNIFunction(normalParams = ["Area", "BlockState"], returnType = "mcfpp.minecraft.std:CommandResult")
fun fillKeep(context: NativeCallContext) {
    NativeStdCommandOperations.fillKeep(context)
}

/**
 * Fills the supplied area with the selected block state. Publishes the command result and success status
 * through context.
 */
@MNIFunction(normalParams = ["Area", "BlockState"], returnType = "mcfpp.minecraft.std:CommandResult")
fun fillReplace(context: NativeCallContext) {
    NativeStdCommandOperations.fillReplace(context)
}

/**
 * Replaces blocks matching the supplied block predicate. Publishes the command result and success status
 * through context.
 */
@MNIFunction(identifier = "fillReplace", normalParams = ["Area", "BlockState", "BlockPredicate"], returnType = "mcfpp.minecraft.std:CommandResult")
fun fillReplaceFiltered(context: NativeCallContext) {
    NativeStdCommandOperations.fillReplaceFiltered(context)
}

/**
 * Replaces matching blocks using the supplied fill mode. Publishes the command result and success status
 * through context.
 */
@MNIFunction(identifier = "fillReplace", normalParams = ["Area", "BlockState", "BlockPredicate", "FillMode"], returnType = "mcfpp.minecraft.std:CommandResult")
fun fillReplaceFilteredMode(context: NativeCallContext) {
    NativeStdCommandOperations.fillReplaceFilteredMode(context)
}
//endregion

//region fillBiome
/** Sets the biome in the supplied area. Publishes the command result and success status through context. */
@MNIFunction(normalParams = ["Area", "Biome"], returnType = "mcfpp.minecraft.std:CommandResult")
fun fillBiome(context: NativeCallContext) {
    NativeStdCommandOperations.fillBiome(context)
}

/**
 * Replaces the selected biome within the supplied area. Publishes the command result and success status
 * through context.
 */
@MNIFunction(identifier = "fillBiome", normalParams = ["Area", "Biome", "Biome"], returnType = "mcfpp.minecraft.std:CommandResult")
fun fillBiomeReplace(context: NativeCallContext) {
    NativeStdCommandOperations.fillBiomeReplace(context)
}
//endregion

//region forceload
/**
 * Marks the chunks covered by the two positions for forced loading. Publishes the command result and
 * success status through context.
 */
@MNIFunction(normalParams = ["pos2", "pos2"], returnType = "mcfpp.minecraft.std:CommandResult")
fun forceload(context: NativeCallContext) {
    NativeStdCommandOperations.forceload(context)
}

/**
 * Removes forced loading from the chunks covered by the two positions. Publishes the command result and
 * success status through context.
 */
@MNIFunction(normalParams = ["pos2", "pos2"], returnType = "mcfpp.minecraft.std:CommandResult")
fun forceloadRemove(context: NativeCallContext) {
    NativeStdCommandOperations.forceloadRemove(context)
}

/**
 * Removes all forced chunk loading in the current dimension. Publishes the command result and success
 * status through context.
 */
@MNIFunction(returnType = "mcfpp.minecraft.std:CommandResult")
fun forceloadRemoveAll(context: NativeCallContext) {
    NativeStdCommandOperations.forceloadRemoveAll(context)
}

/**
 * Queries forced loading for the supplied positions. Publishes the command result and success status
 * through context.
 */
@MNIFunction(normalParams = ["pos2", "pos2"], returnType = "mcfpp.minecraft.std:CommandResult")
fun forceloadQuery(context: NativeCallContext) {
    NativeStdCommandOperations.forceloadQuery(context)
}

/**
 * Lists forced chunks in the current dimension. Publishes the command result and success status through
 * context.
 */
@MNIFunction(returnType = "mcfpp.minecraft.std:CommandResult")
fun forceloadQueryAll(context: NativeCallContext) {
    NativeStdCommandOperations.forceloadQueryAll(context)
}
//endregion

//region give
/**
 * Gives the selected item to the target players. Publishes the command result and success status through
 * context.
 */
@MNIFunction(normalParams = ["entity", "Item"], returnType = "mcfpp.minecraft.std:CommandResult")
fun give(context: NativeCallContext) {
    NativeStdCommandOperations.give(context)
}

/**
 * Gives the supplied item count to the target players. Publishes the command result and success status
 * through context.
 */
@MNIFunction(identifier = "give", normalParams = ["entity", "Item", "int"], returnType = "mcfpp.minecraft.std:CommandResult")
fun giveCount(context: NativeCallContext) {
    NativeStdCommandOperations.giveCount(context)
}
//endregion

//region help
/** Displays command help. Publishes the command result and success status through context. */
@MNIFunction(returnType = "mcfpp.minecraft.std:CommandResult")
fun help(context: NativeCallContext) {
    NativeStdCommandOperations.help(context)
}

/** Displays help for the supplied command. Publishes the command result and success status through context. */
@MNIFunction(identifier = "help", normalParams = ["string"], returnType = "mcfpp.minecraft.std:CommandResult")
fun helpCommand(context: NativeCallContext) {
    NativeStdCommandOperations.helpCommand(context)
}
//endregion

//region jfr
/**
 * Starts a Java Flight Recorder recording on the server. Publishes the command result and success status
 * through context.
 */
@MNIFunction(returnType = "mcfpp.minecraft.std:CommandResult")
fun jfrStart(context: NativeCallContext) {
    NativeStdCommandOperations.jfrStart(context)
}

/**
 * Stops the server Java Flight Recorder recording. Publishes the command result and success status through
 * context.
 */
@MNIFunction(returnType = "mcfpp.minecraft.std:CommandResult")
fun jfrStop(context: NativeCallContext) {
    NativeStdCommandOperations.jfrStop(context)
}
//endregion

//region kick
/**
 * Disconnects the target players with the supplied reason. Publishes the command result and success status
 * through context.
 */
@MNIFunction(normalParams = ["entity", "string = \"\""], returnType = "mcfpp.minecraft.std:CommandResult")
fun kick(context: NativeCallContext) {
    NativeStdCommandOperations.kick(context)
}
//endregion

//region kill
/** Kills the current command executor. Publishes the command result and success status through context. */
@MNIFunction(returnType = "mcfpp.minecraft.std:CommandResult")
fun kill(context: NativeCallContext) {
    NativeStdCommandOperations.kill(context)
}

/** Kills the supplied target entities. Publishes the command result and success status through context. */
@MNIFunction(identifier = "kill", normalParams = ["entity"], returnType = "mcfpp.minecraft.std:CommandResult")
fun killTargets(context: NativeCallContext) {
    NativeStdCommandOperations.killTargets(context)
}
//endregion

//region list
/** Lists connected players. Publishes the command result and success status through context. */
@MNIFunction(returnType = "mcfpp.minecraft.std:CommandResult")
fun list(context: NativeCallContext) {
    NativeStdCommandOperations.list(context)
}
//endregion

//region locate
/** Searches for the supplied structure. Publishes the command result and success status through context. */
@MNIFunction(identifier = "locate", normalParams = ["Structure"], returnType = "mcfpp.minecraft.std:CommandResult")
fun locateStructure(context: NativeCallContext) {
    NativeStdCommandOperations.locateStructure(context)
}

/** Searches for the supplied biome. Publishes the command result and success status through context. */
@MNIFunction(identifier = "locate", normalParams = ["Biome"], returnType = "mcfpp.minecraft.std:CommandResult")
fun locateBiome(context: NativeCallContext) {
    NativeStdCommandOperations.locateBiome(context)
}

/**
 * Searches for the supplied point of interest. Publishes the command result and success status through
 * context.
 */
@MNIFunction(identifier = "locate", normalParams = ["Poi"], returnType = "mcfpp.minecraft.std:CommandResult")
fun locatePoi(context: NativeCallContext) {
    NativeStdCommandOperations.locatePoi(context)
}
//endregion
