package top.mcfpp.analysis

import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.FloatProviders
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.lib.NBTPath
import top.mcfpp.lib.SbObject
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.optimization.mir.NbtPathParser
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool
import top.mcfpp.analysis.StorageAccess.Spill
import top.mcfpp.analysis.StorageBindings.ensure
import top.mcfpp.analysis.StorageConversions.restore
import top.mcfpp.analysis.StoragePathEncoding.emit
import top.mcfpp.analysis.StoragePathEncoding.encodeTo
import top.mcfpp.analysis.StoragePathEncoding.hasRuntimeRepresentation
import top.mcfpp.analysis.StoragePathEncoding.scoreTag
import top.mcfpp.analysis.StoragePathEncoding.scoreWriter
import top.mcfpp.analysis.StorageReads.loadScore
import top.mcfpp.analysis.StorageReads.snapshot

internal object StorageTempAllocation {
    fun intRegister(value: MCInt): StorageLayout.Scoreboard {
        val binding = ensure(value)
        val primary = binding.data.layout
        if (primary is StorageLayout.Scoreboard && binding.place == binding.data.root && binding.location.frameOffset == 0) return primary
        val register = binding.data.register(binding.place, value.type.typeId, value.sbObject.toString(), binding.location)
        if (!binding.data.versions.isMaterialized(binding.place, register, Function.currFunction, binding.location)) {
            val constant = ((snapshot(value) as? CompilerValue.Typed)?.payload as? CompilerValue.Integral)?.value
            if (constant != null) emit(Command("scoreboard players set ${register.player} ${register.objective} ${constant.toInt()}"))
            else { binding.data.materialize(binding.place); loadScore(binding, register) }
            binding.data.versions.materialize(binding.place, register, Function.currFunction, binding.location)
        }
        return register
    }

    fun publishScore(value: MCInt, score: StorageLayout.Scoreboard): MCInt {
        val symbol = Symbol(SymbolId.fresh(), value.identifier, value.type.typeId, mutable = true)
        val place = Place(symbol.id)
        val path = NBTPath.stack.intIndex(0).memberIndex(value.identifier)
        val data = StoredData(place, path, scoreWriter(path, score.player, score.objective, scoreTag(value.type.typeId)), score)
        data.types[value.type.typeId] = value.type
        data.declarations[place] = symbol
        data.facts.initialize(place, ValueFacts(TypeKnowledge.Exact(value.type.typeId), ValueKnowledge.Unknown))
        value.symbol = symbol
        value.storageBinding = StorageBinding(data, place, path)
        value.name = score.player
        EffectAnalysis.declared(place)
        return value
    }

    fun <T : Var<*>> publishNbt(value: T): T {
        val binding = value.storageBinding ?: run {
            check(value.nbtPath.pathList.isNotEmpty()) { "NBT producer has no emitted address" }
            val symbol = value.symbol ?: Symbol(SymbolId.fresh(), value.identifier, value.type.typeId, mutable = true)
            value.symbol = symbol
            val place = Place(symbol.id)
            val data = StoredData(place, value.nbtPath.clone())
            data.declarations[place] = symbol
            EffectAnalysis.declared(place)
            StorageBinding(data, place, data.path).also { value.storageBinding = it }
        }
        binding.data.types[value.type.typeId] = value.type
        binding.data.write(binding.place, ValueFacts(TypeKnowledge.Exact(value.type.typeId), ValueKnowledge.Unknown,
            readableLayout = RuntimeObjectLayouts.identity(value.type)))
        return value
    }

    fun publishBoolean(value: ScoreBool, score: StorageLayout.Scoreboard): ScoreBool {
        val symbol = Symbol(SymbolId.fresh(), value.identifier, value.type.typeId, mutable = true)
        val place = Place(symbol.id)
        val path = NBTPath.stack.intIndex(0).memberIndex(value.identifier)
        val data = StoredData(place, path, scoreWriter(path, score.player, score.objective, "byte"), score)
        data.types[value.type.typeId] = value.type
        data.declarations[place] = symbol
        data.facts.initialize(place, ValueFacts(TypeKnowledge.Exact(value.type.typeId), ValueKnowledge.Unknown))
        value.name = score.player
        value.symbol = symbol
        value.storageBinding = StorageBinding(data, place, path)
        EffectAnalysis.declared(place)
        return value
    }

    fun booleanRegister(value: ScoreBool): StorageLayout.Scoreboard {
        if (value is top.mcfpp.core.lang.bool.PresenceBool) return booleanRegister(value.materializePredicate())
        val proxy = MCInt(value.identifier).apply { type = value.type; storageBinding = ensure(value) }
        return intRegister(proxy)
    }

    fun publishLegacyFloat(value: MCFloat, components: List<StorageLayout.Scoreboard>): MCFloat {
        require(components.size == 4)
        val symbol = Symbol(SymbolId.fresh(), value.identifier, value.type.typeId, mutable = true)
        val place = Place(symbol.id)
        val path = NBTPath.stack.intIndex(0).memberIndex(value.identifier)
        val layout = StorageLayout.LegacyFloat(components.toList())
        val writer = {
            emit(Commands.dataSetValue(path, CompoundTag()))
            listOf("sign", "int0", "int1", "exp").zip(components).forEach { (key, score) ->
                scoreWriter(path.memberIndex(key), score.player, score.objective, "int")()
            }
        }
        val data = StoredData(place, path, writer, layout)
        data.types[value.type.typeId] = value.type
        data.declarations[place] = symbol
        data.facts.initialize(place, ValueFacts(TypeKnowledge.Exact(value.type.typeId), ValueKnowledge.Unknown))
        data.versions.materialize(place, layout, Function.currFunction)
        value.symbol = symbol
        value.storageBinding = StorageBinding(data, place, path)
        value.nbtPath = path.clone()
        EffectAnalysis.declared(place)
        return value
    }

    fun legacyFloatRegisters(value: MCFloat): List<StorageLayout.Scoreboard>? {
        val binding = ensure(value)
        if (binding.data.facts.read(binding.place)?.state != ValueState.INITIALIZED) {
            LogProcessor.error("Legacy float has no initialized producer")
            value.isError = true
            return null
        }
        val data = binding.data
        val primary = data.layout as? StorageLayout.LegacyFloat
        val components = if (primary != null && binding.place == data.root && binding.location.frameOffset == 0) primary.components else
            listOf("sign", "int0", "int1", "exp").map { key ->
                val field = binding.field(key)
                data.register(field.place, MCFPPBaseType.Int.typeId, SbObject.MCFPP_TEMP.toString(), field.location)
            }
        val layout = StorageLayout.LegacyFloat(components)
        if (!data.versions.isMaterialized(binding.place, layout, Function.currFunction, binding.location)) {
            data.materialize(binding.place)
            listOf("sign", "int0", "int1", "exp").zip(components).forEach { (key, score) ->
                loadScore(binding.field(key), score)
            }
            data.versions.materialize(binding.place, layout, Function.currFunction, binding.location)
        }
        return components
    }

    fun spill(values: Collection<Var<*>>): List<Spill> = values.distinct().mapNotNull { value ->
        if (value.isError || !hasRuntimeRepresentation(value) || snapshot(value) != null) return@mapNotNull null
        val binding = ensure(value)
        if (binding.data.facts.read(binding.place)?.state != ValueState.INITIALIZED) return@mapNotNull null
        val physical = when (value) {
            is MCInt -> intRegister(value)
            is ScoreBool -> booleanRegister(value)
            is MCFloat -> if (!FloatProviders.enabled) StorageLayout.LegacyFloat(legacyFloatRegisters(value) ?: return@mapNotNull null)
                else binding.data.layoutAt(binding.place)
            else -> binding.data.layoutAt(binding.place)
        }
        val slot = NBTPath.stack.intIndex(0).memberIndex(TempPool.getVarIdentify())
        encodeTo(slot, value)
        Spill(value, slot, physical)
    }

    fun restore(spills: List<Spill>) {
        for ((value, slot, physical) in spills) {
            fun score(player: String, objective: String, path: NBTPath = slot) {
                emit(Command("execute store result score $player $objective run data get").build(path.toCommandPart()).build("1"))
            }
            when (physical) {
                is StorageLayout.Scoreboard -> score(physical.player, physical.objective)
                is StorageLayout.LegacyFloat -> listOf("sign", "int0", "int1", "exp").zip(physical.components)
                    .forEach { (key, part) -> score(part.player, part.objective, slot.memberIndex(key)) }
                else -> value.storageBinding?.let { emit(Commands.dataSetFrom(it.path, slot)) }
            }
            value.storageBinding?.let {
                if (physical is StorageLayout.Scoreboard || physical is StorageLayout.LegacyFloat)
                    emit(Commands.dataSetFrom(it.path, slot))
                it.data.versions.invalidate(it.place)
                value.storageReadVersion = Function.currFunction to it.data.versions.version(it.place)
            }
        }
    }

    internal fun offsetFrame(path: NBTPath, offset: Int): NBTPath = path.clone().apply {
        val first = pathList.firstOrNull() as? top.mcfpp.lib.MemberPath
        val member = first?.value as? top.mcfpp.core.lang.nbt.MCString
        val text = member?.takeIf { snapshot(it) != null }?.value?.value
        val index = text?.let(NbtPathParser::parse)?.asFrameSlot()?.takeIf { (_, tail) -> tail.segments.isEmpty() }?.first
        if (index != null) {
            pathList[0] = top.mcfpp.lib.MemberPath(top.mcfpp.core.lang.nbt.MCString(
                top.mcfpp.nbt.tags.primitive.StringTag("stack_frame[${index + offset}]")))
        } else if (text == "stack_frame") {
            val element = pathList.getOrNull(1) as? top.mcfpp.lib.IntPath
            val frame = element?.value as? MCInt
            if (frame != null && snapshot(frame) != null)
                pathList[1] = top.mcfpp.lib.IntPath(MCInt(frame.value + offset))
        }
    }

    internal fun inFrame(binding: StorageBinding, offset: Int): StorageBinding =
        if (offset == 0) binding else binding.copy(location = binding.location.inFrame(offset))

    fun address(value: Var<*>, location: Location): NBTPath = ensure(value).data.address(location)

    fun callerValue(value: Var<*>): Var<*> = value.clone().apply {
        nbtPath = offsetFrame(nbtPath, 1)
        storageBinding = storageBinding?.let { inFrame(it, 1) }
        storageReadVersion = null
    }

    fun restoreScore(value: Var<*>, player: String, objective: String): Boolean {
        val binding = value.storageBinding ?: return false
        binding.data.materialize(binding.place)
        loadScore(binding, StorageLayout.Scoreboard(player, objective))
        return true
    }
}
