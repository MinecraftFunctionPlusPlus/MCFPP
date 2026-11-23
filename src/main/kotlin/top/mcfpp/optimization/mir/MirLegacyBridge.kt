package top.mcfpp.optimization.mir

import top.mcfpp.optimization.MinecraftInstruction
import top.mcfpp.optimization.MinecraftLowering
import top.mcfpp.optimization.MinecraftLocation
import java.util.IdentityHashMap

/** Compatibility boundary for the command passes still using MinecraftInstruction. */
internal class MirLegacyBridge {
    private val lowered = IdentityHashMap<MirStatement, MinecraftInstruction>()
    private val raised = IdentityHashMap<MinecraftInstruction, MirStatement>()

    fun lower(statement: MirStatement): MinecraftInstruction = lowered.getOrPut(statement) {
        lower(statement.op) { MirCodec.render(statement) }.also { raised[it] = statement }
    }

    fun raise(instruction: MinecraftInstruction): MirStatement = raised.getOrPut(instruction) {
        MirCodec.parse(instruction.render()).also { lowered[it] = instruction }
    }

    fun lowerAll(body: List<MirStatement>) = body.map(::lower)
    fun raiseAll(body: List<MinecraftInstruction>) = body.map(::raise)

    private fun lower(op: MirInstruction, source: () -> String): MinecraftInstruction = when (op) {
        is MirInstruction.ScoreSet -> MinecraftInstruction.ScoreSet(op.target.legacy(), op.value.toString())
        is MirInstruction.ScoreOp -> MinecraftInstruction.ScoreOperation(op.target.legacy(), op.op, op.source.legacy())
        is MirInstruction.DataGet -> lowerData("get", op.target, listOfNotNull(op.scale), source)
        is MirInstruction.DataRemove -> lowerData("remove", op.target, emptyList(), source)
        is MirInstruction.DataModify -> lowerData("modify", op.target,
            listOfNotNull(op.mode.name.lowercase(java.util.Locale.ROOT), op.insertIndex?.toString()) + when (val value = op.source) {
                is DataSource.Value -> listOf("value", value.snbt)
                is DataSource.From -> listOf("from") + value.location.legacyTokens()
                is DataSource.StringSlice -> listOf("string") + value.location.legacyTokens() +
                    listOfNotNull(value.start?.toString(), value.end?.toString())
                is DataSource.Compute -> listOf("compute", "default", value.valueType, value.expr)
            }, source)
        is MirInstruction.Execute -> if (op.body == MirInstruction.ConditionResult) MinecraftInstruction.Opaque(source())
            else MinecraftInstruction.Execute(op.clauses.flatMap(::legacyTokens),
                lower(op.body) { MirCodec.render(op.body) })
        is MirInstruction.Call -> MinecraftInstruction.Call(op.target,
            op.withClause?.let(MirCodec::tokenize).orEmpty(), op.returning)
        is MirInstruction.Frame -> if (!op.enter || op.initialCompound == "{}") MinecraftInstruction.Frame(op.enter)
            else MinecraftInstruction.Data("modify", MinecraftLocation.Nbt("storage", SYSTEM_STORAGE, "stack_frame"),
                listOf("prepend", "value", op.initialCompound))
        is MirInstruction.Comment -> MinecraftInstruction.Comment(source())
        is MirInstruction.Opaque -> MinecraftLowering.lower(source())
        else -> MinecraftInstruction.Opaque(source())
    }

    private fun lowerData(
        operation: String, location: MirLocation, arguments: List<String>, source: () -> String,
    ): MinecraftInstruction {
        val target = when (location) {
            is MirLocation.FrameSlot -> MinecraftLocation.FrameSlot(location.frame, location.legacyTail())
            is MirLocation.Nbt -> when (val address = location.target) {
                is MirLocation.NbtTarget.Storage -> MinecraftLocation.Nbt("storage", address.storage, location.path.legacySpelling())
                is MirLocation.NbtTarget.Entity -> MinecraftLocation.Nbt("entity", address.target, location.path.legacySpelling())
                is MirLocation.NbtTarget.Block -> null
            }?.takeIf { it.path.isNotEmpty() }
            is MirLocation.Score -> null
        } ?: return MinecraftInstruction.Opaque(source())
        return MinecraftInstruction.Data(operation, target, arguments)
    }

    private fun legacyTokens(clause: ExecuteClause): List<String> = when (clause) {
        is ExecuteClause.IfData -> listOf(if (clause.negated) "unless" else "if", "data") +
            MirLocation.Nbt(clause.target, clause.path).legacyTokens()
        is ExecuteClause.StoreNbt -> listOf("store", clause.kind.name.lowercase(java.util.Locale.ROOT)) +
            clause.location.legacyTokens() + listOf(clause.valueType, clause.scale)
        else -> MirCodec.tokenize(MirCodec.render(clause))
    }

    private fun MirLocation.legacyTokens(): List<String> = when (this) {
        is MirLocation.FrameSlot -> listOf("storage", SYSTEM_STORAGE, "stack_frame[$frame]${legacyTail()}")
        is MirLocation.Nbt -> MirCodec.tokenize(target.render()) + listOfNotNull(path.legacySpelling().takeIf(String::isNotEmpty))
        is MirLocation.Score -> listOf(player, objective)
    }

    private fun NbtPath.legacySpelling() = if (asFrameSlot() != null) legacyFrameSpelling() else sourceSpelling ?: render()

    private fun MirLocation.FrameSlot.legacyTail(): String = tail.legacyFrameSpelling().let {
        if (tail.segments.firstOrNull() is NbtSegment.Field) ".$it" else it
    }

    private fun NbtPath.legacyFrameSpelling(): String = buildString {
        rootFilter?.let { append(top.mcfpp.backend.NbtEncoding.snbt(it)) }
        for (segment in segments) when (segment) {
            is NbtSegment.Field -> {
                if (isNotEmpty()) append('.')
                if (segment.name.isNotEmpty() && segment.name.all {
                        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "_+-"
                    }) append(segment.name)
                else append(NbtPath(segments = listOf(segment)).render())
            }
            else -> append(NbtPath(segments = listOf(segment)).render())
        }
    }

    private fun MirLocation.Score.legacy() = MinecraftLocation.Score(player, objective)
}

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

internal fun String.isSimpleNbtField() = isNotEmpty() && all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "_+-" }
internal fun String.isTemporaryHolder() = startsWith("temp_") && length > 5 && drop(5).all { it in '0'..'9' }
