package top.mcfpp.testing

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.unwrapTyped
import top.mcfpp.project.atomicWrite
import java.nio.file.Path

internal const val TEST_PLAYER = "MCFPPTest"

internal fun defaultTestWorld(): JSONObject = JSONObject().apply {
    put("players", listOf(mapOf("name" to TEST_PLAYER, "position" to listOf(0, 64, 0))))
}

internal fun CompilerValue.testWorld(): JSONObject {
    val record = unwrapTyped() as? CompilerValue.Record
        ?: throw IllegalArgumentException("@Test expects a world object")
    return JSONObject().apply { record.fields.forEach { (name, value) -> put(name, value.jsonValue(name)) } }
}

private fun CompilerValue.jsonValue(path: String): Any? = when (val value = unwrapTyped()) {
    is CompilerValue.Record -> JSONObject().apply {
        value.fields.forEach { (name, field) -> put(name, field.jsonValue("$path.$name")) }
    }
    is CompilerValue.Sequence -> value.elements.mapIndexed { index, entry -> entry.jsonValue("$path[$index]") }
    is CompilerValue.Text -> value.value
    is CompilerValue.Bool -> value.value
    is CompilerValue.Integral -> value.value
    is CompilerValue.FloatBits -> Float.fromBits(value.bits).also {
        require(it.isFinite()) { "@Test world field '$path' must be finite" }
    }
    is CompilerValue.DoubleBits -> Double.fromBits(value.bits).also {
        require(it.isFinite()) { "@Test world field '$path' must be finite" }
    }
    CompilerValue.NullValue -> null
    else -> throw IllegalArgumentException("@Test world field '$path' is not a JSON value")
}

/** Resolve only paths owned by the inline fixture. DSB resolves each referenced file's own paths. */
internal fun JSONObject.resolveFixturePaths(root: Path): JSONObject {
    fun absolute(value: Any?, field: String): String {
        require(value is String && value.isNotBlank()) { "@Test world field '$field' requires a path" }
        return root.resolve(value).toAbsolutePath().normalize().toString()
    }
    for (key in listOf("extends", "fixture", "fixtures")) {
        if (!containsKey(key)) continue
        val paths = this[key]
        this[key] = if (paths is List<*>) paths.map { absolute(it, key) } else absolute(paths, key)
    }
    (this["saves"] as? List<*>)?.filterIsInstance<JSONObject>()?.forEach { save ->
        if (save.containsKey("path")) save["path"] = absolute(save["path"], "saves.path")
    }
    return this
}

internal fun testManifestWorld(fixtures: List<JSONObject>, directory: Path): Any =
    fixtures.singleOrNull() ?: mapOf("fixtures" to fixtures.mapIndexed { index, world ->
        val file = directory.resolve("world-$index.json")
        atomicWrite(file, JSON.toJSONBytes(world))
        file.toAbsolutePath().toString()
    })
