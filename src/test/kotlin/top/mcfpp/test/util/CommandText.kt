package top.mcfpp.test.util

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject

internal fun literalCommandText(payload: String): String = when (val component = JSON.parse(payload)) {
    is String -> component
    is JSONObject -> {
        check(component.getString("type") == "text") { "Only literal text components are supported: $payload" }
        component.getString("text")
    }
    else -> error("Unsupported text component: $payload")
}
