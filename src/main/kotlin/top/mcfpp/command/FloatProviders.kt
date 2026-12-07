package top.mcfpp.command

import com.alibaba.fastjson2.JSON
import top.mcfpp.Project
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageLayout
import top.mcfpp.analysis.ProviderNode
import top.mcfpp.lib.NBTPath
import top.mcfpp.lib.StorageSource
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.primitive.FloatTag
import top.mcfpp.util.LogProcessor

/** Native single-precision float backend introduced in Java Edition 26.3. */
object FloatProviders {
    val enabled: Boolean get() = TargetCapabilities.forVersion(Project.config.version)?.floatBackend == FloatBackend.NUMBER_PROVIDER

    private fun quoted(value: String) = JSON.toJSONString(value)

    private fun temporary() = MCFloat().also { StorageAccess.ensure(it) }

    /** A new stack frame has already been pushed when normal parameters are copied. */
    fun callerValue(value: MCFloat): MCFloat = top.mcfpp.analysis.StorageAccess.callerValue(value) as MCFloat

    fun snapshot(value: MCFloat): MCFloat {
        if (value.isError) return value
        StorageAccess.materialize(value)
        val result = temporary()
        emit(Commands.dataSetFrom(result.nbtPath, value.nbtPath))
        return StorageAccess.publishNbt(result)
    }

    // Macro lowering captures live index values directly into its own argument compound.
    private fun emit(command: Command) = Function.addCommands(command.buildMacroFunction())

    /** Providers can only read command storage. Snapshot other sources and macro paths. */
    private fun storage(path: NBTPath): String {
        var sourcePath = path
        if (path.source !is StorageSource || path.pathToCommandPart().isMacro) {
            val captured = temporary()
            sourcePath = captured.nbtPath
            emit(Commands.dataSetFrom(sourcePath, path))
            StorageAccess.publishNbt(captured)
        }
        return storageProvider((sourcePath.source as StorageSource).storage, sourcePath.pathToCommandPart().toString())
    }

    // Shared command expressions; the IR backend supplies already captured operands.
    fun storageProvider(storage: String, path: String) =
        "{type:\"minecraft:storage\",storage:${quoted(storage)},path:${quoted(path)}}"

    fun scoreProvider(name: String, objective: String): String {
        val target = if (name == "@s") "{type:\"minecraft:context\",target:\"this\"}"
            else "{type:\"minecraft:fixed\",name:${quoted(name)}}"
        return "{type:\"minecraft:score\",target:$target,score:${quoted(objective)}}"
    }

    fun arithmeticProvider(left: String, right: String, operation: String): String = when (operation) {
        "+" -> "{type:\"minecraft:add\",inputs:[$left,$right]}"
        "*" -> "{type:\"minecraft:mul\",inputs:[$left,$right]}"
        "-" -> "{type:\"minecraft:sub\",left:$left,right:$right}"
        "/" -> "{type:\"minecraft:div\",left:$left,right:$right}"
        "%" -> "{type:\"minecraft:mod\",left:$left,right:$right}"
        else -> error("Unsupported float operation: $operation")
    }

    fun comparisonClause(left: String, right: String, operation: String): String =
        "${if (negatedComparison(operation)) "unless" else "if"} predicate ${comparisonSource(left, right, operation)}"

    internal fun comparisonPredicate(left: String, right: String, operation: String): top.mcfpp.optimization.mir.ExecuteClause.IfPredicate {
        val raw = comparisonSource(left, right, operation)
        return top.mcfpp.optimization.mir.ExecuteClause.IfPredicate(negatedComparison(operation), raw,
            top.mcfpp.optimization.mir.MirJsonInspectors.parseObject(raw))
    }

    private fun negatedComparison(operation: String) = operation == ">" || operation == "<" || operation == "!="

    private fun comparisonSource(left: String, right: String, operation: String): String {
        val test = when (operation) {
            ">", "<=" -> "{max:$right}"
            "<", ">=" -> "{min:$right}"
            "==", "!=" -> right
            else -> error("Unsupported float comparison: $operation")
        }
        return "{type:\"minecraft:float_value_check\",value:$left,test:$test}"
    }

    internal fun render(node: ProviderNode, input: (Int) -> String): String = when (node) {
        is ProviderNode.Literal -> node.text
        is ProviderNode.Input -> input(node.index)
        is ProviderNode.Operation -> {
            val args = node.operands.map { render(it, input) }
            fun provider(type: String, fields: String) = "{type:\"minecraft:$type\",$fields}"
            when (node.name) {
                "+", "-", "*", "/", "%" -> arithmeticProvider(args[0], args[1], node.name)
                "floor_div", "floor_mod" -> provider(node.name, "left:${args[0]},right:${args[1]}")
                "from_int", "from_float", "negate", "abs", "floor", "ceil", "truncate", "round", "sqrt", "sin", "cos" ->
                    provider(node.name, "input:${args.single()}")
                "pow" -> provider(node.name, "base:${args[0]},exponent:${args[1]}")
                "min", "max", "length" -> provider(node.name, "inputs:${args.joinToString(",", "[", "]")}")
                "inverted" -> provider("inverted", "term:${args[0]}")
                "all_of", "any_of" -> provider(node.name, "terms:${args.joinToString(",", "[", "]")}")
                "conditional" -> provider("conditional", "condition:${args[0]},on_true:${args[1]},on_false:${args[2]}")
                "number_dispatcher" -> {
                    val cases = args.dropLast(1).chunked(2).joinToString(",", "[", "]") { (condition, value) ->
                        "{condition:$condition,value:$value}"
                    }
                    provider("number_dispatcher", "cases:$cases,default:${args.last()}")
                }
                else -> {
                    val (kind, relation) = node.name.split(':', limit = 2)
                    val (left, right) = args
                    val test = when (relation) {
                        "<=" -> "{max:$right}"
                        ">=" -> "{min:$right}"
                        "==" -> "{min:$right,max:${args[2]}}"
                        else -> error("Unsupported provider comparison: $relation")
                    }
                    provider("${kind}_value_check", "value:$left,test:$test")
                }
            }
        }
    }

    private fun provider(value: MCFloat): String {
        if (value.symbol?.forceRuntime != true && StorageAccess.snapshot(value) != null) return value.value.toString()
        StorageAccess.materialize(value)
        return storage(value.nbtPath)
    }

    private fun valid(vararg values: MCFloat): Boolean {
        if (values.any { it.isError }) return false
        if (values.any { it is MCFloat && top.mcfpp.analysis.StorageAccess.snapshot(it) != null && !it.value.isFinite() }) {
            LogProcessor.error("Minecraft 26.3 float providers require finite float values")
            return false
        }
        return true
    }

    private fun invalidFloat() = temporary().apply { isError = true }

    internal fun expression(value: MCFloat): String = provider(value)

    private fun evaluate(provider: String): MCFloat {
        val result = temporary()
        emit(Command("data modify").build(result.nbtPath.toCommandPart())
            .build("set compute default float $provider"))
        return StorageAccess.publishNbt(result)
    }

    fun assign(target: MCFloat, value: MCFloat): MCFloat {
        if (!valid(value)) return MCFloat(target).apply { parent = target.parent; isError = true }
        StorageAccess.write(target, value)
        return target
    }

    fun materialize(value: MCFloat): MCFloat {
        if (!valid(value)) return MCFloat(value).apply { isError = true }
        StorageAccess.materialize(value)
        return value
    }

    fun arithmetic(left: MCFloat, right: MCFloat, operation: String): Var<*> {
        if (!valid(left, right)) return invalidFloat()
        if (left.symbol?.forceRuntime != true && right.symbol?.forceRuntime != true && top.mcfpp.analysis.StorageAccess.snapshot(left) != null && top.mcfpp.analysis.StorageAccess.snapshot(right) != null) {
            return MCFloat(arithmeticValue(left.value, right.value, operation))
        }
        return evaluate(arithmeticProvider(provider(left), provider(right), operation))
    }

    /** The selected data-set provider uses safe getFloat; invalid results become positive zero. */
    internal fun arithmeticValue(left: Float, right: Float, operation: String): Float {
        val result = arithmeticResult(left, right, operation)
        return if (result.isFinite()) result else 0f
    }

    internal fun arithmeticResult(left: Float, right: Float, operation: String): Float = when (operation) {
        "+" -> (0f + left) + right // Sum starts at +0, including for two negative zero inputs.
        "*" -> (1f * left) * right
        "-" -> left - right
        "/" -> left / right
        "%" -> left % right
        else -> error("Unsupported float operation: $operation")
    }

    fun negate(value: MCFloat): Var<*> {
        if (!valid(value)) return invalidFloat()
        return if (value.symbol?.forceRuntime != true && top.mcfpp.analysis.StorageAccess.snapshot(value) != null) MCFloat(-value.value)
        else evaluate("{type:\"minecraft:negate\",input:${provider(value)}}")
    }

    fun compare(left: MCFloat, right: MCFloat, operation: String): Var<*> {
        if (!valid(left, right)) return ScoreBool().apply { isError = true }
        if (left.symbol?.forceRuntime != true && right.symbol?.forceRuntime != true && top.mcfpp.analysis.StorageAccess.snapshot(left) != null && top.mcfpp.analysis.StorageAccess.snapshot(right) != null) {
            return ScoreBool(when (operation) {
                ">" -> left.value > right.value
                "<" -> left.value < right.value
                ">=" -> left.value >= right.value
                "<=" -> left.value <= right.value
                "==" -> left.value == right.value
                "!=" -> left.value != right.value
                else -> error("Unsupported float comparison: $operation")
            })
        }
        val result = ScoreBool()
        Function.addCommand("execute store success score ${result.name} ${result.boolObject} " +
                comparisonClause(provider(left), provider(right), operation))
        return StorageAccess.publishBoolean(result, StorageLayout.Scoreboard(result.name, result.boolObject.toString()))
    }

    fun fromInt(value: MCInt): MCFloat {
        if (top.mcfpp.analysis.StorageAccess.snapshot(value) != null) return MCFloat(value.value.toFloat())
        val source = StorageAccess.intRegister(value)
        val input = if (source.player == "@s" || !source.player.startsWith('@')) scoreProvider(source.player, source.objective) else {
            val copied = MCInt()
            Function.addCommand("scoreboard players operation ${copied.name} ${copied.sbObject} = ${source.player} ${source.objective}")
            scoreProvider(copied.name, copied.sbObject.toString())
        }
        return evaluate("{type:\"minecraft:from_int\",input:$input}")
    }

    /** Storage providers use Number.floatValue; non-finite results fall back to zero. */
    fun fromStoredNumber(value: Var<*>): MCFloat {
        top.mcfpp.analysis.StorageAccess.flush(listOf(value))
        return evaluate(storage(value.nbtPath))
    }

    fun toInt(value: MCFloat): Var<*> {
        if (!valid(value)) return MCInt().apply { isError = true }
        if (value is MCFloat && top.mcfpp.analysis.StorageAccess.snapshot(value) != null) {
            top.mcfpp.analysis.NumericConversion.floatToIntError(value.value)?.let {
                LogProcessor.error(it)
                return MCInt().apply { isError = true }
            }
            return MCInt(value.value.toInt())
        }
        val result = MCInt().apply { isTemp = true }
        Function.addCommand("execute store result score ${result.name} ${result.sbObject} run " +
                "compute default integer {type:\"minecraft:from_float\",input:${provider(value)}}")
        return StorageAccess.publishScore(result, StorageLayout.Scoreboard(result.name, result.sbObject.toString()))
    }
}
