package top.mcfpp.backend

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.Project
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.ReferenceCommands
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.core.lang.ref.*
import top.mcfpp.lib.NBTPath
import top.mcfpp.lib.StorageSource
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NoStackFunction
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.*
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.util.TempPool

/** Serializable recipes contain command shapes and type declarations, never operand locations. */
/**
 * 生成读写 helper 所需的结构信息，可以随库导出。
 * kind、shape 和 pathShape 决定命令形式。每次访问的具体操作数由请求提供。
 */
data class ReferenceHelperRecipe(
    val namespace: String,
    val identifier: String,
    val kind: ReferenceKind,
    val shape: ReferenceTargetShape?,
    val singleRead: Boolean,
    val operandTypes: Map<TypeId, MCFPPType>,
    val pathShape: List<ReferencePathShape> = emptyList()
) {
    val writeId: String get() = "$namespace:${identifier}_write"
    val readId: String? get() = if (singleRead) "$namespace:${identifier}_read" else null
    internal val removeId: String? get() = if (kind in nbtKinds) "${writeId}_remove" else null
    /** 保留原有 write 字段，由它派生的 helper 也适用于从旧库配方恢复的引用。 */
    internal val scoreHoldersId: String? get() =
        if (kind == ReferenceKind.SCORE_HOLDER || kind == ReferenceKind.SCORE_ENTITY) "${writeId}_score_holders" else null
    internal val scoreEntityHolderId: String? get() = if (kind == ReferenceKind.SCORE_ENTITY &&
        shape != ReferenceTargetShape.PlayerName && shape != ReferenceTargetShape.UUIDText) "${writeId}_score_holder" else null
    internal val functionIds: List<String> get() = listOfNotNull(writeId, readId, removeId, scoreHoldersId, scoreEntityHolderId)

    private companion object {
        val nbtKinds = setOf(ReferenceKind.NBT_STORAGE, ReferenceKind.NBT_ENTITY, ReferenceKind.NBT_BLOCK)
    }
}

/**
 * 生成动态引用访问所需的 datapack 函数，并管理每次编译中已注册的定义。
 * 调用方通过共享请求提供地址与输入，helper 写回读取值和成功标志。
 * 请求在进入用户函数或回调前完成并清理。
 */
object ReferenceAccessHelpers {
    /** 运行时请求的根位置，库内的 helper 和调用方使用相同地址。 */
    val request: NBTPath get() = NBTPath(StorageSource("mcfpp:system")).memberIndex("reference_access")
    /** 当前编译会话拥有的生成配方与函数。 */
    internal class State {
        val registered = linkedMapOf<String, ReferenceHelperRecipe>()
        val generatedFunctions = linkedMapOf<String, Function>()
    }

    private val state get() = CompilationSession.currentState.referenceHelpers
    private val registered get() = state.registered
    private val generatedFunctions get() = state.generatedFunctions

    /** 返回可从该命名空间导出的配方。绑定本地执行者的配方随作用域使用。 */
    fun recipes(namespace: String): List<ReferenceHelperRecipe> = registered.values.filter {
        it.namespace == namespace && !it.shape.isScoped()
    }
    /** 把已生成的 helper ID 转成数据包中的相对路径。 */
    fun helperFunctionPaths(): Set<String> = generatedFunctions.keys.mapTo(hashSetOf()) { id ->
        "${id.substringBefore(':')}/function/${id.substringAfter(':')}.mcfunction"
    }
    /** 清空当前会话的配方与生成记录。 */
    fun reset() { registered.clear(); generatedFunctions.clear() }

    /** 在安装任何条目之前校验整批库配方。 */
    fun validateRecipes(recipes: Collection<ReferenceHelperRecipe>) = validateRecipes(recipes, libraryInput = true)

    /** 检查类型身份、批次内外的重名冲突和库引用的作用域约束。 */
    private fun validateRecipes(recipes: Collection<ReferenceHelperRecipe>, libraryInput: Boolean) {
        val incoming = linkedMapOf<String, ReferenceHelperRecipe>()
        for (recipe in recipes) {
            require(recipe.namespace.isNotEmpty() && recipe.identifier.isNotEmpty()) { "Reference helper requires a namespace and identifier" }
            if (libraryInput) require(!recipe.shape.isScoped()) { "Scoped reference helpers cannot be restored from a library" }
            require(recipe.operandTypes.all { (id, type) -> id == type.typeId }) { "Reference helper contains a stale operand type identity" }
            val previous = incoming.putIfAbsent(recipe.writeId, recipe) ?: registered[recipe.writeId]
            require(previous == null || previous == recipe) { "Conflicting reference helper recipe ${recipe.writeId}" }
            val scope = GlobalScope.getUnsolvedImportNamespace(recipe.namespace)?.scope
            for (id in recipe.functionIds) {
                val existing = scope?.functions?.get(id.substringAfter(':')).orEmpty()
                require(existing.all { it === generatedFunctions[id] }) { "Reference helper target conflicts with an existing declaration: $id" }
            }
        }
    }

    /** 注册库中的配方，并为尚未生成的条目创建函数。 */
    fun restoreRecipes(recipes: Collection<ReferenceHelperRecipe>) {
        validateRecipes(recipes)
        for (recipe in recipes) {
            require(!recipe.shape.isScoped()) { "Scoped reference helpers cannot be restored from a library" }
            val previous = registered.putIfAbsent(recipe.writeId, recipe)
            require(previous == null || previous == recipe) { "Conflicting reference helper recipe ${recipe.writeId}" }
            if (previous == null || !generated(recipe)) generate(recipe)
        }
    }

    /** 安装库 helper。返回的句柄关闭时只移除本次安装新增的配方、函数和宏。 */
    fun installRecipes(recipes: Collection<ReferenceHelperRecipe>): AutoCloseable {
        val incoming = recipes.toList()
        validateRecipes(incoming)
        val beforeRecipes = registered.toMap()
        val beforeFunctions = generatedFunctions.toMap()
        val beforeMacros = Project.macroFunction.toMap()
        // 复用既有 helper 前要求定义完整，这样安装和回滚都能保留原函数的对象身份。
        incoming.flatMap { it.functionIds }.forEach { id ->
            beforeFunctions[id]?.let { previous ->
                check(previous.bodyCompiled && GlobalScope.getUnsolvedImportNamespace(previous.namespace)
                    ?.scope?.functions?.get(previous.identifier).orEmpty().any { it === previous }) {
                    "Reference helper is incomplete: $id"
                }
            }
        }
        val ownedRecipes = linkedMapOf<String, ReferenceHelperRecipe>()
        val ownedFunctions = linkedMapOf<String, Function>()
        val ownedMacros = linkedMapOf<String, String>()
        fun collect() {
            registered.forEach { (id, value) -> if (id !in beforeRecipes) ownedRecipes[id] = value }
            generatedFunctions.forEach { (id, value) -> if (id !in beforeFunctions) ownedFunctions[id] = value }
            Project.macroFunction.forEach { (id, value) -> if (id !in beforeMacros) ownedMacros[id] = value }
        }
        fun release() {
            // 按对象身份验证所有权，避免清理时移除后来登记到同名位置的函数。
            ownedFunctions.forEach { (id, function) ->
                if (generatedFunctions[id] === function) generatedFunctions.remove(id)
                val scope = GlobalScope.getUnsolvedImportNamespace(function.namespace)?.scope
                val overloads = scope?.functions?.get(function.identifier)
                if (scope != null && overloads != null) {
                    overloads.removeAll { it === function }
                    if (overloads.isEmpty() && scope.functions[function.identifier] === overloads)
                        scope.functions.remove(function.identifier)
                }
            }
            ownedRecipes.forEach { (id, recipe) -> if (registered[id] === recipe) registered.remove(id) }
            ownedMacros.forEach { (id, body) -> if (Project.macroFunction[id] === body) Project.macroFunction.remove(id) }
            ownedFunctions.clear(); ownedRecipes.clear(); ownedMacros.clear()
        }
        try {
            restoreRecipes(incoming)
            collect()
        } catch (failure: Throwable) {
            collect()
            release()
            throw failure
        }
        return object : AutoCloseable {
            private var open = true
            override fun close() { if (open) { open = false; release() } }
        }
    }

    /** 安装并返回负责释放这批条目的句柄。 */
    fun installOwned(recipes: Collection<ReferenceHelperRecipe>): AutoCloseable = installRecipes(recipes)

    /** 查找或创建适合该地址形状的配方，然后保证所需函数已生成。 */
    fun register(kind: ReferenceKind, shape: ReferenceTargetShape?, singleRead: Boolean,
                 types: Map<TypeId, MCFPPType>, pathShape: List<ReferencePathShape> = emptyList()): ReferenceHelperRecipe {
        val namespace = Function.currFunction.namespace
        // 同一个形状可以处理不同的持有者、坐标和索引，其实际值随请求传入。
        registered.values.firstOrNull { it.namespace == namespace && it.kind == kind && it.shape == shape && it.singleRead == singleRead && it.pathShape == pathShape }
            ?.let {
                if (!generated(it)) generate(it)
                return it
            }
        var identifier: String
        do {
            identifier = TempPool.getFunctionIdentify("reference_access")
        } while (registered.containsKey("$namespace:${identifier}_write") ||
            GlobalScope.getUnsolvedImportNamespace(namespace)?.scope?.functions?.containsKey(identifier + "_write") == true)
        val recipe = ReferenceHelperRecipe(namespace, identifier, kind, shape,
            singleRead, LinkedHashMap(types), pathShape.toList())
        validateRecipes(listOf(recipe), libraryInput = false)
        registered[recipe.writeId] = recipe
        generate(recipe)
        return recipe
    }

    /** 确认该配方的每个已编译函数仍登记在对应命名空间。 */
    private fun generated(recipe: ReferenceHelperRecipe): Boolean = recipe.functionIds.all { id ->
        val function = generatedFunctions[id]
        function != null && function.bodyCompiled && GlobalScope.getUnsolvedImportNamespace(recipe.namespace)
            ?.scope?.functions?.get(id.substringAfter(':')).orEmpty().any { it === function }
    }

    /** 按地址类别生成写入口。NBT 地址有删除入口，确定至多一个目标的地址有读入口。 */
    private fun generate(recipe: ReferenceHelperRecipe) {
        fun helper(suffix: String, body: (ReferenceVar, ReferenceDescriptor) -> Unit) {
            val id = "${recipe.namespace}:${recipe.identifier}$suffix"
            generatedFunctions[id]?.let { previous ->
                if (previous.bodyCompiled && GlobalScope.getUnsolvedImportNamespace(recipe.namespace)
                        ?.scope?.functions?.get(recipe.identifier + suffix).orEmpty().any { it === previous }) return
            }
            val function = NoStackFunction(recipe.identifier + suffix, Function.nullFunction).apply {
                namespace = recipe.namespace
                returnType = MCFPPPrivateType.Void
                actualCallBody = true
            }
            check((GlobalScope.getUnsolvedImportNamespace(recipe.namespace) ?: GlobalScope.getOrCreateNamespace(recipe.namespace))
                .scope.addFunction(function, false)) { "Reference helper publication failed: ${function.namespaceID}" }
            generatedFunctions[id] = function
            function.runInFunction {
                val type = if (recipe.kind == ReferenceKind.SCORE_HOLDER || recipe.kind == ReferenceKind.SCORE_ENTITY)
                    MCFPPScoreRefType else MCFPPNBTRefType(MCFPPNBTType.NBT)
                // 这个适配器指向调用方填好的请求字段。宏参数从当前请求读取。
                val reference = type.buildUnConcrete("reference_operand").apply { nbtPath = request.memberIndex("reference") }
                StorageAccess.publishNbt(reference)
                StorageAccess.ensure(reference).data.types.putAll(recipe.operandTypes)
                body(reference, ReferenceDescriptor(recipe.kind, CompilerValue.Record(emptyMap()), recipe.shape, recipe.pathShape))
                function.bodyCompiled = true
            }
        }
        helper("_write") { reference, descriptor ->
            emit(reference, descriptor) { target ->
                val input = request.memberIndex("input")
                if (reference.referenceType == MCFPPScoreRefType) ReferenceCommands.writeScoreFromNbt(reference, input, target)
                else ReferenceCommands.writeNbt(reference, recipe.kind, input, target,
                    multiple = recipe.kind == ReferenceKind.NBT_ENTITY && !recipe.singleRead, pathShape = recipe.pathShape)
            }
        }
        if (recipe.removeId != null) helper("_write_remove") { reference, descriptor ->
            emit(reference, descriptor) { target ->
                ReferenceCommands.remove(reference, recipe.kind, target,
                    multiple = recipe.kind == ReferenceKind.NBT_ENTITY && !recipe.singleRead, pathShape = recipe.pathShape)
            }
        }
        if (recipe.singleRead) helper("_read") { reference, descriptor ->
            // 两种引用都按库的请求格式返回成功标志与值。调用方决定最终结果布局。
            val success = Command("execute store success").build(request.memberIndex("success").toCommandPart()).build("byte 1 run")
            emit(reference, descriptor) { target ->
                val value = request.memberIndex("value")
                if (reference.referenceType == MCFPPScoreRefType)
                    ReferenceCommands.readScore(reference, value.toCommandPart().build("int 1"), success.clone(), target)
                else ReferenceCommands.readNbt(reference, recipe.kind, value, success.clone(), target, recipe.pathShape)
            }
        }
        val holders = request.memberIndex("scoreHolders")
        if (recipe.scoreEntityHolderId != null) helper("_write_score_holder") { _, _ ->
            ScoreOperationCommands.captureEntity(holders, request.memberIndex("scoreUuid"))
        }
        if (recipe.scoreHoldersId != null) helper("_write_score_holders") { reference, descriptor ->
            Function.addCommand(Commands.dataSetValue(holders, ListTag()))
            val capture = recipe.scoreEntityHolderId
            if (capture == null) {
                val payload = ReferenceValues.payload(reference)
                val holder = if (recipe.kind == ReferenceKind.SCORE_HOLDER) payload.memberIndex("holder")
                    else payload.memberIndex("target").memberIndex("operand")
                Function.addCommand(Command("data modify").build(holders.toCommandPart()).build("append from").build(holder.toCommandPart()))
            } else emit(reference, descriptor) { target ->
                Command("execute as").build(requireNotNull(target)).build("run function $capture")
            }
        }
    }

    /** 从请求解析可用于命令的实体目标，并发出操作及所需的宏。 */
    private fun emit(reference: ReferenceVar, descriptor: ReferenceDescriptor, operation: (Command?) -> Command) {
        val command = when (descriptor.targetShape) {
            null -> operation(null)
            ReferenceTargetShape.BoundExecutor -> operation(ReferenceValues.field(reference, "resolvedTarget", MCFPPBaseType.String).toCommandPart())
            ReferenceTargetShape.BoundPosition -> operation(Command("~ ~ ~"))
            ReferenceTargetShape.UUIDValue -> UUIDOrigin.access(ReferenceValues.uuidValuePath(reference), operation)
            else -> operation(requireNotNull(ReferenceValues.entityTarget(reference, descriptor)).toCommandPart())
        }
        Function.addCommands(command.buildMacroFunction())
    }
}
