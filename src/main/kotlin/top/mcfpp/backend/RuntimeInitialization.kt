package top.mcfpp.backend

import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.command.CommentLevel
import top.mcfpp.command.FloatProviders
import top.mcfpp.core.lang.MCFloat
import top.mcfpp.core.lang.context.ContextRuntime
import top.mcfpp.io.DatapackLinker
import top.mcfpp.lib.SbObject
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.FunctionTag
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.optimization.PassIds

/** 根据实际链接到的命令生成运行时依赖的初始化代码，不持有工程或库会话。 */
internal object RuntimeInitialization {
    fun linkRuntimeCommands(config: ProjectConfig): String {
        val ticks = FunctionTag.TICK.functions
        val systemTick = Project.mcfppSystemTick
        val index = ticks.indexOfFirst { it === systemTick }
        if (index < 0 || config.debugInfo || !config.optimization.enabled(PassIds.COMMANDS) ||
            "mcfpp/function/sys.tick.mcfunction" in config.resourceOverrides) return DatapackLinker.runtimeCommands()

        // The automatic tick must not make its own GC objective appear necessary.
        ticks.removeAt(index)
        val linked = try { DatapackLinker.runtimeCommands() } finally { ticks.add(index, systemTick) }
        if ("mcfpp_gc" in linked || SbObject.MCFPP_POINTER_COUNTER.name in linked)
            return "$linked\n${systemTick.cmdStr}"
        if (!config.behavior.stackLeakCheck) {
            ticks.removeAt(index)
            return linked
        }

        // Leave the legacy function ID available to packs that still schedule GC.
        val scope = GlobalScope.stdNamespaces.getValue("mcfpp").scope
        val recovery = Function("sys.stack_recovery", "mcfpp", null).apply {
            bodyCompiled = true
            commands.add("tellraw @a {\"text\":\"[MCFPP]Stack Leak\"}")
            commands.add("data modify storage mcfpp:system stack_frame set value []")
        }
        val stackTick = Function("sys.stack_tick", "mcfpp", null).apply {
            bodyCompiled = true
            commands.add("execute if data storage mcfpp:system stack_frame[0] run function ${recovery.namespaceID}")
            recordCall(recovery)
        }
        scope.addFunction(recovery, false)
        scope.addFunction(stackTick, false)
        ticks[index] = stackTick
        return linked
    }

    /**
     * 在调用方的 load 函数上下文中执行。依赖必须先于对象构造器初始化，
     * 因此调用方在这些命令之后追加已编译的初始化函数体。
     */
    fun emit(config: ProjectConfig, scoreboards: Collection<SbObject>, runtimeCommands: String) {
        for (list in listOf("frames", "operations")) {
            val path = "storage ${ContextRuntime.STORAGE} $list"
            if ("data modify $path prepend" in runtimeCommands)
                Function.addCommand("data modify $path set value []")
        }
        // 目标名按完整 token 匹配，避免把名称包含关系误判为运行时依赖。
        for (scoreboard in scoreboards.filter {
            Regex("(?<![a-zA-Z0-9_.-])" + Regex.escape(it.name) + "(?![a-zA-Z0-9_.-])")
                .containsMatchIn(runtimeCommands)
        }) {
            Function.addCommand("scoreboard objectives add ${scoreboard.name} ${scoreboard.criterion}")
        }

        if (Regex("(?<![a-z0-9_.-])math(?:\\.[a-z0-9_-]+)*:[a-z0-9_./-]+").containsMatchIn(runtimeCommands)) {
            Function.addComment("math:_init", CommentLevel.INFO)
            Function.addCommand("scoreboard objectives add mcfpp_init dummy")
            // math3.1 adds numeric constants. Worlds initialized by the previous library
            // already have math=1, so track the numeric revision independently.
            Function.addCommand("execute unless score math_version mcfpp_init matches 315 run function math:_init")
            Function.addCommand("scoreboard players set math_version mcfpp_init 315")
        }

        if (runtimeCommands.contains("mcfpp_ptr_marker") || runtimeCommands.contains(config.tempItemEntityUUID.uuidSNBT)) {
            Function.addCommand("summon item 0 0 0 {" +
                "Tags:[\"mcfpp_ptr_marker\"]," +
                "UUID:${config.tempItemEntityUUID.uuidSNBT}, " +
                "Age:-32768, " +
                "NoGravity: true, " +
                "Item:{id:\"stone\"}, " +
                "Invulnerable: true" +
                "}"
            )
        }

        Function.addComment("class init", CommentLevel.INFO)

        // 原生浮点后端不需要旧数学库用于保存浮点数的 marker 实体。
        if (!FloatProviders.enabled && (runtimeCommands.contains("mcfpp_float_marker") ||
                runtimeCommands.contains(MCFloat.tempFloatEntityUUIDNBT) || runtimeCommands.contains("math.float:"))) {
            Function.addCommand("summon marker 0 0 0 {" +
                "Tags:[\"mcfpp_float_marker\"]," +
                "UUID:${MCFloat.tempFloatEntityUUIDNBT}}"
            )
        }
    }
}
