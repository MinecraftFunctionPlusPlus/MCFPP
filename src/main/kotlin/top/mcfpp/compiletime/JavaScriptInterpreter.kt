package top.mcfpp.compiletime

import javax.script.ScriptEngine
import javax.script.ScriptEngineManager

class JavaScriptInterpreter {
    companion object {
        val engine: ScriptEngine by lazy {
            checkNotNull(ScriptEngineManager().getEngineByName("nashorn")) {
                "JavaScript evaluation requires an installed Nashorn script engine"
            }
        }

        fun eval(str: String) {
            engine.eval(str)
        }
    }

}
