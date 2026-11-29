package top.mcfpp.command

import java.util.Collections
import top.mcfpp.api.resources.PackFormat

enum class FloatBackend { SCOREBOARD_EMULATION, NUMBER_PROVIDER }

data class TargetCapability(
    val version: String,
    val floatBackend: FloatBackend,
    val legacyPackFormat: Int?,
    val packFormat: List<Int>?,
    val functionReturnRun: Boolean,
    val functionMacros: Boolean,
    val heterogeneousLists: Boolean,
    val emptyNbtPathKeys: Boolean,
    val executeRelations: Set<String> = emptySet(),
    val plainNbtText: Boolean = false,
) {
    val itemCommands: Boolean get() = packFormat != null || (legacyPackFormat ?: 0) >= 7
    val damageCommand: Boolean get() = packFormat != null || (legacyPackFormat ?: 0) >= 12
}

/** Explicit supported targets. An unverified future release never inherits capabilities by name. */
object TargetCapabilities {
    // All eight relations were introduced together in Java 1.19.4 (pack_format 12).
    // https://www.minecraft.net/en-us/article/minecraft-java-edition-1-19-4
    private val relations = Collections.unmodifiableSet(linkedSetOf(
        "vehicle", "passengers", "controller", "owner", "leasher", "target", "attacker", "origin"))
    private val targets: Map<String, TargetCapability> = Collections.unmodifiableMap(buildMap {
        for (version in PackFormat.versions()) {
            val format = PackFormat.forVersion(version, false)
            val major = format.major()
            put(version, if (PackFormat.modern(version))
                TargetCapability(version, if (version == "26.3") FloatBackend.NUMBER_PROVIDER else FloatBackend.SCOREBOARD_EMULATION,
                    null, format.pair(), true, true, true, false, relations, plainNbtText = true)
            else TargetCapability(version, FloatBackend.SCOREBOARD_EMULATION, major, null, major >= 26, major >= 18, major >= 71, major < 71,
                if (major >= 12) relations else emptySet()))
        }
    })

    val supportedVersions: Set<String> get() = targets.keys
    fun forVersion(version: String): TargetCapability? = targets[version]
}
