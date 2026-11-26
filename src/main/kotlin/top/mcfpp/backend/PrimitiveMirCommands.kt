package top.mcfpp.backend

import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.lib.NBTPath
import top.mcfpp.lib.StorageSource
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.optimization.mir.*

/** Structured emission shared by TypedIR values, calls and control flow. */
internal abstract class PrimitiveMirCommands {
    protected val commands = arrayListOf<MirStatement>()
    protected var currentSources: List<String> = emptyList()
    protected data class Score(val name: String, val objective: String) {
        val mir get() = MirLocation.Score(name, objective)
        override fun toString() = "$name $objective"
    }

    protected fun emit(op: MirInstruction) { commands.add(MirStatement(op, sources = currentSources)) }
    protected abstract fun emit(command: Command): MirStatement

    protected fun scoreOp(target: Score, op: String, source: Score) = emit(MirInstruction.ScoreOp(target.mir, op, source.mir))
    protected fun scoreSet(target: Score, value: Int) = emit(MirInstruction.ScoreSet(target.mir, value))

    protected fun storageLocation(path: NBTPath): MirLocation? {
        val source = path.source as? StorageSource ?: return null
        val operand = path.pathToCommandPart()
        if (operand.isMacro) return null
        val parsed = NbtPathParser.parse(operand.toString()) ?: return null
        val address = MirLocation.Nbt(MirLocation.NbtTarget.Storage(StorageId.normalize(source.storage)), parsed)
        return address.frameSlot() ?: address
    }

    protected fun dataSetValue(path: NBTPath, value: Tag<*>) {
        val target = storageLocation(path)
        if (target == null) emit(Commands.dataSetValue(path, value))
        else emit(MirInstruction.DataModify(target, DataModifyMode.SET, source = DataSource.Value(NbtEncoding.snbt(value))))
    }

    protected fun dataSetFrom(destination: NBTPath, source: NBTPath) {
        val target = storageLocation(destination)
        val input = storageLocation(source)
        if (target == null || input == null) emit(Commands.dataSetFrom(destination, source))
        else emit(MirInstruction.DataModify(target, DataModifyMode.SET, source = DataSource.From(input)))
    }

    protected fun dataModifyFrom(destination: NBTPath, mode: DataModifyMode, source: NBTPath, index: Int? = null) {
        val target = storageLocation(destination)
        val input = storageLocation(source)
        if (target != null && input != null)
            emit(MirInstruction.DataModify(target, mode, index, DataSource.From(input)))
        else {
            val command = Command("data modify").build(destination.toCommandPart()).build(mode.name.lowercase(java.util.Locale.ROOT))
            if (index != null) command.build(index.toString())
            emit(command.build("from").build(source.toCommandPart()))
        }
    }

    protected fun dataRemove(path: NBTPath) {
        val target = storageLocation(path)
        if (target == null) emit(Command("data remove").build(path.toCommandPart()))
        else emit(MirInstruction.DataRemove(target))
    }

    protected fun loadScore(score: Score, path: NBTPath, scale: String? = "1") {
        val source = storageLocation(path)
        if (source == null) {
            val command = Command("execute store result score $score run data get").build(path.toCommandPart())
            if (scale != null) command.build(scale)
            emit(command)
        } else execute(ExecuteClause.StoreScore(StoreKind.RESULT, score.mir), MirInstruction.DataGet(source, scale))
    }

    protected fun storeScore(path: NBTPath, score: Score, type: String) {
        val target = storageLocation(path)
        if (target == null)
            emit(Command("execute store result").build(path.toCommandPart()).build("$type 1 run scoreboard players get $score"))
        else execute(ExecuteClause.StoreNbt(StoreKind.RESULT, target, type, "1"), MirInstruction.ScoreGet(score.mir))
    }

    protected fun execute(clause: ExecuteClause, body: MirInstruction) = emit(MirInstruction.Execute(listOf(clause), body))

    protected fun ifData(path: NBTPath, negated: Boolean = false): ExecuteClause.IfData {
        val address = requireNotNull(storageLocation(path)?.nbtAddress())
        return ExecuteClause.IfData(negated, address.target, address.path)
    }

    protected fun storeSuccess(score: Score, clause: ExecuteClause) =
        emit(MirInstruction.Execute(listOf(ExecuteClause.StoreScore(StoreKind.SUCCESS, score.mir), clause),
            MirInstruction.ConditionResult))
}
