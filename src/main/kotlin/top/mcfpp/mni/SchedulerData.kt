package top.mcfpp.mni

import top.mcfpp.annotations.MNIFunction
import top.mcfpp.backend.SchedulerRuntime
import top.mcfpp.backend.SchedulerRuntime.Kind
import top.mcfpp.core.lang.MCInt

object SchedulerData {
    @JvmStatic @MNIFunction(normalParams = ["(int) -> bool"])
    fun tick(context: NativeCallContext) =
        context.withArguments { SchedulerRuntime.current.register(MCInt(1), it.single(), Kind.TICK) }
    @JvmStatic @MNIFunction(normalParams = ["int", "(int) -> bool"])
    fun tickDelayed(context: NativeCallContext) =
        context.withArguments { SchedulerRuntime.current.register(it[0], it[1], Kind.TICK) }
    @JvmStatic @MNIFunction(normalParams = ["int", "(int) -> bool"])
    fun loop(context: NativeCallContext) =
        context.withArguments { SchedulerRuntime.current.register(it[0], it[1], Kind.LOOP) }
    @JvmStatic @MNIFunction(normalParams = ["int", "() -> void"])
    fun schedule(context: NativeCallContext) =
        context.withArguments { SchedulerRuntime.current.register(it[0], it[1], Kind.SCHEDULE) }
}
