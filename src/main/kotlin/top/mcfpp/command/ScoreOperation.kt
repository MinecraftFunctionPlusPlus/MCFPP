package top.mcfpp.command

/** Java 版 scoreboard players operation 支持的原地运算。 */
internal enum class ScoreOperation(val symbol: String) {
    SET("="),
    ADD("+="),
    SUBTRACT("-="),
    MULTIPLY("*="),
    DIVIDE("/="),
    MODULO("%="),
    MIN("<"),
    MAX(">"),
    SWAP("><");

    /** 整数常量加减可直接编码为 add 或 remove，其他情况由 operation 处理。 */
    fun immediate(value: Long): ((Command) -> Command)? {
        val delta = when (this) {
            ADD -> value
            SUBTRACT -> -value
            else -> return null
        }
        if (delta !in -Int.MAX_VALUE.toLong()..Int.MAX_VALUE.toLong()) return null
        val action = if (delta < 0) "remove" else "add"
        return { address -> Command("scoreboard players $action").build(address).build(kotlin.math.abs(delta).toString()) }
    }

    /** 在能直接表达左右地址时使用一条原版命令，交换也由该命令同时更新两端。 */
    fun command(target: Command, source: Command): Command =
        Command("scoreboard players operation").build(target).build(symbol).build(source)

    companion object {
        fun compoundAssignment(token: String): ScoreOperation? = when (token) {
            "+=" -> ADD
            "-=" -> SUBTRACT
            "*=" -> MULTIPLY
            "/=" -> DIVIDE
            "%=" -> MODULO
            else -> null
        }
    }
}
