@file:JvmName("StdCommands")
@file:JvmMultifileClass

package top.mcfpp.mni.minecraft

import top.mcfpp.annotations.MNIFunction
import top.mcfpp.backend.NativeStdCommandOperations
import top.mcfpp.mni.NativeCallContext

//region me
/**
 * Broadcasts an action message from the command executor. Publishes the command result and success status
 * through context.
 */
@MNIFunction(normalParams = ["string"], returnType = "mcfpp.minecraft.std:CommandResult")
fun me(context: NativeCallContext) {
    NativeStdCommandOperations.me(context)
}
//endregion

//region pardon
/**
 * Removes the named player from the server ban list. Publishes the command result and success status
 * through context.
 */
@MNIFunction(normalParams = ["string"], returnType = "mcfpp.minecraft.std:CommandResult")
fun pardon(context: NativeCallContext) {
    NativeStdCommandOperations.pardon(context)
}
//endregion

//region pardon-ip
/**
 * Removes the supplied address from the server IP ban list. Publishes the command result and success status
 * through context.
 */
@MNIFunction(normalParams = ["string"], returnType = "mcfpp.minecraft.std:CommandResult")
fun pardonIp(context: NativeCallContext) {
    NativeStdCommandOperations.pardonIp(context)
}
//endregion

//particle
/**
 * Creates particles at the current execution position. Publishes the command result and success status
 * through context.
 */
@MNIFunction(normalParams = ["Particle"], returnType = "mcfpp.minecraft.std:CommandResult")
fun particle(context: NativeCallContext) {
    NativeStdCommandOperations.particle(context)
}

/**
 * Creates particles at the supplied position. Publishes the command result and success status through
 * context.
 */
@MNIFunction(identifier = "particle", normalParams = ["Particle", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun particleAt(context: NativeCallContext) {
    NativeStdCommandOperations.particleAt(context)
}

/**
 * Creates particles with the supplied spread, speed, and count. Publishes the command result and success
 * status through context.
 */
@MNIFunction(identifier = "particle", normalParams = ["Particle", "pos3", "pos3", "float", "int"], returnType = "mcfpp.minecraft.std:CommandResult")
fun particleMoving(context: NativeCallContext) {
    NativeStdCommandOperations.particleMoving(context)
}

/**
 * Creates particles using force visibility mode. Publishes the command result and success status through
 * context.
 */
@MNIFunction(normalParams = ["Particle", "pos3", "pos3", "float", "int"], returnType = "mcfpp.minecraft.std:CommandResult")
fun particleForce(context: NativeCallContext) {
    NativeStdCommandOperations.particleForce(context)
}

/**
 * Creates particles for the selected players. Publishes the command result and success status through
 * context.
 */
@MNIFunction(identifier = "particle", normalParams = ["Particle", "pos3", "pos3", "float", "int", "entity"], returnType = "mcfpp.minecraft.std:CommandResult")
fun particleForPlayers(context: NativeCallContext) {
    NativeStdCommandOperations.particleForPlayers(context)
}

/**
 * Creates particles for the selected players using force visibility mode. Publishes the command result and
 * success status through context.
 */
@MNIFunction(identifier = "particleForce", normalParams = ["Particle", "pos3", "pos3", "float", "int", "entity"], returnType = "mcfpp.minecraft.std:CommandResult")
fun particleForceForPlayers(context: NativeCallContext) {
    NativeStdCommandOperations.particleForceForPlayers(context)
}
//endregion

//region perf
/**
 * Starts the server performance recording. Publishes the command result and success status through context.
 */
@MNIFunction(returnType = "mcfpp.minecraft.std:CommandResult")
fun perfStart(context: NativeCallContext) {
    NativeStdCommandOperations.perfStart(context)
}

/** Stops the server performance recording. Publishes the command result and success status through context. */
@MNIFunction(returnType = "mcfpp.minecraft.std:CommandResult")
fun perfStop(context: NativeCallContext) {
    NativeStdCommandOperations.perfStop(context)
}
//endregion

//region place
/** Places a configured feature at the current execution position. */
@MNIFunction(identifier = "place",normalParams = ["ConfiguredFeature"])
fun placeFeature(context: NativeCallContext) {
    NativeStdCommandOperations.placeFeature(context)
}

/** Places a configured feature at the supplied position. */
@MNIFunction(identifier = "place",normalParams = ["ConfiguredFeature", "pos3"])
fun placeFeatureAt(context: NativeCallContext) {
    NativeStdCommandOperations.placeFeatureAt(context)
}

/** Places a structure from a template pool with the supplied target and depth. */
@MNIFunction(identifier = "place",normalParams = ["TemplatePool", "string", "int"])
fun placeJigsaw(context: NativeCallContext) {
    NativeStdCommandOperations.placeJigsaw(context)
}

/** Places a structure from a template pool at the supplied position. */
@MNIFunction(identifier = "place",normalParams = ["TemplatePool", "string", "int", "pos3"])
fun placeJigsawAt(context: NativeCallContext) {
    NativeStdCommandOperations.placeJigsawAt(context)
}

/** Places the selected structure at the current execution position. */
@MNIFunction(identifier = "place",normalParams = ["Structure"])
fun placeStructure(context: NativeCallContext) {
    NativeStdCommandOperations.placeStructure(context)
}

/** Places the selected structure at the supplied position. */
@MNIFunction(identifier = "place",normalParams = ["Structure", "pos3"])
fun placeStructureAt(context: NativeCallContext) {
    NativeStdCommandOperations.placeStructureAt(context)
}

/** Places a structure template with the supplied rotation, mirror, integrity, and seed. */
@MNIFunction(identifier = "place", normalParams = ["string", "pos3 = pos3.RELATIVE", "PlaceRotation = none", "PlaceMirror = none", "float = 1.0", "int = System.randInt()"])
fun placeTemplate(context: NativeCallContext) {
    NativeStdCommandOperations.placeTemplate(context)
}

/** Places a structure template using strict placement mode. */
@MNIFunction(identifier = "placeStrict" ,normalParams = ["string", "pos3 = pos3.HERE", "PlaceRotation = none", "PlaceMirror = none", "float = 1.0", "int = System.randInt()"])
fun placeTemplateStrict(context: NativeCallContext) {
    NativeStdCommandOperations.placeTemplateStrict(context)
}
//endregion

//region playsound
/** Plays a sound with the supplied category, targets, position, volume, pitch, and minimum volume. */
@MNIFunction(normalParams = ["Sound", "SoundType", "entity = @s", "pos3 = pos3.HERE", "float = 1.0", "float = 1.0", "float = 0.0"])
fun playsound(context: NativeCallContext) {
    NativeStdCommandOperations.playsound(context)
}
//endregion

//region publish
/**
 * Opens the world to LAN players with the supplied permissions, game mode, and port. Publishes the command
 * result and success status through context.
 */
@MNIFunction(normalParams = ["bool = false", "Gamemode = survival", "int = System.randInt(1025,65536)"] ,returnType = "mcfpp.minecraft.std:CommandResult")
fun publish(context: NativeCallContext) {
    NativeStdCommandOperations.publish(context)
}
//endregion

//region reload
/** Reloads enabled data packs. Publishes the command result and success status through context. */
@MNIFunction(returnType = "mcfpp.minecraft.std:CommandResult")
fun reload(context: NativeCallContext) {
    NativeStdCommandOperations.reload(context)
}
//endregion

//region save save-all save-off save-on
/** Saves world data. Publishes the command result and success status through context. */
@MNIFunction(returnType = "mcfpp.minecraft.std:CommandResult")
fun save(context: NativeCallContext) {
    NativeStdCommandOperations.save(context)
}

/**
 * Saves world data and flushes it to disk. Publishes the command result and success status through context.
 */
@MNIFunction(returnType = "mcfpp.minecraft.std:CommandResult")
fun saveAll(context: NativeCallContext) {
    NativeStdCommandOperations.saveAll(context)
}

/** Disables automatic world saving. Publishes the command result and success status through context. */
@MNIFunction(returnType = "mcfpp.minecraft.std:CommandResult")
fun saveOff(context: NativeCallContext) {
    NativeStdCommandOperations.saveOff(context)
}

/** Enables automatic world saving. Publishes the command result and success status through context. */
@MNIFunction(returnType = "mcfpp.minecraft.std:CommandResult")
fun saveOn(context: NativeCallContext) {
    NativeStdCommandOperations.saveOn(context)
}
//endregion

//region say
/** Broadcasts a chat message. Publishes the command result and success status through context. */
@MNIFunction(normalParams = ["string"], returnType = "mcfpp.minecraft.std:CommandResult")
fun say(context: NativeCallContext) {
    NativeStdCommandOperations.say(context)
}
//endregion

//TODO schedule

//region seed
/** Displays the world seed. Publishes the command result and success status through context. */
@MNIFunction(returnType = "mcfpp.minecraft.std:CommandResult")
fun seed(context: NativeCallContext) {
    NativeStdCommandOperations.seed(context)
}
//endregion

//region setblock
/**
 * Places a block at the supplied position using the selected replacement mode. Publishes the command result
 * and success status through context.
 */
@MNIFunction(normalParams = ["pos3", "BlockState", "SetBlockMode = replace"], returnType = "mcfpp.minecraft.std:CommandResult")
fun setblock(context: NativeCallContext) {
    NativeStdCommandOperations.setblock(context)
}
//endregion

//region setidletimeout
/**
 * Sets the player inactivity timeout in minutes. Publishes the command result and success status through
 * context.
 */
@MNIFunction(normalParams = ["int"], returnType = "mcfpp.minecraft.std:CommandResult")
fun setidletimeout(context: NativeCallContext) {
    NativeStdCommandOperations.setidletimeout(context)
}
//endregion

//region setworldspawn
/**
 * Sets the world spawn position and angle. Publishes the command result and success status through context.
 */
@MNIFunction(normalParams = ["pos3 = pos3.RELATIVE", "pos2 = pos2.RELATIVE"], returnType = "mcfpp.minecraft.std:CommandResult")
fun setworldspawn(context: NativeCallContext) {
    NativeStdCommandOperations.setworldspawn(context)
}
//endregion

//region spreadplayers
/**
 * Distributes the target entities around a center with the supplied spacing and range. Publishes the
 * command result and success status through context.
 */
@MNIFunction(normalParams = ["pos2", "float", "float", "bool", "entity"], returnType = "mcfpp.minecraft.std:CommandResult")
fun spreadplayers(context: NativeCallContext) {
    NativeStdCommandOperations.spreadplayers(context)
}

/**
 * Distributes target entities below the supplied maximum height. Publishes the command result and success
 * status through context.
 */
@MNIFunction(identifier = "spreadplayers", normalParams = ["pos2", "float", "float", "int", "bool", "entity"], returnType = "mcfpp.minecraft.std:CommandResult")
fun spreadplayersUnder(context: NativeCallContext) {
    NativeStdCommandOperations.spreadplayersUnder(context)
}
//endregion

//region stop
/** Stops the server. Publishes the command result and success status through context. */
@MNIFunction(returnType = "mcfpp.minecraft.std:CommandResult")
fun stop(context: NativeCallContext) {
    NativeStdCommandOperations.stop(context)
}
//endregion

//region stopsound
/**
 * Stops all sounds for the target players. Publishes the command result and success status through context.
 */
@MNIFunction(normalParams = ["entity"], returnType = "mcfpp.minecraft.std:CommandResult")
fun stopAllSound(context: NativeCallContext) {
    NativeStdCommandOperations.stopAllSound(context)
}

/**
 * Stops sounds in the selected category for the target players. Publishes the command result and success
 * status through context.
 */
@MNIFunction(normalParams = ["entity", "SoundType"], returnType = "mcfpp.minecraft.std:CommandResult")
fun stopSound(context: NativeCallContext) {
    NativeStdCommandOperations.stopSound(context)
}

/**
 * Stops the selected sound for the target players. Publishes the command result and success status through
 * context.
 */
@MNIFunction(identifier = "stopSound", normalParams = ["entity", "Sound"], returnType = "mcfpp.minecraft.std:CommandResult")
fun stopSoundNamed(context: NativeCallContext) {
    NativeStdCommandOperations.stopSoundNamed(context)
}

/**
 * Stops the selected sound and category for the target players. Publishes the command result and success
 * status through context.
 */
@MNIFunction(identifier = "stopSound", normalParams = ["entity", "SoundType", "Sound"], returnType = "mcfpp.minecraft.std:CommandResult")
fun stopSoundTyped(context: NativeCallContext) {
    NativeStdCommandOperations.stopSoundTyped(context)
}
//endregion

//region summon
/**
 * Summons an entity at the supplied position. Publishes the command result and success status through
 * context.
 */
@MNIFunction(normalParams = ["EntityType", "pos3"], returnType = "mcfpp.minecraft.std:CommandResult")
fun summon(context: NativeCallContext) {
    NativeStdCommandOperations.summon(context)
}

/**
 * Summons an entity with the supplied position and NBT data. Publishes the command result and success
 * status through context.
 */
@MNIFunction(identifier = "summon", normalParams = ["EntityType", "pos3", "nbt"], returnType = "mcfpp.minecraft.std:CommandResult")
fun summonWithNbt(context: NativeCallContext) {
    NativeStdCommandOperations.summonWithNbt(context)
}

/** 在保存的位置和维度生成指定实体，使用原版默认数据。 */
@MNIFunction(identifier = "summon", normalParams = ["EntityType", "ContextPosition"], returnType = "mcfpp.minecraft.std:CommandResult")
fun summonAtContext(context: NativeCallContext) = NativeStdCommandOperations.summon(context)

/** 在保存的位置和维度生成指定实体，用 NBT 对象指定初始数据。 */
@MNIFunction(identifier = "summon", normalParams = ["EntityType", "ContextPosition", "nbt"], returnType = "mcfpp.minecraft.std:CommandResult")
fun summonAtContextWithNbt(context: NativeCallContext) = NativeStdCommandOperations.summonWithNbt(context)
//endregion

//region teammsg
/**
 * Sends a message to the command executor's team. Publishes the command result and success status through
 * context.
 */
@MNIFunction(normalParams = ["string"], returnType = "mcfpp.minecraft.std:CommandResult")
fun teammsg(context: NativeCallContext) {
    NativeStdCommandOperations.teammsg(context)
}
//endregion

//region tellraw
/**
 * Sends formatted text to the target players. Publishes the command result and success status through
 * context.
 */
@MNIFunction(normalParams = ["entity", "text"], returnType = "mcfpp.minecraft.std:CommandResult")
fun tellraw(context: NativeCallContext) {
    NativeStdCommandOperations.tellraw(context)
}
//endregion

// tick 不能调用

//region titile
/**
 * Clears the target players' current titles. Publishes the command result and success status through
 * context.
 */
@MNIFunction(normalParams = ["entity"], returnType = "mcfpp.minecraft.std:CommandResult")
fun titleClear(context: NativeCallContext) {
    NativeStdCommandOperations.titleClear(context)
}

/**
 * Resets the target players' titles and timing settings. Publishes the command result and success status
 * through context.
 */
@MNIFunction(normalParams = ["entity"], returnType = "mcfpp.minecraft.std:CommandResult")
fun titleReset(context: NativeCallContext) {
    NativeStdCommandOperations.titleReset(context)
}

/** Displays formatted text in the selected title position. */
@MNIFunction(normalParams = ["entity", "text", "TitlePos"])
fun titleTitle(context: NativeCallContext) {
    NativeStdCommandOperations.titleTitle(context)
}

/** Sets title fade-in, display, and fade-out durations. */
@MNIFunction(normalParams = ["entity", "Time", "Time", "Time"])
fun titleSet(context: NativeCallContext) {
    NativeStdCommandOperations.titleSet(context)
}
//endregion

//region tm
/**
 * Sends a message to the command executor's team using the tm command. Publishes the command result and
 * success status through context.
 */
@MNIFunction(normalParams = ["string"], returnType = "mcfpp.minecraft.std:CommandResult")
fun tm(context: NativeCallContext) {
    NativeStdCommandOperations.tm(context)
}
//endregion

//region transfer
/**
 * Connects the target players to the supplied server address and port. Publishes the command result and
 * success status through context.
 */
@MNIFunction(normalParams = ["string", "int = 25565", "entity = @s"], returnType = "mcfpp.minecraft.std:CommandResult")
fun transfer(context: NativeCallContext) {
    NativeStdCommandOperations.transfer(context)
}
//endregion
