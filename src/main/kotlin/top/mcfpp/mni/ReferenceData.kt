package top.mcfpp.mni

import top.mcfpp.api.resources.MinecraftNames
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.annotations.MNIFunction
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.FunctionValue
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.entity.EntityTargetAccess
import top.mcfpp.core.lang.ref.*
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor

/** Implements Minecraft address creation and writes through ScoreRef and NBTRef values. */
/** 注册引用类型的 MNI 成员与构造函数，并把编译工作交给地址构造器或读写入口。 */
object ReferenceData {
    private const val NBT_RECEIVER = "NBTRef<E>"
    private const val VIEW_RECEIVER = "NBTView<E>"
    private const val SCORE_RECEIVER = "ScoreRef"
    private val addressMutations = setOf("set", "setScore", "copyFrom", "remove")
    private val readers = setOf("tryReadNbt", "tryReadScore")
    private val nativeMembers by lazy {
        (NativeSignatureValidator.methods(ReferenceData::class.java) +
            NativeSignatureValidator.methods(ScoreReferenceData::class.java))
            .groupBy { it.getAnnotation(MNIFunction::class.java)?.caller }
    }

    /** 供前端识别会修改 Minecraft 地址目标的原生成员。 */
    internal fun mutatesAddress(method: java.lang.reflect.Method): Boolean =
        (method.declaringClass == ReferenceData::class.java && method.name in addressMutations) ||
            method.declaringClass == ScoreReferenceData::class.java

    /** 根据原生方法身份识别引用读取，避免把普通同名方法当成 tryRead。 */
    internal fun isReader(method: java.lang.reflect.Method): Boolean =
        method.declaringClass == ReferenceData::class.java && method.name in readers

    /** 从正常的类型成员查找结果中取出读入口，供内联 lambda 和 IR 使用。 */
    internal fun reader(type: MCFPPType, identifier: String): NativeFunction? =
        (type as? MCFPPReferenceType)?.instanceData?.scope?.getFunctionCandidates(identifier)
            ?.filterIsInstance<NativeFunction>()?.singleOrNull { isReader(it.javaMethod) }

    /** 绑定引用类型的 MNI 成员，把 NBTRef 的 E 替换成实际目标值类型。 */
    fun members(type: MCFPPReferenceType): CompoundData = CompoundData(type.typeName, "mcfpp.lang").apply {
        commonType = type
        when (type) {
            is MCFPPNBTViewType -> injectNativeMembers(nativeMembers.getValue(VIEW_RECEIVER), mapOf("E" to type.valueType))
            is MCFPPNBTRefType -> injectNativeMembers(nativeMembers.getValue(NBT_RECEIVER), mapOf("E" to type.valueType))
            MCFPPScoreRefType -> injectNativeMembers(nativeMembers.getValue(SCORE_RECEIVER))
            MCFPPBlockRefType -> Unit
        }
    }

    @JvmStatic
    @MNIFunction(identifier = "path", caller = NBT_RECEIVER, genericType = ["E", "U"], readOnlyParams = ["type"],
        normalParams = ["string"], parameterNames = ["path"], returnType = "NBTRef<U>")
    fun referencePath(context: NativeCallContext) = project(context, true)

    @JvmStatic
    @MNIFunction(identifier = "path", caller = VIEW_RECEIVER, genericType = ["E", "U"], readOnlyParams = ["type"],
        normalParams = ["string"], parameterNames = ["path"], returnType = "NBTRef<U>")
    fun viewPath(context: NativeCallContext) = project(context, true)

    @JvmStatic
    @MNIFunction(identifier = "view", caller = NBT_RECEIVER, genericType = ["E", "S"], readOnlyParams = ["type"],
        returnType = "NBTView<S>")
    fun referenceView(context: NativeCallContext) = project(context, false)

    @JvmStatic
    @MNIFunction(identifier = "view", caller = VIEW_RECEIVER, genericType = ["E", "S"], readOnlyParams = ["type"],
        returnType = "NBTView<S>")
    fun selectView(context: NativeCallContext) = project(context, false)

    private fun project(context: NativeCallContext, path: Boolean) = context.withAdapters { receiver, args ->
        val type = StorageAccess.resolveTypeValue(args.first())
        if (type == null) LogProcessor.error("NBT address projection requires an explicit type")
        else {
            val result = if (path) NbtAddressProjection.path(receiver, type, args.last())
                else NbtAddressProjection.view(receiver, type)
            if (result is ReferenceVar) context.publishReferenceProperty(result)
        }
    }

    /** NBTRef 的读取入口，成功时在调用点的执行上下文传入 E。 */
    @JvmStatic
    @MNIFunction(identifier = "tryRead", caller = NBT_RECEIVER, genericType = ["E"],
        normalParams = ["(E) -> void"], parameterNames = ["callback"], returnType = "bool")
    fun tryReadNbt(context: NativeCallContext) = read(context)

    /** ScoreRef 的读取入口，存在分数时在调用点的执行上下文传入 int。 */
    @JvmStatic
    @MNIFunction(identifier = "tryRead", caller = SCORE_RECEIVER, normalParams = ["(int) -> void"],
        parameterNames = ["callback"], returnType = "bool")
    fun tryReadScore(context: NativeCallContext) = read(context)

    /** 从 MNI 调用上下文取出接收者和函数值，并发布是否读到的布尔结果。 */
    private fun read(context: NativeCallContext) = context.withAdapters { receiver, arguments ->
        context.publishResult(read(receiver, arguments.single() as FunctionValue))
    }

    /** 交给回调生成器。编译器已解析出内联目标时，可以一并提供该函数。 */
    internal fun read(receiver: Var<*>, callback: FunctionValue, inlineTarget: Function? = null,
                      discardResult: Boolean = false): Var<*> =
        ReferenceReadCallbacks.emitValue(receiver, callback, inlineTarget, discardResult)

    /** 把 E 写入该 NBT 地址。 */
    @MNIFunction(caller = NBT_RECEIVER, genericType = ["E"], normalParams = ["E"], parameterNames = ["value"])
    @JvmStatic fun set(context: NativeCallContext) = context.withAdapters { receiver, arguments ->
        ReferenceAccess.set(receiver, arguments.single())
    }

    /** 把整数写入该计分板地址。 */
    @MNIFunction(identifier = "set", caller = SCORE_RECEIVER, normalParams = ["int"], parameterNames = ["value"])
    @JvmStatic fun setScore(context: NativeCallContext) = context.withAdapters { receiver, arguments ->
        ReferenceAccess.set(receiver, arguments.single())
    }

    /** 源地址有可读值时，从相同目标类型的另一个 NBT 引用复制。 */
    @MNIFunction(caller = NBT_RECEIVER, genericType = ["E"], normalParams = [NBT_RECEIVER], parameterNames = ["source"])
    @JvmStatic fun copyFrom(context: NativeCallContext) = context.withAdapters { receiver, arguments ->
        ReferenceNbtMutations.copyFrom(receiver, arguments.single())
    }

    /** 移除显式 NBT 地址上的数据。路径缺失时保留当前状态。 */
    @MNIFunction(caller = NBT_RECEIVER, genericType = ["E"])
    @JvmStatic fun remove(context: NativeCallContext) = context.withAdapters { receiver, _ ->
        ReferenceNbtMutations.remove(receiver)
    }

    /** 从持有者名称和计分项名称构造计分板地址。 */
    @JvmStatic @top.mcfpp.mni.annotation.NoExternalWrites
    @MNIFunction(normalParams = ["string", "string"], returnType = "ScoreRef")
    fun scoreRef(context: NativeCallContext) = context.withArguments { context.publishResult(factory("scoreRef", emptyList(), it)) }

    /** 从 storage ID 和路径构造指定目标值类型的 NBT 地址。 */
    @JvmStatic @top.mcfpp.mni.annotation.NoExternalWrites
    @MNIFunction(readOnlyParams = ["type"], normalParams = ["string", "string"], genericType = ["T"], returnType = "NBTRef<T>")
    fun nbtStorageRef(context: NativeCallContext) = context.withArguments { context.publishResult(factory("nbtStorageRef", it.take(1), it.drop(1))) }

    /** 从实体目标和路径构造指定目标值类型的 NBT 地址。 */
    @JvmStatic @top.mcfpp.mni.annotation.NoExternalWrites
    @MNIFunction(readOnlyParams = ["type"], normalParams = ["entity", "string"], genericType = ["T"], returnType = "NBTRef<T>")
    fun nbtEntityRef(context: NativeCallContext) = context.withArguments { context.publishResult(factory("nbtEntityRef", it.take(1), it.drop(1))) }

    /** 从维度、坐标和路径构造指定目标值类型的方块 NBT 地址。 */
    @JvmStatic @top.mcfpp.mni.annotation.NoExternalWrites
    @MNIFunction(readOnlyParams = ["type"], normalParams = ["string", "int", "int", "int", "string"], genericType = ["T"], returnType = "NBTRef<T>")
    fun nbtBlockRef(context: NativeCallContext) = context.withArguments { context.publishResult(factory("nbtBlockRef", it.take(1), it.drop(1))) }

    /** 在调用方作用域执行已识别的地址工厂，其他原生函数交回正常调用流程。 */
    fun sourceFactory(function: Function, readonly: List<Var<*>>, normal: List<Var<*>>): Var<*>? {
        val native = function as? NativeFunction ?: return null
        if (native.javaMethod.declaringClass == BlockReferenceData::class.java)
            return BlockReferenceData.block(normal)
        if (native.javaMethod.declaringClass != ReferenceData::class.java || native.javaMethod.name !in factoryNames) return null
        return factory(native.javaMethod.name, readonly, normal)
    }

    private val factoryNames = setOf("scoreRef", "nbtStorageRef", "nbtEntityRef", "nbtBlockRef")

    /** 检查四种工厂的参数和目标值类型，随后按对应地址类别创建引用。 */
    private fun factory(name: String, readonly: List<Var<*>>, args: List<Var<*>>): Var<*> = try {
        val type = if (name == "scoreRef") {
            require(readonly.isEmpty()) { "scoreRef does not accept type arguments" }
            MCFPPScoreRefType
        } else {
            require(readonly.size == 1) { "$name requires exactly one stored type argument" }
            MCFPPNBTRefType(StorageAccess.resolveTypeValue(readonly.single()) ?: error("$name requires a stored type argument"))
        }
        fun requireType(index: Int, expected: MCFPPType) {
            require(args.getOrNull(index)?.type == expected) { "$name argument ${index + 1} requires $expected" }
        }
        fun checkText(index: Int, label: String, valid: (String) -> Boolean) {
            // 编译期能取得的字符串在此校验，运行时操作数则保留到地址记录里。
            var snapshot = args.getOrNull(index)?.let(StorageAccess::snapshot)
            while (snapshot is CompilerValue.Typed) snapshot = snapshot.payload
            (snapshot as? CompilerValue.Text)?.value?.let { require(valid(it)) { "Invalid $label for $name" } }
        }
        fun resource(index: Int) = checkText(index, "resource identifier", MinecraftNames::isResource)
        fun path(index: Int) = checkText(index, "NBT path") { it.isNotBlank() && it.none { character -> character == '\n' || character == '\r' || character == '\u0000' } }
        when (name) {
            "scoreRef" -> {
                require(args.size == 2)
                requireType(0, MCFPPBaseType.String); requireType(1, MCFPPBaseType.String)
                checkText(0, "fixed scoreboard holder") { it.isNotEmpty() && !it.startsWith('@') && it != "*" && it.none(Char::isWhitespace) }
                checkText(1, "scoreboard objective", MinecraftNames::isSimpleName)
                ReferenceValues.create(type, ReferenceKind.SCORE_HOLDER, linkedMapOf("holder" to args[0], "objective" to args[1]))
            }
            "nbtStorageRef" -> {
                require(args.size == 2)
                requireType(0, MCFPPBaseType.String); requireType(1, MCFPPBaseType.String)
                resource(0); path(1)
                ReferenceValues.create(type, ReferenceKind.NBT_STORAGE, linkedMapOf("storage" to args[0], "path" to args[1]))
            }
            "nbtEntityRef" -> {
                require(args.size == 2 && args[0] is EntityTargetAccess) { "nbtEntityRef requires an entity target" }
                requireType(1, MCFPPBaseType.String)
                path(1)
                ReferenceValues.create(type, ReferenceKind.NBT_ENTITY, mapOf("path" to args[1]), args[0])
            }
            "nbtBlockRef" -> {
                require(args.size == 5)
                requireType(0, MCFPPBaseType.String)
                (1..3).forEach { requireType(it, MCFPPBaseType.Int) }
                requireType(4, MCFPPBaseType.String)
                resource(0); path(4)
                ReferenceValues.create(type, ReferenceKind.NBT_BLOCK,
                    linkedMapOf("dimension" to args[0], "x" to args[1], "y" to args[2], "z" to args[3], "path" to args[4]))
            }
            else -> error("Unknown reference factory")
        }
    } catch (failure: IllegalArgumentException) { fail(failure.message ?: "Invalid reference address")
    } catch (failure: IllegalStateException) { fail(failure.message ?: "Invalid reference address") }

    /** 报告无效地址，并让后续表达式可以继续诊断。 */
    private fun fail(message: String): Var<*> {
        LogProcessor.error(message)
        return UnknownVar("reference_factory")
    }
}
