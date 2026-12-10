package top.mcfpp.test.entity

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.io.DatapackCreator
import top.mcfpp.test.util.DatapackSandbox263
import top.mcfpp.test.util.MCFPPStringTest
import java.nio.file.Path
import kotlin.io.path.isRegularFile
import kotlin.test.Test
import kotlin.test.assertEquals

class EntityPoolRuntimeTest {
    @Test fun poolLifecycleAndHandleSafetyExecuteInDatapackSandbox(@TempDir root: Path) {
        assumeTrue(DatapackSandbox263.jar.isRegularFile(), "The bundled Datapack Sandbox is required")
        CompilationSession.runIsolated {
            val config = Project.config
            val ignored = CompileSettings.ignoreStdLib
            val debug = CompileSettings.isDebug
            try {
                Project.config = ProjectConfig()
                CompileSettings.ignoreStdLib = false
                CompileSettings.isDebug = false
                MCFPPStringTest.readFromString("""
                    namespace test.pool
                    import mcfpp.minecraft.entity:*
                    import mcfpp.minecraft.resource:Storage

                    const workers = entityPool<ArmorStand, WorkerState>("test:workers")
                    const otherPool = entityPool<ArmorStand, WorkerState>("test:other")

                    data WorkerState { var ticks: int }
                    data PoolOut {
                        var initOk: int
                        var visitedSum: int
                        var entryOk: int
                        var staleEntryOk: int
                        var crossPoolEntryOk: int
                        var reusedTargetOk: int
                        var reusedSum: int
                        var queryName: string
                    }

                    @Run
                    func setup() {
                        var res = Storage("fixture:pool").dat<PoolOut>()
                        if (workers.init({ id: "minecraft:overworld" }, 0 64 0) &&
                            otherPool.init({ id: "minecraft:overworld" }, 0 65 0)) {
                            res.initOk.set(1)
                        } else {
                            res.initOk.set(0)
                        }
                    }

                    @Run
                    func runFlow() {
                        const res = Storage("fixture:pool").dat<PoolOut>()
                        /summon minecraft:armor_stand 0 64 0 {UUID:[I;0,0,0,1],Tags:["worker_a"],CustomName:"old_a"}
                        /summon minecraft:armor_stand 1 64 0 {UUID:[I;0,0,0,2],Tags:["worker_b"],CustomName:"old_b"}
                        var regA = workers.add(entityByUUID<ArmorStand>("0-0-0-0-1"), { ticks: 10 })
                        var regB = workers.add(entityByUUID<ArmorStand>("0-0-0-0-2"), { ticks: 20 })
                        var hA = regA.handle ?: return
                        var hB = regB.handle ?: return

                        res.visitedSum.set(0)
                        workers.forEach { entry ->
                            res.visitedSum.tryRead { prev -> res.visitedSum.set(prev + entry.state.ticks) }
                            entry.state.ticks += 1
                        }

                        var entryOk = workers.withEntry(hA) { entry ->
                            if (entry.withTarget { target ->
                                target.dat().path<string>("CustomName").set("renamed_a")
                            }) {
                                /scoreboard players set #target_ok ep_verify 1
                            }
                            entry.queryTarget { target ->
                                target.dat().path<string>("CustomName").tryRead { v -> res.queryName.set(v) }
                                return "done_a"
                            }
                            entry.remove()
                        }
                        if (entryOk) { res.entryOk.set(1) } else { res.entryOk.set(0) }

                        var staleEntryOk = workers.withEntry(hA) { entry ->
                            entry.withTarget { target ->
                                target.dat().path<string>("CustomName").set("bad_stale")
                            }
                        }
                        if (staleEntryOk) { res.staleEntryOk.set(1) } else { res.staleEntryOk.set(0) }

                        var crossPoolEntryOk = otherPool.withEntry(hB) { entry ->
                            entry.withTarget { target ->
                                target.dat().path<string>("CustomName").set("bad_cross")
                            }
                        }
                        if (crossPoolEntryOk) { res.crossPoolEntryOk.set(1) } else { res.crossPoolEntryOk.set(0) }

                        /summon minecraft:armor_stand 2 64 0 {UUID:[I;0,0,0,3],Tags:["worker_c"],CustomName:"old_c"}
                        var regC = workers.add(entityByUUID<ArmorStand>("0-0-0-0-3"), { ticks: 5 })
                        var hC = regC.handle ?: return

                        var reusedTargetOk = workers.withEntry(hC) { entry ->
                            entry.withTarget { target ->
                                target.dat().path<string>("CustomName").set("renamed_c")
                            }
                        }
                        if (reusedTargetOk) { res.reusedTargetOk.set(1) } else { res.reusedTargetOk.set(0) }

                        res.reusedSum.set(0)
                        workers.forEach { entry ->
                            res.reusedSum.tryRead { prev -> res.reusedSum.set(prev + entry.state.ticks) }
                        }
                    }
                """.trimIndent(), version = "26.3")
                assertEquals(0, Project.errorCount)
                DatapackCreator.createDatapack(root.toString())
                val pack = root.resolve(Project.config.name)
                val snapshot = DatapackSandbox263.snapshot(root, pack, listOf(
                    "scoreboard objectives add ep_verify dummy",
                    "scoreboard players set #target_ok ep_verify 0",
                    "function test.pool:setup",
                    "function test.pool:run_flow",
                    "execute store success score a_ok ep_verify if entity @e[tag=worker_a,nbt={CustomName:\"renamed_a\"}]",
                    "execute store success score b_ok ep_verify if entity @e[tag=worker_b,nbt={CustomName:\"old_b\"}]",
                    "execute store success score c_ok ep_verify if entity @e[tag=worker_c,nbt={CustomName:\"renamed_c\"}]",
                ), load = true)
                val storage = snapshot.getJSONObject("storage").getJSONObject("fixture:pool")
                assertEquals(1, storage.getIntValue("initOk"), storage.toString())
                assertEquals(30, storage.getIntValue("visitedSum"), storage.toString())
                assertEquals(1, storage.getIntValue("entryOk"), storage.toString())
                assertEquals("renamed_a", storage.getString("queryName"), storage.toString())
                assertEquals(0, storage.getIntValue("staleEntryOk"), storage.toString())
                assertEquals(0, storage.getIntValue("crossPoolEntryOk"), storage.toString())
                assertEquals(1, storage.getIntValue("reusedTargetOk"), storage.toString())
                assertEquals(26, storage.getIntValue("reusedSum"), storage.toString())

                val verify = snapshot.getJSONObject("scores").getJSONObject("ep_verify")
                assertEquals(1, verify.getIntValue("#target_ok"))
                assertEquals(1, verify.getIntValue("a_ok"))
                assertEquals(1, verify.getIntValue("b_ok"))
                assertEquals(1, verify.getIntValue("c_ok"))
            } finally {
                Project.config = config
                CompileSettings.ignoreStdLib = ignored
                CompileSettings.isDebug = debug
            }
        }
    }
}
