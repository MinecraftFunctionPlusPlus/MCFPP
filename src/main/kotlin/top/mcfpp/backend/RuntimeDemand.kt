package top.mcfpp.backend

/** Reachable command text, including opaque native and dependency payloads. */
internal class RuntimeDemand(private val commands: List<String>) {
    private val words by lazy {
        buildSet {
            for (command in commands) {
                var start = 0
                for (index in command.indices) {
                    if (command[index].isObjectiveWord()) continue
                    if (start < index) add(command.substring(start, index))
                    start = index + 1
                }
                if (start < command.length) add(command.substring(start))
            }
        }
    }

    operator fun contains(text: String): Boolean = commands.any { text in it }

    fun contains(pattern: Regex): Boolean = commands.any(pattern::containsMatchIn)

    fun withCommands(additional: List<String>) = RuntimeDemand(commands + additional)

    fun mentionsObjective(name: String): Boolean {
        if (name.isEmpty()) return false
        if (name.all { it.isObjectiveWord() }) return name in words
        return commands.any { command ->
            var start = command.indexOf(name)
            while (start >= 0) {
                if (command.getOrNull(start - 1)?.isObjectiveWord() != true &&
                    command.getOrNull(start + name.length)?.isObjectiveWord() != true) return@any true
                start = command.indexOf(name, start + 1)
            }
            false
        }
    }

    private fun Char.isObjectiveWord() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this in "_.-"
}
