package top.mcfpp.backend

import top.mcfpp.Project
import top.mcfpp.analysis.EnumField
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.dataConstant
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.FloatProviders
import top.mcfpp.core.lang.MCInt
import top.mcfpp.lib.NBTPath
import top.mcfpp.lib.StorageSource
import top.mcfpp.model.compound.Enum
import top.mcfpp.model.compound.EnumBindings
import top.mcfpp.model.compound.EnumMember
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.*
import top.mcfpp.optimization.PassIds
import top.mcfpp.type.MCFPPNBTType
import top.mcfpp.util.TempPool

/** Internal enum storage always contains the declared NBT binding. Only external reads need normalization. */
internal class EnumLookup(private val emit: (Command) -> Unit = { Function.addCommands(it.buildMacroFunction()) }) {

    private fun temporary() = NBTPath.stack.intIndex(0).memberIndex(TempPool.getVarIdentify())
    private fun score() = MCInt().run { "$name $sbObject" }
    private val probe by lazy { temporary() }
    private val changed by lazy { score() }
    private val valid by lazy { score() }
    private val anyMatch by lazy { score() }

    private fun remove(path: NBTPath) = emit(Command("data remove").build(path.toCommandPart()))

    private fun scalarCases(enum: Enum): Boolean = !Project.config.debugInfo &&
        Project.config.optimization.enabled(PassIds.COMMANDS) && enum.members.values.all { member ->
            when (val tag = member.data) {
                is StringTag, is ByteTag, is ShortTag, is IntTag, is LongTag -> true
                is FloatTag -> tag.value.isFinite()
                is DoubleTag -> tag.value.isFinite()
                else -> false
            }
        }

    private fun storageId(value: String) = if (':' in value) value else "minecraft:$value"

    private fun addressesStorage(path: NBTPath, id: String) =
        (path.source as? StorageSource)?.storage?.let(::storageId) == storageId(id)

    /** The path contains only named compound members, so a root pattern selects the same leaf. */
    fun decodeStorage(enum: Enum, storage: String, fields: List<String>, destination: NBTPath): Boolean {
        if (!scalarCases(enum) || addressesStorage(destination, storage)) return false
        remove(destination)
        emitScalarCases(enum, storage, fields, destination, normalize = true) { it.data }
        return true
    }

    private fun emitScalarCases(enum: Enum, storage: String, fields: List<String>, destination: NBTPath,
                                normalize: Boolean, property: (EnumMember) -> Tag<*>) {
        for (member in enum.members.values) {
            val variants = if (normalize) EnumBindings.representations(member.data) else listOf(member.data)
            for (variant in variants) {
                var pattern: Tag<*> = variant
                for (field in fields.asReversed()) pattern = CompoundTag(field to pattern)
                emit(Command("execute if data storage $storage").build(NbtEncoding.snbt(pattern)).build("run")
                    .build(Commands.dataSetValue(destination, property(member))))
            }
        }
    }

    private fun matchScalarSnapshot(enum: Enum, source: NBTPath, destination: NBTPath, normalize: Boolean,
                                    property: (EnumMember) -> Tag<*>): Boolean {
        val storage = "mcfpp:enum_lookup"
        if (!scalarCases(enum) || addressesStorage(source, storage) || addressesStorage(destination, storage)) return false
        // Matching only inspects this owned copy, including for a macro or indexed source path.
        val input = NBTPath(StorageSource(storage)).memberIndex("input")
        remove(input)
        emit(Commands.dataSetFrom(input, source))
        remove(destination)
        emitScalarCases(enum, storage, listOf("input"), destination, normalize, property)
        remove(input)
        return true
    }

    // Vanilla reports a failed modification when the two complete tags are equal.
    private fun compare(source: NBTPath, candidate: Tag<*>) {
        emit(Commands.dataSetValue(probe, candidate))
        compareProbe(source)
    }

    private fun compareProbe(source: NBTPath) {
        emit(Command("execute store success score $changed run").build(Commands.dataSetFrom(probe, source)))
    }

    fun project(enum: Enum, source: NBTPath, destination: NBTPath, property: (EnumMember) -> Tag<*>) {
        if (matchScalarSnapshot(enum, source, destination, normalize = false, property)) return
        remove(destination)
        for (member in enum.members.values) {
            compare(source, member.data)
            emit(Command("execute if score $changed matches 0 run").build(Commands.dataSetValue(destination, property(member))))
        }
        emit(Command("execute unless data").build(source.toCommandPart()).build("run data remove").build(destination.toCommandPart()))
    }

    fun project(enum: Enum, source: NBTPath, destination: NBTPath, field: EnumField) {
        project(enum, source, destination) { member ->
            if (field == EnumField.ORDINAL) IntTag(member.value) else StringTag(member.identifier)
        }
    }

    /** A legacy float adapter stores a compound while enum identity keeps the original NBT tag. */
    fun copyData(enum: Enum, source: NBTPath, destination: NBTPath, rawNbt: Boolean, copy: () -> Unit) {
        if (rawNbt || FloatProviders.enabled) return copy()
        val projections = enum.members.values.associateWith { member ->
            val value = member.dataConstant()
            if (value == null || member.dataType == MCFPPNBTType.NBT) member.data
            else StorageAccess.snapshotTag(value, types = member.dataValueTypes) ?: member.data
        }
        if (projections.all { (member, tag) -> tag == member.data }) return copy()
        project(enum, source, destination) { projections.getValue(it) }
    }

    fun decode(enum: Enum, source: NBTPath, destination: NBTPath) {
        if (matchScalarSnapshot(enum, source, destination, normalize = true) { it.data }) return
        remove(destination)
        for (member in enum.members.values) {
            Function.addCommand("scoreboard players set $valid 1")
            match(source, member.data)
            emit(Command("execute if score $valid matches 1 run").build(Commands.dataSetValue(destination, member.data)))
        }
    }

    private fun match(source: NBTPath, expected: Tag<*>) {
        emit(Command("execute unless data").build(source.toCommandPart()).build("run scoreboard players set $valid 0"))
        when (expected) {
            is CompoundTag -> {
                // Rebuild the expected shape with the input's own tag widths. An extra key or
                // list element then makes the full NBT comparison fail, including on old targets.
                emit(Commands.dataSetValue(probe, CompoundTag()))
                val children = expected.value.mapKeys { (key, _) ->
                    if (key.isSimpleNbtField()) key else NbtEncoding.snbt(StringTag(key))
                }
                for (key in children.keys) emit(Commands.dataSetFrom(probe.memberIndex(key), source.memberIndex(key)))
                requireProbeMatch(source)
                for ((key, child) in children) match(source.memberIndex(key), child)
            }
            is ListTag -> {
                emit(Commands.dataSetValue(probe, ListTag()))
                for (i in expected.indices) {
                    val child = source.intIndex(i).toCommandPart()
                    emit(Command("execute if data").build(child).build("run data modify").build(probe.toCommandPart())
                        .build("append from").build(child))
                }
                requireProbeMatch(source)
                for (i in expected.indices) match(source.intIndex(i), expected[i])
            }
            else -> {
                val variants = EnumBindings.representations(expected)
                if (variants.size == 1) matchExact(source, variants.single()) else {
                    Function.addCommand("scoreboard players set $anyMatch 0")
                    for (candidate in variants) {
                        compare(source, candidate)
                        Function.addCommand("execute if score $changed matches 0 run scoreboard players set $anyMatch 1")
                    }
                    Function.addCommand("execute if score $anyMatch matches 0 run scoreboard players set $valid 0")
                }
            }
        }
    }

    private fun matchExact(source: NBTPath, expected: Tag<*>) {
        emit(Commands.dataSetValue(probe, expected))
        requireProbeMatch(source)
    }

    private fun requireProbeMatch(source: NBTPath) {
        compareProbe(source)
        Function.addCommand("execute if score $changed matches 1 run scoreboard players set $valid 0")
    }
}
