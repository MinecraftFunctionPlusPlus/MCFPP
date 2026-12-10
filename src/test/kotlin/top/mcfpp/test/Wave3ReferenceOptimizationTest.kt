package top.mcfpp.test

import org.junit.jupiter.api.io.TempDir
import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.io.DatapackCreator
import top.mcfpp.io.FunctionInventory
import top.mcfpp.test.util.MCFPPStringTest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Wave3ReferenceOptimizationTest {
    private inline fun withStdlib(block: () -> Unit) {
        CompilationSession.runIsolated {
            val config = Project.config
            val ignored = CompileSettings.ignoreStdLib
            try {
                Project.config = ProjectConfig()
                CompileSettings.ignoreStdLib = false
                block()
            } finally {
                Project.config = config
                CompileSettings.ignoreStdLib = ignored
            }
        }
    }

    @Test fun projectedStorageRefSupportsFixedStorageAndBlockLiteralSetWrites() = withStdlib {
        MCFPPStringTest.readFromString("""
            import mcfpp.minecraft.resource:Storage

            data State { var score: int }

            @Run
            func runTest() {
                var s = Storage("wave3:data");
                s.dat<State>().score.set(42);
                var b = nbtBlockRef<int>("minecraft:overworld", 0, 64, 0, "Items[0].count");
                b.set(7);
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = FunctionInventory.all().associateBy { it.identifier }
        val runTest = functions.entries.first { it.key.equals("run_test", ignoreCase = true) || it.key == "runTest" }.value.cmdStr
        assertTrue("data modify storage wave3:data score set value 42" in runTest, runTest)
        assertTrue("execute in minecraft:overworld run data modify block 0 64 0 Items[0].count set value 7" in runTest, runTest)
        assertFalse("function default.test:reference_access" in runTest, runTest)
        assertFalse("macro_" in runTest, runTest)
    }

    @Test fun borrowedExecutorDatFieldSetWritesDirectly() = withStdlib {
        MCFPPStringTest.readFromString("""
            @Run
            func update() {
                @e[tag="wave3_target",limit=1].withEntityCtx { ctx ->
                    ctx.executor.dat().path<int>("CustomScore").set(99);
                };
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val all = FunctionInventory.all().joinToString("\n") { it.cmdStr }
        assertTrue("data modify entity @s CustomScore set value 99" in all, all)
    }

    @Test fun specialPolicyEntityNbtFieldRejectsDescriptorLoss() {
        withStdlib {
            MCFPPStringTest.readFromString("""
                import mcfpp.minecraft.entity:*
                var leaked: NBTRef<float>? = null;
                func bad(d: EntityRef<ItemDisplay>) {
                    leaked = d.viewRange;
                }
            """.trimIndent(), version = "26.3")
            assertTrue(Project.errorCount > 0)
        }
        withStdlib {
            MCFPPStringTest.readFromString("""
                import mcfpp.minecraft.entity:*
                func escapeReturn(d: EntityRef<ItemDisplay>): NBTRef<float> {
                    return d.viewRange;
                }
            """.trimIndent(), version = "26.3")
            assertTrue(Project.errorCount > 0)
        }
    }

    @Test fun passengerPoolAcceptsParenthesizedAndConstTagPredicates(@TempDir root: Path) = withStdlib {
        MCFPPStringTest.readFromString("""
            import mcfpp.lang:*
            @Run
            func enter() {
                const OCCUPIED = "occupied";
                @s.withEntityCtx { carrier ->
                    carrier.tryFirstPassenger({ seat -> (!seat.executor.hasTag(OCCUPIED)) }) { seat ->
                        seat.executor.addTag(OCCUPIED);
                    };
                };
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        DatapackCreator.createDatapack(root.toString())
        val files = Files.walk(root.resolve(Project.config.name).resolve("data")).use { paths ->
            paths.filter { it.toString().endsWith(".mcfunction") }.map { Files.readString(it) }.toList()
        }
        val combined = files.joinToString("\n")
        assertTrue("on passengers unless entity @s[tag=occupied] run return run function " in combined, combined)
        assertFalse(Files.walk(root).anyMatch { it.fileName.toString().contains("context_match") })
    }

    @Test fun referenceEntityFieldAndDisplaySkipRedundantWrappersAndResets() = withStdlib {
        MCFPPStringTest.readFromString("""
            import mcfpp.minecraft.entity:*
            func tweak(d: EntityRef<ItemDisplay>) {
                d.viewRange.set(2.0f);
                var scale = DisplayVector3();
                scale.x = 1.0;
                scale.y = 2.0;
                scale.z = 3.0;
                d.transform.scale = scale;
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val names = FunctionInventory.all().map { it.identifier }
        assertFalse(names.any { "entity_field_write" in it }, names.toString())
        assertFalse(names.any { "display_vector_write" in it }, names.toString())
    }
}
