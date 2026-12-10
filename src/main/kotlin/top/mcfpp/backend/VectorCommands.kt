package top.mcfpp.backend

import com.alibaba.fastjson2.JSONObject
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageLayout
import top.mcfpp.analysis.StoragePathEncoding.emit
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.FloatProviders
import top.mcfpp.core.lang.MCFloat
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.VectorVar
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.lib.NBTPath
import top.mcfpp.lib.StorageSource
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.FloatTag
import top.mcfpp.nbt.tags.primitive.IntTag
import top.mcfpp.optimization.mir.ExecuteClause
import top.mcfpp.optimization.mir.MirJsonInspectors
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPVectorType
import top.mcfpp.type.TypeRelations
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool

internal object VectorCommands {
    data class Operand(val path: NBTPath, val vector: Boolean, val floating: Boolean) {
        fun componentObject(index: Int, asFloat: Boolean): JSONObject {
            val source = if (vector) path.intIndex(index) else path
            val provider = FloatProviders.storageProviderObject(
                (source.source as StorageSource).storage, source.pathToCommandPart().toString()
            )
            return if (asFloat && !floating) JSONObject().apply {
                put("type", "minecraft:from_int")
                put("input", provider)
            } else provider
        }

        fun component(index: Int, asFloat: Boolean): String =
            MirJsonInspectors.renderProvider(componentObject(index, asFloat))
    }

    fun zeros(vector: MCFPPVectorType) = ListTag().apply {
        repeat(vector.dimension) { add(if (vector.floating) FloatTag(0f) else IntTag(0)) }
    }

    fun mode(vector: MCFPPVectorType) = if (vector.floating) "float" else "integer"

    fun componentExpression(operator: String, vector: MCFPPVectorType, operands: List<Operand>, index: Int): String {
        val left = operands[0].component(index, vector.floating)
        if (operator == "negation") return "{type:\"minecraft:negate\",input:$left}"
        val right = operands[1].component(index, vector.floating)
        if (operator == "/" && !vector.floating) return "{type:\"minecraft:floor_div\",left:$left,right:$right}"
        return FloatProviders.arithmeticProvider(left, right, operator)
    }

    fun length(vector: MCFPPVectorType, operand: Operand): String {
        val components = (0 until vector.dimension).map { operand.componentObject(it, asFloat = true) }
        val node = JSONObject().apply {
            put("type", "minecraft:length")
            put("inputs", components)
        }
        return MirJsonInspectors.renderProvider(node)
    }

    fun equality(vector: MCFPPVectorType, operands: List<Operand>, negated: Boolean): ExecuteClause.IfPredicate {
        val kind = if (vector.floating) "float" else "int"
        val terms = (0 until vector.dimension).map { index ->
            val left = operands[0].componentObject(index, vector.floating)
            val right = operands[1].componentObject(index, vector.floating)
            FloatProviders.valueCheckObject(kind, left, JSONObject().apply {
                put("min", right)
                put("max", right)
            })
        }
        val predicate = terms.singleOrNull() ?: JSONObject().apply {
            put("type", "minecraft:all_of")
            put("terms", terms)
        }
        return ExecuteClause.IfPredicate(negated, MirJsonInspectors.renderProvider(predicate), predicate)
    }

    fun evaluate(operator: String, arguments: List<Var<*>>): Var<*> {
        val vector = arguments.firstNotNullOf { it.type as? MCFPPVectorType }
        if (!FloatProviders.enabled || arguments.size == 2 &&
            TypeRelations.resolveOperator(operator, arguments[0].type.typeId, arguments[1].type.typeId) == null ||
            arguments.size == 1 && operator != "negation" && operator != "length") {
            LogProcessor.error("Unsupported vector operation '$operator' for ${arguments.joinToString { it.type.typeName }}")
            return UnknownVar(arguments[0].identifier)
        }
        val operands = arguments.map { value ->
            StorageAccess.materialize(value)
            val path = value.nbtPath
            val stored = if (path.source is StorageSource && !path.pathToCommandPart().isMacro) path
            else {
                val capture = value.type.buildUnConcrete(TempPool.getVarIdentify())
                StorageAccess.ensure(capture)
                emit(Commands.dataSetFrom(capture.nbtPath, path))
                capture.nbtPath
            }
            Operand(stored, value.type is MCFPPVectorType, value.type == MCFPPBaseType.Float ||
                (value.type as? MCFPPVectorType)?.floating == true)
        }
        return when (operator) {
            "length" -> {
                val result = MCFloat()
                StorageAccess.ensure(result)
                emit(FloatProviders.computeCommand(result.nbtPath, "float", length(vector, operands.single())))
                StorageAccess.publishNbt(result)
            }
            "==", "!=" -> {
                val result = ScoreBool()
                val predicate = equality(vector, operands, operator == "!=")
                val condition = if (operator == "!=") "unless" else "if"
                emit(Command("execute store success score ${result.name} ${result.boolObject} $condition predicate ${predicate.raw}"))
                StorageAccess.publishBoolean(result, StorageLayout.Scoreboard(result.name, result.boolObject.toString()))
            }
            else -> {
                val result = VectorVar(vector)
                StorageAccess.ensure(result)
                emit(Commands.dataSetValue(result.nbtPath, zeros(vector)))
                repeat(vector.dimension) { index ->
                    emit(FloatProviders.computeCommand(result.nbtPath.intIndex(index), mode(vector),
                        componentExpression(operator, vector, operands, index)))
                }
                StorageAccess.publishNbt(result)
            }
        }
    }
}
