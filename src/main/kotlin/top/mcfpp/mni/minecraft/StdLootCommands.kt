@file:JvmName("StdCommands")
@file:JvmMultifileClass

package top.mcfpp.mni.minecraft

import top.mcfpp.annotations.MNIFunction
import top.mcfpp.backend.NativeStdCommandOperations
import top.mcfpp.mni.NativeCallContext

//region
/**
 * Generates loot from the supplied table and gives the items to the target players. Publishes the command
 * result and success status through context.
 */
@MNIFunction(normalParams = ["entity", "LootTable"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootGive(context: NativeCallContext) {
    NativeStdCommandOperations.lootGive(context)
}

/**
 * Generates loot from the supplied table and inserts the items into the target block container. Publishes
 * the command result and success status through context.
 */
@MNIFunction(normalParams = ["pos3", "LootTable"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootInsert(context: NativeCallContext) {
    NativeStdCommandOperations.lootInsert(context)
}

/**
 * Generates loot from the supplied table and spawns the items at the target position. Publishes the command
 * result and success status through context.
 */
@MNIFunction(normalParams = ["pos3", "LootTable"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootSpawn(context: NativeCallContext) {
    NativeStdCommandOperations.lootSpawn(context)
}

/**
 * Generates loot from the supplied table and writes the items to the target block slots. Publishes the
 * command result and success status through context.
 */
@MNIFunction(identifier = "lootReplace", normalParams = ["pos3", "Slot", "LootTable"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootReplaceBlock(context: NativeCallContext) {
    NativeStdCommandOperations.lootReplaceBlock(context)
}

/**
 * Generates loot from the supplied table and writes the items to the target entity slots. Publishes the
 * command result and success status through context.
 */
@MNIFunction(identifier = "lootReplace", normalParams = ["entity", "Slot", "LootTable"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootReplaceEntity(context: NativeCallContext) {
    NativeStdCommandOperations.lootReplaceEntity(context)
}

/**
 * Generates loot from the supplied table and writes the items to the target block slots. Limits the number
 * of destination slots to the supplied count. Publishes the command result and success status through
 * context.
 */
@MNIFunction(identifier = "lootReplace", normalParams = ["pos3", "Slot", "LootTable", "int"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootReplaceBlockCount(context: NativeCallContext) {
    NativeStdCommandOperations.lootReplaceBlockCount(context)
}

/**
 * Generates loot from the supplied table and writes the items to the target entity slots. Limits the number
 * of destination slots to the supplied count. Publishes the command result and success status through
 * context.
 */
@MNIFunction(identifier = "lootReplace", normalParams = ["entity", "Slot", "LootTable", "int"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootReplaceEntityCount(context: NativeCallContext) {
    NativeStdCommandOperations.lootReplaceEntityCount(context)
}

/**
 * Generates fishing loot from the supplied table and position and gives the items to the target players.
 * Publishes the command result and success status through context.
 */
@MNIFunction(normalParams = ["entity", "LootTable", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootGiveFish(context: NativeCallContext) {
    NativeStdCommandOperations.lootGiveFish(context)
}

/**
 * Generates fishing loot from the supplied table and position and gives the items to the target players.
 * Uses the supplied item as the tool. Publishes the command result and success status through context.
 */
@MNIFunction(normalParams = ["entity", "LootTable", "pos3", "Item"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootGiveFishUsing(context: NativeCallContext) {
    NativeStdCommandOperations.lootGiveFishUsing(context)
}
/**
 * Generates fishing loot from the supplied table and position and gives the items to the target players.
 * Uses the command executor's main-hand item. Publishes the command result and success status through
 * context.
 */
@MNIFunction(normalParams = ["entity", "LootTable", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootGiveFishUsingMainHand(context: NativeCallContext) {
    NativeStdCommandOperations.lootGiveFishUsingMainHand(context)
}

/**
 * Generates fishing loot from the supplied table and position and gives the items to the target players.
 * Uses the command executor's off-hand item. Publishes the command result and success status through
 * context.
 */
@MNIFunction(normalParams = ["entity", "LootTable", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootGiveFishUsingOffHand(context: NativeCallContext) {
    NativeStdCommandOperations.lootGiveFishUsingOffHand(context)
}

/**
 * Generates fishing loot from the supplied table and position and inserts the items into the target block
 * container. Publishes the command result and success status through context.
 */
@MNIFunction(normalParams = ["pos3", "LootTable", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootInsertFish(context: NativeCallContext) {
    NativeStdCommandOperations.lootInsertFish(context)
}

/**
 * Generates fishing loot from the supplied table and position and inserts the items into the target block
 * container. Uses the supplied item as the tool. Publishes the command result and success status through
 * context.
 */
@MNIFunction(normalParams = ["pos3", "LootTable", "pos3", "Item"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootInsertFishUsing(context: NativeCallContext) {
    NativeStdCommandOperations.lootInsertFishUsing(context)
}

/**
 * Generates fishing loot from the supplied table and position and inserts the items into the target block
 * container. Uses the command executor's main-hand item. Publishes the command result and success status
 * through context.
 */
@MNIFunction(normalParams = ["pos3", "LootTable", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootInsertFishUsingMainHand(context: NativeCallContext) {
    NativeStdCommandOperations.lootInsertFishUsingMainHand(context)
}

/**
 * Generates fishing loot from the supplied table and position and inserts the items into the target block
 * container. Uses the command executor's off-hand item. Publishes the command result and success status
 * through context.
 */
@MNIFunction(normalParams = ["pos3", "LootTable", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootInsertFishUsingOffHand(context: NativeCallContext) {
    NativeStdCommandOperations.lootInsertFishUsingOffHand(context)
}

/**
 * Generates fishing loot from the supplied table and position and spawns the items at the target position.
 * Publishes the command result and success status through context.
 */
@MNIFunction(normalParams = ["pos3", "LootTable", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootSpawnFish(context: NativeCallContext) {
    NativeStdCommandOperations.lootSpawnFish(context)
}

/**
 * Generates fishing loot from the supplied table and position and spawns the items at the target position.
 * Uses the supplied item as the tool. Publishes the command result and success status through context.
 */
@MNIFunction(normalParams = ["pos3", "LootTable", "pos3", "Item"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootSpawnFishUsing(context: NativeCallContext) {
    NativeStdCommandOperations.lootSpawnFishUsing(context)
}

/**
 * Generates fishing loot from the supplied table and position and spawns the items at the target position.
 * Uses the command executor's main-hand item. Publishes the command result and success status through
 * context.
 */
@MNIFunction(normalParams = ["pos3", "LootTable", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootSpawnFishUsingMainHand(context: NativeCallContext) {
    NativeStdCommandOperations.lootSpawnFishUsingMainHand(context)
}

/**
 * Generates fishing loot from the supplied table and position and spawns the items at the target position.
 * Uses the command executor's off-hand item. Publishes the command result and success status through
 * context.
 */
@MNIFunction(normalParams = ["pos3", "LootTable", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootSpawnFishUsingOffHand(context: NativeCallContext) {
    NativeStdCommandOperations.lootSpawnFishUsingOffHand(context)
}

/**
 * Generates fishing loot from the supplied table and position and writes the items to the target block
 * slots. Publishes the command result and success status through context.
 */
@MNIFunction(identifier = "lootReplaceFish", normalParams = ["pos3", "Slot", "LootTable", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootReplaceBlockFish(context: NativeCallContext) {
    NativeStdCommandOperations.lootReplaceBlockFish(context)
}

/**
 * Generates fishing loot from the supplied table and position and writes the items to the target entity
 * slots. Publishes the command result and success status through context.
 */
@MNIFunction(identifier = "lootReplaceFish", normalParams = ["entity", "Slot", "LootTable", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootReplaceEntityFish(context: NativeCallContext) {
    NativeStdCommandOperations.lootReplaceEntityFish(context)
}

/**
 * Generates fishing loot from the supplied table and position and writes the items to the target block
 * slots. Limits the number of destination slots to the supplied count. Publishes the command result and
 * success status through context.
 */
@MNIFunction(identifier = "lootReplaceFish", normalParams = ["pos3", "Slot", "int", "LootTable", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootReplaceBlockCountFish(context: NativeCallContext) {
    NativeStdCommandOperations.lootReplaceBlockCountFish(context)
}

/**
 * Generates fishing loot from the supplied table and position and writes the items to the target entity
 * slots. Limits the number of destination slots to the supplied count. Publishes the command result and
 * success status through context.
 */
@MNIFunction(identifier = "lootReplaceFish", normalParams = ["entity", "Slot", "int", "LootTable", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootReplaceEntityCountFish(context: NativeCallContext) {
    NativeStdCommandOperations.lootReplaceEntityCountFish(context)
}

/**
 * Generates loot for the supplied entity and gives the items to the target players. Publishes the command
 * result and success status through context.
 */
@MNIFunction(normalParams = ["entity", "entity"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootGiveKill(context: NativeCallContext) {
    NativeStdCommandOperations.lootGiveKill(context)
}

/**
 * Generates loot for the supplied entity and inserts the items into the target block container. Publishes
 * the command result and success status through context.
 */
@MNIFunction(identifier = "lootInsert", normalParams = ["pos3", "entity"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootInsertKill(context: NativeCallContext) {
    NativeStdCommandOperations.lootInsertKill(context)
}

/**
 * Generates loot for the supplied entity and spawns the items at the target position. Publishes the command
 * result and success status through context.
 */
@MNIFunction(identifier = "lootSpawn", normalParams = ["pos3", "entity"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootSpawnKill(context: NativeCallContext) {
    NativeStdCommandOperations.lootSpawnKill(context)
}

/**
 * Generates loot for the supplied entity and writes the items to the target block slots. Publishes the
 * command result and success status through context.
 */
@MNIFunction(identifier = "lootReplace", normalParams = ["pos3", "Slot", "entity"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootReplaceBlockKill(context: NativeCallContext) {
    NativeStdCommandOperations.lootReplaceBlockKill(context)
}

/**
 * Generates loot for the supplied entity and writes the items to the target entity slots. Publishes the
 * command result and success status through context.
 */
@MNIFunction(identifier = "lootReplace", normalParams = ["entity", "Slot", "entity"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootReplaceEntityKill(context: NativeCallContext) {
    NativeStdCommandOperations.lootReplaceEntityKill(context)
}

/**
 * Generates loot for the supplied entity and writes the items to the target block slots. Limits the number
 * of destination slots to the supplied count. Publishes the command result and success status through
 * context.
 */
@MNIFunction(identifier = "lootReplace", normalParams = ["pos3", "Slot", "int", "entity"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootReplaceBlockCountKill(context: NativeCallContext) {
    NativeStdCommandOperations.lootReplaceBlockCountKill(context)
}

/**
 * Generates loot for the supplied entity and writes the items to the target entity slots. Limits the number
 * of destination slots to the supplied count. Publishes the command result and success status through
 * context.
 */
@MNIFunction(identifier = "lootReplace", normalParams = ["entity", "Slot", "int", "entity"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootReplaceEntityCountKill(context: NativeCallContext) {
    NativeStdCommandOperations.lootReplaceEntityCountKill(context)
}

/**
 * Generates block drops from the supplied position and gives the items to the target players. Publishes the
 * command result and success status through context.
 */
@MNIFunction(normalParams = ["entity", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootGiveMine(context: NativeCallContext) {
    NativeStdCommandOperations.lootGiveMine(context)
}

/**
 * Generates block drops from the supplied position and gives the items to the target players. Uses the
 * supplied item as the tool. Publishes the command result and success status through context.
 */
@MNIFunction(normalParams = ["entity", "pos3", "Item"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootGiveMineUsing(context: NativeCallContext) {
    NativeStdCommandOperations.lootGiveMineUsing(context)
}

/**
 * Generates block drops from the supplied position and gives the items to the target players. Uses the
 * command executor's main-hand item. Publishes the command result and success status through context.
 */
@MNIFunction(normalParams = ["entity", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootGiveMineUsingMainHand(context: NativeCallContext) {
    NativeStdCommandOperations.lootGiveMineUsingMainHand(context)
}

/**
 * Generates block drops from the supplied position and gives the items to the target players. Uses the
 * command executor's off-hand item. Publishes the command result and success status through context.
 */
@MNIFunction(normalParams = ["entity", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootGiveMineUsingOffHand(context: NativeCallContext) {
    NativeStdCommandOperations.lootGiveMineUsingOffHand(context)
}

/**
 * Generates block drops from the supplied position and inserts the items into the target block container.
 * Publishes the command result and success status through context.
 */
@MNIFunction(normalParams = ["pos3", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootInsertMine(context: NativeCallContext) {
    NativeStdCommandOperations.lootInsertMine(context)
}

/**
 * Generates block drops from the supplied position and inserts the items into the target block container.
 * Uses the supplied item as the tool. Publishes the command result and success status through context.
 */
@MNIFunction(normalParams = ["pos3", "pos3", "Item"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootInsertMineUsing(context: NativeCallContext) {
    NativeStdCommandOperations.lootInsertMineUsing(context)
}

/**
 * Generates block drops from the supplied position and inserts the items into the target block container.
 * Uses the command executor's main-hand item. Publishes the command result and success status through
 * context.
 */
@MNIFunction(normalParams = ["pos3", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootInsertMineUsingMainHand(context: NativeCallContext) {
    NativeStdCommandOperations.lootInsertMineUsingMainHand(context)
}

/**
 * Generates block drops from the supplied position and inserts the items into the target block container.
 * Uses the command executor's off-hand item. Publishes the command result and success status through
 * context.
 */
@MNIFunction(normalParams = ["pos3", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootInsertMineUsingOffHand(context: NativeCallContext) {
    NativeStdCommandOperations.lootInsertMineUsingOffHand(context)
}

/**
 * Generates block drops from the supplied position and spawns the items at the target position. Publishes
 * the command result and success status through context.
 */
@MNIFunction(normalParams = ["pos3", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootSpawnMine(context: NativeCallContext) {
    NativeStdCommandOperations.lootSpawnMine(context)
}

/**
 * Generates block drops from the supplied position and spawns the items at the target position. Uses the
 * supplied item as the tool. Publishes the command result and success status through context.
 */
@MNIFunction(normalParams = ["pos3", "pos3", "Item"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootSpawnMineUsing(context: NativeCallContext) {
    NativeStdCommandOperations.lootSpawnMineUsing(context)
}

/**
 * Generates block drops from the supplied position and spawns the items at the target position. Uses the
 * command executor's main-hand item. Publishes the command result and success status through context.
 */
@MNIFunction(normalParams = ["pos3", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootSpawnMineUsingMainHand(context: NativeCallContext) {
    NativeStdCommandOperations.lootSpawnMineUsingMainHand(context)
}

/**
 * Generates block drops from the supplied position and spawns the items at the target position. Uses the
 * command executor's off-hand item. Publishes the command result and success status through context.
 */
@MNIFunction(normalParams = ["pos3", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootSpawnMineUsingOffHand(context: NativeCallContext) {
    NativeStdCommandOperations.lootSpawnMineUsingOffHand(context)
}

/**
 * Generates block drops from the supplied position and writes the items to the target block slots.
 * Publishes the command result and success status through context.
 */
@MNIFunction(identifier = "lootReplaceMine", normalParams = ["pos3", "Slot", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootReplaceBlockMine(context: NativeCallContext) {
    NativeStdCommandOperations.lootReplaceBlockMine(context)
}

/**
 * Generates block drops from the supplied position and writes the items to the target entity slots.
 * Publishes the command result and success status through context.
 */
@MNIFunction(identifier = "lootReplaceMine", normalParams = ["entity", "Slot", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootReplaceEntityMine(context: NativeCallContext) {
    NativeStdCommandOperations.lootReplaceEntityMine(context)
}

/**
 * Generates block drops from the supplied position and writes the items to the target block slots. Limits
 * the number of destination slots to the supplied count. Publishes the command result and success status
 * through context.
 */
@MNIFunction(identifier = "lootReplaceMine", normalParams = ["pos3", "Slot", "int", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootReplaceBlockCountMine(context: NativeCallContext) {
    NativeStdCommandOperations.lootReplaceBlockCountMine(context)
}

/**
 * Generates block drops from the supplied position and writes the items to the target entity slots. Limits
 * the number of destination slots to the supplied count. Publishes the command result and success status
 * through context.
 */
@MNIFunction(identifier = "lootReplaceMine", normalParams = ["entity", "Slot", "int", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun lootReplaceEntityCountMine(context: NativeCallContext) {
    NativeStdCommandOperations.lootReplaceEntityCountMine(context)
}
//endregion
