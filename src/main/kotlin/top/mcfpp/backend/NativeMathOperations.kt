package top.mcfpp.backend

import top.mcfpp.Project
import top.mcfpp.analysis.ProviderNode
import top.mcfpp.analysis.ProviderOp
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageLayout
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.FloatProviders
import top.mcfpp.command.MathProvider
import top.mcfpp.core.lang.MCFloat
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.mni.NativeCallContext
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool

/** Backend boundary for scalar math. Never folds runtime library algorithms with host Math. */
object NativeMathOperations {
    private const val legacy = "math.float:hpo/float/"
    private fun emit(command: String) = Function.addCommand(command)
    private fun emit(command: Command) = Function.addCommands(command.buildMacroFunction())
    private fun score(value: MCInt): String = StorageAccess.intRegister(value).let { "${it.player} ${it.objective}" }
    private fun integerResult(read: (String) -> Unit): MCInt {
        val result = MCInt().apply { isTemp = true }
        val address = "${result.name} ${result.sbObject}"
        read(address)
        return StorageAccess.publishScore(result, StorageLayout.Scoreboard(result.name, result.sbObject.toString()))
    }
    private fun float(value: Var<*>) = StorageAccess.read(value) as MCFloat
    private fun fp(value: Var<*>): Any = FloatProviders.expressionObject(float(value))
    private fun ip(value: Var<*>): Any =
        StorageAccess.intRegister(value as MCInt).let { FloatProviders.scoreProviderObject(it.player, it.objective) }

    fun apply(context: NativeCallContext, operation: String) = context.withArguments { args ->
        if (args.any { it.isError }) return@withArguments
        if (!validate(args, operation)) return@withArguments
        val result = when {
            operation == "sinCos" -> sinCos(context, float(args[0]))
            operation == "atan2Fixed" -> angle(args[0] as MCInt, args[1] as MCInt)
            context.declaredReturnType == MCFPPBaseType.Int -> integer(args, operation)
            FloatProviders.enabled -> nativeFloat(args, operation)
            else -> legacyFloat(args, operation)
        }
        context.publishResult(result)
    }

    private fun validate(args: List<Var<*>>, operation: String): Boolean {
        fun knownFloat(index: Int) = (args[index] as? MCFloat)?.let { if (StorageAccess.snapshot(it) != null) it.value else null }
        fun knownInt(index: Int) = (args[index] as? MCInt)?.let { if (StorageAccess.snapshot(it) != null) it.value else null }
        val reason = if (operation == "isqrt" && (knownInt(0) ?: 0) < 0) "isqrt requires x >= 0"
            else MathProvider.find(operation)?.argumentError(::knownFloat, ::knownInt)
        if (reason != null) LogProcessor.error(reason)
        return reason == null
    }

    private fun integer(args: List<Var<*>>, operation: String): MCInt {
        if (FloatProviders.enabled && operation != "isqrt") {
            val expression = scalarProvider(args, operation)
            return integerResult {
                emit("execute store result score $it run compute default integer $expression")
            }
        }
        val checked = Project.config.behavior.checkedMath
        val divisor = if (checked && (operation == "floorDiv" || operation == "floorMod")) {
            (args[1] as MCInt).takeIf { StorageAccess.snapshot(it) != null }?.value
        } else null
        val values = args.map { score(it as MCInt) }
        return integerResult { target ->
            when (operation) {
                "absInt" -> {
                    emit("scoreboard players operation $target = ${values[0]}")
                    val negativeOne = score(MCInt(-1))
                    emit("execute if score $target matches ..-1 run scoreboard players operation $target *= $negativeOne")
                    if (checked) emit("execute if score $target matches -2147483648 run scoreboard players set $target 0")
                }
                "minInt", "maxInt" -> {
                    emit("scoreboard players operation $target = ${values[0]}")
                    emit("scoreboard players operation $target ${if (operation == "minInt") "<" else ">"} ${values[1]}")
                }
                "floorDiv", "floorMod" -> {
                    emit("scoreboard players operation $target = ${values[0]}")
                    val operator = if (operation == "floorDiv") "/=" else "%="
                    val divide = "scoreboard players operation $target $operator ${values[1]}"
                    if (checked && divisor == null) {
                        emit("execute unless score ${values[1]} matches 0 run $divide")
                        emit("execute if score ${values[1]} matches 0 run scoreboard players set $target 0")
                    } else emit(divide)
                    if (checked && operation == "floorDiv" && (divisor == null || divisor == -1)) {
                        val isNegativeOne = if (divisor == null) " if score ${values[1]} matches -1" else ""
                        emit("execute if score ${values[0]} matches -2147483648$isNegativeOne run scoreboard players set $target 0")
                    }
                }
                "powInt" -> {
                    emit("scoreboard players operation mp_base int = ${values[0]}")
                    emit("scoreboard players operation mp_n int = ${values[1]}")
                    emit("function math:scalar/ipow")
                    emit("scoreboard players operation $target = mp_result int")
                }
                "isqrt" -> {
                    emit("scoreboard players operation ms_input int = ${values[0]}")
                    emit("scoreboard players set ms_low int 0")
                    emit("scoreboard players set ms_high int 46341")
                    if (FloatProviders.enabled) {
                        val root = FloatProviders.render(
                            ProviderNode.Operation(
                                ProviderOp.FROM_FLOAT,
                                listOf(ProviderNode.Operation(ProviderOp.SQRT, listOf(ProviderNode.Operation(ProviderOp.FROM_INT, listOf(ProviderNode.Input(0)))))),
                            ),
                        ) { ip(args[0]) }
                        emit("execute if score ms_input int matches 1.. store result score ms_low int run compute default integer $root")
                        emit("scoreboard players operation ms_high int = ms_low int")
                        emit("scoreboard players add ms_high int 2")
                        emit("execute if score ms_low int matches 1.. run scoreboard players remove ms_low int 1")
                        emit("execute if score ms_high int matches 46342.. run scoreboard players set ms_high int 46341")
                    }
                    emit("execute if score ms_input int matches 1.. run function math:scalar/isqrt")
                    emit("scoreboard players operation $target = ms_low int")
                }
                else -> error(operation)
            }
        }
    }

    private fun scalarProvider(args: List<Var<*>>, operation: String): String {
        val provider = requireNotNull(MathProvider.find(operation))
        val inputs = args.mapIndexed { index, value ->
            if (provider.inputs[index] == MCFPPBaseType.Int.typeId) ip(value) else fp(value)
        }
        return FloatProviders.render(provider.expression(), inputs::get)
    }

    private fun nativeFloat(args: List<Var<*>>, operation: String): MCFloat = evaluate(scalarProvider(args, operation))

    private fun evaluate(expression: String): MCFloat {
        val result = MCFloat().apply { isTemp = true }
        StorageAccess.ensure(result)
        emit(FloatProviders.computeCommand(result.nbtPath, "float", expression))
        return StorageAccess.publishNbt(result)
    }

    private fun legacyFloat(args: List<Var<*>>, operation: String): MCFloat {
        MCFloat.requireLegacyBackend()
        val x = float(args[0])
        when (operation) {
            "hypot2", "hypot3" -> {
                var sum = x.times(x) as MCFloat
                for (arg in args.drop(1)) {
                    val v = float(arg)
                    sum = sum.plus(v.times(v)) as MCFloat
                }
                return legacyFloat(listOf(sum), "sqrt")
            }
            "minFloat", "maxFloat" -> {
                val right = float(args[1])
                val test = (if (operation == "minFloat") x.isSmallerOrEqual(right) else x.isBiggerOrEqual(right)) as top.mcfpp.core.lang.bool.ScoreBool
                val choice = StorageAccess.booleanRegister(test)
                x.loadWork()
                val result = MCFloat.captureWorkResult()
                val destination = StorageAccess.legacyFloatRegisters(result)!!
                val source = StorageAccess.legacyFloatRegisters(right)!!
                destination.zip(source).forEach { (to, from) ->
                    emit("execute if score ${choice.player} ${choice.objective} matches 0 run scoreboard players operation ${to.player} ${to.objective} = ${from.player} ${from.objective}")
                }
                return StorageAccess.publishLegacyFloat(result, destination)
            }
            "powFloatInt", "nroot" -> {
                val degree = score(args[1] as MCInt)
                x.loadWork()
                emit("scoreboard players operation ${if (operation == "nroot") "mr_n" else "mf_n"} int = $degree")
                emit("function ${legacy}${if (operation == "nroot") "nroot" else "pow"}")
            }
            "sin", "cos" -> {
                legacySinCos(x)
                return fromFixed(operation)
            }
            else -> {
                x.loadWork()
                when (operation) {
                    "absFloat" -> emit("execute unless score float_sign int matches 0 run scoreboard players set float_sign int 1")
                    "sqrt" -> {
                        emit("execute if score float_sign int matches 1 run function ${legacy}_sqrt")
                        emit("execute unless score float_sign int matches 1 run function ${legacy}zero")
                    }
                    "floor", "ceil", "trunc", "round" -> {
                        emit("scoreboard players set mr_mode int ${listOf("trunc", "floor", "ceil", "round").indexOf(operation)}")
                        emit("function ${legacy}round")
                    }
                    else -> error(operation)
                }
            }
        }
        return MCFloat.captureWorkResult()
    }

    private fun fromFixed(name: String): MCFloat {
        val value = integerResult { emit("scoreboard players operation $it = $name int") }
        return NumericConversions.promoteToFloat(value).div(MCFloat(10000f)) as MCFloat
    }

    private fun legacySinCos(x: MCFloat) {
        // Reduce in the decimal representation before conversion; large angles cannot overflow int.
        x.loadWork()
        emit("function ${legacy}angle")
        emit("function math:scalar/sincos")
    }

    private fun sinCos(context: NativeCallContext, x: MCFloat): DataTemplateObject {
        val s: MCFloat
        val c: MCFloat
        if (FloatProviders.enabled) {
            s = nativeFloat(listOf(x), "sin")
            c = nativeFloat(listOf(x), "cos")
        } else {
            legacySinCos(x)
            s = fromFixed("sin")
            c = fromFixed("cos")
        }
        val result = context.declaredReturnType.buildUnConcrete(TempPool.getVarIdentify()) as DataTemplateObject
        StorageAccess.ensure(result)
        emit(Commands.dataSetValue(result.nbtPath, CompoundTag()))
        StorageAccess.publishNbt(result)
        DataTemplate.assignField(result, "sin", s)
        DataTemplate.assignField(result, "cos", c)
        return result
    }

    private fun angle(y: MCInt, x: MCInt): MCFloat {
        val sy = score(y)
        val sx = score(x)
        emit("scoreboard players operation sin int = $sy")
        emit("scoreboard players operation cos int = $sx")
        emit("function math:scalar/atan2")
        val degrees = fromFixed("theta")
        return degrees.times(MCFloat(0.017453292519943295f)) as MCFloat
    }
}
