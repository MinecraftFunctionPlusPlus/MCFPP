package top.mcfpp.core.lang.ref

import top.mcfpp.analysis.*
import top.mcfpp.antlr.BranchNarrowing
import top.mcfpp.backend.EntityContextCommandOperations
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.backend.ReferenceAccessHelpers
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.ScoreOperation
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.Void
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.context.*
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.primitive.ByteTag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor

/**
 * ScoreRef 和 NBTRef 的公共访问入口。调用方在这里校验类型和借用作用域、捕获操作数，
 * 并同步可能指向同一份数据的编译器变量。各后端决定目标命令和读取结果的物理表示。
 *
 * 已知形状的地址可以在调用处生成命令。形状在运行时确定时，使用引用值携带的 helper。
 */
object ReferenceAccess {
    /** 引用记录存有 read 和 write 两个入口，其他 helper 名称由 write 派生。 */
    private enum class Operation(val method: String, val suffix: String = "", val keepsResult: Boolean = false) {
        READ("read", keepsResult = true), WRITE("write"), REMOVE("write", "_remove"),
        SCORE_HOLDERS("write", "_score_holders", keepsResult = true)
    }

    /** 在求值下一项前保存分数地址。可变静态字段的当前地址由运行时数据决定。 */
    internal fun captureScoreOperand(value: Var<*>): Var<*> {
        if (value.type != MCFPPScoreRefType || !value.isStatic || value.isConst || value.isError)
            return StorageAccess.capture(value)
        val binding = StorageAccess.ensure(value)
        val runtime = value.clone().apply { storageBinding = binding.copy(trustConstants = false) }
        val captured = StorageAccess.capture(runtime)
        val owned = captured.storageBinding ?: return captured
        val fact = owned.data.facts.read(owned.place) ?: return captured
        // 静态字段可由别的函数在运行时更新，地址形状也可能随之改变。
        owned.data.facts.refine(owned.place, fact.copy(reference = fact.reference?.invalidated()))
        return captured
    }

    /** 生成计分板原地运算。交换会写到两边，其余运算只使目标的缓存失效。 */
    internal fun operateScore(reference: Var<*>, input: Var<*>, operation: ScoreOperation): Var<*> {
        return try {
            if (reference.isError || input.isError) return returnError("Cannot operate on an invalid score reference or value")
            val sourceIsReference = input.type == MCFPPScoreRefType
            if (reference.type != MCFPPScoreRefType || (!sourceIsReference && input.type != MCFPPBaseType.Int) ||
                (operation == ScoreOperation.SWAP && !sourceIsReference))
                return returnError("Score operation requires a ScoreRef target and a compatible operand")
            ReferenceValues.provenance(reference).forEach(ContextBorrowing::requireUsable)
            if (sourceIsReference) ReferenceValues.provenance(input).forEach(ContextBorrowing::requireUsable)
            val destination = captureScoreOperand(reference)
            val source = if (input is MCInt) ScoreReferenceAccess.captureFixedInput(input) else captureScoreOperand(input)
            if (destination.isError || source.isError) return returnError("Cannot capture score operation operands")
            val observed = StorageAccess.visibleValues(Function.currFunction.scope)
            val targetDescriptor = ReferenceValues.descriptor(destination)
            val sourceDescriptor = if (sourceIsReference) ReferenceValues.descriptor(source) else null
            flushAliased(observed, targetDescriptor)
            if (sourceIsReference) flushAliased(observed, sourceDescriptor)
            ScoreReferenceAccess.operate(destination, targetDescriptor, source, sourceDescriptor, operation)
            barrierAliased(observed, targetDescriptor)
            if (operation == ScoreOperation.SWAP) barrierAliased(observed, sourceDescriptor)
            EffectAnalysis.recordEffect(Effect.Unknown)
            Void
        } catch (failure: ContextAccessException) {
            returnError(failure.message.orEmpty())
        }
    }

    /** 校验读权限、借用生命周期，并确认编译器已知的实体地址至多选中一个目标。 */
    fun requireReadable(reference: Var<*>) {
        EntityNbtField.from(reference)?.requireReadable()
        requireReference(reference)
        ReferenceValues.provenance(reference).forEach(ContextBorrowing::requireUsable)
        val metadata = ReferenceValues.metadata(reference)
        val descriptor = metadata?.staticDescriptor
        if (descriptor != null && descriptor.kind in setOf(ReferenceKind.SCORE_ENTITY, ReferenceKind.NBT_ENTITY) && !metadata.targetFacts.selectingSingleEntity)
            throw ContextAccessException("Entity data references require a provably single target for tryRead; enter withEntityCtx or use a known limit of 1")
    }

    /** 生成写入目标地址的命令。普通引用按目标类型做隐式转换，失败时返回带诊断的值。 */
    fun set(reference: Var<*>, input: Var<*>): Var<*> {
        // 关键字 set 的源码入口也使用这里，分数间赋值沿用原版 operation =。
        if (reference.type == MCFPPScoreRefType && input.type == MCFPPScoreRefType)
            return operateScore(reference, input, ScoreOperation.SET)
        return try {
            // 声明式实体属性的默认值、编码和 null 规则由字段策略解释。
            EntityNbtField.from(reference)?.let { return it.write(reference, input) }
            val type = requireReference(reference)
            ReferenceValues.provenance(reference).forEach(ContextBorrowing::requireUsable)
            ContextBorrowing.escapeDiagnostic(input, "an external reference target")?.let { throw ContextAccessException(it) }
            if (reference.isError || input.isError) return returnError("Cannot write an invalid reference or value")
            if (!StorageAccess.satisfiesContract(input, type.valueType))
                return returnError("Cannot assign '${input.type.typeName}' to '${type.valueType.typeName}' reference target")

            // 先保存本次求值的地址和值，再同步可能重叠的存储。固定分数地址已经完整，可直接使用。
            val fixed = if (type == MCFPPScoreRefType) ReferenceValues.fixedScore(reference) else null
            val owned = if (fixed != null) reference else StorageAccess.capture(reference)
            val converted = input.implicitCast(type.valueType)
            val value = if (fixed != null && converted is MCInt) ScoreReferenceAccess.captureFixedInput(converted)
                else StorageAccess.capture(converted)
            if (owned.isError || value.isError) return returnError("Cannot capture reference write operands")
            val observed = StorageAccess.visibleValues(Function.currFunction.scope)
            val descriptor = ReferenceValues.descriptor(owned)
            flushAliased(observed, descriptor)
            when (type) {
                MCFPPScoreRefType -> ScoreReferenceAccess.write(owned, descriptor, fixed, value)
                is MCFPPNBTRefType -> NbtReferenceAccess.write(owned, descriptor, value)
                is MCFPPNBTViewType, MCFPPBlockRefType -> error("Address has no writable path")
            }
            // 写入 Minecraft 地址可能使普通变量缓存的常量或寄存器过期。
            barrierAliased(observed, descriptor)
            EffectAnalysis.recordEffect(Effect.Unknown)
            Void
        } catch (failure: ContextAccessException) {
            returnError(failure.message.orEmpty())
        }
    }

    /** 把读取结果存到调用方指定的 NBT 槽。失败时清空结果，成功标志独立于读到的值。 */
    fun readInto(reference: Var<*>, destination: Var<*>, success: ScoreBool) =
        read(reference, destination, success)

    /** 供原始 NBT 复制使用。保留底层标签，跳过声明式字段的类型转换。 */
    internal fun readRawNbt(reference: Var<*>, destination: Var<*>, success: ScoreBool) =
        read(reference, destination, success, rawNbt = true)

    /** 为成功回调准备值。分数默认保留在计分板，固定分数的 MIR 前递路径使用栈帧槽。 */
    internal fun readForCallback(reference: Var<*>, destination: Var<*>, success: ScoreBool, forwardFixedScore: Boolean) =
        read(reference, destination, success, scoreResult = !forwardFixedScore)

    /** Reads an integer operand without branching on presence. */
    internal fun scoreValue(reference: Var<*>): Var<*> {
        if (reference.isError) return reference
        return try {
            requireReadable(reference)
            val owned = captureScoreOperand(reference)
            if (owned.isError) return owned
            val descriptor = ReferenceValues.descriptor(owned)
            flushAliased(StorageAccess.visibleValues(Function.currFunction.scope), descriptor)
            ScoreReferenceAccess.readValue(owned, descriptor).also { EffectAnalysis.recordEffect(Effect.ReadsRuntime) }
        } catch (failure: ContextAccessException) {
            returnError(failure.message.orEmpty())
        }
    }

    @JvmName("copyNbt")
    internal fun copyNbt(reference: Var<*>, destination: NBTPath) {
        requireReadable(reference)
        val descriptor = ReferenceValues.descriptor(reference)
        flushAliased(StorageAccess.visibleValues(Function.currFunction.scope), descriptor)
        if (descriptor == null) readDynamic(reference, null) { Commands.dataSetFrom(destination, it) }
        else emitKnown(reference, descriptor) { target ->
            top.mcfpp.command.ReferenceCommands.readNbt(reference, descriptor.kind, destination, null, target, descriptor.pathShape)
        }
        EffectAnalysis.recordEffect(Effect.ReadsRuntime)
    }

    /** 完成公共校验与存储同步，再让目标后端生成读取命令。 */
    private fun read(reference: Var<*>, destination: Var<*>, success: ScoreBool,
                     rawNbt: Boolean = false, scoreResult: Boolean = false) {
        requireReadable(reference)
        if (!rawNbt) EntityNbtField.from(reference)?.let { return it.readInto(reference, destination, success) }
        val type = requireReference(reference)
        if (!rawNbt && destination.type != type.valueType)
            throw ContextAccessException("Reference read destination must have type '${type.valueType.typeName}'")
        val fixed = if (type == MCFPPScoreRefType) ReferenceValues.fixedScore(reference) else null
        val owned = if (fixed != null) reference else StorageAccess.capture(reference)
        if (owned.isError) throw ContextAccessException("Cannot capture reference read operand")
        val descriptor = ReferenceValues.descriptor(owned)
        flushAliased(StorageAccess.visibleValues(Function.currFunction.scope), descriptor)
        // 后端决定值放在哪里。公用成功标志由计分板承载，提供给后续的条件调用。
        val status = StorageLayout.Scoreboard(success.name, success.boolObject.toString())
        when (type) {
            MCFPPScoreRefType -> ScoreReferenceAccess.read(owned, descriptor, fixed, destination, status, scoreResult)
            is MCFPPNBTRefType -> NbtReferenceAccess.read(owned, descriptor, destination, status)
            is MCFPPNBTViewType, MCFPPBlockRefType -> error("Address has no readable path")
        }
        StorageAccess.publishBoolean(success, status)
        EffectAnalysis.recordEffect(Effect.ReadsRuntime)
    }

    /** 访问前物化可能与目标重叠的编译器变量，确保 Minecraft 命令能看到最新值。 */
    internal fun flushAliased(observed: Collection<Var<*>>, descriptor: ReferenceDescriptor?) {
        if (observed.isEmpty()) return
        when (descriptor?.kind) {
            // 地址形状未知时保守处理。实体和方块的原生 NBT 与编译器的变量槽分开。
            null -> StorageAccess.flush(observed)
            ReferenceKind.NBT_ENTITY, ReferenceKind.NBT_BLOCK -> Unit
            ReferenceKind.NBT_STORAGE -> {
                val storage = ReferenceValues.storageNamespace(descriptor)
                if (storage == null || storage in setOf("mcfpp:system", "mcfpp:frames")) StorageAccess.flush(observed)
                else StorageAccess.flush(observed.filter {
                    (it.storageBinding?.data?.path?.source as? top.mcfpp.lib.StorageSource)?.storage == storage
                })
            }
            ReferenceKind.SCORE_HOLDER, ReferenceKind.SCORE_ENTITY -> {
                val objective = ReferenceValues.scoreObjective(descriptor)
                if (objective == null) StorageAccess.flush(observed)
                else StorageAccess.flush(observed.filter {
                    it.storageBinding?.data?.usesScoreObjective(objective) == true
                })
            }
        }
    }

    /** 写入后使可能重叠的事实和缓存布局失效。已知命名空间或计分项时可缩小范围。 */
    internal fun barrierAliased(observed: Collection<Var<*>>, descriptor: ReferenceDescriptor?) {
        if (observed.isEmpty()) return
        invalidateNarrowedAliases(descriptor, observed)
        when (descriptor?.kind) {
            null -> StorageAccess.applyEffect(observed, Effect.Unknown)
            ReferenceKind.NBT_ENTITY, ReferenceKind.NBT_BLOCK -> Unit
            ReferenceKind.NBT_STORAGE -> {
                val storage = ReferenceValues.storageNamespace(descriptor)
                if (storage == null || storage in setOf("mcfpp:system", "mcfpp:frames"))
                    StorageAccess.applyEffect(observed, Effect.Unknown)
                else StorageAccess.applyEffect(observed.filter {
                    (it.storageBinding?.data?.path?.source as? top.mcfpp.lib.StorageSource)?.storage == storage
                }, Effect.Unknown)
            }
            ReferenceKind.SCORE_HOLDER, ReferenceKind.SCORE_ENTITY -> {
                val objective = ReferenceValues.scoreObjective(descriptor)
                if (objective == null) StorageAccess.applyEffect(observed, Effect.Unknown)
                else StorageAccess.barrierAfterScoreSet(observed, objective)
            }
        }
    }

    internal fun invalidateNarrowedAliases(descriptor: ReferenceDescriptor?, observed: Collection<Var<*>>? = null) {
        if (!BranchNarrowing.hasFacts) return
        val aliases: (Var<*>) -> Boolean = when (descriptor?.kind) {
            null -> { _ -> true }
            ReferenceKind.NBT_ENTITY, ReferenceKind.NBT_BLOCK -> return
            ReferenceKind.NBT_STORAGE -> {
                val storage = ReferenceValues.storageNamespace(descriptor)
                val matches: (Var<*>) -> Boolean = { value ->
                    storage == null || (value.storageBinding?.path?.source as? top.mcfpp.lib.StorageSource)?.storage == storage
                }
                matches
            }
            ReferenceKind.SCORE_HOLDER, ReferenceKind.SCORE_ENTITY -> {
                val objective = ReferenceValues.scoreObjective(descriptor)
                val matches: (Var<*>) -> Boolean = { value ->
                    objective == null || value.storageBinding?.data?.usesScoreObjective(objective) == true
                }
                matches
            }
        }
        for (value in observed ?: StorageAccess.visibleValues(Function.currFunction.scope)) {
            if (aliases(value)) BranchNarrowing.invalidate(value)
        }
    }

    internal fun invalidateNarrowedArguments(arguments: Iterable<Var<*>>) {
        if (!BranchNarrowing.hasFacts) return
        for (argument in arguments) {
            if (argument.type is MCFPPReferenceType && argument.type !is MCFPPNBTViewType)
                invalidateNarrowedAliases(ReferenceValues.descriptor(argument))
        }
    }

    /** 取出引用类型及其目标值类型，以便按读写策略派发。 */
    private fun requireReference(value: Var<*>): MCFPPReferenceType =
        (value.type as? MCFPPReferenceType)?.takeUnless { it is MCFPPNBTViewType || it == MCFPPBlockRefType }
        ?: throw ContextAccessException("Reference access requires ScoreRef or NBTRef<T>")

    /** 解析已知形状的地址并发出命令，动态字段需要时由命令构造器生成宏。 */
    internal fun emitKnown(reference: Var<*>, descriptor: ReferenceDescriptor, build: (Command?) -> Command) {
        Function.addCommands(knownCommand(reference, descriptor, build).buildMacroFunction())
    }

    /** 为命令构造器准备实体目标。绑定执行者需要使用原作用域保留的实体能力。 */
    internal fun knownCommand(reference: Var<*>, descriptor: ReferenceDescriptor, build: (Command?) -> Command): Command =
        if (descriptor.targetShape.isScoped()) {
            val targetRecord = descriptor.fields.fields["target"] as? CompilerValue.Record
            val marker = (targetRecord?.fields?.get("borrow") as? CompilerValue.Text)?.value
            val target = ReferenceValues.provenance(reference)
                .filter { it is ContextBorrowPayload.Executor || it is ContextBorrowPayload.Position }
                .singleOrNull { ReferenceValues.borrowIdentity(it) == marker }
                ?: throw ContextAccessException("Scoped reference requires its retained context capability")
            EntityContextCommandOperations.command(listOf(addressOperand(target))) {
                build(it.single())
            }
        } else if (descriptor.targetShape == ReferenceTargetShape.UUIDValue) {
            top.mcfpp.backend.UUIDOrigin.access(ReferenceValues.uuidValuePath(reference), build)
        } else build(descriptor.targetShape?.let { requireNotNull(ReferenceValues.entityTarget(reference, descriptor)).toCommandPart() })

    private fun addressOperand(borrow: ContextBorrowPayload): Var<*> = when (borrow) {
        is ContextBorrowPayload.Executor -> borrow.adapter("reference_executor", MCFPPEntityType.NormalSelector)
        is ContextBorrowPayload.Position -> borrow.adapter("reference_position", ContextTypes.Position)
        else -> error("Unsupported reference borrowing source")
    }
    /** 通过引用记录携带的 write helper 写入运行时地址。 */
    internal fun writeDynamic(reference: Var<*>, value: Var<*>) = dynamic(reference, value, Operation.WRITE)
    /** 通过动态 NBT 引用的删除 helper 移除目标标签。 */
    internal fun removeDynamic(reference: Var<*>) = dynamic(reference, null, Operation.REMOVE)

    /** 解析动态分数地址，把按选择器顺序取得的持有者复制到运算槽。 */
    internal fun collectScoreHolders(reference: Var<*>, destination: NBTPath) {
        dynamic(reference, null, Operation.SCORE_HOLDERS)
        val request = ReferenceAccessHelpers.request
        Function.addCommand(Commands.dataSetFrom(destination, request.memberIndex("scoreHolders")))
        Function.addCommand(Command("data remove").build(request.toCommandPart()))
    }

    /** 调用读 helper，把成功标志提取到计分板，让后端消费请求中返回的值。 */
    internal fun readDynamic(reference: Var<*>, success: StorageLayout.Scoreboard?, consume: (NBTPath) -> Command) {
        dynamic(reference, null, Operation.READ)
        val request = ReferenceAccessHelpers.request
        if (success != null) Function.addCommand(Command("execute store result score ${success.player} ${success.objective} run data get")
            .build(request.memberIndex("success").toCommandPart()).build("1"))
        Function.addCommand(consume(request.memberIndex("value")))
        // 回调也可以读写引用。进入回调前取走结果并清理共享请求槽。
        Function.addCommand(Command("data remove").build(request.toCommandPart()))
    }

    /** 用库兼容的 NBT 请求格式构造 helper 调用。读请求由读取端消费后清理。 */
    private fun dynamic(reference: Var<*>, input: Var<*>?, operation: Operation) {
        val request = ReferenceAccessHelpers.request
        // 无 read helper 或无匹配实体时调用可能被跳过，初始结果因此是失败。
        Function.addCommand(Commands.dataSetValue(request, CompoundTag("success" to ByteTag(0))))
        StorageAccess.encodeTo(request.memberIndex("reference"), reference)
        Function.addCommand(Command("data remove").build(request.memberIndex("reference").memberIndex("resolvedTarget").toCommandPart()))
        if (input != null) StorageAccess.encodeTo(request.memberIndex("input"), input)
        val method = operation.method
        fun dispatch(excludeBound: Boolean) {
            val field = ReferenceValues.field(requestReference(reference), method, MCFPPBaseType.String)
            val dispatch = Command("function").buildMacro(field)
            if (operation.suffix.isNotEmpty()) dispatch.build(operation.suffix, false)
            val commands = dispatch.buildMacroFunction()
            val condition = Command("execute if data").build(request.memberIndex("reference").memberIndex(method).toCommandPart())
            if (excludeBound) condition.build("unless data").build(request.memberIndex("reference").memberIndex("target").toCommandPart())
                .build("{kind:\"bound_executor\"}", false)
                .build("unless data").build(request.memberIndex("reference").memberIndex("target").toCommandPart())
                .build("{kind:\"bound_position\"}", false)
            commands[commands.lastIndex] = condition.build("run").build(commands.last())
            Function.addCommands(commands)
        }
        // 借用标记只标识作用域。进入对应上下文后才写入本次调用使用的真实实体目标。
        // 保留实体目标编码器生成的完整操作，包括它可能附加的命令前缀。
        for (borrow in ReferenceValues.provenance(reference)) {
            if (borrow !is ContextBorrowPayload.Executor && borrow !is ContextBorrowPayload.Position) continue
            ContextBorrowing.requireUsable(borrow)
            val operation = EntityContextCommandOperations.command(listOf(addressOperand(borrow))) { targets ->
                val branch = Commands.tempFunction("reference_borrow", Function.currFunction) {
                    if (borrow is ContextBorrowPayload.Executor)
                        Function.addCommands(Command("data modify").build(request.memberIndex("reference").memberIndex("resolvedTarget").toCommandPart())
                            .build("set value \"").build(targets.single(), false).build("\"", false).buildMacroFunction())
                    dispatch(excludeBound = false)
                }
                branch.second.actualCallBody = true
                branch.first
            }
            val pattern = NbtEncoding.snbt(CompoundTag(
                "kind" to StringTag(if (borrow is ContextBorrowPayload.Executor) "bound_executor" else "bound_position"),
                "borrow" to StringTag(ReferenceValues.borrowIdentity(borrow))))
            Function.addCommands(Command("execute if data").build(request.memberIndex("reference").memberIndex("target").toCommandPart())
                .build(pattern, false).build("run").build(operation).buildMacroFunction())
        }
        // 普通派发只处理非借用地址，避免刚解析过的绑定执行者再被调用一次。
        dispatch(excludeBound = true)
        if (!operation.keepsResult) Function.addCommand(Command("data remove").build(request.toCommandPart()))
    }

    /** 把共享请求里的 reference 字段包装成可读取 helper 名称的引用视图。 */
    private fun requestReference(original: Var<*>): ReferenceVar = (original.type as MCFPPReferenceType)
        .buildUnConcrete("reference_request").apply {
            nbtPath = ReferenceAccessHelpers.request.memberIndex("reference")
            StorageAccess.publishNbt(this)
        }

    /** 报告错误，并返回允许后续编译诊断继续进行的占位结果。 */
    private fun returnError(message: String): Var<*> {
        LogProcessor.error(message)
        return UnknownVar("reference_access")
    }
}
