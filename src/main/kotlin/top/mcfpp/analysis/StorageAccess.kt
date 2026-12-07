package top.mcfpp.analysis

import top.mcfpp.model.MemberLookup

import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.lib.NBTPath
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.type.*
import top.mcfpp.util.TempPool

/**
 * 编译器访问变量值的公共入口。调用方用 [Var] 表示变量，分析器用 [Place] 标识
 * 逻辑位置，再由 [StorageBinding] 连到实际布局、类型和值的事实。
 *
 * 例如，算术需要 [intRegister]，函数参数传递需要 [encodeTo]，而一个直接生成
 * 写入命令的后端需要用 [publishScore] 或 [publishNbt] 登记结果。
 * 具体的绑定、读写、控制流和编码分别由对应的实现类处理。
 */
object StorageAccess {
    /** 保存可回滚的编译状态。只记录已有对象，避开 getter、地址分配和运行时命令。 */
    internal fun checkpoint(values: Iterable<Var<*>>, stores: Iterable<StoredData> = emptyList()): StorageCheckpoint =
        StorageFlow.checkpoint(values, stores)

    /** 按编译器对象图收集可回滚的状态。roots 可以同时包含变量和存储所有者。 */
    internal fun checkpointGraph(roots: Iterable<Any>, collector: StorageCheckpointCollector? = null): StorageCheckpoint =
        StorageFlow.checkpointGraph(roots, collector)

    /** 按存储所有者保存当前控制流事实。指向同一份存储的多个变量共用一份快照。 */
    fun flowSnapshot(values: Iterable<Var<*>>): Map<StoredData, FlowFacts> =
        StorageFlow.flowSnapshot(values)

    /** 把指定分支的事实装回当前状态，并使旧路径的物化缓存失效。 */
    fun restoreFlow(state: Map<StoredData, FlowFacts>) =
        StorageFlow.restoreFlow(state)

    /** 合并分支事实，例如只有仍可到达的分支都同意一个常量时才能继续用它。 */
    fun joinFlow(branches: List<Map<StoredData, FlowFacts>>): Map<StoredData, FlowFacts> =
        StorageFlow.joinFlow(branches)

    /** 复制事实并把对应控制流标成不可达，用于已经结束的路径。 */
    fun exitFlow(state: Map<StoredData, FlowFacts>) =
        StorageFlow.exitFlow(state)

    /** 准备循环入口。可能在后续迭代发生变化的运行时值先落地，再放宽值与存在性事实。 */
    fun widenLoop(entry: Map<StoredData, FlowFacts>): Map<StoredData, FlowFacts> =
        StorageFlow.widenLoop(entry)

    /** 用入口和回边求出稳定的循环头事实，再合并 break 和自然退出。 */
    fun finishLoop(entry: Map<StoredData, FlowFacts>, backEdges: List<Map<StoredData, FlowFacts>>,
                   breakExits: List<Map<StoredData, FlowFacts>>, maySkip: Boolean = true,
                   naturalExits: List<Map<StoredData, FlowFacts>>? = null): Map<StoredData, FlowFacts> =
        StorageFlow.finishLoop(entry, backEdges, breakExits, maySkip, naturalExits)

    /** 使变量读出的旧视图及其已物化布局失效，之后的读取会重新取得值。 */
    fun invalidateReads(values: Iterable<Var<*>>) =
        StorageFlow.invalidateReads(values)

    /** 生成读取运行时列表长度的命令。列表未初始化或无法在运行时表示时返回 null。 */
    fun iterationLength(value: Var<*>): MCInt? =
        StorageIteration.iterationLength(value)

    /** 检查工作列表的首元素是否存在。循环按实际元素停止。 */
    fun iterationHasElement(value: Var<*>): Var<*> =
        StorageIteration.iterationHasElement(value)

    /** 读取运行时工作列表的首元素。调用方先用 iterationHasElement 守卫，每轮重新读取。 */
    fun iterationHead(value: Var<*>): Var<*> =
        StorageIteration.iterationHead(value)

    /** 从遍历专用的工作列表移除首元素，下一轮读取原来的第二项。 */
    fun consumeIterationHead(value: Var<*>) =
        StorageIteration.consumeIterationHead(value)

    /** 读取指定索引的列表元素，按列表声明的元素类型解释结果。 */
    fun iterationElement(value: Var<*>, index: MCInt): Var<*> =
        StorageIteration.iterationElement(value, index)

    /** 把仅存在于编译期且内容完整的列表拆成元素，供编译期展开迭代。 */
    fun closedIterationElements(value: Var<*>): List<Var<*>>? =
        StorageIteration.closedIterationElements(value)

    /** 声明并分配返回槽。返回值的初始化由函数各返回路径提供。 */
    fun declareReturnSlot(value: Var<*>): StorageBinding =
        StorageFlow.declareReturnSlot(value)

    /** 合并各返回路径。只有合并后的返回槽确定已初始化，才登记可读取的返回值。 */
    fun finishReturns(value: Var<*>, exits: List<Map<StoredData, FlowFacts>>): Boolean =
        StorageFlow.finishReturns(value, exits)

    /** 检查该值已有可消费的有效载荷，用于区分已产生的值和仅分配的空槽。 */
    fun hasActualPayload(value: Var<*>): Boolean =
        StoragePayloads.hasActualPayload(value)

    /** 取得实际值类型的访问视图，供需要检查真实载荷的代码使用。 */
    fun actualView(value: Var<*>): Var<*> =
        StoragePayloads.actualView(value)

    /** 取出绑定保存的选择器表达式，包括创建时已捕获的参数。 */
    fun selectorProgram(binding: StorageBinding): top.mcfpp.lib.SelectorExpression? =
        StoragePayloads.selectorProgram(binding)

    /** 用当前帧的地址解析已捕获的实体目标及其参数。 */
    fun entityTarget(binding: StorageBinding): top.mcfpp.lib.EntityTarget? =
        StoragePayloads.entityTarget(binding)

    /** 在指定帧创建命名的值副本。sourceFrameOffset 描述源所在帧，targetFrame 决定副本放在哪一帧。 */
    fun capturePayload(type: MCFPPType, source: Var<*>, name: String,
                       sourceFrameOffset: Int = 0, targetFrame: Int = 0): Var<*>? =
        StoragePayloads.capturePayload(type, source, name, sourceFrameOffset, targetFrame)

    /** 按帧偏移重新解释同一个值的地址，保留原有存储绑定的身份。 */
    fun rebasePayload(value: Var<*>, frameOffset: Int): Var<*> =
        StoragePayloads.rebasePayload(value, frameOffset)

    /** 按操作符和操作数类型求值，必要时走运行时运算。 */
    fun binary(left: Var<*>, right: Var<*>, operation: String): Var<*> =
        StorageConversions.binary(left, right, operation)

    /** 按操作符和操作数类型求值，必要时走运行时运算。 */
    fun unary(value: Var<*>, operation: String): Var<*> =
        StorageConversions.unary(value, operation)

    /** 取得字面量类型的基础类型视图，使运算复用基础布局，同时保留原声明类型。 */
    fun primitiveView(value: Var<*>): Var<*> =
        StorageConversions.primitiveView(value)

    /** 用赋值规则检查值是否满足目标类型的约束。 */
    fun satisfiesContract(value: Var<*>, target: MCFPPType): Boolean =
        StorageConversions.satisfiesContract(value, target)

    /** 创建拥有完整常量事实的字面量。运行时布局在需要地址时分配。 */
    fun literal(type: MCFPPType, value: CompilerValue, name: String = TempPool.getVarIdentify(), types: Map<TypeId, MCFPPType> = emptyMap()): Var<*> =
        StorageLiterals.literal(type, value, name, types)

    /** 在已有的 Var 上登记字面量事实，返回同一个适配对象。 */
    fun <T : Var<*>> initializeLiteral(adapter: T, value: CompilerValue, types: Map<TypeId, MCFPPType> = emptyMap()): T =
        StorageLiterals.initializeLiteral(adapter, value, types)

    /** 读取该绑定保留的类型表，供还原载荷与引用描述使用。 */
    fun boundTypes(value: Var<*>): Map<TypeId, MCFPPType> =
        StorageLiterals.boundTypes(value)

    /** 从编译期类型值中取出它表示的 MCFPPType。 */
    fun resolveTypeValue(value: Var<*>): MCFPPType? =
        StorageLiterals.resolveTypeValue(value)

    /** 按当前元素值创建列表，捕获元素值供构造使用。 */
    fun listLiteral(type: MCFPPType, elements: List<Var<*>>, name: String = TempPool.getVarIdentify()): Var<*> =
        StorageLiterals.listLiteral(type, elements, name)

    /** 构造字典字面量，消费当前各字段的值并记录它们的类型信息。 */
    fun dictionaryLiteral(type: MCFPPType, elements: Map<String, Var<*>>, name: String = TempPool.getVarIdentify()): Var<*> =
        StorageLiterals.dictionaryLiteral(type, elements, name)

    /** 取得 range 已初始化的 int 左右端点。 */
    fun rangeIterationBounds(value: Var<*>): Pair<Var<*>, Var<*>>? =
        StorageIteration.rangeIterationBounds(value)

    /** 保证整数可从计分板读出。主布局已经是可用分数时直接复用，否则生成载入命令。 */
    fun intRegister(value: MCInt): StorageLayout.Scoreboard =
        StorageTempAllocation.intRegister(value)

    /** 登记后端已写入的分数作为整数结果。调用方负责生成写分数的命令。 */
    fun publishScore(value: MCInt, score: StorageLayout.Scoreboard): MCInt =
        StorageTempAllocation.publishScore(value, score)

    /** 登记后端命令写到已分配 NBT 地址的结果，使后续读取知道该位置已初始化。 */
    fun <T : Var<*>> publishNbt(value: T): T =
        StorageTempAllocation.publishNbt(value)

    /** 登记后端已写入的布尔分数，供后续条件分支读取。 */
    fun publishBoolean(value: ScoreBool, score: StorageLayout.Scoreboard): ScoreBool =
        StorageTempAllocation.publishBoolean(value, score)

    /** 取得布尔值的运行时分数。对尚未落地的条件，先生成求值命令。 */
    fun booleanRegister(value: ScoreBool): StorageLayout.Scoreboard =
        StorageTempAllocation.booleanRegister(value)

    /** 登记后端已产生的旧版浮点分数组件，组成一个可供表达式消费的值。 */
    fun publishLegacyFloat(value: MCFloat, components: List<StorageLayout.Scoreboard>): MCFloat =
        StorageTempAllocation.publishLegacyFloat(value, components)

    /** 取得旧版浮点布局所需的分数组件。 */
    fun legacyFloatRegisters(value: MCFloat): List<StorageLayout.Scoreboard>? =
        StorageTempAllocation.legacyFloatRegisters(value)

    /** 把声明的 Symbol 绑定到 Var，并建立对应的存储身份和初始事实。 */
    fun declare(value: Var<*>, symbol: Symbol): StorageBinding =
        StorageBindings.declare(value, symbol)

    /** 更新选择器时复用已捕获的操作数，只捕获新增参数。 */
    fun updateSelector(value: top.mcfpp.core.lang.entity.SelectorVar, selector: top.mcfpp.lib.EntitySelector = value.value) =
        StorageBindings.updateSelector(value, selector)

    /** 捕获构造实体目标的操作数。之后对原参数变量赋值，目标仍使用捕获值。 */
    fun updateEntityTarget(value: top.mcfpp.core.lang.entity.SelectorVar, target: top.mcfpp.lib.EntityTarget,
                           preserveOperands: Boolean = false) =
        StorageBindings.updateEntityTarget(value, target, preserveOperands)

    /** 冻结 readonly 参数的完整值，供独立的编译期声明使用。 */
    internal fun freezeReadonly(value: Var<*>, name: String): Var<*>? =
        StoragePayloads.freezeReadonly(value, name)

    /** 将运行时参数绑定到被调用方的入参槽，写入由调用方生成的参数传递命令完成。 */
    fun bindIncomingParameter(value: Var<*>): StorageBinding =
        StorageBindings.bindIncomingParameter(value)

    /** 为静态字段建立持久存储绑定，以便各函数访问同一份值。 */
    fun bindStaticField(value: Var<*>) =
        StorageBindings.bindStaticField(value)

    /** 为模板接收者分配运行时布局，用实际的初始化事实跟踪字段。 */
    internal fun initializeTemplateReceiver(value: DataTemplateObject) =
        StorageBindings.initializeTemplateReceiver(value)

    /** 把成员声明及其类型信息登记到对应的存储位置，供后续字段访问使用。 */
    internal fun registerMember(declaration: Var<*>, binding: StorageBinding, actualDeclaration: Boolean = false) =
        StorageBindings.registerMember(declaration, binding, actualDeclaration)

    /** 取得存储绑定。需要时分配运行时布局，实际写入由 materialize 或显式生成的命令完成。 */
    fun ensure(value: Var<*>): StorageBinding =
        StorageBindings.ensure(value)

    /** 根据已知值为子字段和元素补齐类型和值的事实。 */
    internal fun seedParts(data: StoredData, parent: Place, value: Var<*>) =
        StorageBindings.seedParts(data, parent, value)

    /** 按 Minecraft NBT 路径语法转义字段名。含点号的键会保留为一个字段。 */
    fun quotedKey(key: String) =
        StoragePathEncoding.quotedKey(key)

    /** 构造指定元素的访问视图，供后续读取或赋值。 */
    fun element(container: Var<*>, index: Var<*>, type: MCFPPType): Var<*> =
        StorageReads.element(container, index, type)

    /** 为原位置创建临时类型视图。赋给别的变量时使用普通值复制。 */
    fun view(source: Var<*>, target: MCFPPType, diagnose: Boolean = true): Var<*> =
        StorageConversions.view(source, target, diagnose)

    /** 用已有绑定构造指定类型与名称的 Var 访问视图。 */
    fun adapter(type: MCFPPType, name: String, binding: StorageBinding): Var<*> =
        StorageConversions.adapter(type, name, binding)

    /** 按联合类型公开的成员约束查找，即使编译器已知具体值属于哪个分支。 */
    fun unionMember(owner: Var<*>, key: String, accessModifier: top.mcfpp.model.Member.AccessModifier): MemberLookup<Var<*>> =
        StorageConversions.unionMember(owner, key, accessModifier)

    /** 只查询当前可证明的完整常量。运行时才确定、尚未初始化或无法证明的值返回 null。 */
    fun snapshot(value: Var<*>): CompilerValue? =
        StorageReads.snapshot(value)

    /** 检查该位置是否受运行时声明约束，从而应跳过编译期常量求值。 */
    internal fun runtimeOnly(binding: StorageBinding): Boolean =
        StorageReads.runtimeOnly(binding)

    /** 用完整常量载荷检查目标布局，包括声明类型已擦除的记录值。 */
    internal fun constantLayoutMatches(value: CompilerValue, target: MCFPPType): Boolean =
        StorageReads.constantLayoutMatches(value, target)

    /** 读取当前值并取得可用的表示。载入寄存器只更新物化状态，逻辑值及其写入版本保持原样。 */
    fun read(value: Var<*>): Var<*> =
        StorageReads.read(value)

    /** 把接收者调用产生的变更写回同一份载荷，同时保留变量声明的类型。 */
    fun writeReceiver(target: Var<*>, source: Var<*>, effect: Effect? = null) =
        StorageWrites.writeReceiver(target, source, effect)

    /** 生成对可选属性的存在性条件。present 决定检查存在还是缺失。 */
    internal fun presence(property: top.mcfpp.core.lang.PropertyVar, present: Boolean): Var<*> =
        (property.property.accessor as? top.mcfpp.core.lang.pool.PoolStateAccessor)?.presence(present)
            ?: StorageReads.presence(property, present)

    /** 根据当前控制流事实判断可选属性是否可直接读取。 */
    internal fun canReadOptional(property: top.mcfpp.core.lang.PropertyVar): Boolean =
        StorageReads.canReadOptional(property)

    /** 生成删除字段的操作，并更新该字段的存储状态与存在性事实。 */
    internal fun removeField(property: top.mcfpp.core.lang.PropertyVar) =
        StorageWrites.removeField(property)

    /** 构造器专用的字段初始化入口，直接写入固定字段的存储槽。 */
    internal fun initializeFixedField(target: Var<*>, source: Var<*>): Var<*> =
        StorageWrites.initializeFixedField(target, source)

    /** 执行变量赋值，检查写入约束并更新目标的值、布局和版本。 */
    fun write(target: Var<*>, source: Var<*>): Var<*> =
        StorageWrites.write(target, (source as? top.mcfpp.core.lang.pool.PoolStateValue)?.snapshot() ?: source)

    /** 根据函数的副作用检查调用可能写到的变量是否允许修改。 */
    internal fun checkCallWrites(name: String, effect: Effect, values: List<Var<*>>, receiver: Var<*>? = null): Boolean =
        StorageWrites.checkCallWrites(name, effect, values, receiver)

    /** 检查当前访问位置的写入约束，包括常量初始化与重赋值。 */
    fun canWrite(target: Var<*>): Boolean =
        StorageWrites.canWrite(target)

    /** 确保值已在分配的运行时地址产生，必要时发出初始化或写回命令。 */
    fun materialize(value: Var<*>) =
        StorageWrites.materialize(value)

    /** 保存求值当下的值。常量可直接复制，运行时值按需复制到独立位置。 */
    fun capture(value: Var<*>): Var<*> =
        StoragePayloads.capture(value)

    /** 允许整数运算在安全时直接使用现有寄存器，减少一次复制。 */
    internal fun capture(value: Var<*>, keepIntScore: Boolean): Var<*> =
        StoragePayloads.capture(value, keepIntScore)

    /**
     * 调用方生成运行时值复制后，将已初始化的布局、类型和有限的函数目标等事实
     * 记录到目标绑定。目标值仍视为运行时值。子地址按 [Place] 定位并换算到目标帧。
     */
    internal fun copyRuntimeEvidence(source: StorageBinding, target: StorageBinding, includeRoot: Boolean = true,
                                     preserveShape: Boolean = true) =
        StoragePayloads.copyRuntimeEvidence(source, target, includeRoot, preserveShape)

    /** 发布值之前解析其中所有可调用载荷的目标，包括嵌套容器里的函数值。 */
    fun bindFunctionTargets(value: Var<*>, resolver: FunctionTargetResolver) =
        StoragePayloads.bindFunctionTargets(value, resolver)

    /** 调用前保存的临时值，记录恢复所需的 NBT 暂存槽和原布局。 */
    data class Spill(val value: Var<*>, val path: NBTPath, val layout: StorageLayout)

    /** 调用前把还会用到的临时值存入调用者的 NBT 暂存槽，保护它们免于被被调用方覆盖。 */
    fun spill(values: Collection<Var<*>>): List<Spill> =
        StorageTempAllocation.spill(values)

    /** 从调用前分配的暂存槽恢复临时值及其物理布局。 */
    fun restore(spills: List<Spill>) =
        StorageTempAllocation.restore(spills)

    /** 改变绑定的相对帧地址，同时保持逻辑位置和存储所有者。 */
    internal fun inFrame(binding: StorageBinding, offset: Int): StorageBinding =
        StorageTempAllocation.inFrame(binding, offset)

    /** 以变量的存储所有者为基准，解析指定位置的 NBT 地址。 */
    fun address(value: Var<*>, location: Location): NBTPath =
        StorageTempAllocation.address(value, location)

    /** 进入被调用方帧后重新解释调用者的变量地址，继续共享同一份存储身份和写入版本。 */
    fun callerValue(value: Var<*>): Var<*> =
        StorageTempAllocation.callerValue(value)

    /** 从变量的 NBT 表示载入指定分数。有可用绑定时返回 true。 */
    fun restoreScore(value: Var<*>, player: String, objective: String): Boolean =
        StorageTempAllocation.restoreScore(value, player, objective)

    /** 保守地丢弃可能被外部写入改变的存储事实及缓存。 */
    fun barrier(values: Collection<Var<*>>) =
        StorageFlow.barrier(values)

    /** 计分项被外部写入后，使可能从该计分项读取的值和缓存布局失效。 */
    internal fun barrierAfterScoreSet(values: Collection<Var<*>>, objective: String) =
        StorageFlow.barrierAfterScoreSet(values, objective)

    /** 把调用或外部命令的写入影响映射到可见变量，按副作用范围更新存储事实。 */
    fun applyEffect(values: Collection<Var<*>>, effect: Effect) =
        StorageFlow.applyEffect(values, effect)

    /** 记录顺序执行的 setter 带来的确定初始化。具体值仍在运行时决定。 */
    internal fun applyDefiniteGlobalInitializations(values: Collection<Var<*>>, places: Set<Place>) =
        StorageFlow.applyDefiniteGlobalInitializations(values, places)

    /** 在外部命令访问之前，物化给定变量中需要且能够写到运行时的值。 */
    fun flush(values: Collection<Var<*>>) =
        StorageFlow.flush(values)

    /** 沿当前词法作用域及其父作用域收集可见变量，供副作用分析使用。 */
    fun visibleValues(scope: top.mcfpp.model.scope.IScope): List<Var<*>> =
        StorageFlow.visibleValues(scope)

    /** 收集可能被调用影响的全局变量，包括调用点词法作用域之外的对象字段。 */
    internal fun callGlobals(): List<Var<*>> =
        StorageFlow.callGlobals()

    /** 让可能被外部代码修改的全局变量重新从运行时取值。 */
    internal fun invalidateMutableGlobals(values: List<Var<*>>) =
        StorageFlow.invalidateMutableGlobals(values)

    /** 生成把源值写入指定 NBT 路径的命令。可编码的常量直接写标签，其余值从运行时地址复制。 */
    fun encodeTo(path: NBTPath, source: Var<*>) =
        StoragePathEncoding.encodeTo(path, (source as? top.mcfpp.core.lang.pool.PoolStateValue)?.snapshot() ?: source)

    /** 尝试把已知值编码成 NBT 标签。调用者可直接把返回标签写入生成的命令。 */
    fun constantEncoding(value: Var<*>): Tag<*>? =
        StoragePathEncoding.constantEncoding(value)

    internal fun constantEncoding(value: Var<*>, canonicalFloats: Boolean): Tag<*>? =
        StoragePathEncoding.constantEncoding(value, canonicalFloats)

    /** 根据实际产生的值和可证明的子元素布局，判断它能否用运行时数据表示。 */
    fun hasRuntimeRepresentation(value: Var<*>): Boolean =
        StoragePathEncoding.hasRuntimeRepresentation(value)

    /** 检查集合里各元素的类型能否用当前目标支持的 NBT 格式编码。 */
    internal fun collectionEncodingSupported(value: Var<*>): Boolean =
        StoragePathEncoding.collectionEncodingSupported(value)

    /** 取得该值实际载荷对应的 NBT 标签类型。 */
    internal fun sourceEncoding(value: Var<*>): Class<out Tag<*>>? =
        StoragePathEncoding.sourceEncoding(value)

    /** 取得给定语言类型预期的 NBT 标签类型。 */
    internal fun encoding(type: MCFPPType): Class<out Tag<*>>? =
        StoragePathEncoding.encoding(type)

    /** 报告当前目标无法编码该列表的诊断。 */
    internal fun reportListEncoding() =
        StoragePathEncoding.reportListEncoding()

    /** 选择把分数写入 NBT 时使用的数值标签类型。 */
    internal fun scoreTag(type: TypeId?): String =
        StoragePathEncoding.scoreTag(type)

    /** 构造按需执行的写回操作，把指定分数写到 NBT 路径。 */
    internal fun scoreWriter(path: NBTPath, player: String, objective: String, tag: String): () -> Unit =
        StoragePathEncoding.scoreWriter(path, player, objective, tag)

    /** 把编译器已知的完整值转换成 NBT 标签。 */
    internal fun snapshotTag(value: CompilerValue, type: TypeId? = null, types: Map<TypeId, MCFPPType> = emptyMap()): Tag<*>? =
        StoragePathEncoding.snapshotTag(value, type, types)

    /** 根据存储绑定里的事实取出实际的值类型，供运行时编码和转换使用。 */
    fun actualType(value: Var<*>): MCFPPType =
        StorageConversions.actualType(value)

    /** 把保存的编译期值恢复成指定类型的 Var，类型或布局无法匹配时返回 null。 */
    internal fun restore(type: MCFPPType, snapshot: CompilerValue, name: String,
                        types: Map<TypeId, MCFPPType> = emptyMap()): Var<*>? =
        StorageConversions.restore(type, snapshot, name, types)
}
