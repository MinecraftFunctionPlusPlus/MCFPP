package top.mcfpp.test.util

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject

internal fun literalCommandText(payload: String, readStorageText: ((String, String, Boolean) -> String)? = null): String {
    return when (val component = JSON.parse(payload)) {
        is String -> component
        is JSONObject -> when (component.getString("type")) {
            "text" -> component.getString("text")
            "nbt" -> {
                check(readStorageText != null && component.containsKey("storage") && !component.getBooleanValue("interpret")) {
                    "Unsupported storage text component: $payload"
                }
                readStorageText(component.getString("storage"), component.getString("nbt"), component.getBooleanValue("plain"))
            }
            else -> error("Unsupported text component: $payload")
        }
        else -> error("Unsupported text component: $payload")
    }
}
