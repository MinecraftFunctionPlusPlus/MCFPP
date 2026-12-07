package top.mcfpp.test

import top.mcfpp.command.CommandTag
import top.mcfpp.command.Command
import top.mcfpp.optimization.CommandCostModel
import top.mcfpp.optimization.mir.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MirCodecAndNbtPathTest {
    private fun path(text: String) = assertNotNull(NbtPathParser.parse(text), text)

    @Test
    fun structuredCommandsRetainTheirInstructionUntilEdited() {
        val operation = MirInstruction.ScoreGet(MirLocation.Score("#a", "points"))
        val command = Command(operation)
        val lowering = LinkedMirProgram.Lowering()
        assertSame(operation, lowering.lower(command).op)
        command.sources = listOf("read points")
        command.tagged(CommandTag.MACRO_ARGUMENT_CAPTURE)
        val original = lowering.lower(command)
        assertSame(operation, original.op)
        assertEquals(command.sources, original.sources)
        assertEquals(setOf(CommandTag.MACRO_ARGUMENT_CAPTURE), original.tags)
        val restore = command.checkpointCommandState()
        command.prepend("execute if score #a points matches 1 run")
        assertIs<MirInstruction.Execute>(lowering.lower(command).op)
        restore()
        assertSame(original, lowering.lower(command))
        assertEquals("scoreboard players get #a points", command.analyze())
    }

    @Test
    fun prependingPartsPreservesOrderAndReplacementPoints() {
        val command = Command("say").build("original", "body")
        val prefix = Command("execute").build("@s", "executor")
        command.prepend(prefix)
        assertEquals("execute @s say original", command.toString())
        assertEquals(2, command.replace("executor" to "@a", "body" to "changed"))
        assertEquals("execute @a say changed", command.toString())
        command.removeLast()
        assertEquals(0, command.replace("body" to "missing"))
        assertEquals("@s", prefix.get("executor"))
    }

    @Test
    fun parsesAndQuotesFieldNames() {
        val cases = listOf(
            "$ir" to "$ir",
            "$call_12" to "$call_12",
            "成员１２" to "成员１２",
            "𐐀2" to "𐐀2",
            "\"space and.dot:colon\"" to "space and.dot:colon",
            "\"a\\\"b\\\\c\"" to "a\"b\\c",
            "'a\\'b\\\\c'" to "a'b\\c",
            "\"\\u0024ir\"" to "$ir",
            "\"\"" to "",
        )
        for ((input, name) in cases) {
            val parsed = path(input)
            assertEquals(listOf(name), parsed.fixedFieldChain(), input)
            assertEquals(name, parsed.firstField())
            assertEquals(parsed, path(parsed.render()))
        }
        assertEquals("\"$ir\"", path("$ir").render())
        assertEquals("abc_X-+0", path("'abc_X-+0'").render())
        for (invalid in listOf("$(x)", "\"$(x)\"", "a.$(x)", "a b", "a:b", "a.", "'unterminated", "arr[-]"))
            assertNull(NbtPathParser.parse(invalid), invalid)
        assertEquals("minecraft:chests", StorageId.normalize("chests"))
        assertEquals("demo:chests", StorageId.normalize("demo:chests"))
    }

    @Test
    fun parsesListAndCompoundFilters() {
        val filter = path("""Items[{id:"minecraft:stone"}].count""")
        assertIs<NbtSegment.Filter>(filter.segments[1])
        assertEquals(filter, path(filter.render()))
        assertEquals(NbtSegment.Index(-1), path("Items[-1]").segments.last())
        assertEquals(NbtSegment.AllElements, path("Items[]").segments.last())
        for (text in listOf("""{Tags:["a"]}""", """{Tags:["a"]}.Inventory""", """foo.{Tags:["a"]}""", """foo{Tags:["a"]}""")) {
            val parsed = path(text)
            assertEquals(parsed, path(parsed.render()))
            assertNull(parsed.fixedFieldChain())
        }
        assertNotNull(path("""{Tags:["a"]}""").rootFilter)
        assertNull(NbtPathParser.parse("""Items[{id:"minecraft:stone"]"""))
    }

    @Test
    fun comparesStructuralPathsAndExtractsFrameSlots() {
        val all = path("Items[].id")
        assertTrue(all.overlaps(path("Items[0].id")))
        assertTrue(all.overlaps(path("""Items[{id:"stone"}].id""")))
        assertTrue(path("""Items[{id:"stone"}].id""").overlaps(path("Items[-1]")))
        assertFalse(all.overlaps(path("Items[0].count")))
        assertFalse(path("Items[0]").overlaps(path("Items[1]")))
        assertTrue(path("""{Tags:["a"]}""").overlaps(path("Items")))
        assertTrue(path("Items").isPrefixOf(all))
        assertTrue(path("Items[0]").isPrefixOf(path("Items[0].id")))
        assertFalse(path("Items[0]").isPrefixOf(path("Items[1].id")))
        assertEquals(0 to path("$ir.slot"), path("stack_frame[0].\"$ir\".slot").asFrameSlot())
        assertEquals(2 to NbtPath(segments = emptyList()), path("stack_frame[2]").asFrameSlot())
        for (noSlot in listOf("stack_frame[-1].$ir", "stack_frame[].$ir", "{}.stack_frame[0]", "other.stack_frame[0]"))
            assertNull(path(noSlot).asFrameSlot())
    }

    @Test
    fun compoundFiltersKeepFollowingFieldsAligned() {
        val plain = path("foo.bar")
        for (filtered in listOf(path("""foo{Tags:["a"]}.bar"""), path("""foo.{Tags:["a"]}.bar"""))) {
            assertTrue(filtered.overlaps(plain))
            assertTrue(plain.overlaps(filtered))
            assertFalse(filtered.overlaps(path("foo.other")))
            assertTrue(plain.isPrefixOf(filtered))
            assertFalse(filtered.isPrefixOf(plain))
        }
    }

    @Test
    fun executeConsumesRunOperandsAtTheirExactArity() {
        val holder = "execute if score run obj matches 1 run say ok"
        val op = assertIs<MirInstruction.Execute>(MirCodec.parse(holder).op)
        assertEquals(listOf(ExecuteClause.IfScoreMatches(false, MirLocation.Score("run", "obj"), "1")), op.clauses)
        assertEquals(MirInstruction.Opaque("say ok"), op.body)
        val compare = "execute as run if score player run = run run store success score run run run say  ok"
        val clauses = assertIs<MirInstruction.Execute>(MirCodec.parse(compare).op)
        assertEquals(3, clauses.clauses.size)
        assertEquals(ExecuteClause.As("run"), clauses.clauses[0])
        assertEquals(ExecuteClause.IfScoreCompare(false, MirLocation.Score("player", "run"), "=", MirLocation.Score("run", "run")),
            clauses.clauses[1])
        assertEquals(ExecuteClause.StoreScore(StoreKind.SUCCESS, MirLocation.Score("run", "run")), clauses.clauses[2])
        assertEquals(compare, MirCodec.render(clauses))
        val terminal = assertIs<MirInstruction.Execute>(MirCodec.parse("execute unless data storage run run").op)
        assertEquals(MirInstruction.ConditionResult, terminal.body)
        assertEquals("execute unless data storage run run", MirCodec.render(terminal))
    }

    @Test
    fun parsesBlockAddressesInDataCommandsAndExecuteClauses() {
        val get = assertIs<MirInstruction.DataGet>(MirCodec.parse("data get block ~ ~ ~ Items[0]").op)
        assertEquals(MirLocation.Nbt(MirLocation.NbtTarget.Block("~", "~", "~"), path("Items[0]")), get.target)
        val command = "execute if data block 1 2 3 run store result block ~ ~ ~ run int 1 run data remove block 1 2 3 CustomName"
        val execute = assertIs<MirInstruction.Execute>(MirCodec.parse(command).op)
        assertEquals(ExecuteClause.IfData(false, MirLocation.NbtTarget.Block("1", "2", "3"), path("run")), execute.clauses[0])
        assertEquals(ExecuteClause.StoreNbt(StoreKind.RESULT,
            MirLocation.Nbt(MirLocation.NbtTarget.Block("~", "~", "~"), path("run")), "int", "1"), execute.clauses[1])
        assertIs<MirInstruction.DataRemove>(execute.body)
        assertEquals(command, MirCodec.render(execute))
        val modify = "data modify block 1 2 3 Items insert -1 from block ~ ~ ~ Items[-1]"
        val op = assertIs<MirInstruction.DataModify>(MirCodec.parse(modify).op)
        assertEquals(-1, op.insertIndex)
        assertIs<DataSource.From>(op.source)
        assertEquals(modify, MirCodec.render(op))
    }

    @Test
    fun keepsSpellingAndCommandTagsOnParsedStatements() {
        val line = "data modify storage mcfpp:system stack_frame[0].\"$ir\" set value 1"
        val tags = setOf(CommandTag.REFERENCE_DESCRIPTOR_ASSIGNMENT)
        val statement = MirCodec.parse(line, tags)
        val op = assertIs<MirInstruction.DataModify>(statement.op)
        assertEquals(MirLocation.FrameSlot(0, path("$ir")), op.target)
        assertEquals(tags, statement.tags)
        assertEquals(line, MirCodec.render(statement))
        assertEquals(line.dropLast(1) + "2", MirCodec.render(statement.copy(op = op.copy(source = DataSource.Value("2")))))

        val call = "return run function demo:next with storage mcfpp:system stack_frame[0]"
        assertEquals(MirInstruction.Call("demo:next", "with storage mcfpp:system stack_frame[0]", true), MirCodec.parse(call).op)
        val display = """return run title @a actionbar {text:"hello world",extra:[{text:"!"}]}"""
        assertEquals(DisplayKind.ACTIONBAR, assertIs<MirInstruction.Tellraw>(MirCodec.parse(display).op).kind)
        val tellraw = """tellraw @s {text:"hello world"}"""
        assertEquals(MirInstruction.Tellraw("@s", """{text:"hello world"}"""), MirCodec.parse(tellraw).op)
        val macro = "  $data get storage demo:value $(path)"
        assertEquals(MirInstruction.Opaque(macro, true), MirCodec.parse(macro).op)
        for (text in listOf(call, display, tellraw, macro, "  scoreboard  players set run o +01  ",
            "data get block 1 2 3", "data modify storage demo:x 'odd.key' set string entity @s CustomName -5 -1",
            """execute store result score temp_1 o run compute default integer {type:"minecraft:from_float",input:2.0}""",
            """tellraw @a [{text:"a \"word\""}, {text:"!"}]""", "# a comment", "  unsupported  command  ")) {
            assertEquals(text, MirCodec.render(MirCodec.parse(text)), text)
        }
    }

    @Test
    fun countsExactReferencesAndKeepsTheEffectsOfBothOperands() {
        val functions = mapOf("demo:entry" to listOf(
            "scoreboard players operation temp_1 points += temp_10 points",
            "execute if score temp_10 points matches 0 run scoreboard players get * other",
            "tellraw @s {score:{objective:\"points\",name:\"temp_10\"}}",
            "data modify storage mcfpp:system stack_frame[0].temp_1 set from storage mcfpp:system stack_frame[0].temp_10",
            "say temp_1 demo:leaf",
            "function demo:leaf",
            "return run function demo:leaf10",
        ).map { MirCodec.parse(it) }, "demo:leaf" to emptyList(), "demo:leaf10" to emptyList())
        val mir = MirAnalysis(functions,
            macros = mapOf("m" to "$function demo:leaf_$(suffix)"),
            jsonResources = mapOf("data/demo/tags/function/load.json" to """{"values":["demo:leaf10"]}"""))
        assertEquals(mapOf("temp_1" to 1, "temp_10" to 3, "*" to 1), mir.exactScoreHolderCounts)
        assertEquals(mapOf("temp_1" to 1, "temp_10" to 1), mir.exactFrameFieldCounts)
        assertEquals(mapOf("demo:leaf" to 1, "demo:leaf10" to 2), mir.functionReferenceCounts)
        val effects = mir.instructionEffects.getValue("demo:entry")
        val dest = MirLocation.Score("temp_1", "points")
        assertEquals(setOf(dest), effects[0].scoreWrites)
        assertEquals(setOf(dest, MirLocation.Score("temp_10", "points")), effects[0].scoreReads)
        assertEquals(setOf("other"), effects[1].wildcardScoreObjectives)
        assertEquals(setOf("demo:leaf_"), mir.instructionEffects.getValue("mcfpp:dynamic/m").single().dynamicCallPrefixes)
        val whole = mir.effects(MirCodec.parse("data get storage mcfpp:system stack_frame[]").op)
        assertEquals(whole.nbtReads, whole.wholeFrameEscapes)
    }

    @Test
    fun frameIsolationDecodesProvidersAndTextAndFollowsCalls() {
        val caller = "demo:caller"
        val leaf = "demo:leaf"
        val reader = listOf(
            "data modify storage demo:out value set compute default float {path:\"stack_frame[0].$ir\",storage:\"mcfpp:system\",type:\"minecraft:storage\"}",
            """tellraw @s {nbt:"stack_frame[0].\u0024call_12",storage:"mcfpp:\u0073ystem",interpret:false}""",
        ).map { MirCodec.parse(it) }
        val framed = listOf(
            "data modify storage mcfpp:system stack_frame prepend value {}",
            "function $leaf",
            "data remove storage mcfpp:system stack_frame[0]",
        ).map { MirCodec.parse(it) }
        val analysis = MirAnalysis(mapOf(caller to framed, leaf to reader, "demo:independent" to listOf(MirCodec.parse("say ok"))))
        assertEquals(setOf(caller, leaf), analysis.frameObservers("mcfpp:system"))
        assertEquals(setOf("demo:independent"), analysis.frameIndependentCalls())
        assertTrue(analysis.checkFrameIsolation(caller, framedTarget = leaf, unusedMember = "$ir10"))
        assertFalse(analysis.checkFrameIsolation(caller, framedTarget = leaf, unusedMember = "$ir"))
        assertFalse(analysis.checkFrameIsolation(caller, unusedMember = "$call_12"))
        assertFalse(analysis.checkFrameIsolation(leaf))
        assertTrue(analysis.checkFrameIsolation(leaf, checkFrameDepth = false))
        assertEquals(mapOf("$ir" to 1, "$call_12" to 1), analysis.exactFrameFieldCounts)
        assertEquals(setOf(MirLocation.FrameSlot(0, path("$ir"))), analysis.instructionEffects.getValue(leaf)[0].nbtReads)

        val seed = """data modify storage mcfpp:system stack_frame prepend value {desc:{path:"stack_frame[0].$ir",storage:"mcfpp:system"}}"""
        val seeded = MirAnalysis(mapOf(caller to listOf(MirCodec.parse(seed), framed.last())))
        assertFalse(seeded.checkFrameIsolation(caller, unusedMember = "$ir", checkFrameDepth = false))
    }

    @Test
    fun inspectsLiteralTextAndMirrorsCommandCosts() {
        val text = """[{text:"hello "},{text:"world",extra:[{text:"!"}]}]"""
        assertTrue(MirJsonInspectors.isLiteralText(text))
        assertEquals("hello world!", MirJsonInspectors.compactPlainText(text))
        assertFalse(MirJsonInspectors.isLiteralText("""{score:{name:"temp_1",objective:"o"}}"""))
        assertEquals(listOf(MirLocation.Score("temp_1", "o")),
            MirJsonInspectors.extractScoreRefs("""{score:{name:"temp_1",objective:"o"}}"""))
        val commands = listOf(
            "scoreboard players set player obj 2",
            "execute if data storage mcfpp:system stack_frame[0].test run data get entity @p Health",
            "function demo:call with storage mcfpp:system stack_frame[0]",
            "$data get storage demo:x $(path)",
            "# comment",
        )
        val model = CommandCostModel()
        val estimator = MirCostEstimator(model)
        val macroCost = model.storage + model.macroBase + commands[3].length * model.macroCharacter + model.macroArgument
        val mixedCost = model.command + model.playerNbt + model.storage + macroCost + 3 * model.macroFunctionCommand
        assertEquals(mixedCost, estimator.cost(commands.map { MirCodec.parse(it).op }), 1e-9)
        assertEquals(model.entityNbt, estimator.cost(MirCodec.parse("data get block ~ ~ ~ Items[0]").op))
    }

    private companion object {
        const val ir = "\$ir"
        const val ir10 = "\$ir10"
        const val call_12 = "\$call_12"
        const val data = "\$data"
        const val function = "\$function"
    }
}
