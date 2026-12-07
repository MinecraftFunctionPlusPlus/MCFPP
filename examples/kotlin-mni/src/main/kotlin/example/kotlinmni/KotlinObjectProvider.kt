package example.kotlinmni

import top.mcfpp.annotations.MNIFunction
import top.mcfpp.core.lang.MCInt
import top.mcfpp.mni.NativeCallContext
import top.mcfpp.mni.annotation.NoExternalWrites

@NoExternalWrites
object KotlinObjectProvider {
    @JvmStatic
    @MNIFunction(identifier = "objectSum", readOnlyParams = ["int"], normalParams = ["int"], returnType = "int")
    fun sum(context: NativeCallContext) {
        val constant = context.argument(0) as MCInt
        val value = context.argument(1) as MCInt
        context.publishResult(MCInt(constant.value + value.value))
    }

    @JvmStatic
    @MNIFunction(identifier = "objectPing")
    fun ping(context: NativeCallContext) = Unit

    /** Native context: metadata still describes the MCFPP argument list. */
    @JvmStatic
    @MNIFunction(identifier = "objectContextProbe", normalParams = ["int"])
    fun contextProbe(context: NativeCallContext) {
        check(context.arguments.size == 1) { "Expected one MCFPP argument" }
    }
}
