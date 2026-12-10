package top.mcfpp.command

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import top.mcfpp.Project
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageLayout
import top.mcfpp.analysis.ProviderNode
import top.mcfpp.analysis.ProviderOp
import top.mcfpp.analysis.ValueCheckRelation
import top.mcfpp.lib.NBTPath
import top.mcfpp.lib.StorageSource
import top.mcfpp.model.function.Function
import top.mcfpp.optimization.mir.ExecuteClause
import top.mcfpp.optimization.mir.MirJsonInspectors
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

    private fun captureStoragePath(path: NBTPath): NBTPath {
        if (path.source is StorageSource && !path.pathToCommandPart().isMacro) return path
        return temporary().also { captured ->
            emit(Commands.dataSetFrom(captured.nbtPath, path))
            StorageAccess.publishNbt(captured)
        }.nbtPath
    }

    internal fun storageObject(path: NBTPath): JSONObject = captureStoragePath(path).let { sourcePath ->
        storageProviderObject((sourcePath.source as StorageSource).storage, sourcePath.pathToCommandPart().toString())
    }

    internal fun expressionObject(value: MCFloat): Any {
        if (value.symbol?.forceRuntime != true && StorageAccess.snapshot(value) != null) return value.value
        StorageAccess.materialize(value)
        return storageObject(value.nbtPath)
    }

    /** Providers can only read command storage. Snapshot other sources and macro paths. */
    private fun storage(path: NBTPath): String = MirJsonInspectors.renderProvider(storageObject(path))

    // Shared command expressions; the IR backend supplies already captured operands.
    private fun providerJson(type: String, configure: JSONObject.() -> Unit): JSONObject =
        JSONObject().apply {
            put("type", "minecraft:$type")
            configure()
        }

    internal fun computeCommand(path: NBTPath, mode: String, expression: String): Command =
        Command("data modify").build(path.toCommandPart()).build("set compute default $mode $expression")

    internal fun storageProviderObject(storage: String, path: String): JSONObject =
        providerJson("storage") {
            put("storage", storage)
            put("path", path)
        }

    internal fun scoreProviderObject(name: String, objective: String): JSONObject =
        providerJson("score") {
            put("target", if (name == "@s") providerJson("context") { put("target", "this") }
                else providerJson("fixed") { put("name", name) })
            put("score", objective)
        }

    internal fun valueCheckObject(kind: String, value: Any, test: Any): JSONObject =
        providerJson("${kind}_value_check") {
            put("value", value)
            put("test", test)
        }

    internal fun arithmeticObject(left: Any, right: Any, operation: String): JSONObject = when (operation) {
        "+" -> providerJson("add") { put("inputs", listOf(left, right)) }
        "*" -> providerJson("mul") { put("inputs", listOf(left, right)) }
        "-" -> providerJson("sub") { put("left", left); put("right", right) }
        "/" -> providerJson("div") { put("left", left); put("right", right) }
        "%" -> providerJson("mod") { put("left", left); put("right", right) }
        else -> error("Unsupported float operation: $operation")
    }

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

    internal fun comparisonPredicate(left: Any, right: Any, operation: String): ExecuteClause.IfPredicate {
        val test = when (operation) {
            ">", "<=" -> JSONObject().apply { put("max", right) }
            "<", ">=" -> JSONObject().apply { put("min", right) }
            "==", "!=" -> right
            else -> error("Unsupported float comparison: $operation")
        }
        val predicate = valueCheckObject("float", left, test)
        return ExecuteClause.IfPredicate(negatedComparison(operation), MirJsonInspectors.renderProvider(predicate), predicate)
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

    internal fun renderObject(node: ProviderNode, input: (Int) -> Any): Any = when (node) {
        is ProviderNode.Literal -> node.value
        is ProviderNode.Input -> input(node.index)
        is ProviderNode.ValueCheck -> {
            val left = renderObject(node.value, input)
            val right = renderObject(node.bound, input)
            val test = JSONObject().apply {
                when (node.relation) {
                    ValueCheckRelation.AT_MOST -> put("max", right)
                    ValueCheckRelation.AT_LEAST -> put("min", right)
                    ValueCheckRelation.EQUAL -> { put("min", right); put("max", right) }
                }
            }
            valueCheckObject(if (node.floating) "float" else "int", left, test)
        }
        is ProviderNode.Conditional -> providerJson("conditional") {
            put("condition", renderObject(node.condition, input))
            put("on_true", renderObject(node.onTrue, input))
            put("on_false", renderObject(node.onFalse, input))
        }
        is ProviderNode.Dispatcher -> providerJson("number_dispatcher") {
            put("cases", node.cases.map { (condition, value) ->
                JSONObject().apply {
                    put("condition", renderObject(condition, input))
                    put("value", renderObject(value, input))
                }
            })
            put("default", renderObject(node.default, input))
        }
        is ProviderNode.Operation -> {
            val args = node.operands.map { renderObject(it, input) }
            when (node.op) {
                ProviderOp.ADD, ProviderOp.MUL, ProviderOp.MIN, ProviderOp.MAX, ProviderOp.LENGTH ->
                    providerJson(node.op.mcName) { put("inputs", args) }
                ProviderOp.SUB, ProviderOp.DIV, ProviderOp.MOD, ProviderOp.FLOOR_DIV, ProviderOp.FLOOR_MOD ->
                    providerJson(node.op.mcName) { put("left", args[0]); put("right", args[1]) }
                ProviderOp.FROM_INT, ProviderOp.FROM_FLOAT, ProviderOp.NEGATE, ProviderOp.ABS,
                ProviderOp.FLOOR, ProviderOp.CEIL, ProviderOp.TRUNCATE, ProviderOp.ROUND,
                ProviderOp.SQRT, ProviderOp.SIN, ProviderOp.COS ->
                    providerJson(node.op.mcName) { put("input", args.single()) }
                ProviderOp.POW -> providerJson("pow") { put("base", args[0]); put("exponent", args[1]) }
                ProviderOp.INVERTED -> providerJson("inverted") { put("term", args.single()) }
                ProviderOp.ALL_OF, ProviderOp.ANY_OF -> providerJson(node.op.mcName) { put("terms", args) }
            }
        }
    }

    internal fun render(node: ProviderNode, input: (Int) -> Any): String =
        MirJsonInspectors.renderProvider(renderObject(node, input))

    private fun provider(value: MCFloat): String = MirJsonInspectors.renderProvider(expressionObject(value))

    private fun valid(vararg values: MCFloat): Boolean {
        if (values.any { it.isError }) return false
        if (values.any { top.mcfpp.analysis.StorageAccess.snapshot(it) != null && !it.value.isFinite() }) {
            LogProcessor.error("Minecraft 26.3 float providers require finite float values")
            return false
        }
        return true
    }

    private fun invalidFloat() = temporary().apply { isError = true }

    internal fun expression(value: MCFloat): String = provider(value)

    private fun evaluate(provider: String): MCFloat {
        val result = temporary()
        emit(computeCommand(result.nbtPath, "float", provider))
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
        if (top.mcfpp.analysis.StorageAccess.snapshot(value) != null) {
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
