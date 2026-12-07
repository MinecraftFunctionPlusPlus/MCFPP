@file:Suppress("UNUSED_PARAMETER")

package top.mcfpp.test.mnifixtures

import top.mcfpp.annotations.MNIFunction
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.Var
import top.mcfpp.mni.annotation.NoExternalWrites
import top.mcfpp.mni.NativeCallContext

private fun note(name: String) {
    KotlinMniObservations.calls.add(name)
}

object KotlinMniObservations {
    val calls = arrayListOf<String>()
    val values = linkedMapOf<String, Int>()
}

@NoExternalWrites
@MNIFunction(identifier = "kotlinTopVoid")
fun kotlinTopVoid(context: NativeCallContext) = note("kotlinTopVoid")

@NoExternalWrites
@MNIFunction(identifier = "kotlinTopArgs", readOnlyParams = ["int"], normalParams = ["int"])
fun kotlinTopArgs(context: NativeCallContext) {
    val readOnly = context.argument(0) as MCInt
    val normal = context.argument(1)
    note("kotlinTopArgs")
    KotlinMniObservations.values["kotlinTopArgs"] = readOnly.value
    KotlinMniObservations.values["kotlinTopNormal"] = (normal as MCInt).value
}

@NoExternalWrites
@MNIFunction(identifier = "kotlinTopCaller", caller = "int")
fun kotlinTopCaller(context: NativeCallContext) {
    val caller = context.receiverValue() as MCInt
    note("kotlinTopCaller")
    KotlinMniObservations.values["kotlinTopCaller"] = caller.value
}

@NoExternalWrites
@MNIFunction(identifier = "kotlinTopResult", returnType = "int")
fun kotlinTopResult(context: NativeCallContext) {
    note("kotlinTopResult")
    context.publishResult(MCInt(7))
}

@NoExternalWrites
@MNIFunction(identifier = "kotlinTopAll", readOnlyParams = ["int"], normalParams = ["int"], caller = "int", returnType = "int")
fun kotlinTopAll(context: NativeCallContext) {
    val readOnly = context.argument(0) as MCInt
    val normal = context.argument(1) as MCInt
    val caller = context.receiverValue() as MCInt
    note("kotlinTopAll")
    context.publishResult(MCInt(readOnly.value * 100 + normal.value * 10 + caller.value))
}

@NoExternalWrites
object KotlinMniObjectProvider {
    @JvmStatic @MNIFunction(identifier = "kotlinObjectVoid")
    fun voidEntry(context: NativeCallContext) = note("kotlinObjectVoid")

    @JvmStatic @MNIFunction(identifier = "kotlinObjectArgs", readOnlyParams = ["int"], normalParams = ["int"])
    fun argsEntry(context: NativeCallContext) {
        val readOnly = context.argument(0) as MCInt
        val normal = context.argument(1)
        note("kotlinObjectArgs")
        KotlinMniObservations.values["kotlinObjectArgs"] = readOnly.value
        KotlinMniObservations.values["kotlinObjectNormal"] = (normal as MCInt).value
    }

    @JvmStatic @MNIFunction(identifier = "kotlinObjectCaller", caller = "int")
    fun callerEntry(context: NativeCallContext) {
        val caller = context.receiverValue() as MCInt
        note("kotlinObjectCaller")
        KotlinMniObservations.values["kotlinObjectCaller"] = caller.value
    }

    @JvmStatic @MNIFunction(identifier = "kotlinObjectResult", returnType = "int")
    fun resultEntry(context: NativeCallContext) {
        note("kotlinObjectResult")
        context.publishResult(MCInt(7))
    }

    @JvmStatic @MNIFunction(identifier = "kotlinObjectAll", readOnlyParams = ["int"], normalParams = ["int"], caller = "int", returnType = "int")
    fun allEntry(context: NativeCallContext) {
        val readOnly = context.argument(0) as MCInt
        val normal = context.argument(1) as MCInt
        val caller = context.receiverValue() as MCInt
        note("kotlinObjectAll")
        context.publishResult(MCInt(readOnly.value * 100 + normal.value * 10 + caller.value))
    }
}

class KotlinMniCompanionProvider {
    companion object {
        @JvmStatic @NoExternalWrites @MNIFunction(identifier = "kotlinCompanionVoid")
        fun voidEntry(context: NativeCallContext) = note("kotlinCompanionVoid")

        @JvmStatic @NoExternalWrites @MNIFunction(identifier = "kotlinCompanionArgs", readOnlyParams = ["int"], normalParams = ["int"])
        fun argsEntry(context: NativeCallContext) {
            val readOnly = context.argument(0) as MCInt
            val normal = context.argument(1)
            note("kotlinCompanionArgs")
            KotlinMniObservations.values["kotlinCompanionArgs"] = readOnly.value
            KotlinMniObservations.values["kotlinCompanionNormal"] = (normal as MCInt).value
        }

        @JvmStatic @NoExternalWrites @MNIFunction(identifier = "kotlinCompanionCaller", caller = "int")
        fun callerEntry(context: NativeCallContext) {
            val caller = context.receiverValue() as MCInt
            note("kotlinCompanionCaller")
            KotlinMniObservations.values["kotlinCompanionCaller"] = caller.value
        }

        @JvmStatic @NoExternalWrites @MNIFunction(identifier = "kotlinCompanionResult", returnType = "int")
        fun resultEntry(context: NativeCallContext) {
            note("kotlinCompanionResult")
            context.publishResult(MCInt(7))
        }

        @JvmStatic @NoExternalWrites @MNIFunction(identifier = "kotlinCompanionAll", readOnlyParams = ["int"], normalParams = ["int"], caller = "int", returnType = "int")
        fun allEntry(context: NativeCallContext) {
            val readOnly = context.argument(0) as MCInt
            val normal = context.argument(1) as MCInt
            val caller = context.receiverValue() as MCInt
            note("kotlinCompanionAll")
            context.publishResult(MCInt(readOnly.value * 100 + normal.value * 10 + caller.value))
        }

        @JvmStatic @NoExternalWrites
        @MNIFunction(identifier = "kotlinDefaultArgument", normalParams = ["int"])
        fun defaultArgument(context: NativeCallContext = error("Native context is required")) {
            val value = context.argument(0) as MCInt
            KotlinMniObservations.values["kotlinDefaultArgument"] = value.value
        }

        @JvmStatic @NoExternalWrites
        @MNIFunction(identifier = "kotlinSuspend", normalParams = ["int"])
        suspend fun suspendEntry(context: NativeCallContext) {
            val value = context.argument(0) as MCInt
            KotlinMniObservations.values["kotlinSuspend"] = value.value
        }
    }
}
