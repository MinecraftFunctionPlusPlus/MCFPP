package top.mcfpp.analysis

import top.mcfpp.lib.stackFrameDepth
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.context.ContextBorrowPayload
import top.mcfpp.core.lang.context.ContextBorrowing
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.lib.NBTPath
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool
import top.mcfpp.analysis.StorageConversions.error
import top.mcfpp.analysis.StorageLiterals.boundTypes
import top.mcfpp.analysis.StorageLiterals.seedSnapshot
import top.mcfpp.analysis.StoragePathEncoding.emit
import top.mcfpp.analysis.StoragePathEncoding.isLocalRoot
import top.mcfpp.analysis.StoragePathEncoding.runtimeSnapshot
import top.mcfpp.analysis.StoragePathEncoding.scoreTag
import top.mcfpp.analysis.StoragePathEncoding.scoreWriter
import top.mcfpp.analysis.StoragePathEncoding.snapshotTag
import top.mcfpp.analysis.StoragePathEncoding.writeLiteral
import top.mcfpp.analysis.StoragePayloads.selectorProgram
import top.mcfpp.analysis.StorageReads.constantFor
import top.mcfpp.analysis.StorageReads.snapshot

/** 建立逻辑变量到存储所有者的绑定，跟踪声明、字段和帧中的运行时地址。 */
internal object StorageBindings {
    /** 创建声明自己的存储身份，并继承已有字面量或借用的初始事实。 */
    fun declare(value: Var<*>, symbol: Symbol): StorageBinding {
        val previous = value.storageBinding
        check(previous == null || value.symbol?.isLiteral == true) { "Declaration already has storage" }
        val initializer = previous?.let { constantFor(value.type, it) }
        val borrow = if (previous == null) ContextBorrowPayload.direct(value) else ContextBorrowing.payload(previous)
        value.symbol = symbol
        val place = Place(symbol.id)
        val data = StoredData(place, value.nbtPath.clone(), layout = if (borrow == null) StorageLayout.Constant else StorageLayout.CompilerOnly,
            contextScope = symbol.contextScope)
        data.types[value.type.typeId] = value.type
        data.declarations[place] = symbol
        previous?.data?.types?.let(data.types::putAll)
        data.facts.initialize(place, ValueFacts(TypeKnowledge.Exact(value.type.typeId),
            borrow?.let(ValueKnowledge::Borrow) ?: initializer?.let(ValueKnowledge::Constant) ?: ValueKnowledge.Unknown,
            if (initializer == null && borrow == null) ValueState.UNINITIALIZED else ValueState.INITIALIZED,
            reference = previous?.data?.facts?.read(previous.place)?.reference))
        initializer?.let { seedSnapshot(data, place, it) }
        EffectAnalysis.declared(place)
        return StorageBinding(data, place, data.path).also { value.storageBinding = it }
    }

    /** 更新选择器表达式时保留先前已捕获的参数。 */
    fun updateSelector(value: top.mcfpp.core.lang.entity.SelectorVar, selector: top.mcfpp.lib.EntitySelector = value.value) {
        updateEntityTarget(value, top.mcfpp.lib.EntityTarget.Selector(selector), preserveOperands = true)
    }

    /** 捕获目标参数，并把可在当前布局求值的实体表达式登记为变量的新值。 */
    fun updateEntityTarget(value: top.mcfpp.core.lang.entity.SelectorVar, target: top.mcfpp.lib.EntityTarget,
                           preserveOperands: Boolean = false) {
        val binding = ensure(value)
        val expression = (top.mcfpp.lib.SelectorExpression.capture(target, binding.data,
                if (preserveOperands) selectorProgram(binding) else null,
                binding.path.stackFrameDepth)) ?: run {
            LogProcessor.error("Entity target operands cannot be captured in the current storage layout")
            value.isError = true
            return
        }
        binding.data.types[value.type.typeId] = value.type
        binding.data.write(binding.place, ValueFacts(TypeKnowledge.Exact(value.type.typeId),
            ValueKnowledge.Program(expression)))
        EffectAnalysis.recordWrite(binding.place, contents = true)
        value.storageReadVersion = null
    }

    val erasedTypes get() = setOf(MCFPPBaseType.Any, MCFPPBaseType.Object)

    /** 将参数绑定到调用方写入的槽，按其声明类型建立初始的可读布局。 */
    fun bindIncomingParameter(value: Var<*>): StorageBinding {
        val binding = value.storageBinding ?: bindStoredValue(value)
        if (value.symbol?.readonly == true) return binding
        binding.data.types[value.type.typeId] = value.type
        // 每次调用的实参可以不同，清除这份绑定原有的子字段事实，再用入参约束重建。
        fun readableLayout(type: MCFPPType): TypeId? = RuntimeObjectLayouts.identity(binding.data.types[type.typeId] ?: type)
        binding.data.facts.forgetDescendants(binding.place)
        binding.data.facts.refine(binding.place, ValueFacts(if (value.type in erasedTypes) TypeKnowledge.Unknown
            else TypeKnowledge.Exact(value.type.typeId), ValueKnowledge.Unknown, ValueState.INITIALIZED,
            readableLayout = readableLayout(value.type)))
        fun fields(type: MCFPPType, parent: StorageBinding, seen: Set<TypeId> = emptySet()) {
            if (type !is MCFPPDataTemplateType) return
            if (type.typeId in seen) return
            for (field in type.instanceFields) {
                val child = parent.field(field.identifier)
                registerMember(field, child)
                binding.data.facts.refine(child.place, ValueFacts(if (field.type in erasedTypes) TypeKnowledge.Unknown
                    else TypeKnowledge.Exact(field.type.typeId), ValueKnowledge.Unknown, ValueState.INITIALIZED,
                    readableLayout = readableLayout(field.type)))
                fields(field.type, child, seen + type.typeId)
            }
        }
        fields(value.type, binding)
        return binding
    }

    /** 将根绑定定位到静态字段的所有者地址，保留适用的分数布局和延迟写入操作。 */
    fun bindStaticField(value: Var<*>) {
        val ownerPath = value.nbtPath.clone()
        val binding = ensure(value)
        if (binding.place != binding.data.root || binding.path == ownerPath) return
        val data = binding.data
        val layout = when {
            !value.type.hasRuntimeRepresentation -> StorageLayout.CompilerOnly
            data.layout is StorageLayout.Scoreboard -> data.layout
            else -> StorageLayout.Nbt(ownerPath.source.toString(), ownerPath.toCommandPart().toString())
        }
        val writer = if (layout is StorageLayout.Scoreboard)
            scoreWriter(ownerPath, layout.player, layout.objective, scoreTag(value.type.typeId))
        else (data.facts.read(data.root)?.value as? ValueKnowledge.Constant)?.value?.let { snapshotTag(it, types = data.types) }
            ?.let(NbtEncoding::snbt)?.let { encoded ->
                { emit(Command.buildAll("data modify", ownerPath, "set value", encoded)) }
            }?.takeIf { layout != StorageLayout.CompilerOnly }
        data.relocate(ownerPath, layout, writer)
        value.storageReadVersion = null
    }

    /** 使用已有的运行时地址建立绑定，必要时为入参计算默认栈帧路径。 */
    private fun bindStoredValue(value: Var<*>): StorageBinding {
        value.storageBinding?.let { return it }
        value.bindDeclaration()
        value.storageBinding?.let { return it }
        if (value.nbtPath.pathList.isEmpty()) value.nbtPath = NBTPath.getNormalStackPath(value)
        val incomingPath = value.nbtPath.clone()
        val binding = declare(value, value.symbol!!)
        if (value.type.hasRuntimeRepresentation) binding.data.allocate(incomingPath,
            StorageLayout.Nbt(incomingPath.source.toString(), incomingPath.toCommandPart().toString()), null)
        else binding.data.retainCompilerValue()
        return binding
    }

    /** 创建模板接收者的根槽，并把构造器尚未赋值的字段登记为未初始化。 */
    internal fun initializeTemplateReceiver(value: DataTemplateObject) {
        val binding = ensure(value)
        if (value.type.hasRuntimeRepresentation || (value.type as? MCFPPDataTemplateType)?.instanceFields?.any { it.type.hasRuntimeRepresentation } == true)
            emit(Commands.dataSetValue(binding.path, CompoundTag()))
        binding.data.write(binding.place, ValueFacts(TypeKnowledge.Exact(value.type.typeId), ValueKnowledge.Unknown))
        binding.data.facts.forgetDescendants(binding.place)
        for (field in (value.type as MCFPPDataTemplateType).instanceFields) {
            val child = binding.field(field.identifier)
            registerMember(field, child)
            binding.data.facts.refine(child.place, ValueFacts(TypeKnowledge.Exact(field.type.typeId),
                ValueKnowledge.Unknown, ValueState.UNINITIALIZED))
        }
    }

    /** 登记字段类型与布局。actualDeclaration 表示调用方正在登记实际的成员声明。 */
    internal fun registerMember(declaration: Var<*>, binding: StorageBinding, actualDeclaration: Boolean = false) {
        binding.data.types.putIfAbsent(declaration.type.typeId, declaration.type)
        val viewRoot = binding.view?.takeIf { it.place != binding.place }?.place
        val rootKnowledge = viewRoot?.let { binding.data.facts.read(it)?.type }
        val unprovenView = rootKnowledge == TypeKnowledge.Unknown || rootKnowledge is TypeKnowledge.Candidates ||
            rootKnowledge is TypeKnowledge.Exact && rootKnowledge.type in erasedTypes.map { it.typeId }
        // 擦除类型上的视图可以提供字段类型，但要有确切的根类型才能登记成员声明及其可写性。
        if (actualDeclaration || !unprovenView) {
            binding.data.declarations.putIfAbsent(binding.place, Symbol(binding.place.root, declaration.identifier,
                declaration.type.typeId, mutable = !declaration.isConst, readonly = declaration.symbol?.readonly == true))
            if (declaration.isConst) binding.data.declarations[binding.place]?.let {
                binding.data.declarations[binding.place] = it.copy(mutable = false)
            }
        }
        val actual = (binding.data.facts.read(binding.place)?.type as? TypeKnowledge.Exact)?.type
            ?.let(binding.data.types::get)
        if (binding.data.layout == StorageLayout.CompilerOnly && declaration.type.hasRuntimeRepresentation &&
            actual?.hasRuntimeRepresentation != false)
            binding.data.registerLayout(binding.place, StorageLayout.Nbt(binding.path.source.toString(), binding.path.toCommandPart().toString()), replace = false)
    }

    /** 取得变量的地址绑定，必要时为原来仅以常量表示的值预留运行时槽。 */
    fun ensure(value: Var<*>): StorageBinding {
        if (value is top.mcfpp.core.lang.bool.RuntimePredicate) return ensure(value.materializePredicate())
        value.storageBinding?.let { existing ->
            if (existing.data.layout != StorageLayout.Constant) return existing
            val data = existing.data
            val rootFact = data.facts.read(data.root)
            val rootValue = (rootFact?.value as? ValueKnowledge.Constant)?.value
            // 编译期专用值保留原载荷和事实，后续分析仍通过同一个绑定查询它。
            if (!value.type.hasRuntimeRepresentation || rootValue != null && !runtimeSnapshot(rootValue, data.types)) {
                data.retainCompilerValue()
                data.path = NBTPath.stack.intIndex(0).fieldIndex(value.symbol?.name ?: value.identifier)
                return existing
            }
            val rootName = value.symbol?.name ?: value.identifier
            val rootPath = NBTPath.stack.intIndex(0).fieldIndex(rootName)
            val frozen = rootValue?.let { snapshotTag(it, types = data.types) }
                ?.let(NbtEncoding::snbt)
            val localLiteral = isLocalRoot(value, existing) &&
                (value.type !is MCFPPReferenceType || rootFact?.reference?.staticDescriptor?.complete == true)
            // 此处只登记地址和延迟写入操作。需要 NBT 内容时由物化流程调用 writer。
            val writer: (() -> Unit)? = frozen?.let { encoded ->
                { writeLiteral(rootPath, encoded, localLiteral) }
            }
            data.allocate(rootPath, StorageLayout.Nbt(rootPath.source.toString(), rootPath.toCommandPart().toString()), writer)
            // 根地址变化后，从新的根重建字段或元素路径，Place 仍标识原来的逻辑位置。
            var path = rootPath
            for (segment in existing.place.path) path = when (segment) {
                is PathSegment.Field -> path.fieldIndex(segment.name)
                is PathSegment.Index -> path.intIndex(segment.index)
                PathSegment.UnknownIndex -> return error(value.type, "A dynamic access requires its captured location").storageBinding ?: existing
            }
            return existing.copy(path = path).also { value.storageBinding = it; value.nbtPath = path.clone() }
        }
        if (value.identifier.isEmpty()) value.identifier = TempPool.getVarIdentify()
        val symbol = value.symbol ?: Symbol(SymbolId.fresh(), value.identifier, value.type.typeId, mutable = true)
        declare(value, symbol)
        return ensure(value)
    }

    /** 从可证明的常量值补齐子字段和元素的事实。 */
    internal fun seedParts(data: StoredData, parent: Place, value: Var<*>) {
        data.types[value.type.typeId] = value.type
        data.types.putAll(boundTypes(value))
        snapshot(value)?.let { seedSnapshot(data, parent, it) }
    }
}
