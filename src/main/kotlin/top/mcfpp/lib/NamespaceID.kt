package top.mcfpp.lib

import top.mcfpp.util.StringHelper.toSnakeCase

/** A Minecraft resource ID with its physical path, including any subdirectories. */
data class NamespaceID(val namespace: String, val identifier: String) {
    override fun toString(): String = "$namespace:$identifier"

    fun child(sourceName: String) = copy(identifier = "$identifier/${sourceName.toSnakeCase()}")

    companion object {
        fun fromSource(namespace: String, name: String) = NamespaceID(namespace.toSnakeCase(), name.toSnakeCase())

        fun parse(resource: String) = NamespaceID(resource.substringBefore(':', "minecraft"), resource.substringAfter(':'))
    }
}
