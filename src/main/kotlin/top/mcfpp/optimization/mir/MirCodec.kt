package top.mcfpp.optimization.mir

import top.mcfpp.command.CommandTag
import top.mcfpp.command.Comment
import java.util.Locale

internal object MirCodec {
    fun tokenize(line: String): List<String> = buildList {
        scanTokens(line) { text, _ -> add(text) }
    }

    fun parse(line: String, tags: Set<CommandTag> = emptySet(), comment: Comment? = null): MirStatement {
        val trimmed = line.trimStart()
        val op = when {
            trimmed.startsWith('$') -> MirInstruction.Opaque(line, isMacro = true)
            trimmed.startsWith('#') -> MirInstruction.Comment(line)
            else -> when (val parsed = Cursor(line).instruction()) {
                null, is MirInstruction.Opaque -> MirInstruction.Opaque(line)
                else -> parsed
            }
        }
        return MirStatement(op, tags.toSet(), line, comment)
    }

    fun render(stmt: MirStatement): String = stmt.originalLine?.takeUnless { hasNonCanonicalFramePath(stmt.op) }
        ?: render(stmt.op)

    private fun hasNonCanonicalFramePath(op: MirInstruction): Boolean {
        fun path(location: MirLocation): Boolean {
            val slot = location.frameSlot() ?: return false
            val spelling = slot.tail.sourceSpelling?.removePrefix(".") ?: return false
            return spelling != slot.tail.render()
        }
        return when (op) {
            is MirInstruction.DataGet -> path(op.target)
            is MirInstruction.DataRemove -> path(op.target)
            is MirInstruction.DataModify -> path(op.target) || when (val source = op.source) {
                is DataSource.From -> path(source.location)
                is DataSource.StringSlice -> path(source.location)
                is DataSource.Compute, is DataSource.Value -> false
            }
            is MirInstruction.Execute -> op.clauses.any { clause -> when (clause) {
                is ExecuteClause.IfData -> path(MirLocation.Nbt(clause.target, clause.path))
                is ExecuteClause.StoreNbt -> path(clause.location)
                else -> false
            } } || hasNonCanonicalFramePath(op.body)
            is MirInstruction.ReturnRun -> hasNonCanonicalFramePath(op.body)
            is MirInstruction.Call -> op.withClause?.let(MirCodec::callSource)?.let(::path) == true
            else -> false
        }
    }

    fun render(op: MirInstruction): String = when (op) {
        is MirInstruction.ScoreSet -> "scoreboard players set ${op.target.render()} ${op.value}"
        is MirInstruction.ScoreAdd -> "scoreboard players ${if (op.isRemove) "remove" else "add"} ${op.target.render()} ${op.delta}"
        is MirInstruction.ScoreOp -> "scoreboard players operation ${op.target.render()} ${op.op} ${op.source.render()}"
        is MirInstruction.ScoreGet -> "scoreboard players get ${op.target.render()}"
        is MirInstruction.DataGet -> "data get ${op.target.render()}${op.scale?.let { " $it" }.orEmpty()}"
        is MirInstruction.DataRemove -> "data remove ${op.target.render()}"
        is MirInstruction.DataModify -> {
            val index = op.insertIndex?.let { " $it" }.orEmpty()
            "data modify ${op.target.render()} ${op.mode.word()}$index ${render(op.source)}"
        }
        is MirInstruction.Execute -> {
            val clauses = op.clauses.joinToString(" ", transform = ::render)
            if (op.body == MirInstruction.ConditionResult) "execute $clauses"
            else "execute $clauses run ${render(op.body)}"
        }
        MirInstruction.ConditionResult -> ""
        is MirInstruction.Compute -> render(op.value)
        is MirInstruction.Call -> {
            val args = op.withClause?.let { withClause ->
                val source = callSource(withClause)
                if (source == null) " $withClause" else " with ${source.render()}"
            }.orEmpty()
            "${op.returnPrefix()}function ${op.target}$args"
        }
        is MirInstruction.Return -> "return ${op.value}"
        is MirInstruction.ReturnRun -> "return run ${render(op.body)}"
        is MirInstruction.Tellraw -> {
            val command = if (op.kind == DisplayKind.TELLRAW) "tellraw ${op.target}" else "title ${op.target} ${op.kind.word()}"
            "${if (op.returning) "return run " else ""}$command ${op.payload}"
        }
        is MirInstruction.Frame -> if (op.enter) "data modify storage $SYSTEM_STORAGE stack_frame prepend value ${op.initialCompound}"
            else "data remove storage $SYSTEM_STORAGE stack_frame[0]"
        is MirInstruction.Comment -> op.text
        is MirInstruction.Opaque -> op.text
    }

    private fun MirInstruction.Call.returnPrefix() = if (returning) "return run " else ""

    private fun render(source: DataSource): String = when (source) {
        is DataSource.Value -> "value ${source.snbt}"
        is DataSource.From -> "from ${source.location.render()}"
        is DataSource.StringSlice -> listOfNotNull("string", source.location.render(), source.start, source.end).joinToString(" ")
        is DataSource.Compute -> "compute default ${source.valueType} ${source.expr}"
    }

    internal fun render(clause: ExecuteClause): String = when (clause) {
        is ExecuteClause.As -> "as ${clause.target}"
        is ExecuteClause.IfScoreMatches -> "${condition(clause.negated)} score ${clause.score.render()} matches ${clause.range}"
        is ExecuteClause.IfScoreCompare ->
            "${condition(clause.negated)} score ${clause.left.render()} ${clause.op} ${clause.right.render()}"
        is ExecuteClause.IfData -> "${condition(clause.negated)} data ${MirLocation.Nbt(clause.target, clause.path).render()}"
        is ExecuteClause.IfPredicate -> "${condition(clause.negated)} predicate ${clause.raw}"
        is ExecuteClause.IfEntity -> "${condition(clause.negated)} entity ${clause.selector}"
        is ExecuteClause.StoreScore -> "store ${clause.kind.word()} score ${clause.score.render()}"
        is ExecuteClause.StoreNbt ->
            "store ${clause.kind.word()} ${clause.location.render()} ${clause.valueType} ${clause.scale}"
        is ExecuteClause.OpaqueClause -> clause.tokens.joinToString(" ")
    }

    private fun condition(negated: Boolean) = if (negated) "unless" else "if"
    private fun Enum<*>.word() = name.lowercase(Locale.ROOT)

    internal fun callSource(withClause: String): MirLocation? {
        val cursor = Cursor(withClause)
        if (cursor.take() != "with") return null
        return cursor.location(optionalPath = true)?.takeIf { cursor.done }
    }

    private data class Token(val text: String, val start: Int)

    private inline fun scanTokens(line: String, emit: (String, Int) -> Unit) {
        var start = -1
        var quote: Char? = null
        var escaped = false
        var depth = 0
        for ((index, char) in line.withIndex()) {
            if (start < 0 && !char.isWhitespace()) start = index
            if (quote != null) {
                if (char == quote && !escaped) quote = null
                escaped = char == '\\' && !escaped
            } else when (char) {
                '\'', '"' -> quote = char
                '[', '{', '(' -> depth++
                ']', '}', ')' -> depth--
                else -> if (char.isWhitespace() && depth == 0 && start >= 0) {
                    emit(line.substring(start, index), start)
                    start = -1
                }
            }
        }
        if (start >= 0) emit(line.substring(start), start)
    }

    private class Cursor(private val line: String) {
        private val tokens = buildList { scanTokens(line) { text, start -> add(Token(text, start)) } }
        private var index = 0
        private val next: String? get() = tokens.getOrNull(index)?.text
        val done: Boolean get() = index == tokens.size

        fun take(): String? = next?.also { index++ }

        fun instruction(): MirInstruction? {
            val start = index
            val op = when (take()?.removePrefix("minecraft:")) {
                "scoreboard" -> scoreboard()
                "data" -> data()
                "execute" -> execute()
                "function" -> call()
                "return" -> returnCommand()
                "tellraw" -> display()
                "title" -> display(title = true)
                "compute" -> compute()?.let(MirInstruction::Compute)
                else -> null
            }
            if (op != null && done) return op
            val raw = tokens.getOrNull(start)?.let { line.substring(it.start) } ?: return null
            index = tokens.size
            return MirInstruction.Opaque(raw)
        }

        private fun score(): MirLocation.Score? {
            val player = take() ?: return null
            return MirLocation.Score(player, take() ?: return null)
        }

        private fun scoreboard(): MirInstruction? {
            if (take() != "players") return null
            val action = take()
            val target = score() ?: return null
            return when (action) {
                "get" -> MirInstruction.ScoreGet(target)
                "set" -> take()?.toIntOrNull()?.let { MirInstruction.ScoreSet(target, it) }
                "add", "remove" -> take()?.toIntOrNull()?.let { MirInstruction.ScoreAdd(target, it, action == "remove") }
                "operation" -> {
                    val op = take()?.takeIf { it in scoreOps } ?: return null
                    MirInstruction.ScoreOp(target, op, score() ?: return null)
                }
                else -> null
            }
        }

        private fun nbtTarget(): MirLocation.NbtTarget? = when (take()) {
            "storage" -> take()?.let(MirLocation.NbtTarget::Storage)
            "entity" -> take()?.let(MirLocation.NbtTarget::Entity)
            "block" -> block()
            else -> null
        }

        private fun block(): MirLocation.NbtTarget.Block? {
            val x = take() ?: return null
            val y = take() ?: return null
            return MirLocation.NbtTarget.Block(x, y, take() ?: return null)
        }

        fun location(optionalPath: Boolean = false): MirLocation? {
            val target = nbtTarget() ?: return null
            val path = if (optionalPath && done) NbtPath(segments = emptyList()) else path() ?: return null
            if (target is MirLocation.NbtTarget.Storage && target.storage == SYSTEM_STORAGE) {
                path.asFrameSlot()?.let { (frame, tail) -> return MirLocation.FrameSlot(frame, tail) }
            }
            return MirLocation.Nbt(target, path)
        }

        private fun path(): NbtPath? = take()?.let(NbtPathParser::parse)

        private fun data(): MirInstruction? {
            val action = take()
            val target = location(optionalPath = action == "get") ?: return null
            return when (action) {
                "get" -> MirInstruction.DataGet(target, take())
                "remove" -> if (target is MirLocation.FrameSlot && target.frame == 0 && target.tail.segments.isEmpty())
                    MirInstruction.Frame(false) else MirInstruction.DataRemove(target)
                "modify" -> modify(target)
                else -> null
            }
        }

        private fun modify(target: MirLocation): MirInstruction? {
            val mode = DataModifyMode.entries.firstOrNull { it.word() == next } ?: return null
            take()
            val index = if (mode == DataModifyMode.INSERT) take()?.toIntOrNull() ?: return null else null
            val source = when (take()) {
                "value" -> take()?.let(DataSource::Value)
                "from" -> location(optionalPath = true)?.let(DataSource::From)
                "string" -> stringSlice()
                "compute" -> compute()
                else -> null
            } ?: return null
            if (mode == DataModifyMode.PREPEND && source is DataSource.Value && source.snbt.startsWith('{') &&
                target is MirLocation.Nbt && target.target == MirLocation.NbtTarget.Storage(SYSTEM_STORAGE) &&
                target.path.fixedFieldChain() == listOf("stack_frame"))
                return MirInstruction.Frame(true, source.snbt)
            return MirInstruction.DataModify(target, mode, index, source)
        }

        private fun stringSlice(): DataSource.StringSlice? {
            val address = location(optionalPath = true) ?: return null
            val start = if (done) null else take()?.toIntOrNull() ?: return null
            val end = if (done) null else take()?.toIntOrNull() ?: return null
            return DataSource.StringSlice(address, start, end)
        }

        private fun compute(): DataSource.Compute? {
            if (take() != "default") return null
            val valueType = take() ?: return null
            return DataSource.Compute(valueType, take() ?: return null)
        }

        private fun execute(): MirInstruction? {
            val clauses = mutableListOf<ExecuteClause>()
            var canFinish = false
            while (!done && next != "run") {
                val start = index
                val leader = take()
                val clause = when (leader) {
                    "as" -> take()?.let(ExecuteClause::As)
                    "if", "unless" -> condition(leader == "unless", start)
                    "store" -> store(start)
                    else -> modifier(leader, start)
                } ?: return null
                clauses += clause
                canFinish = leader == "if" || leader == "unless"
            }
            if (clauses.isEmpty()) return null
            val body = if (done && canFinish) MirInstruction.ConditionResult
                else if (take() == "run") instruction() ?: return null else return null
            return MirInstruction.Execute(clauses.toList(), body)
        }

        private fun condition(negated: Boolean, start: Int): ExecuteClause? = when (take()) {
            "score" -> scoreCondition(negated)
            "data" -> dataCondition(negated)
            "predicate" -> take()?.let { ExecuteClause.IfPredicate(negated, it, MirJsonInspectors.parseObject(it)) }
            "entity" -> take()?.let { ExecuteClause.IfEntity(negated, it) }
            "biome", "block" -> opaque(start, 4)
            "blocks" -> opaque(start, 10)
            "dimension", "function" -> opaque(start, 1)
            "loaded" -> opaque(start, 3)
            "items" -> when (take()) {
                "entity" -> opaque(start, 3)
                "block" -> opaque(start, 5)
                else -> null
            }
            else -> null
        }

        private fun scoreCondition(negated: Boolean): ExecuteClause? {
            val left = score() ?: return null
            val op = take() ?: return null
            return when (op) {
                "matches" -> take()?.let { ExecuteClause.IfScoreMatches(negated, left, it) }
                in comparisonOps -> score()?.let { ExecuteClause.IfScoreCompare(negated, left, op, it) }
                else -> null
            }
        }

        private fun dataCondition(negated: Boolean): ExecuteClause.IfData? {
            val target = nbtTarget() ?: return null
            return ExecuteClause.IfData(negated, target, path() ?: return null)
        }

        private fun store(start: Int): ExecuteClause? {
            val kind = when (take()) {
                "result" -> StoreKind.RESULT
                "success" -> StoreKind.SUCCESS
                else -> return null
            }
            return when (next) {
                "score" -> {
                    take()
                    score()?.let { ExecuteClause.StoreScore(kind, it) }
                }
                "bossbar" -> {
                    take()
                    opaque(start, 2)
                }
                else -> {
                    val address = location() ?: return null
                    val type = take() ?: return null
                    ExecuteClause.StoreNbt(kind, address, type, take() ?: return null)
                }
            }
        }

        private fun modifier(leader: String?, start: Int): ExecuteClause? = when (leader) {
            "align", "anchored", "at", "in", "on", "summon" -> opaque(start, 1)
            "positioned" -> when (next) {
                "as", "over" -> opaque(start, 2)
                else -> opaque(start, 3)
            }
            "rotated" -> opaque(start, 2)
            "facing" -> opaque(start, 3)
            else -> null
        }

        private fun opaque(start: Int, remaining: Int): ExecuteClause.OpaqueClause? {
            repeat(remaining) { take() ?: return null }
            return ExecuteClause.OpaqueClause(tokens.subList(start, index).map(Token::text))
        }

        private fun call(): MirInstruction.Call? {
            val target = take() ?: return null
            if (done) return MirInstruction.Call(target)
            val clause = line.substring(tokens[index].start).trimEnd()
            index = tokens.size
            return MirInstruction.Call(target, clause)
        }

        private fun returnCommand(): MirInstruction? {
            val value = take() ?: return null
            if (value != "run") return value.toIntOrNull()?.let(MirInstruction::Return)
            return when (val body = instruction() ?: return null) {
                is MirInstruction.Call -> if (body.returning) MirInstruction.ReturnRun(body) else body.copy(returning = true)
                is MirInstruction.Tellraw -> if (body.returning) MirInstruction.ReturnRun(body) else body.copy(returning = true)
                else -> MirInstruction.ReturnRun(body)
            }
        }

        private fun display(title: Boolean = false): MirInstruction.Tellraw? {
            val target = take() ?: return null
            val kind = if (!title) DisplayKind.TELLRAW else when (take()) {
                "title" -> DisplayKind.TITLE
                "subtitle" -> DisplayKind.SUBTITLE
                "actionbar" -> DisplayKind.ACTIONBAR
                else -> return null
            }
            return MirInstruction.Tellraw(target, take() ?: return null, kind)
        }
    }

    private val scoreOps = setOf("=", "+=", "-=", "*=", "/=", "%=", "<", ">", "><")
    private val comparisonOps = setOf("=", "<", "<=", ">=", ">")
}
