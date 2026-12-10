package top.mcfpp.test

import org.junit.jupiter.api.io.TempDir
import top.mcfpp.CompilerBehaviorConfig
import top.mcfpp.CompilerFlags
import top.mcfpp.parseCompilerArgs
import top.mcfpp.readProjectConfig
import top.mcfpp.project.CompilationCache
import top.mcfpp.project.ProjectTemplates
import java.nio.file.Files
import java.nio.file.Path
import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.UuidOriginMode
import top.mcfpp.analysis.ProviderNode
import top.mcfpp.backend.UUIDOrigin
import top.mcfpp.command.Command
import top.mcfpp.command.FloatProviders
import top.mcfpp.command.MathProvider
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.core.lang.entity.SelectorVar
import top.mcfpp.io.FunctionInventory
import top.mcfpp.lib.EntitySelector
import top.mcfpp.lib.EntitySource
import top.mcfpp.lib.NBTPath
import top.mcfpp.lib.StorageSource
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.optimization.OptimizationConfig
import top.mcfpp.test.util.MCFPPStringTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class Wave5DefensiveOverheadTest {
    @Test fun uuidOriginDoesNotSeedCopyDestinationsOrWrapTextCopy() = CompilationSession.runIsolated {
        Project.config = ProjectConfig(version = "26.3", behavior = CompilerBehaviorConfig(uuidOrigin = UuidOriginMode.EPHEMERAL))
        val owner = Function("wave5_uuid", "wave5", null)
        GlobalScope.getOrCreateNamespace(owner.namespace).scope.addFunction(owner, false)
        val from = NBTPath(EntitySource(SelectorVar(EntitySelector(EntitySelector.Companion.SelectorType.SELF)))).memberIndex("UUID")
        owner.runInFunction {
            Function.addCommand(UUIDOrigin.access(from) { Command("data get entity").build(it).build("UUID") })
            UUIDOrigin.text(NBTPath(StorageSource("wave5:input")).memberIndex("uuid"))
        }
        val functions = owner.child + owner
        val direct = owner.cmdStr
        val all = (functions + FunctionInventory.all()).joinToString("\n") { it.cmdStr }
        assertTrue("set from entity @s UUID" in all, all)
        assertTrue("uuid_text" in direct && "set from storage mcfpp:system" in direct, direct)
        assertFalse("uuid_to_text" in all, all)
        assertFalse(all.lineSequence().any { it.endsWith("set value [I;]") || it.endsWith("set value []") }, all)
        assertFalse(all.lineSequence().any { it.endsWith("set value \"\"") }, all)
    }

    @Test fun dynamicMemberPathProbesAreOptIn() {
        val source = """
            @Run
            func probe() {
                nbtStorageRef<string>("wave5:input", "fragment").tryRead { fragment ->
                    nbtStorageRef<int>("wave5:target", "record").path<int>(fragment).set(7)
                }
            }
        """.trimIndent()
        val plain = compile(source, "26.3")
        val checked = compile(source, "26.3", CompilerBehaviorConfig(checkedNbtPath = true))
        for (probe in listOf("segment:\"\"", "first:\"[\"", "first:\"{\"")) {
            assertFalse(probe in plain, plain)
            assertTrue(probe in checked, checked)
        }
        assertTrue("wave5:target" in plain, plain)
    }

    @Test fun legacyIntegerGuardsAreOptInAndKnownNonzeroDivisorNeedsNoGuard() {
        val source = """
            import mcfpp.math:*
            external a:int = -17
            external b:int = 3
            @Run
            func probe() {
                var magnitude = abs(a)
                var quotient = floorDiv(a,b)
                var remainder = floorMod(a,b)
                /data modify storage wave5:math magnitude set from storage mcfpp:system stack_frame[0].magnitude
                /data modify storage wave5:math quotient set from storage mcfpp:system stack_frame[0].quotient
                /data modify storage wave5:math remainder set from storage mcfpp:system stack_frame[0].remainder
            }
        """.trimIndent()
        val plain = compile(source, "1.21.8")
        val checked = compile(source, "1.21.8", CompilerBehaviorConfig(checkedMath = true))
        assertTrue("/=" in plain && "%=" in plain, plain)
        assertFalse("matches -2147483648" in plain || "matches 0 run scoreboard players" in plain, plain)
        assertTrue("matches -2147483648" in checked && "matches 0 run scoreboard players" in checked, checked)
        val known = compile(source.replace("floorDiv(a,b)", "floorDiv(a,3)").replace("floorMod(a,b)", "floorMod(a,3)"),
            "1.21.8", CompilerBehaviorConfig(checkedMath = true))
        assertTrue("/=" in known && "%=" in known, known)
        assertFalse("matches 0 run scoreboard players" in known, known)
    }

    @Test fun fusedFloatDomainGuardsAreOptIn() = CompilationSession.runIsolated {
        Project.config = ProjectConfig(version = "26.3")
        for (provider in listOf(MathProvider.SQRT, MathProvider.POW_FLOAT, MathProvider.POW_FLOAT_INT)) {
            val operands = provider.inputs.indices.map { ProviderNode.Input(it) }
            val direct = provider.expression(operands)
            Project.config.behavior = CompilerBehaviorConfig()
            assertEquals(direct, provider.inlineExpression(operands), provider.name)
            Project.config.behavior = CompilerBehaviorConfig(checkedMath = true)
            val guarded = provider.inlineExpression(operands)
            assertNotEquals(direct, guarded, provider.name)
            assertTrue(guarded is ProviderNode.Conditional, provider.name)
            assertTrue("minecraft:conditional" in FloatProviders.render(guarded) { 1 }, provider.name)
        }
    }

    @Test fun behaviorFlagsOverrideTomlAndChangeCacheIdentity(@TempDir root: Path) {
        val project = ProjectTemplates.create(root, false)
        val original = Files.readString(project.file)
        fun behavior(vararg flags: String) = CompilationSession.runIsolated {
            val options = parseCompilerArgs(arrayOf(project.file.toString(), *flags))
            assertTrue(options.parseResult.errors().isEmpty())
            readProjectConfig(options).behavior
        }
        assertEquals(CompilerBehaviorConfig(), behavior())
        val table = "\n[behavior]\ncheckedNbtPath = true\ncheckedMath = true\n"
        Files.writeString(project.file, original + table)
        assertTrue(behavior().checkedNbtPath && behavior().checkedMath)
        assertFalse(behavior("--no-checked-nbt-path").checkedNbtPath)
        Files.writeString(project.file, "args = [\"--no-checked-math\"]\n" + original + table)
        assertFalse(behavior().checkedMath)
        assertTrue(behavior("--checked-math").checkedMath)
        fun fingerprint(flags: CompilerFlags) = requireNotNull(CompilationCache.create(project, "build", flags, "wave5")).inputFingerprint()
        val base = fingerprint(CompilerFlags())
        assertNotEquals(base, fingerprint(CompilerFlags().apply { checkedMath = true }))
        assertNotEquals(base, fingerprint(CompilerFlags().apply { checkedNbtPath = true }))
    }

    private fun compile(source: String, version: String, behavior: CompilerBehaviorConfig = CompilerBehaviorConfig()): String =
        CompilationSession.runIsolated {
            Project.config = ProjectConfig(behavior = behavior, optimization = OptimizationConfig(level = 0))
            CompileSettings.ignoreStdLib = false
            MCFPPStringTest.readFromString(source, version = version)
            assertEquals(0, Project.errorCount)
            (FunctionInventory.all().map { it.cmdStr } + Project.macroFunction.values).joinToString("\n")
        }
}
