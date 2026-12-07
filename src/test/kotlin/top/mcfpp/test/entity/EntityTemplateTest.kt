package top.mcfpp.test.entity

import top.mcfpp.Project
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.ContextCommandExecutor
import top.mcfpp.io.DatapackCreator
import top.mcfpp.io.LibBinWriter
import top.mcfpp.analysis.InheritanceContractValidator
import top.mcfpp.core.lang.entity.EntityTemplates
import top.mcfpp.model.compound.DataTemplate
import java.nio.file.Files
import top.mcfpp.util.LogProcessor
import kotlin.test.*

class EntityTemplateTest {
    @Test fun literalSummonMergesOverridesWithoutMutatingTemplateDefaults() {
        MCFPPStringTest.readFromString("""
            namespace fixture.entityliteral
            import mcfpp.minecraft.entity:*
            entity Marker: BlockDisplay {
                entity var count: int = 20
                constructor(n: nbt): BlockDisplay(n)
            }
            func main() {
                var template = Marker({nested: {keep: 1, replace: 2}, Tags: ["caller"]})
                var first = template.summon({nested: {replace: 3}})
                var second = template.summon({})
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val machine = execute("fixture.entityliteral:main")
        val displays = machine.entities.filter { it.type == "minecraft:block_display" }
        assertEquals(2, displays.size)
        for ((index, display) in displays.withIndex()) {
            assertEquals(setOf("caller", "mcfpp.entity.fixture.entityliteral+3a+Marker"), display.tags)
            assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("fixture.entityliteral:Marker"),
                machine.readEntity(display.name, "data.mcfpp.type"))
            assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(1), machine.readEntity(display.name, "nested.keep"))
            assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(3 - index), machine.readEntity(display.name, "nested.replace"))
            assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(20),
                machine.readEntity(display.name, """data.mcfpp."fixture.entityliteral:Marker".count"""))
        }
    }

    private val declarations = """
        namespace fixture.entitytemplates
        import mcfpp.minecraft.entity:*
        func stoneDisplayData(n: nbt): nbt {
            var defaults: nbt = {block_state: {Name: "minecraft:stone"}}
            return defaults.merge(n)
        }
        entity StoneDisplay: BlockDisplay {
            var initialCount: int = 10
            entity var count: int = initialCount
            private entity var consumed: int = 0
            constructor(n: nbt): BlockDisplay(stoneDisplayData(n))
            entity func consume() {
                this.count -= 1
                this.consumed += 1
            }
            entity func consumedCount(): int { return this.consumed }
            entity func sayImStone() {
                /say Im stone
            }
            func configure(n: int) { this.initialCount = n }
        }
        entity PolishedStoneDisplay: StoneDisplay {
            constructor(n: nbt): StoneDisplay(n)
        }
    """.trimIndent()

    @Test fun templatesConstructAndSummonTypedReferences() {
        MCFPPStringTest.readFromString(declarations + "\n" + """
            func keep(ref: EntityRef<StoneDisplay>): EntityRef<BlockDisplay> { return ref }
            func inherited() {
                var child = PolishedStoneDisplay({})
                var ref = child.summon({})
                keep(ref)
            }
            func main() {
                var template = StoneDisplay({block_state: {Name: "minecraft:stone"}})
                template.configure(20)
                var a = template.summon({})
                var b = template.summon({})
                a.consume()
                a.sayImStone()
                tp(a, 1 2 3)
                var count: int = a.count
                keep(b)
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val template = GlobalScope.localNamespaces.getValue("fixture.entitytemplates").scope.getTemplate("StoneDisplay")!!
        assertTrue(template.isEntityTemplate)
        assertTrue(template.scope.getVar("count")!!.isEntityMember)
        assertFalse(template.scope.getVar("initialCount")!!.isEntityMember)
    }

    @Test fun entityReceiverEscapesByUuidAndSurvivesAnExecutorChange() {
        MCFPPStringTest.readFromString("""
            namespace fixture.receiver
            import mcfpp.minecraft.entity:*
            entity Marker: BlockDisplay {
                entity var count: int = 20
                entity func self(): EntityRef<Marker> { return this }
                entity func decrement() { this.count -= 1 }
                entity func fromOther() {
                    @e.tag("other").forEach { ctx ->
                        this.decrement()
                        var observed = this.count
                        /scoreboard players set #observed fixture ${'$'}{observed}
                    }
                }
            }
            func main() {
                var first = Marker().summon({})
                var second = Marker().summon({Tags: ["other"]})
                var exported = first.self()
                exported.fromOther()
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val machine = execute("fixture.receiver:main")
        val displays = machine.entities.filter { it.type == "minecraft:block_display" }
        assertEquals(listOf(19, 20), displays.map {
            (machine.readEntity(it.name, """data.mcfpp."fixture.receiver:Marker".count""") as top.mcfpp.nbt.tags.primitive.IntTag).value
        })
        assertEquals(19, machine.values["#observed fixture"])
        assertTrue(machine.executed.any { it == "data modify storage mcfpp:system stack_frame[0].return set from entity @s UUID" })
    }

    @Test fun ordinarySummonWrapperMergesCallerDataLast() {
        MCFPPStringTest.readFromString("""
            namespace fixture.entityoverride
            import mcfpp.minecraft.entity:*
            entity BaseStone: BlockDisplay {}
            entity CustomStone: BaseStone {
                func spawnCustom(d: nbt): EntityRef<CustomStone> {
                    var defaults: nbt = {foo: 1, nested: {keep: 2, replace: 3}}
                    return this.summon(defaults.merge(d))
                }
                entity func speak() {
                    /say custom
                }
            }
            entity InheritedStone: CustomStone {}
            func spawn(d: nbt) {
                var ref = CustomStone().spawnCustom(d)
                ref.speak()
            }
            func main() {
                spawn({foo: 4, nested: {replace: 5}, Tags: ["runtime_caller"]})
                var child = InheritedStone().spawnCustom({foo: 6})
                child.speak()
                var empty = CustomStone().spawnCustom({})
                empty.speak()
                var plain = BaseStone().summon({foo: 7})
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        for (name in listOf("BaseStone", "CustomStone", "InheritedStone")) {
            val template = GlobalScope.localNamespaces.getValue("fixture.entityoverride").scope.getTemplate(name)!!
            val summon = template.scope.functions.getValue("summon").single { it is EntityTemplates.SummonFunction }
            assertSame(template, summon.owner)
            assertFalse(summon.isOverride)
        }
        val machine = execute("fixture.entityoverride:main")
        val displays = machine.entities.filter { it.type == "minecraft:block_display" }
        assertEquals(4, displays.size)
        val first = displays[0].name
        val second = displays[1].name
        assertEquals(setOf("runtime_caller", "mcfpp.entity.fixture.entityoverride+3a+CustomStone",
            "mcfpp.entity.fixture.entityoverride+3a+BaseStone"), displays[0].tags)
        assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("fixture.entityoverride:CustomStone"),
            machine.readEntity(first, "data.mcfpp.type"))
        assertTrue(machine.executed.any { it == "tag @s add mcfpp.entity.fixture.entityoverride+3a+CustomStone" })
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(4), machine.readEntity(first, "foo"))
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(2), machine.readEntity(first, "nested.keep"))
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(5), machine.readEntity(first, "nested.replace"))
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(6), machine.readEntity(second, "foo"))
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(2), machine.readEntity(second, "nested.keep"))
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(1), machine.readEntity(displays[2].name, "foo"))
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(7), machine.readEntity(displays[3].name, "foo"))
        assertEquals(3, machine.messages.count { it == "custom" })
    }

    private fun execute(entry: String): ContextCommandExecutor {
        val output = Files.createTempDirectory("mcfpp-entity-summon-")
        DatapackCreator.createDatapack(output.toString())
        val functions = linkedMapOf<String, List<String>>()
        Files.walk(output).use { paths -> paths.filter { Files.isRegularFile(it) && it.toString().endsWith(".mcfunction") }.forEach { file ->
            val names = output.relativize(file).map { it.toString() }
            val data = names.indexOf("data")
            if (data >= 0 && names.getOrNull(data + 2) == "function")
                functions["${names[data + 1]}:${names.drop(data + 3).joinToString("/").removeSuffix(".mcfunction")}"] = Files.readAllLines(file)
        } }
        return ContextCommandExecutor(listOf("function default:load", "function $entry"), functions,
            macros = Project.macroFunction.toMap(), commandBudget = 60_000)
    }

    @Test fun nbtMergeReturnsAnIndependentRecursiveCopy() {
        MCFPPStringTest.readFromString("""
            namespace fixture.nbtmerge
            func merge(base: nbt, incoming: nbt) {
                var memberResult = base.merge(incoming)
                /data modify storage fixture:merge original set value ${'$'}{base}
                /data modify storage fixture:merge incoming set value ${'$'}{incoming}
                /data modify storage fixture:merge member set value ${'$'}{memberResult}
            }
            func main() {
                merge({nested: {keep: 1, replace: 2}, values: [1, 2]}, {nested: {replace: 3}, values: [4]})
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val machine = execute("fixture.nbtmerge:main")
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(2), machine.readStorage("fixture:merge", "original.nested.replace"))
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(3), machine.readStorage("fixture:merge", "incoming.nested.replace"))
        assertEquals(2, (machine.readStorage("fixture:merge", "original.values").value as List<*>).size)
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(1), machine.readStorage("fixture:merge", "member.nested.keep"))
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(3), machine.readStorage("fixture:merge", "member.nested.replace"))
        assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(4), machine.readStorage("fixture:merge", "member.values[0]"))
        assertEquals(1, (machine.readStorage("fixture:merge", "member.values").value as List<*>).size)
    }

    @Test fun templateAndEntityMembersRequireTheCorrectReceiver() {
        for (invalid in listOf("template.consume()", "template.count = 1", "ref.configure(1)", "ref.initialCount = 1", "ref.consumed = 1")) {
            val diagnostics = LogProcessor.beginDiagnosticCapture().use { capture ->
                MCFPPStringTest.readFromString(declarations + "\n" + """
                    func main() {
                        var template = StoneDisplay({})
                        var ref = template.summon({})
                        $invalid
                    }
                """.trimIndent(), version = "26.3")
                capture.seal().diagnostics
            }
            assertTrue(Project.errorCount > 0, invalid)
            assertTrue(diagnostics.isNotEmpty(), invalid)
        }
    }

    @Test fun summonsCopyCurrentTemplateStateAndMethodsUseTheReferencedEntity() {
        MCFPPStringTest.readFromString(declarations + "\n" + """
            func main() {
                var template = StoneDisplay({data: {qwq: 1}})
                template.initialCount = 20
                var a = template.summon({})
                template.initialCount = 30
                var b = template.summon({})
                a.consume()
                a.sayImStone()
                var aCount = a.count
                var bCount = b.count
                var consumed = a.consumedCount()
                /scoreboard players set a fixture ${'$'}{aCount}
                /scoreboard players set b fixture ${'$'}{bCount}
                /scoreboard players set consumed fixture ${'$'}{consumed}
                if (a.checkType<StoneDisplay>() && a.checkType<BlockDisplay>()) {
                    /say types-good
                }
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val output = Files.createTempDirectory("mcfpp-entity-template-")
        DatapackCreator.createDatapack(output.toString())
        val functions = linkedMapOf<String, List<String>>()
        Files.walk(output).use { paths -> paths.filter { Files.isRegularFile(it) && it.toString().endsWith(".mcfunction") }.forEach { file ->
            val names = output.relativize(file).map { it.toString() }
            val data = names.indexOf("data")
            if (data >= 0 && names.getOrNull(data + 2) == "function")
                functions["${names[data + 1]}:${names.drop(data + 3).joinToString("/").removeSuffix(".mcfunction")}"] = Files.readAllLines(file)
        } }
        val main = functions.getValue("fixture.entitytemplates:main")
        assertFalse(main.any { it.startsWith("function ") && "/_init_stonedisplay_" in it }, main.joinToString("\n"))
        assertFalse(main.any { it.endsWith(" merge value {}") }, main.joinToString("\n"))
        val commands = functions.values.flatten()
        val typeTags = commands.flatMap { command ->
            Regex("""mcfpp\.entity\.[A-Za-z0-9_.+\-]+""").findAll(command)
                .filter { command.startsWith("tag @s add ") || command.startsWith("data merge entity @s ") }
                .map { it.value }.toList()
        }
        assertTrue(typeTags.isNotEmpty() && typeTags.all { it.matches(Regex("[A-Za-z0-9_.+\\-]+")) })
        assertTrue(typeTags.none { it.startsWith("mcfpp.entity.mcfpp.minecraft.entity+") })
        assertTrue(commands.any { command -> typeTags.any { "@s[tag=$it]" in command } })
        val machine = ContextCommandExecutor(listOf("function default:load", "function fixture.entitytemplates:main"), functions,
            macros = Project.macroFunction.toMap(), commandBudget = 60_000)
        assertEquals(19, machine.values["a fixture"])
        assertEquals(30, machine.values["b fixture"])
        assertEquals(1, machine.values["consumed fixture"])
        val displays = machine.entities.filter { it.type == "minecraft:block_display" }
        assertEquals(2, displays.size)
        for (display in displays) {
            assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(1), machine.readEntity(display.name, "data.qwq"))
            assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("minecraft:stone"), machine.readEntity(display.name, "block_state.Name"))
        }
        assertContains(machine.messages, "Im stone")
        assertContains(machine.messages, "types-good")
    }

    @Test fun exportedTemplatesKeepEntityMembersAndParentConstructorDelegation() {
        val includes = Project.config.includes
        try {
            MCFPPStringTest.readFromString(declarations + "\n" + """
                func spawn(n: nbt): EntityRef<StoneDisplay> {
                    return StoneDisplay(n).summon({})
                }
            """.trimIndent(), version = "26.3")
            assertEquals(0, Project.errorCount)
            val output = Files.createTempDirectory("mcfpp-entity-template-library-")
            LibBinWriter.write(output.toString())
            Project.config.includes = arrayListOf(output.toString())
            MCFPPStringTest.readFromString("""
                namespace fixture.consumer
                import fixture.entitytemplates:*
                func main() {
                    var ref = spawn({})
                    ref.consume()
                    var template = PolishedStoneDisplay({})
                    var another = template.summon({})
                    another.sayImStone()
                }
            """.trimIndent(), version = "26.3")
            assertEquals(0, Project.errorCount)
        } finally {
            Project.config.includes = includes
        }
    }

    @Test fun exportedReceiverWrappersKeepTheirLocalIntrinsicSummon() {
        val includes = Project.config.includes
        try {
            MCFPPStringTest.readFromString("""
                namespace fixture.entityoverrideexport
                import mcfpp.minecraft.entity:*
                entity Base: BlockDisplay {}
                entity Child: Base {
                    func spawnCustom(d: nbt): EntityRef<Child> {
                        var defaults: nbt = {foo: 1}
                        return this.summon(defaults.merge(d))
                    }
                }
                func make(): EntityRef<Child> { return Child().spawnCustom({}) }
            """.trimIndent(), version = "26.3")
            assertEquals(0, Project.errorCount)
            val output = Files.createTempDirectory("mcfpp-entity-override-library-")
            LibBinWriter.write(output.toString())
            Project.config.includes = arrayListOf(output.toString())
            MCFPPStringTest.readFromString("""
                namespace fixture.entityoverrideconsumer
                import fixture.entityoverrideexport:*
                func main() { var ref = Child().spawnCustom({bar: 2}) }
            """.trimIndent(), version = "26.3")
            assertEquals(0, Project.errorCount)
            val child = assertNotNull(GlobalScope.getTemplate("fixture.entityoverrideexport", "Child"))
            val summon = child.scope.functions.getValue("summon").single { it is EntityTemplates.SummonFunction }
            assertSame(child, summon.owner)
            assertFalse(summon.isOverride)
        } finally {
            Project.config.includes = includes
        }
    }

    @Test fun intrinsicSummonDeclarationsBelongToEachReceiverWithoutOverrideMetadata() {
        Project.init()
        val root = DataTemplate("Entity", "mcfpp.minecraft.entity").apply { isEntityTemplate = true }
        val child = DataTemplate("Child", "fixture.intrinsic").apply { isEntityTemplate = true; extends(root) }
        EntityTemplates.installDefaultSummon(child)
        val original = root.scope.functions.getValue("summon").single()
        val local = child.scope.functions.getValue("summon").single()
        assertNotSame(original, local)
        assertSame(child, local.owner)
        assertFalse(original.isOverride)
        assertFalse(local.isOverride)
        assertTrue(InheritanceContractValidator.check(child).isValid)
        EntityTemplates.installDefaultSummon(child)
        assertSame(local, child.scope.functions.getValue("summon").single())
    }
}
