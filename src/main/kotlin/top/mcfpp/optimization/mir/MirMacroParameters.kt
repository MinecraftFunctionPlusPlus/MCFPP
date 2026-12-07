package top.mcfpp.optimization.mir

internal object MirMacroParameters {
    val placeholder = Regex("\\\$\\(([A-Za-z0-9_]+)\\)")

    fun keys(body: List<MirStatement>): Set<String>? {
        val keys = linkedSetOf<String>()
        for (statement in body) {
            val macro = (statement.op as? MirInstruction.Opaque)?.takeIf { it.isMacro } ?: continue
            if ("$(" in placeholder.replace(macro.text, "")) return null
            placeholder.findAll(macro.text).forEach { keys += it.groupValues[1] }
        }
        return keys.takeIf { it.isNotEmpty() }
    }
}
