package top.mcfpp.mni.annotation

import top.mcfpp.model.annotation.FunctionAnnotation
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.FunctionTag

/** Adds the annotated MCFPP function to minecraft:load so it runs when the data pack loads. */
open class Load : FunctionAnnotation("Load", "mcfpp.lang") {
    override fun stateShell(): top.mcfpp.model.annotation.Annotation =
        if (javaClass == Load::class.java) Load() else super.stateShell()

    override fun forFunction(function: Function) { function.addTag(FunctionTag.LOAD) }
}
