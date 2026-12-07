package top.mcfpp.backend

import top.mcfpp.Project
import top.mcfpp.analysis.*
import top.mcfpp.analysis.lambda.LambdaLowering
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.FloatProviders
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.bool.BaseBool
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.primitive.ByteTag
import top.mcfpp.nbt.tags.primitive.IntTag
import top.mcfpp.optimization.PassIds
import top.mcfpp.type.MCFPPFunctionType
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool

/** One queue per compilation's namespace, with a frozen active batch for each game tick. */
internal class SchedulerRuntime {
    enum class Kind { TICK, LOOP, SCHEDULE }

    companion object {
        val current get() = CompilationSession.currentState.scheduler
        private const val activeHead = "active[0]"
    }

    private var ownerTick: Function? = null
    private var process: Function? = null
    private var runtimeStorage = ""
    private var nextCode = 0
    private var everyTick = false
    private var hasOneTick = false
    private var nativeUpdates = false
    private var batch: Function? = null
    private var repeatTask: Function? = null
    private val taskPath get() = if (nativeUpdates) activeHead else "current"

    fun register(delay: Var<*>, callback: Var<*>, kind: Kind) {
        val callable = callback as? FunctionValue
        if (delay !is MCInt || callable == null) { LogProcessor.error("Scheduler requires an int delay and a callback"); return }
        val repeating = kind != Kind.SCHEDULE
        val knownDelay = StorageAccess.snapshot(delay)?.let { ((it as? CompilerValue.Typed)?.payload ?: it) as? CompilerValue.Integral }?.value
        if (knownDelay != null && knownDelay < if (kind == Kind.LOOP) 1 else 0) {
            LogProcessor.error(when (kind) {
                Kind.TICK -> "tick delay must be nonnegative"
                Kind.LOOP -> "loop interval must be at least 1 tick"
                Kind.SCHEDULE -> "schedule delay must be nonnegative"
            })
            return
        }
        val known = if (kind == Kind.TICK) knownDelay?.coerceAtLeast(1) else knownDelay
        if (!repeating && known == 0L) { LambdaLowering.invoke(callable, emptyList()); return }
        ensureRuntime(known == 1L)
        val caller = Function.currFunction
        val signature = callable.type as MCFPPFunctionType
        val needsPayload = callable.candidates().size != 1 ||
            callable.knownTarget()?.normalParams?.size != signature.parameters.size
        val directReturn = !Project.config.debugInfo && Project.config.optimization.enabled(PassIds.SAVES)
        val code = nextCode++
        val entry = top.mcfpp.model.function.OwnedFunction(TempPool.getFunctionIdentify("scheduled_callback"), caller, null)
        entry.isDerivedImplementation = true
        GlobalScope.getOrCreateNamespace(entry.namespace).scope.addFunction(entry, false)
        entry.runInFunction {
            val runtimeCallback = FunctionValue("callback", signature)
            runtimeCallback.nbtPath = task().memberIndex("callback")
            StorageAccess.bindIncomingParameter(runtimeCallback)
            StorageAccess.copyRuntimeEvidence(StorageAccess.ensure(callable), StorageAccess.ensure(runtimeCallback))
            val args = if (repeating) {
                val frame = MCInt("frame")
                frame.nbtPath = task().memberIndex("frame")
                StorageAccess.bindIncomingParameter(frame)
                listOf(frame)
            } else emptyList()
            val keepPath = taskState().memberIndex("keep")
            if (repeating && directReturn) LambdaLowering.invokeBooleanInto(runtimeCallback, args, keepPath)
            else {
                val result = LambdaLowering.invoke(runtimeCallback, args)
                if (repeating && result is BaseBool) StorageAccess.encodeTo(keepPath, result)
            }
            if (nativeUpdates && repeating) {
                val keep = "data storage $runtimeStorage $activeHead.state{keep:1b}"
                if (known != 1L) Function.addCommand("execute if $keep run ${resetDelay()}")
                Function.addCommand(Command("execute if $keep run").build(Commands.function(requireNotNull(repeatTask))))
            }
        }
        entry.bodyCompiled = true
        if (code == 0) process!!.commands.add(Command("function ${entry.namespaceID}")) else {
            if (code == 1) {
                val first = process!!.commands.single()
                process!!.commands[0] = Command("execute if ${dispatchTest(0)} run return run").build(first)
            }
            process!!.commands.add(Command("execute if ${dispatchTest(code)} run return run function ${entry.namespaceID}"))
        }
        process!!.child.add(entry)
        entry.parent.add(process!!)

        val state = CompoundTag("code" to code)
        val record = if (nativeUpdates) CompoundTag().apply { put("state", state) } else state
        if (repeating || !nativeUpdates) record.put("frame", IntTag(0))
        if (!nativeUpdates) {
            record.put("keep", ByteTag(0))
            if (known == 1L) record.put("oneTick", ByteTag(1))
        }
        val needsInterval = !nativeUpdates || (repeating && known != 1L)
        val repeatInterval = if (kind == Kind.TICK) 1 else known?.toInt()
        if (needsInterval && repeatInterval != null) record.put("interval", IntTag(repeatInterval))
        if (known != null) state.put("remaining", IntTag(known.toInt()))
        fun enqueueRecord() {
            if (known != null && !needsPayload) {
                Function.addCommand("data modify storage $runtimeStorage queued append value ${NbtEncoding.snbt(record)}")
                return
            }
            val slot = NBTPath.stack.intIndex(0).memberIndex(TempPool.getVarIdentify())
            Function.addCommand(Commands.dataSetValue(slot, record))
            if (known == null) {
                if (needsInterval && repeatInterval == null) StorageAccess.encodeTo(slot.memberIndex("interval"), delay)
                val stateSlot = if (nativeUpdates) slot.memberIndex("state") else slot
                val remaining = stateSlot.memberIndex("remaining")
                StorageAccess.encodeTo(remaining, delay)
                if (kind == Kind.TICK) {
                    Function.addCommand(Command("execute if data ${stateSlot.toCommandPart()}{remaining:0} run")
                        .build(Commands.dataSetValue(remaining, IntTag(1))))
                }
            }
            if (needsPayload) StorageAccess.encodeTo(slot.memberIndex("callback"), callable)
            Function.addCommand(Command("data modify storage $runtimeStorage queued append from").build(slot.toCommandPart()))
        }
        if (known != null) {
            enqueueRecord()
            return
        }
        val enqueue = Commands.tempFunction("schedule_register", caller) { enqueueRecord() }.first
        val score = StorageAccess.intRegister(delay)
        if (!repeating) {
            val immediate = Commands.tempFunction("schedule_immediate", caller) { LambdaLowering.invoke(callable, emptyList()) }.first
            Function.addCommand("execute if score ${score.player} ${score.objective} matches 0 run $immediate")
        }
        val enqueueRange = if (kind == Kind.TICK) "0.." else "1.."
        val invalidRange = if (kind == Kind.LOOP) "..0" else "..-1"
        Function.addCommand("execute if score ${score.player} ${score.objective} matches $enqueueRange run $enqueue")
        Function.addCommand("execute if score ${score.player} ${score.objective} matches $invalidRange run tellraw @a {\"type\":\"text\",\"text\":\"Invalid scheduler delay or interval\"}")
    }

    private fun task(): NBTPath {
        val root = NBTPath(top.mcfpp.lib.StorageSource(runtimeStorage))
        return if (nativeUpdates) root.memberIndex("active").intIndex(0) else root.memberIndex("current")
    }

    private fun taskNumber(field: String) = FloatProviders.storageProvider(runtimeStorage, "$taskPath.$field")

    private fun taskState() = if (nativeUpdates) task().memberIndex("state") else task()

    // A compound matcher attaches to a named field. Keep the index on the frozen queue head.
    private val statePath get() = if (nativeUpdates) "$activeHead.state" else "current"

    private fun intCheck(provider: String, number: Int) =
        "{type:\"minecraft:int_value_check\",value:$provider,test:$number}"

    private fun dispatchTest(code: Int) = "data storage $runtimeStorage $statePath{code:$code}"

    private fun resetDelay() = "data modify storage $runtimeStorage $statePath.remaining set from storage $runtimeStorage $taskPath.interval"

    private fun pendingTasks() = "data storage $runtimeStorage queued[0]"

    internal fun nativeTickBody(): String? = ownerTick?.takeIf { it === Project.projectTick && nativeUpdates }
        ?.child?.singleOrNull()?.namespaceID?.toString()

    /** Keep the tick tag's entry and allocate its frame only when the scheduler runs. */
    fun moveFrameToActiveTick(entry: Function): Boolean {
        if (entry !== ownerTick || entry.frameExits.isNotEmpty() || Project.config.debugInfo ||
            !Project.config.optimization.enabled(PassIds.FRAMES)) return false
        val tick = entry.child.singleOrNull() ?: return false
        val call = Commands.function(tick)
        if (entry.commands.singleOrNull()?.analyze() != call.analyze() ||
            tick.commands.firstOrNull()?.analyze() != "execute unless ${pendingTasks()} run return 0") return false

        entry.commands[0] = Command("execute if ${pendingTasks()} run").build(call)
        tick.commands[0] = Commands.stackIn()
        tick.commands.add(Commands.stackOut())
        return true
    }

    private fun ensureRuntime(fast: Boolean) {
        if (ownerTick === Project.projectTick) {
            if (everyTick && !fast || !nativeUpdates && !hasOneTick && fast) {
                everyTick = false
                hasOneTick = hasOneTick || fast
                batchCommands()
            }
            return
        }
        ownerTick = Project.projectTick
        everyTick = fast
        hasOneTick = fast
        nativeUpdates = FloatProviders.enabled && !Project.config.debugInfo &&
            Project.config.optimization.enabled(PassIds.COMMANDS)
        nextCode = 0
        runtimeStorage = "${Project.config.rootNamespace}:scheduler"
        val namespace = GlobalScope.getOrCreateNamespace(Project.config.rootNamespace).scope
        val tick = Function("__scheduler/tick", Project.config.rootNamespace, null)
        val batch = Function("__scheduler/batch", Project.config.rootNamespace, null)
        this.batch = batch
        val dispatch = Function("__scheduler/dispatch", Project.config.rootNamespace, null)
        process = dispatch
        for (function in listOf(tick, batch, dispatch)) {
            function.isDerivedImplementation = true
            function.bodyCompiled = true
            namespace.addFunction(function, false)
        }
        tick.runInFunction {
            Function.addCommand("execute unless ${pendingTasks()} run return 0")
            Function.addCommand("data modify storage $runtimeStorage active set from storage $runtimeStorage queued")
            Function.addCommand("data modify storage $runtimeStorage queued set value []")
            Function.addCommand(Commands.function(batch))
            if (!nativeUpdates) Function.addCommand("data remove storage $runtimeStorage current")
            Function.addCommand("data remove storage $runtimeStorage active")
        }
        repeatTask = Commands.tempFunction("schedule_repeat", batch) {
            if (nativeUpdates) {
                emitNativeFrameAdvance()
                // A queued task has no repeat flag. Only completed repeating callbacks can set it.
                Function.addCommand("data remove storage $runtimeStorage $statePath.keep")
            } else {
                val frame = MCInt()
                Function.addCommand("execute store result score ${frame.name} ${frame.sbObject} run data get storage $runtimeStorage current.frame")
                Function.addCommand("scoreboard players add ${frame.name} ${frame.sbObject} 1")
                Function.addCommand("execute store result storage $runtimeStorage current.frame int 1 run scoreboard players get ${frame.name} ${frame.sbObject}")
            }
            Function.addCommand("data modify storage $runtimeStorage queued append from storage $runtimeStorage $taskPath")
        }.second
        batchCommands()
        tick.child.add(batch); batch.parent.add(tick)
        batch.child.add(dispatch); dispatch.parent.add(batch)
        Project.projectTick.commands.add(Command("function ${tick.namespaceID}"))
        Project.projectTick.child.add(tick)
        tick.parent.add(Project.projectTick)
        Project.projectLoad.commands.add(Command("data modify storage $runtimeStorage queued set value []"))
        Project.projectLoad.commands.add(Command("data remove storage $runtimeStorage active"))
        Project.projectLoad.commands.add(Command("data remove storage $runtimeStorage current"))
    }

    private fun emitNativeFrameAdvance() {
        val frame = taskNumber("frame")
        val increment = FloatProviders.arithmeticProvider(frame, "1", "+")
        Function.addCommand("data modify storage $runtimeStorage $taskPath.frame set compute default integer $increment")
    }

    private fun batchCommands() {
        val batch = requireNotNull(batch)
        val dispatch = requireNotNull(process)
        val repeat = requireNotNull(repeatTask)
        val fastTask = "data storage $runtimeStorage current{oneTick:1b}"
        if (!nativeUpdates) {
            val reset = resetDelay()
            repeat.commands.removeAll { it.toString().endsWith(reset) }
            if (!everyTick) repeat.commands.add(0, Command(if (hasOneTick) "execute unless $fastTask run $reset" else reset))
        }
        batch.commands.clear()
        batch.runInFunction {
            val removeHead = "data remove storage $runtimeStorage $activeHead"
            if (!nativeUpdates) {
                Function.addCommand("data modify storage $runtimeStorage current set from storage $runtimeStorage $activeHead")
                Function.addCommand(removeHead)
                Function.addCommand("data modify storage $runtimeStorage current.keep set value 0b")
            }
            when {
                everyTick -> Function.addCommand(Commands.function(dispatch))
                nativeUpdates -> Function.addCommand(Commands.tempFunction("schedule_countdown", batch) { emitNativeCountdown(dispatch) }.first)
                hasOneTick -> {
                    val countdown = Commands.tempFunction("schedule_countdown", batch) { emitCountdown(dispatch) }.first
                    Function.addCommand(Command("execute if $fastTask run").build(Commands.function(dispatch)))
                    Function.addCommand(Command("execute unless $fastTask run").build(countdown))
                }
                else -> emitCountdown(dispatch)
            }
            if (nativeUpdates) Function.addCommand(removeHead)
            else Function.addCommand("execute if data storage $runtimeStorage current{keep:1b} run function ${repeat.namespaceID}")
            Function.addCommand("execute if data storage $runtimeStorage $activeHead run function ${batch.namespaceID}")
        }
    }

    private fun emitNativeCountdown(dispatch: Function) {
        // New and repeated tasks enter the queue with a positive remaining delay.
        val remaining = FloatProviders.storageProvider(runtimeStorage, "$statePath.remaining")
        Function.addCommand("execute if data storage $runtimeStorage $statePath{remaining:1} run return run function ${dispatch.namespaceID}")
        val decrement = FloatProviders.arithmeticProvider(remaining, "1", "-")
        Function.addCommand("data modify storage $runtimeStorage $statePath.remaining set compute default integer $decrement")
        Function.addCommand("data modify storage $runtimeStorage queued append from storage $runtimeStorage $taskPath")
    }

    private fun emitCountdown(dispatch: Function) {
        val counter = MCInt().let { "${it.name} ${it.sbObject}" }
        Function.addCommand("execute store result score $counter run data get storage $runtimeStorage current.remaining")
        Function.addCommand("scoreboard players remove $counter 1")
        Function.addCommand("execute store result storage $runtimeStorage current.remaining int 1 run scoreboard players get $counter")
        // Complete the waiting path before a due callback can clobber scratch registers.
        Function.addCommand("execute if score $counter matches 1.. run data modify storage $runtimeStorage queued append from storage $runtimeStorage current")
        Function.addCommand("execute if score $counter matches ..0 run function ${dispatch.namespaceID}")
    }
}
