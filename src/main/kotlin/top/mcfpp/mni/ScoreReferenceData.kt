package top.mcfpp.mni

import top.mcfpp.annotations.MNIFunction
import top.mcfpp.command.ScoreOperation
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.ref.ReferenceAccess

/** ScoreRef 的原地运算成员。所有重载共享引用作用域检查和计分板写入路径。 */
internal object ScoreReferenceData {
    private const val SCORE = "ScoreRef"

    /** 把另一个分数复制到当前地址。 */
    @JvmStatic
    @MNIFunction(identifier = "set", caller = SCORE, normalParams = ["ScoreRef"], parameterNames = ["source"])
    fun setScoreRef(context: NativeCallContext) = operate(context, ScoreOperation.SET)

    /** 把整数加到目标分数。 */
    @JvmStatic
    @MNIFunction(identifier = "add", caller = SCORE, normalParams = ["int"], parameterNames = ["amount"])
    fun addInt(context: NativeCallContext) = operate(context, ScoreOperation.ADD)

    /** 把源地址的分数加到目标分数。 */
    @JvmStatic
    @MNIFunction(identifier = "add", caller = SCORE, normalParams = ["ScoreRef"], parameterNames = ["source"])
    fun addRef(context: NativeCallContext) = operate(context, ScoreOperation.ADD)

    /** 从目标分数减去整数。 */
    @JvmStatic
    @MNIFunction(identifier = "subtract", caller = SCORE, normalParams = ["int"], parameterNames = ["amount"])
    fun subtractInt(context: NativeCallContext) = operate(context, ScoreOperation.SUBTRACT)

    /** 从目标分数减去源地址的分数。 */
    @JvmStatic
    @MNIFunction(identifier = "subtract", caller = SCORE, normalParams = ["ScoreRef"], parameterNames = ["source"])
    fun subtractRef(context: NativeCallContext) = operate(context, ScoreOperation.SUBTRACT)

    /** 把目标分数乘以整数。 */
    @JvmStatic
    @MNIFunction(identifier = "multiply", caller = SCORE, normalParams = ["int"], parameterNames = ["factor"])
    fun multiplyInt(context: NativeCallContext) = operate(context, ScoreOperation.MULTIPLY)

    /** 把目标分数乘以源地址的分数。 */
    @JvmStatic
    @MNIFunction(identifier = "multiply", caller = SCORE, normalParams = ["ScoreRef"], parameterNames = ["source"])
    fun multiplyRef(context: NativeCallContext) = operate(context, ScoreOperation.MULTIPLY)

    /** 使用原版计分板除法除以整数。 */
    @JvmStatic
    @MNIFunction(identifier = "divide", caller = SCORE, normalParams = ["int"], parameterNames = ["divisor"])
    fun divideInt(context: NativeCallContext) = operate(context, ScoreOperation.DIVIDE)

    /** 使用原版计分板除法除以源地址的分数。 */
    @JvmStatic
    @MNIFunction(identifier = "divide", caller = SCORE, normalParams = ["ScoreRef"], parameterNames = ["source"])
    fun divideRef(context: NativeCallContext) = operate(context, ScoreOperation.DIVIDE)

    /** 按原版计分板规则对整数取模。 */
    @JvmStatic
    @MNIFunction(identifier = "modulo", caller = SCORE, normalParams = ["int"], parameterNames = ["divisor"])
    fun moduloInt(context: NativeCallContext) = operate(context, ScoreOperation.MODULO)

    /** 按原版计分板规则对源地址的分数取模。 */
    @JvmStatic
    @MNIFunction(identifier = "modulo", caller = SCORE, normalParams = ["ScoreRef"], parameterNames = ["source"])
    fun moduloRef(context: NativeCallContext) = operate(context, ScoreOperation.MODULO)

    /** 将目标分数更新为自身与整数中的较小值。 */
    @JvmStatic
    @MNIFunction(identifier = "min", caller = SCORE, normalParams = ["int"], parameterNames = ["limit"])
    fun minInt(context: NativeCallContext) = operate(context, ScoreOperation.MIN)

    /** 将目标分数更新为两个分数中的较小值。 */
    @JvmStatic
    @MNIFunction(identifier = "min", caller = SCORE, normalParams = ["ScoreRef"], parameterNames = ["source"])
    fun minRef(context: NativeCallContext) = operate(context, ScoreOperation.MIN)

    /** 将目标分数更新为自身与整数中的较大值。 */
    @JvmStatic
    @MNIFunction(identifier = "max", caller = SCORE, normalParams = ["int"], parameterNames = ["limit"])
    fun maxInt(context: NativeCallContext) = operate(context, ScoreOperation.MAX)

    /** 将目标分数更新为两个分数中的较大值。 */
    @JvmStatic
    @MNIFunction(identifier = "max", caller = SCORE, normalParams = ["ScoreRef"], parameterNames = ["source"])
    fun maxRef(context: NativeCallContext) = operate(context, ScoreOperation.MAX)

    /** 交换两个真实计分板地址的分数。 */
    @JvmStatic
    @MNIFunction(identifier = "swap", caller = SCORE, normalParams = ["ScoreRef"], parameterNames = ["other"])
    fun swapRef(context: NativeCallContext) = operate(context, ScoreOperation.SWAP)

    /** 增加指定的有符号增量。 */
    @JvmStatic
    @MNIFunction(identifier = "increase", caller = SCORE, normalParams = ["int"], parameterNames = ["i"])
    fun increaseBy(context: NativeCallContext) = operate(context, ScoreOperation.ADD)

    /** 从当前分数减去 i。负数按减法规则增加分数。 */
    @JvmStatic
    @MNIFunction(identifier = "decrease", caller = SCORE, normalParams = ["int"], parameterNames = ["i"])
    fun decreaseBy(context: NativeCallContext) = operate(context, ScoreOperation.SUBTRACT)

    /** 使用默认增量 1。 */
    @JvmStatic
    @MNIFunction(identifier = "increase", caller = SCORE)
    fun increaseOne(context: NativeCallContext) = operate(context, ScoreOperation.ADD, defaultOperand = 1)

    /** 减去默认值 1。 */
    @JvmStatic
    @MNIFunction(identifier = "decrease", caller = SCORE)
    fun decreaseOne(context: NativeCallContext) = operate(context, ScoreOperation.SUBTRACT, defaultOperand = 1)

    /** MNI 只负责参数适配。原版命令和别名同步由 ReferenceAccess 生成。 */
    private fun operate(context: NativeCallContext, operation: ScoreOperation, defaultOperand: Int? = null) {
        context.withAdapters { receiver, args ->
            val source = if (defaultOperand == null) args.single() else MCInt(defaultOperand)
            ReferenceAccess.operateScore(receiver, source, operation)
        }
    }
}
