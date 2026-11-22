package top.mcfpp.analysis

import top.mcfpp.command.Command
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool
import top.mcfpp.analysis.StorageBindings.ensure
import top.mcfpp.analysis.StorageBindings.erasedTypes
import top.mcfpp.analysis.StorageConversions.adapter
import top.mcfpp.analysis.StorageConversions.error
import top.mcfpp.analysis.StorageConversions.restore
import top.mcfpp.analysis.StorageLiterals.boundTypes
import top.mcfpp.analysis.StoragePathEncoding.emit
import top.mcfpp.analysis.StoragePathEncoding.hasRuntimeRepresentation
import top.mcfpp.analysis.StorageReads.element
import top.mcfpp.analysis.StorageReads.read
import top.mcfpp.analysis.StorageReads.snapshot
import top.mcfpp.analysis.StorageTempAllocation.publishBoolean
import top.mcfpp.analysis.StorageTempAllocation.publishScore

internal object StorageIteration {
    fun iterationLength(value: Var<*>): MCInt? {
        if (value.type !is top.mcfpp.type.MCFPPListType && value.type !is top.mcfpp.type.MCFPPImmutableListType) {
            LogProcessor.error("Value is not an iterable list")
            return null
        }
        val binding = ensure(value)
        if (binding.data.facts.read(binding.place)?.state != ValueState.INITIALIZED) {
            LogProcessor.error("Cannot iterate a list without an initialized producer")
            return null
        }
        if (!hasRuntimeRepresentation(value)) {
            LogProcessor.error("Compiler-only list iteration requires a closed element sequence")
            return null
        }
        binding.data.materialize(binding.place)
        val score = StorageLayout.Scoreboard(TempPool.getVarIdentify(), top.mcfpp.lib.SbObject.MCFPP_TEMP.toString())
        emit(Command("execute store result score ${score.player} ${score.objective} run data get")
            .build(binding.path.toCommandPart()))
        return publishScore(MCInt(), score)
    }

    fun iterationHasElement(value: Var<*>): Var<*> {
        if (value.type !is MCFPPListType && value.type !is MCFPPImmutableListType)
            return error(MCFPPBaseType.Bool, "Value is not an iterable list")
        val binding = ensure(value)
        if (binding.data.facts.read(binding.place)?.state != ValueState.INITIALIZED)
            return error(MCFPPBaseType.Bool, "Cannot iterate a list without an initialized producer")
        if (!hasRuntimeRepresentation(value))
            return error(MCFPPBaseType.Bool, "Compiler-only list iteration requires a closed element sequence")
        binding.data.materialize(binding.place)
        if (!top.mcfpp.Project.config.debugInfo && top.mcfpp.Project.config.optimization.enabled(top.mcfpp.optimization.PassIds.COMMANDS)) {
            val head = binding.copy(place = binding.place.index(0), path = binding.path.intIndex(0))
            return top.mcfpp.core.lang.bool.PresenceBool(head, present = true)
        }
        val result = ScoreBool()
        emit(Command("scoreboard players set ${result.name} ${result.boolObject} 0"))
        emit(Command("execute if data").build(binding.path.intIndex(0).toCommandPart())
            .build("run scoreboard players set ${result.name} ${result.boolObject} 1"))
        return publishBoolean(result, StorageLayout.Scoreboard(result.name, result.boolObject.toString()))
    }

    fun iterationHead(value: Var<*>): Var<*> {
        val type = (value.type as MCFPPTypeWithGeneric).generic.single()
        val root = ensure(value)
        val evidence = root.data.facts.read(root.place.unknownIndex())
        // The existence guard dominates this read. A wildcard read expands through the
        // known length, which has no alternatives for an empty list even in this guarded body.
        val place = root.place.index(0)
        val actual = if (type in erasedTypes) evidence?.type ?: TypeKnowledge.Unknown
            else TypeKnowledge.Exact(type.typeId)
        root.data.types[type.typeId] = type
        root.data.facts.refine(place, ValueFacts(actual, ValueKnowledge.Unknown,
            readableLayout = evidence?.readableLayout, reference = evidence?.reference))
        return read(adapter(type, TempPool.getVarIdentify(), root.copy(place = place, path = root.path.intIndex(0))))
    }

    fun consumeIterationHead(value: Var<*>) {
        emit(Command("data remove").build(ensure(value).path.intIndex(0).toCommandPart()))
    }

    fun iterationElement(value: Var<*>, index: MCInt): Var<*> {
        val type = when (val declared = value.type) {
            is top.mcfpp.type.MCFPPListType -> declared.generic[0]
            is top.mcfpp.type.MCFPPImmutableListType -> declared.generic[0]
            else -> return error(value.type, "Value is not an iterable list")
        }
        return read(element(value, index, type))
    }

    fun closedIterationElements(value: Var<*>): List<Var<*>>? {
        if (hasRuntimeRepresentation(value)) return null
        val complete = snapshot(value) ?: return null
        val sequence = (if (complete is CompilerValue.Typed) complete.payload else complete) as? CompilerValue.Sequence ?: return null
        val elementType = when (val declared = value.type) {
            is MCFPPListType -> declared.generic.single()
            is MCFPPImmutableListType -> declared.generic.single()
            else -> return null
        }
        return sequence.elements.mapIndexed { index, part ->
            restore(elementType, part, "${value.identifier}_$index", boundTypes(value)) ?: return null
        }
    }

    fun rangeIterationBounds(value: Var<*>): Pair<Var<*>, Var<*>>? {
        if (value.type != MCFPPBaseType.Range) return null
        val root = ensure(value)
        val endpoints = listOf("left", "right").map { name ->
            val binding = root.field(name)
            val fact = binding.data.facts.read(binding.place)
            if (fact?.state != ValueState.INITIALIZED || fact.type != TypeKnowledge.Exact(MCFPPBaseType.Int.typeId)) {
                LogProcessor.error("Range iteration requires both initialized int endpoints")
                return null
            }
            adapter(MCFPPBaseType.Int, value.identifier + "_" + name, binding)
        }
        return endpoints[0] to endpoints[1]
    }
}
