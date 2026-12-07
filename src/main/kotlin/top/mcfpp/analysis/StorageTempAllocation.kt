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
import top.mcfpp.lib.offsetStackFrame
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

/** 为表达式安排运行时临时布局，登记后端产生的结果及调用前后的暂存状态。 */
internal object StorageTempAllocation {
    /** 返回一个可直接供命令读取的整数分数。 */
    fun intRegister(value: MCInt): StorageLayout.Scoreboard {
        val binding = ensure(value)
        val primary = binding.data.layout
        if (primary is StorageLayout.Scoreboard && binding.place == binding.data.root && binding.location.frameOffset == 0) return primary
        // 字段和其他帧的值需要独立寄存器。版本与当前函数都匹配时才能复用已载入的分数。
        val register = binding.data.register(binding.place, value.type.typeId, value.sbObject.toString(), binding.location)
        if (!binding.data.versions.isMaterialized(binding.place, register, Function.currFunction, binding.location)) {
            val constant = ((snapshot(value) as? CompilerValue.Typed)?.payload as? CompilerValue.Integral)?.value
            if (constant != null) emit(Command("scoreboard players set ${register.player} ${register.objective} ${constant.toInt()}"))
            else { binding.data.materialize(binding.place); loadScore(binding, register) }
            binding.data.versions.materialize(binding.place, register, Function.currFunction, binding.location)
        }
        return register
    }

    /** 把后端已产生的计分板结果绑定到表达式临时值。 */
    fun publishScore(value: MCInt, score: StorageLayout.Scoreboard): MCInt {
        val symbol = Symbol(SymbolId.fresh(), value.identifier, value.type.typeId, mutable = true)
        val place = Place(symbol.id)
        val path = NBTPath.stack.intIndex(0).memberIndex(value.identifier)
        // 分数是主布局。参数传递等操作需要 NBT 时才调用登记好的写回操作。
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

    /** 把后端已经写入的 NBT 地址登记为可读结果。 */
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
        // 具体数据在运行时才知道，只登记已初始化及布局事实。
        binding.data.write(binding.place, ValueFacts(TypeKnowledge.Exact(value.type.typeId), ValueKnowledge.Unknown,
            readableLayout = RuntimeObjectLayouts.identity(value.type)))
        return value
    }

    /** 登记已生成的布尔分数，并保留按需写成 NBT byte 的操作。 */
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

    /** 把布尔值作为分数使用。未求值的存在性条件先生成求值命令。 */
    fun booleanRegister(value: ScoreBool): StorageLayout.Scoreboard {
        if (value is top.mcfpp.core.lang.bool.RuntimePredicate) return booleanRegister(value.materializePredicate())
        val proxy = MCInt(value.identifier).apply { type = value.type; storageBinding = ensure(value) }
        return intRegister(proxy)
    }

    /** 登记旧版浮点的四个已生成分数组件，并为整个值提供 NBT 写回操作。 */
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

    /** 取得四个当前有效的浮点分数组件，必要时从各字段重新载入。 */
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

    /** 将跨调用使用的运行时值保存到独立的 NBT 槽，记录各自的物理布局。 */
    fun spill(values: Collection<Var<*>>): List<Spill> = values.distinct().mapNotNull { value ->
        // 常量可随时重新生成，未初始化的临时值也无需在调用前保存。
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

    /** 从暂存槽恢复值及其运行时布局，并重新登记当前函数的读取版本。 */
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

    internal fun inFrame(binding: StorageBinding, offset: Int): StorageBinding =
        if (offset == 0) binding else binding.copy(location = binding.location.inFrame(offset))

    fun address(value: Var<*>, location: Location): NBTPath = ensure(value).data.address(location)

    fun callerValue(value: Var<*>): Var<*> = value.clone().apply {
        nbtPath = nbtPath.offsetStackFrame(1)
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
