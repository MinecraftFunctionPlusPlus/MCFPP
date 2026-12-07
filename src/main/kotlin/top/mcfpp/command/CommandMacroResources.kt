package top.mcfpp.command

import top.mcfpp.Project
import top.mcfpp.model.function.Function

/** Shared templates keep their stable resource IDs. A one-off macro follows its source function. */
internal fun macroResourceId(key: String): String = if (':' in key) key else "mcfpp:dynamic/$key"

internal fun publishOwnedMacro(name: String, body: String): String {
    val owner = Function.currFunction
    val key = if (owner !== Function.nullFunction && owner.identifier.isNotEmpty())
        owner.namespaceID.child(name).toString() else name
    Project.macroFunction[key] = body
    return macroResourceId(key)
}
