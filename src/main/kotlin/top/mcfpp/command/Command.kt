package top.mcfpp.command

import top.mcfpp.Project
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.command.Command.CommandPart
import top.mcfpp.command.Command.MacroPart
import top.mcfpp.core.lang.Var
import top.mcfpp.exception.CommandException
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.util.TempPool
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.optimization.mir.MirCodec
import top.mcfpp.optimization.mir.MirInstruction
import top.mcfpp.optimization.mir.MirStatement
import java.io.Serializable
import java.util.*

internal enum class CommandTag {
    SCORE_LITERAL_ASSIGNMENT, REFERENCE_DESCRIPTOR_ASSIGNMENT, MACRO_ARGUMENT_CAPTURE, EXECUTOR_SCORE_SNAPSHOT,
}

/**
 * 一条命令。在MCFPP编译过程中，一条命令可能会被分为多个命令片段，由接口`ICommandPart`实现。一个`Command`对象可以包含多个`CommandPart`对象。命令中的片段可以被字符串标签标记，从而能够对命令的某些片段进行替换操作。
 *
 * 要开始构建一个命令，可以使用`Command`的伴随对象中的`Command.build`方法，或者使用`Command(String)`构造函数。此后，可以继续通过链式调用成员方法`build(String)`或者`build(Command)`来添加命令片段，或者使用`build(command:String, pointID: String)`来在添加命令片段的同时，标记该片段的替换标签为`pointID`。
 *
 * 对于宏命令而言，可以使用成员方法`buildMacro(id: Var<*>)`来构建一个宏命令，其中`id`代表的变量就是要传递给宏的变量。随后，构建出的宏命令需要再使用`buildMacroFunction`方法将宏命令转换为宏函数来调用，从而提高宏命令的效率。此方法将会返回一个新的`Command`对象，即调用此宏函数的命令。
 *
 * 使用 `replace("pointID" to "target")` 替换指定替换点的文本。
 *
 * @constructor Create empty Command
 *
 * @see CommandPart
 * @see MacroPart
 */
open class Command: Serializable {
    var debugPoint: top.mcfpp.debug.DebugPoint? = null
    var debugPointCaptured: Boolean = false
    internal var sources: List<String> = emptyList()
    @Transient private var mirStatement: MirStatement? = null

    /**
     * 命令片段的列表
     */
    private val commandParts = ArrayList<ICommandPart>()

    /**
     * 命令的标签列表
     */
    private val tags = ArrayList<String>()

    /**
     * 可替换位点。键是位点的id，值是这个位点在commandStringList中的位置
     */
    private val replacePoint = HashMap<String,Int>()

    /**
     * 只读。这个命令是否是一个宏命令
     */
    val isMacro: Boolean
        get() = commandParts.any { it is MacroPart }

    constructor()

    /**
     * 创建一个新的命令，拥有一个固定的命令片段
     *
     * @param command 命令片段的内容
     */
    constructor(command: String){
        commandParts.add(CommandPart(command))
    }

    internal constructor(instruction: MirInstruction) : this(MirStatement(instruction))

    internal constructor(statement: MirStatement) : this(MirCodec.render(statement)) {
        statement.tags.forEach(::tagged)
        sources = statement.sources
        mirStatement = statement
    }

    internal fun toMirStatement(): MirStatement {
        val commandTags = CommandTag.entries.filterTo(mutableSetOf(), ::hasTag)
        val previous = mirStatement
        if (previous != null) {
            if (previous.tags == commandTags && previous.sources == sources) return previous
            val updated = previous.originalLine?.let {
                MirStatement(previous.op, commandTags, it, previous.comment, sources)
            } ?: previous.copy(tags = commandTags, sources = sources)
            mirStatement = updated
            return updated
        }
        return MirCodec.parse(analyze(), commandTags, this as? Comment, sources).also {
            // Custom command subclasses can supply their own rendering.
            if (javaClass == Command::class.java || this is Comment) mirStatement = it
        }
    }

    /**
     * 创建一个新的命令，拥有一个固定的命令片段，并且标记这个命令片段的替换位点
     *
     * @param command 命令片段的内容
     * @param pointID 替换位点的ID
     */
    constructor(command: String, pointID: String){
        replacePoint[pointID] = commandParts.size
        commandParts.add(CommandPart(command))
    }

    /**
     * 这个命令是否拥有指定的tag
     *
     * @param tag 目标tag
     * @return 是否有这个tag
     */
    fun hasTag(tag: String): Boolean{
        return tags.contains(tag)
    }

    internal fun hasTag(tag: CommandTag): Boolean = hasTag(tag.name)

    internal fun tagged(tag: CommandTag): Command = apply { tags.add(tag.name) }

    /**
     * 将这个命令解析为字符串，同时合并所有的命令片段并清空替换位点
     *
     * @return
     */
    open fun analyze(): String{
        if (replacePoint.isEmpty()) (commandParts.singleOrNull() as? CommandPart)?.let { return it.command }
        if(isMacro){
            throw CommandException("Try to analyze a macro command")
        }
        val sb = StringBuilder()
        for (c in commandParts){
            sb.append(c)
        }
        commandParts.clear()
        commandParts.add(CommandPart(sb.toString()))
        replacePoint.clear()
        return sb.toString()
    }

    /**
     * 替换目标位点中的字符串
     *
     * @param pointID 位点的ID
     * @param target 目标字符串
     *
     * @return 如果没有可以替换的位点，则返回false
     */
    private fun replace(pointID: String, target: String): Boolean{
        val point = replacePoint[pointID] ?: return false
        mirStatement = null
        commandParts[point] = CommandPart(target)
        return true
    }

    /**
     * 替换多个目标位点中的字符串
     *
     * @param pointIDtoTarget 多个目标位点的ID和目标字符串
     */
    fun replace(vararg pointIDtoTarget: Pair<String,String>): Int{
        var suc = 0
        for (pt in pointIDtoTarget){
            if(replace(pt.first,pt.second)) suc++
        }
        return suc
    }

    /**
     * 获取指定标签对应的命令片段的字符串
     */
    fun get(pointID: String): String?{
        val point = replacePoint[pointID] ?: return null
        return commandParts[point].toString()
    }

    /**
     * 在这条命令的开头插入命令
     *
     * @param command 固定的命令字符串
     * @param withBlank 是否在插入的命令和原命令之间加一个空格
     */
    fun prepend(command: String, withBlank: Boolean = true){
        prependParts(listOf(CommandPart(command)), emptyMap(), withBlank)
    }

    /**
     * 在这条命令的开头插入命令
     *
     * @param command 插入的命令
     * @param withBlank 是否在插入的命令和原命令之间加一个空格
     */
    fun prepend(command: Command, withBlank: Boolean = true){
        prependParts(command.commandParts.toList(), command.replacePoint.toMap(), withBlank)
    }

    private fun prependParts(parts: List<ICommandPart>, points: Map<String, Int>, withBlank: Boolean) {
        mirStatement = null
        val gap = withBlank && parts.isNotEmpty() && commandParts.isNotEmpty()
        val added = parts.size + if (gap) 1 else 0
        replacePoint.replaceAll { _, index -> index + added }
        if (gap) commandParts.add(0, CommandPart(" "))
        commandParts.addAll(0, parts)
        replacePoint.putAll(points)
    }

    /**
     * 在这条命令的末尾继续构建命令
     *
     * @param command 固定的命令字符串
     * @param withBlank 是否在插入的命令和原命令之间加一个空格
     *
     * @return 构建后的命令
     */
    fun build(command: String, withBlank: Boolean) : Command{
        mirStatement = null
        if(withBlank && commandParts.isNotEmpty()) commandParts.add(CommandPart(" "))
        commandParts.add(CommandPart(command))
        return this
    }
    fun build(command: String): Command = build(command,true)

    /**
     * 在这条命令的末尾继续构建命令
     *
     * @param command 可被替换的命令字符串
     * @return 构建后的命令
     */
    fun build(command: Command, withBlank: Boolean): Command{
        mirStatement = null
        if(withBlank && commandParts.isNotEmpty()) commandParts.add(CommandPart(" "))
        for (kv in command.replacePoint){
            replacePoint[kv.key] = kv.value + commandParts.size
        }
        commandParts.addAll(command.commandParts)
        return this
    }
    fun build(command: Command): Command = build(command,true)

    /**
     * 在这条命令的末尾继续构建命令
     *
     * @param command 可被替换的命令字符串
     * @param pointID 命令字符串的位点ID
     * @return 构建后的命令
     */
    fun build(command: String, pointID: String, withBlank: Boolean) : Command{
        mirStatement = null
        if(withBlank && commandParts.isNotEmpty()) commandParts.add(CommandPart(" "))
        replacePoint[pointID] = commandParts.size
        commandParts.add(CommandPart(command))
        return this
    }
    fun build(command: String, pointID: String): Command = build(command,pointID,true)

    /**
     * 在这条命令的末尾构建一个宏参数。得到的命令需要使用[buildMacroFunction]方法进行转换才能使用。
     *
     * 插入的命令片段的值为空字符串，替换位点的id为宏参数
     */
    fun buildMacro(v: Var<*>, withBlank: Boolean): Command {
        mirStatement = null
        if(withBlank && commandParts.isNotEmpty()) commandParts.add(CommandPart(" "))
        commandParts.add(MacroPart(v))
        return this
    }
    fun buildMacro(v: Var<*>) : Command = buildMacro(v,true)

    /**
     * 将此命令以宏命令的方式调用。自动确定宏参数的路径。
     *
     * @return 用来调用 *执行宏参数的函数* 的function命令，以及传入宏参数使用的值
     */
    fun buildMacroFunction() : Array<Command>{
        if(!isMacro) return arrayOf(this)
        val f = TempPool.getFunctionIdentify("macro")
        val argumentPath = NBTPath.macroTemp.memberIndex(f)
        val slots = IdentityHashMap<Var<*>, String>()
        val variables = ArrayList<Var<*>>()
        val body = StringBuilder("$")
        for (part in commandParts) {
            if (part is MacroPart) {
                val slot = slots[part.v] ?: "arg_${variables.size}".also { slots[part.v] = it; variables.add(part.v) }
                body.append("$(").append(slot).append(")")
            } else body.append(part)
        }
        val resource = publishOwnedMacro(f, body.toString())
        val re = Commands.fakeFunction(Function.nullFunction) {
            Function.addCommand(Commands.dataSetValue(argumentPath, CompoundTag()))
            variables.forEach { StorageAccess.encodeTo(argumentPath.memberIndex(slots[it]!!), it) }
        }.toMutableList()
        re.drop(1).forEach { it.tagged(CommandTag.MACRO_ARGUMENT_CAPTURE) }
        val call = Command.build("function $resource with").build(argumentPath.toCommandPart())
        re.add(call)
        return re.toTypedArray()
    }

    /**
     * 将此命令以宏命令的方式调用。手动指定宏参数的路径
     *
     * @param nbtPath 用于替换宏参数的nbt路径
     * @return 用来调用 *执行宏参数的函数* 的function命令。无需自行补全with参数
     */
    fun buildMacroFunction(nbtPath: NBTPath): Command{
        if(!isMacro) return this
        val body = "$$this"
        // The invocation supplies its own arguments, so identical templates can share a stable ID.
        val f = UUID.nameUUIDFromBytes(body.toByteArray(Charsets.UTF_8)).toString()
        Project.macroFunction[f] = body
        return Command.build("function mcfpp:dynamic/$f with").build(nbtPath.toCommandPart())
    }

    /** The caller has already stored this operand. A fixed compound can supply it by name. */
    internal fun buildMacroFunctionWithStoredField(operand: Var<*>, path: NBTPath): Command? {
        if (!isMacro || path.source !is top.mcfpp.lib.StorageSource ||
            commandParts.any { if (it is MacroPart) it.v !== operand else "$(" in it.toString() }) return null
        val member = (path.pathList.lastOrNull() as? top.mcfpp.lib.MemberPath)?.value ?: return null
        if (StorageAccess.snapshot(member) == null) return null
        val key = member.value.value
        if (!storedMacroKey.matches(key)) return null
        val parent = path.parent() ?: return null
        val parentPath = parent.pathToCommandPart()
        if (parentPath.isMacro || !storedMacroParent.matches(parentPath.toString())) return null

        val name = TempPool.getFunctionIdentify("macro")
        val body = commandParts.joinToString("", prefix = "$") { part ->
            if (part is MacroPart) "\$($key)" else part.toString()
        }
        val resource = publishOwnedMacro(name, body)
        return Command("function $resource with").build(parent.toCommandPart())
    }

    fun buildAll(vararg parts: Any?): Command {
        for (part in parts){
            when (part) {
                null -> build("null")
                is Var<*> -> build(part.toCommandPart())
                is Command -> build(part)
                is NBTPath -> build(part.toCommandPart())
                else -> build(part.toString())
            }
        }
        return this
    }

    /**
     * 将此命令解析为一个字符串
     *
     * @return 解析后的字符串
     */
    override fun toString(): String{
        val sb = StringBuilder()
        for (c in commandParts){
            sb.append(c)
        }
        return sb.toString()
    }

    /**
     * 复制这个命令
     *
     * @return 复制后的命令
     */
    fun clone(): Command{
        val c = Command("")
        c.commandParts.clear()
        c.commandParts.addAll(commandParts)
        c.replacePoint.putAll(replacePoint)
        c.sources = sources
        c.mirStatement = mirStatement?.takeIf { it.comment == null }
        return c
    }

    /** Compiler savepoint; parts are immutable and shared safely between command builders. */
    internal fun checkpointCommandState(): () -> Unit {
        check(javaClass == Command::class.java || javaClass == Comment::class.java) {
            "Command journal cannot capture ${javaClass.name}"
        }
        val parts = commandParts.toList()
        val savedTags = tags.toList()
        val points = HashMap(replacePoint)
        val savedSources = sources
        val savedMir = mirStatement
        return {
            commandParts.clear(); commandParts.addAll(parts)
            tags.clear(); tags.addAll(savedTags)
            replacePoint.clear(); replacePoint.putAll(points)
            sources = savedSources
            mirStatement = savedMir
        }
    }

    internal fun journalValues(): List<Var<*>> = commandParts.mapNotNull {
        when (it) {
            is MacroPart -> it.v
            else -> null
        }
    }

    internal fun preparationFacts(identity: (Any?) -> Any?): List<Any?> = listOf(
        commandParts.map { part ->
            when (part) {
                is CommandPart -> listOf("text", part.command)
                is MacroPart -> listOf("macro", identity(part.v))
            }
        }, replacePoint.entries.sortedBy { it.key }.map { listOf(it.key, it.value) }, tags.toList(), sources.toList()
    )

    fun removeLast(): Command {
        mirStatement = null
        commandParts.removeLast()
        replacePoint.entries.removeIf { it.value >= commandParts.size }
        return this
    }

    companion object{
        private val storedMacroKey = Regex("[A-Za-z0-9_]+")
        private val storedMacroParent = Regex("""[A-Za-z0-9_+-]+(?:\[-?\d+\])*(?:\.[A-Za-z0-9_+-]+(?:\[-?\d+\])*)*""")

        /**
         * 构建命令
         *
         * @param command 固定的命令字符串
         * @return
         */
        fun build(command: String) : Command{
            return Command(command)
        }

        /**
         * 构建命令
         *
         * @param command 可被替换的命令字符串
         * @param pointID 命令字符串的位点ID
         * @return
         */
        fun build(command: String, pointID: String) : Command{
            return Command(command, pointID)
        }

        fun buildAll(vararg parts: Any?): Command = Command().buildAll(*parts)
    }

    /**
     * 表示一个命令片段，作为命令的一部分。一个命令对象中包含数个命令片段。
     */
    private sealed interface ICommandPart: Serializable

    /**
     * 一个普通的命令片段，由一个固定的字符串构成
     *
     * @param command 命令片段的字符串
     */
    private data class CommandPart(val command: String): ICommandPart{
        override fun toString(): String {
            return command
        }
    }

    /**
     * 一个宏命令片段，由一个变量构成。这个变量就是要传递给宏命令的宏参数
     *
     * @param v 宏命令片段的变量
     */
    private data class MacroPart(val v: Var<*>): ICommandPart{
        override fun toString(): String {
            return "$(${v.identifier})"
        }
    }
}
