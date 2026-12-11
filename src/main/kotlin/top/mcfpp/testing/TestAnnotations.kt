package top.mcfpp.testing

import top.mcfpp.model.annotation.FunctionAnnotation
import top.mcfpp.model.Namespace
import top.mcfpp.model.annotation.Annotation
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.util.LogProcessor

/** These annotations describe MCFPP functions, not JVM test methods. */
abstract class TestAnnotation(name: String) : FunctionAnnotation(name, "mcfpp.test") {
    override fun forFunction(function: Function) {
        if (function.owner != null || function.normalParams.isNotEmpty() ||
            function.javaClass != Function::class.java || function.isAbstract ||
            function.returnType != MCFPPPrivateType.Void) {
            LogProcessor.error("@$identifier requires a top-level, parameterless, non-generic void function")
        }
    }
}

class Test() : TestAnnotation("Test") {
    @Suppress("UNUSED_PARAMETER")
    constructor(world: Map<String, Any?>) : this()

    internal fun world() = compilerArguments().singleOrNull()?.testWorld()

    override fun stateShell(): Annotation = Test()

    override fun forFunction(function: Function) {
        super.forFunction(function)
        try {
            world()
        } catch (error: IllegalArgumentException) {
            LogProcessor.error(error.message ?: "Invalid @Test world")
        }
    }
}
class BeforeEach : TestAnnotation("BeforeEach") {
    override fun stateShell(): Annotation = BeforeEach()
}
class AfterEach : TestAnnotation("AfterEach") {
    override fun stateShell(): Annotation = AfterEach()
}
class Disabled() : TestAnnotation("Disabled") {
    var reason: String = "Disabled"
        private set
    constructor(reason: String) : this() { this.reason = reason }
    override fun stateShell(): Annotation = Disabled(reason)
    override fun stateFields() = state(::reason)
}

internal fun registerTestAnnotations(namespace: Namespace) {
    listOf(Test::class.java, BeforeEach::class.java, AfterEach::class.java, Disabled::class.java).forEach {
        namespace.scope.addAnnotation(it.simpleName, it)
    }
}
