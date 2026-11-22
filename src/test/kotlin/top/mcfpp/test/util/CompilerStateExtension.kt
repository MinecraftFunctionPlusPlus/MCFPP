package top.mcfpp.test.util

import org.junit.jupiter.api.extension.AfterEachCallback
import org.junit.jupiter.api.extension.BeforeEachCallback
import org.junit.jupiter.api.extension.ExtensionContext
import top.mcfpp.compiler.CompilationSession

class CompilerStateExtension : BeforeEachCallback, AfterEachCallback {
    private val namespace = ExtensionContext.Namespace.create(CompilerStateExtension::class.java)

    override fun beforeEach(context: ExtensionContext) {
        context.getStore(namespace).put("compilation", CompilationSession.open())
    }

    override fun afterEach(context: ExtensionContext) {
        context.getStore(namespace).remove("compilation", CompilationSession::class.java)?.close()
    }
}
