@file:JvmName("KotlinTopLevelProvider")

package example.kotlinmni

import top.mcfpp.annotations.MNIFunction
import top.mcfpp.core.lang.MCInt
import top.mcfpp.mni.annotation.NoExternalWrites
import top.mcfpp.mni.NativeCallContext

@NoExternalWrites
@MNIFunction(identifier = "topLevelDouble", normalParams = ["int"], returnType = "int")
fun topLevelDouble(context: NativeCallContext) {
    val value = context.argument(0) as MCInt
    context.publishResult(MCInt(value.value * 2))
}
