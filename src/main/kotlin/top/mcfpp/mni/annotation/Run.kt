package top.mcfpp.mni.annotation

import top.mcfpp.model.annotation.FunctionAnnotation
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.util.LogProcessor

/** Exposes a source function for manual execution by editor tooling. */
class Run : FunctionAnnotation("Run", "mcfpp.lang") {
    override fun stateShell(): top.mcfpp.model.annotation.Annotation = Run()

    override fun forFunction(function: Function) {
        if (!accepts(function)) LogProcessor.error(TARGET_ERROR)
    }

    companion object {
        internal const val TARGET_ERROR = "@Run requires a top-level void function with a body, no generic or value parameters, and no context requirements"

        internal fun accepts(function: Function): Boolean =
            function.javaClass == Function::class.java && function.ownerType == Function.Companion.OwnerType.NONE &&
                function.ast != null && function.normalParams.isEmpty() && function.contextParams.isEmpty() &&
                function.returnType == MCFPPPrivateType.Void
    }
}
