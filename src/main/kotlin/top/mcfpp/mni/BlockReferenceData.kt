package top.mcfpp.mni

import top.mcfpp.annotations.MNIFunction
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.core.lang.ref.NbtHostAddresses
import top.mcfpp.mni.annotation.NoExternalWrites
import top.mcfpp.util.LogProcessor

object BlockReferenceData {
    @JvmStatic
    @NoExternalWrites
    @MNIFunction(normalParams = ["string", "int", "int", "int"], returnType = "BlockRef")
    fun atCoordinates(context: NativeCallContext) = context.withArguments { context.publishResult(block(it)) }

    @JvmStatic
    @NoExternalWrites
    @MNIFunction(normalParams = ["string", "pos3"], returnType = "BlockRef")
    fun atPosition(context: NativeCallContext) = context.withArguments { context.publishResult(block(it)) }

    internal fun block(arguments: List<Var<*>>): Var<*> = try {
        NbtHostAddresses.blockAt(arguments)
    } catch (failure: ContextAccessException) {
        LogProcessor.error(failure.message.orEmpty())
        UnknownVar("blockAt")
    } catch (failure: IllegalStateException) {
        LogProcessor.error(failure.message.orEmpty())
        UnknownVar("blockAt")
    }
}
