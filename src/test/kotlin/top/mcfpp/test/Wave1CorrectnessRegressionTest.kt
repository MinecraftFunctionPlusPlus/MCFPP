package top.mcfpp.test

import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.analysis.*
import top.mcfpp.antlr.BranchNarrowing
import top.mcfpp.command.CommandTag
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.core.lang.nbt.MCString
import top.mcfpp.core.lang.ref.ReferenceAccess
import top.mcfpp.core.lang.ref.ReferenceValues
import top.mcfpp.io.DatapackCreator
import top.mcfpp.io.FunctionInventory
import top.mcfpp.lib.NBTPath
import top.mcfpp.lib.StorageSource
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.optimization.IRVerifier
import top.mcfpp.optimization.mir.*
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.type.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlin.test.Test

class Wave1CorrectnessRegressionTest {
    @Test fun floatProviderDomainChecksConditionsConstantsFiniteAndMissingFallback() {
        val zeroDiv = mapOf("type" to "minecraft:div", "left" to 1.0, "right" to 0.0)
        val constantZeroDiv = mapOf(
            "type" to "minecraft:div",
            "left" to mapOf("type" to "minecraft:constant", "value" to 1.0),
            "right" to mapOf("type" to "minecraft:constant", "value" to 0.0),
        )
        val constantSafeDiv = mapOf(
            "type" to "minecraft:div",
            "left" to mapOf("type" to "minecraft:constant", "value" to 4.0),
            "right" to mapOf("type" to "minecraft:constant", "value" to 2.0),
        )
        val safeSqrt = mapOf("type" to "minecraft:sqrt", "input" to mapOf("type" to "minecraft:constant", "value" to 9.0))
        val negSqrt = mapOf("type" to "minecraft:sqrt", "input" to mapOf("type" to "minecraft:constant", "value" to -1.0))

        assertFalse(MirFloatProviderDomain.unrestricted(Float.NaN))
        assertFalse(MirFloatProviderDomain.unrestricted(Double.POSITIVE_INFINITY))
        assertFalse(MirFloatProviderDomain.unrestricted(mapOf("type" to "minecraft:div", "left" to 1.0, "right" to Float.NaN)))
        assertFalse(MirFloatProviderDomain.unrestricted(constantZeroDiv))
        assertFalse(MirFloatProviderDomain.unrestricted(negSqrt))
        assertTrue(MirFloatProviderDomain.unrestricted(constantSafeDiv))
        assertTrue(MirFloatProviderDomain.unrestricted(safeSqrt))

        val badCond = mapOf("type" to "minecraft:float_value_check", "value" to zeroDiv, "test" to 1.0)
        val goodCond = mapOf("type" to "minecraft:float_value_check", "value" to constantSafeDiv, "test" to mapOf("min" to 0.0, "max" to 5.0))
        assertFalse(MirFloatProviderDomain.unrestricted(mapOf(
            "type" to "minecraft:conditional", "condition" to badCond, "on_true" to 1.0, "on_false" to 2.0
        )))
        assertTrue(MirFloatProviderDomain.unrestricted(mapOf(
            "type" to "minecraft:conditional", "condition" to goodCond, "on_true" to 1.0, "on_false" to 2.0
        )))
        assertFalse(MirFloatProviderDomain.unrestricted(mapOf(
            "type" to "minecraft:number_dispatcher",
            "cases" to listOf(mapOf("condition" to mapOf("type" to "minecraft:float_value_check", "value" to negSqrt, "test" to 0.0), "value" to 1.0)),
            "default" to 0.0
        )))

        val prior = MirCodec.parse("data modify storage mcfpp:system stack_frame[0].temp_1 set value 1.0f")
        val missingFallback = MirCodec.parse(
            """data modify storage mcfpp:system stack_frame[0].temp_1 set compute default float {type:"minecraft:storage",storage:"demo:in",path:"x"}"""
        )
        val withFallback = MirCodec.parse(
            """data modify storage mcfpp:system stack_frame[0].temp_1 set compute default float {type:"minecraft:storage",storage:"demo:in",path:"x",fallback:0.0}"""
        )
        assertEquals(listOf(prior, missingFallback), MirDeadStoreAndLoad.compact(listOf(prior, missingFallback)))
        assertEquals(listOf(withFallback), MirDeadStoreAndLoad.compact(listOf(prior, withFallback)))
    }

    @Test fun mirStorageDefinitionsOverlapsIsSymmetricAndConservativeForEntitiesAndBlocks() {
        val path = NbtPath(segments = listOf(NbtSegment.Field("x")))
        val fixedStorage = MirLocation.Nbt(MirLocation.NbtTarget.Storage("demo:state"), path)
        val dynamicStorage = MirLocation.Nbt(MirLocation.NbtTarget.Storage("demo:\$(slot)"), path)
        assertTrue(MirStorageDefinitions.overlaps(fixedStorage, dynamicStorage))
        assertTrue(MirStorageDefinitions.overlaps(dynamicStorage, fixedStorage))

        val selfEntity = MirLocation.Nbt(MirLocation.NbtTarget.Entity("@s"), path)
        val otherEntity = MirLocation.Nbt(MirLocation.NbtTarget.Entity("@p"), path)
        assertTrue(MirStorageDefinitions.overlaps(selfEntity, otherEntity))
        assertFalse(MirStorageDefinitions.overlaps(fixedStorage, selfEntity))

        val absBlock = MirLocation.Nbt(MirLocation.NbtTarget.Block("0", "64", "0"), path)
        val relBlock = MirLocation.Nbt(MirLocation.NbtTarget.Block("~", "~", "~"), path)
        assertTrue(MirStorageDefinitions.overlaps(absBlock, relBlock))
        assertFalse(MirStorageDefinitions.overlaps(fixedStorage, absBlock))
    }

    @Test fun irVerifierEnforcesDominanceDefBeforeUseAndInstructionContracts() {
        val intType = MCFPPBaseType.Int.typeId
        val boolType = MCFPPBaseType.Bool.typeId
        val strType = MCFPPBaseType.String.typeId
        val types = mapOf(
            intType to MCFPPBaseType.Int,
            boolType to MCFPPBaseType.Bool,
            strType to MCFPPBaseType.String,
        )
        val x = Symbol(SymbolId.fresh(), "x", intType, mutable = true)
        val declarations = mapOf(x.id to x)

        // Intra-block use-before-def & self-reference
        val useBeforeDef = TypedIR(
            entry = 0,
            blocks = listOf(BasicBlock(0, listOf(
                Instruction.Binary(1, "+", ValueRef.Result(intType, 2), ValueRef.Constant(intType, CompilerValue.Integral(1)), intType),
                Instruction.Read(2, Location(Place(x.id)), intType),
            ), Terminator.Return(ValueRef.Result(intType, 1)))),
            declarations = declarations,
            boundTypes = types,
        )
        assertThrows<IllegalArgumentException> { IRVerifier.verify(useBeforeDef) }

        val selfRef = TypedIR(
            entry = 0,
            blocks = listOf(BasicBlock(0, listOf(
                Instruction.Binary(1, "+", ValueRef.Result(intType, 1), ValueRef.Constant(intType, CompilerValue.Integral(1)), intType),
            ), Terminator.Return(ValueRef.Result(intType, 1)))),
            declarations = declarations,
            boundTypes = types,
        )
        assertThrows<IllegalArgumentException> { IRVerifier.verify(selfRef) }

        // Non-dominating use across CFG branches
        val nonDominating = TypedIR(
            entry = 0,
            blocks = listOf(
                BasicBlock(0, emptyList(), Terminator.Branch(ValueRef.Constant(boolType, CompilerValue.Bool(true)), 1, 2)),
                BasicBlock(1, listOf(Instruction.Read(10, Location(Place(x.id)), intType)), Terminator.Jump(3)),
                BasicBlock(2, emptyList(), Terminator.Jump(3)),
                BasicBlock(3, emptyList(), Terminator.Return(ValueRef.Result(intType, 10))),
            ),
            declarations = declarations,
            boundTypes = types,
        )
        assertThrows<IllegalArgumentException> { IRVerifier.verify(nonDominating) }

        // Non-bool branch condition
        val badBranch = TypedIR(
            entry = 0,
            blocks = listOf(
                BasicBlock(0, emptyList(), Terminator.Branch(ValueRef.Constant(intType, CompilerValue.Integral(1)), 1, 1)),
                BasicBlock(1, emptyList(), Terminator.Return(null)),
            ),
            declarations = declarations,
            boundTypes = types,
        )
        assertThrows<IllegalArgumentException> { IRVerifier.verify(badBranch) }

        // Invalid binary operation/result type
        val badBinary = TypedIR(
            entry = 0,
            blocks = listOf(BasicBlock(0, listOf(
                Instruction.Binary(1, "<", ValueRef.Constant(intType, CompilerValue.Integral(1)), ValueRef.Constant(intType, CompilerValue.Integral(2)), intType),
            ), Terminator.Return(ValueRef.Result(intType, 1)))),
            declarations = declarations,
            boundTypes = types,
        )
        assertThrows<IllegalArgumentException> { IRVerifier.verify(badBinary) }

        // Return type mismatch
        val validIr = TypedIR(
            entry = 0,
            blocks = listOf(BasicBlock(0, emptyList(), Terminator.Return(ValueRef.Constant(intType, CompilerValue.Integral(5))))),
            declarations = declarations,
            boundTypes = types,
        )
        IRVerifier.verify(validIr, MCFPPBaseType.Int)
        assertThrows<IllegalArgumentException> { IRVerifier.verify(validIr, MCFPPBaseType.String) }

        // Undeclared root on non-optional Read
        val undeclaredRead = TypedIR(
            entry = 0,
            blocks = listOf(BasicBlock(0, listOf(
                Instruction.Read(1, Location(Place(SymbolId.fresh())), intType),
            ), Terminator.Return(ValueRef.Result(intType, 1)))),
            declarations = emptyMap(),
            boundTypes = types,
        )
        assertThrows<IllegalArgumentException> { IRVerifier.verify(undeclaredRead) }
    }

    @Test fun poolComparisonSnapshotsLeftScoreWhenRhsHasSideEffects(@TempDir root: Path) = compile(root, """
        import mcfpp.minecraft.entity:*
        const a = entityPool<Zombie, S>("test:pool_a")
        const b = entityPool<Zombie, S>("test:pool_b")
        data S { var count: int = 0 }
        data Box {
            var value: int {
                get {
                    /tag @s add side_effect
                    return field
                }
            }
        }
        @Run
        func main() {
            external localLimit = 5
            a.forEach { entryA ->
                var box: Box = { value: 1 }
                b.forEach { entryB ->
                    if (entryA.state.count == entryB.state.count) {
                        /say same_pool
                    }
                }
                if (entryA.state.count == box.value) {
                    /say prop
                }
                if (entryA.state.count == localLimit) {
                    /say pure_local
                }
            }
        }
    """.trimIndent(), "26.3") { functions ->
        val commands = functions.flatten()
        // Side-effecting / outer-pool RHS must snapshot @s score before evaluating RHS
        val snapshotCount = commands.count { "scoreboard players operation " in it && "= @s ep" in it }
        assertTrue(snapshotCount >= 2, "Expected snapshots for outer pool and property getter RHS, got:\n${commands.joinToString("\n")}")
    }

    @Test fun entityPoolLookupTagCheckIdConflictAndInitGuard(@TempDir root: Path) {
        // Direct EntityPool<T, S>("dup") must not bypass entityPoolLayouts conflict check
        compile(root.resolve("conflict"), """
            import mcfpp.minecraft.entity:*
            const p1 = entityPool<Zombie, StateA>("dup")
            const p2 = EntityPool<Zombie, StateB>("dup")
            data StateA { var a: int = 0 }
            data StateB { var b: string = "x" }
        """.trimIndent(), "26.3", fails = true)

        compile(root.resolve("ok"), """
            import mcfpp.minecraft.entity:*
            const pool = entityPool<Zombie, State>("test:safe_pool")
            data State { var hp: int = 10 }
            @Run
            func main() {
                var ok = pool.init({ id: "minecraft:overworld" }, 0 100 0)
                var z = entityByUUID<Zombie>("0-0-0-0-1")
                var reg = pool.add(z, { hp: 10 })
                var h = reg.handle ?: return
                pool.withEntry(h) { e -> e.state.hp = 20 }
                pool.remove(h)
            }
        """.trimIndent(), "26.3") { functions ->
            val commands = functions.flatten()
            val initFn = functions.single { fn -> fn.any { "summon minecraft:item_display" in it } }
            assertTrue(initFn.any { "execute unless entity " in it && "summon minecraft:item_display" in it })
            assertTrue(initFn.any { it.startsWith("return run execute if entity ") })
            assertFalse("return 1" in initFn)
            assertTrue(commands.any { "tag=mcfpp.ep.live" in it && "if entity @s[" in it })
            assertTrue(commands.any { "on origin if entity @s[tag=mcfpp.ep." in it && ",tag=mcfpp.ep.live]" in it })
            assertTrue(commands.any { "tag @s add mcfpp.ep.live" in it })
            assertTrue(commands.any { "tag @s remove mcfpp.ep.live" in it })
        }
    }

    @Test fun childProjectionStripsEntityFieldProjectionPolicy(@TempDir root: Path) = compile(root, """
        import mcfpp.minecraft.entity:*
        @Run
        func main() {
            var d = entityByUUID<BlockDisplay>("0-0-0-0-1")
            d.blockState.path<string>("Name").set("minecraft:stone")
        }
    """.trimIndent(), "26.3") { functions ->
        val commands = functions.flatten()
        assertTrue(commands.any { "block_state.Name set value \"minecraft:stone\"" in it }, commands.joinToString("\n"))
        assertFalse(commands.any { "block_state set " in it }, commands.joinToString("\n"))
    }

    @Test fun nbtCopyFromValidatesNamedArgumentAndRoutesEnumAndEntityField(@TempDir root: Path) {
        compile(root.resolve("bad_arg"), """
            import mcfpp.minecraft.resource:Storage
            func main() {
                var s = Storage("test:s").dat().path<int>("v")
                var x: int = 0
                x.copyFrom(anything = s)
            }
        """.trimIndent(), "26.3", fails = true)

        compile(root.resolve("enum_and_field"), """
            import mcfpp.minecraft.entity:*
            import mcfpp.minecraft.resource:Storage
            enum Mode { idle = "idle", alert = "alert" }
            @Run
            func main() {
                var ref = Storage("test:s").dat().path<Mode>("mode")
                external mode: Mode = Mode.idle
                mode.copyFrom(source = ref)
                var d = entityByUUID<ItemDisplay>("0-0-0-0-1")
                external vr: float = 0.0f
                vr.copyFrom(d.viewRange)
            }
        """.trimIndent(), "26.3") { functions ->
            val commands = functions.flatten()
            assertTrue(commands.any { "view_range" in it }, commands.joinToString("\n"))
            assertTrue(commands.any { "execute if score " in it && "matches 1 run data modify " in it }, commands.joinToString("\n"))
        }
    }

    @Test fun referenceWriteToCompilerStorageInvalidatesBranchNarrowing() {
        CompilationSession.runIsolated {
            Project.config = ProjectConfig()
            val narrowed = MCString("x").apply {
                nbtPath = NBTPath(StorageSource("demo:other")).memberIndex("nested").memberIndex("x")
            }
            val symbol = Symbol(SymbolId.fresh(), "x", MCFPPBaseType.String.typeId, mutable = true)
            narrowed.symbol = symbol
            val rootPlace = Place(symbol.id)
            val data = StoredData(rootPlace, NBTPath(StorageSource("demo:other")))
            val fieldPlace = rootPlace.field("nested").field("x")
            narrowed.storageBinding = StorageBinding(data, fieldPlace, narrowed.nbtPath)
            val fn = top.mcfpp.model.function.Function("probe", "default.test", null)
            top.mcfpp.model.function.Function.currFunction = fn
            val literalA: MCFPPType = ConstantBinding.literalType(MCFPPBaseType.String, CompilerValue.Text("a"))!!

            BranchNarrowing.inScope {
                val scope = CompilationSession.currentState.branchNarrowing!!
                // Case 1: write to mcfpp:system invalidates narrowed var even when storage is demo:other
                scope.facts = mapOf(fieldPlace to literalA)
                assertEquals(literalA, BranchNarrowing.readType(narrowed))
                val systemRef = ReferenceValues.storageAddressEvidence("mcfpp:system", "stack_frame[0].x")!!.staticDescriptor
                ReferenceAccess.invalidateNarrowedAliases(systemRef, listOf(narrowed))
                assertNull(BranchNarrowing.readType(narrowed))

                // Case 2: write to demo:other invalidates field-projected binding via binding.data.path.source
                scope.facts = mapOf(fieldPlace to literalA)
                assertEquals(literalA, BranchNarrowing.readType(narrowed))
                val otherRef = ReferenceValues.storageAddressEvidence("demo:other", "nested.x")!!.staticDescriptor
                ReferenceAccess.invalidateNarrowedAliases(otherRef, listOf(narrowed))
                assertNull(BranchNarrowing.readType(narrowed))
            }
        }
    }

    @Test fun runtimeRepresentationAndFloatTypePredicateInference() {
        CompilationSession.runIsolated {
            Project.config = ProjectConfig()
            CompileSettings.ignoreStdLib = false
            MCFPPStringTest.readFromString("""
                import mcfpp.minecraft.entity:*
                func isTarget(x: (float | string)): bool { return x == 1.5f; }
                func check(z: EntityRef<Zombie>) {}
            """.trimIndent(), version = "26.3")
            assertEquals(0, Project.errorCount)
            val zombie = GlobalScope.getTemplate("mcfpp.minecraft.entity", "Zombie")
                ?: GlobalScope.getUnsolvedImportNamespace("mcfpp.minecraft.entity")!!.scope.getTemplate("Zombie")!!
            assertFalse(zombie.getType().hasRuntimeRepresentation)

            val optionalNeverTemplate = DataTemplate("OptNever", "default.test").apply {
                scope.putVar("x", top.mcfpp.core.lang.UnknownVar("x", MCFPPNeverType).apply { nullable = true }, true)
            }
            assertTrue(optionalNeverTemplate.getType().hasRuntimeRepresentation)
            val objWithOptionalNever = MCFPPObjectType(listOf(ObjectFieldContract("x", MCFPPNeverType, optional = true)))
            assertTrue(objWithOptionalNever.hasRuntimeRepresentation)

            val predFn = FunctionInventory.all().single { it.identifier == "isTarget" }
            assertNotNull(predFn.typePredicate)
        }
    }

    private fun compile(
        output: Path, source: String, version: String, fails: Boolean = false,
        verify: (List<List<String>>) -> Unit = {},
    ) {
        CompilationSession.runIsolated {
            Project.config = ProjectConfig()
            CompileSettings.ignoreStdLib = false
            MCFPPStringTest.readFromString(source, version = version)
            if (fails) {
                assertTrue(Project.errorCount > 0, "Expected compilation error")
                return@runIsolated
            }
            assertEquals(0, Project.errorCount)
            DatapackCreator.createDatapack(output.toString())
            val data = output.resolve(Project.config.name).resolve("data")
            val functions = Files.walk(data).use { paths ->
                paths.filter { it.toString().endsWith(".mcfunction") }.map {
                    Files.readAllLines(it).map(String::trim).filter { line -> line.isNotBlank() && !line.startsWith("#") }
                }.toList()
            }
            verify(functions)
        }
    }
}
