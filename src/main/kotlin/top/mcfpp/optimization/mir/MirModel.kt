package top.mcfpp.optimization.mir

import com.alibaba.fastjson2.JSONObject
import top.mcfpp.command.CommandTag
import top.mcfpp.command.Comment

sealed interface MirLocation {
    fun render(): String

    data class Score(val player: String, val objective: String) : MirLocation {
        val isSelectorOrWildcard: Boolean get() = player == "*" || player.startsWith('@')
        override fun render() = "$player $objective"
    }

    sealed interface NbtTarget {
        fun render(): String

        data class Storage(val storage: String) : NbtTarget {
            override fun render() = "storage $storage"
        }

        data class Entity(val target: String) : NbtTarget {
            override fun render() = "entity $target"
        }

        data class Block(val x: String, val y: String, val z: String) : NbtTarget {
            override fun render() = "block $x $y $z"
        }
    }

    data class Nbt(val target: NbtTarget, val path: NbtPath) : MirLocation {
        override fun render(): String = path.renderOperand().let { if (it.isEmpty()) target.render() else "${target.render()} $it" }
    }

    data class FrameSlot(val frame: Int, val tail: NbtPath) : MirLocation {
        override fun render() = address().render()

        internal fun address() = Nbt(
            NbtTarget.Storage(SYSTEM_STORAGE),
            tail.inFrame(frame),
        )
    }
}

internal const val SYSTEM_STORAGE = "mcfpp:system"

internal fun MirLocation.nbtAddress(): MirLocation.Nbt? = when (this) {
    is MirLocation.FrameSlot -> address()
    is MirLocation.Nbt -> this
    is MirLocation.Score -> null
}

internal fun MirLocation.frameSlot(): MirLocation.FrameSlot? {
    if (this is MirLocation.FrameSlot) return this
    val address = nbtAddress() ?: return null
    if (address.target != MirLocation.NbtTarget.Storage(SYSTEM_STORAGE)) return null
    val (depth, tail) = address.path.asFrameSlot() ?: return null
    return MirLocation.FrameSlot(depth, tail)
}

internal fun frameMember(frame: Int, field: String) =
    MirLocation.FrameSlot(frame, NbtPath(segments = listOf(NbtSegment.Field(field))))

internal fun String.isTemporaryHolder() = startsWith("temp_") && length > 5 && drop(5).all { it in '0'..'9' }

/** Private callback metadata for forwarding a fixed scoreboard read. */
internal data class ScoreReadCallback(val body: String, val parameter: String, val temporary: String)

enum class StoreKind { RESULT, SUCCESS }
enum class DataModifyMode { SET, MERGE, APPEND, PREPEND, INSERT }
enum class DisplayKind { TELLRAW, TITLE, SUBTITLE, ACTIONBAR }

sealed interface ExecuteClause {
    data class As(val target: String) : ExecuteClause
    data class IfScoreMatches(val negated: Boolean, val score: MirLocation.Score, val range: String) : ExecuteClause
    data class IfScoreCompare(
        val negated: Boolean,
        val left: MirLocation.Score,
        val op: String,
        val right: MirLocation.Score,
    ) : ExecuteClause

    data class IfData(val negated: Boolean, val target: MirLocation.NbtTarget, val path: NbtPath) : ExecuteClause
    data class IfPredicate(val negated: Boolean, val raw: String, val parsed: JSONObject?) : ExecuteClause
    data class IfEntity(val negated: Boolean, val selector: String) : ExecuteClause
    data class StoreScore(val kind: StoreKind, val score: MirLocation.Score) : ExecuteClause
    data class StoreNbt(
        val kind: StoreKind,
        val location: MirLocation,
        val valueType: String,
        val scale: String,
    ) : ExecuteClause

    data class OpaqueClause(val tokens: List<String>) : ExecuteClause
}

sealed interface DataSource {
    data class Value(val snbt: String) : DataSource
    data class From(val location: MirLocation) : DataSource
    data class StringSlice(val location: MirLocation, val start: Int? = null, val end: Int? = null) : DataSource
    data class Compute(val valueType: String, val expr: String) : DataSource
}

sealed interface MirInstruction {
    data class ScoreSet(val target: MirLocation.Score, val value: Int) : MirInstruction
    data class ScoreAdd(val target: MirLocation.Score, val delta: Int, val isRemove: Boolean = false) : MirInstruction
    data class ScoreOp(val target: MirLocation.Score, val op: String, val source: MirLocation.Score) : MirInstruction
    data class ScoreGet(val target: MirLocation.Score) : MirInstruction
    data class DataGet(val target: MirLocation, val scale: String? = null) : MirInstruction
    data class DataRemove(val target: MirLocation) : MirInstruction
    data class DataModify(
        val target: MirLocation,
        val mode: DataModifyMode,
        val insertIndex: Int? = null,
        val source: DataSource,
    ) : MirInstruction

    data class Execute(val clauses: List<ExecuteClause>, val body: MirInstruction) : MirInstruction

    /** The final condition supplies the result of an execute command without a run clause. */
    data object ConditionResult : MirInstruction

    data class Compute(val value: DataSource.Compute) : MirInstruction
    data class Call(
        val target: String,
        val withClause: String? = null,
        val returning: Boolean = false,
        /** A macro emitted with a compiler-owned set of possible destinations. */
        val macroTargets: Set<String>? = null,
    ) : MirInstruction
    data class Return(val value: Int) : MirInstruction
    data class ReturnRun(val body: MirInstruction) : MirInstruction
    data class Tellraw(
        val target: String,
        val payload: String,
        val kind: DisplayKind = DisplayKind.TELLRAW,
        val returning: Boolean = false,
    ) : MirInstruction

    data class Frame(val enter: Boolean, val initialCompound: String = "{}") : MirInstruction
    data class Comment(val text: String) : MirInstruction
    data class Opaque(val text: String, val isMacro: Boolean = false) : MirInstruction {
        internal val macroBody by lazy {
            if (isMacro) MirCodec.parse(text.trimStart().drop(1)).op else null
        }
    }
}

internal data class MirStatement(
    val op: MirInstruction,
    val tags: Set<CommandTag> = emptySet(),
    val comment: Comment? = null,
    val sources: List<String> = emptyList(),
) {
    // Source spelling belongs to a parsed statement. A copy renders from its structured instruction.
    internal var originalLine: String? = null
        private set
    private val renderedInstruction by lazy { MirCodec.render(op) }
    internal val rendered: String get() = originalLine ?: renderedInstruction

    internal constructor(
        op: MirInstruction, tags: Set<CommandTag>, originalLine: String, comment: Comment?, sources: List<String>,
    ) : this(op, tags, comment, sources) {
        this.originalLine = originalLine
    }
}

internal fun MirStatement.withMetadataFrom(vararg preceding: MirStatement): MirStatement = copy(
    tags = tags + preceding.flatMap { it.tags },
    comment = comment ?: preceding.firstNotNullOfOrNull { it.comment },
    sources = (preceding.flatMap { it.sources } + sources).distinct(),
)

internal fun List<MirStatement>.previousExecutable(before: Int = size): Int {
    for (index in before - 1 downTo 0) if (this[index].op !is MirInstruction.Comment) return index
    return -1
}
