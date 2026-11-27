package top.mcfpp.test

import kotlin.test.*
import kotlin.test.Test
import top.mcfpp.command.FloatProviders
import top.mcfpp.nbt.tags.primitive.FloatTag
import top.mcfpp.optimization.*
import top.mcfpp.optimization.mir.*
import top.mcfpp.test.util.ScoreCommandExecutor
import top.mcfpp.test.util.ContextCommandExecutor

class TemporaryCopiesTest {
    @Test fun foldsFrameRecordsAcrossCallsThatWriteOtherSlots() {
        val root = "storage mcfpp:system stack_frame[0]"
        val first = "data modify $root.record set value {nested:{left:1}}"
        val change = "data modify $root.record.nested.right set value 2"
        val call = "function demo:update"
        val copy = "data modify $root.result set from $root.record.nested"
        val merge = "data modify $root.result merge value {left:3}"
        fun fold(callee: String): List<String> {
            val body = listOf(first, change, call, copy, merge).map(MirCodec::parse)
            return MirRecordFolding.fold(body, MirAnalysis(mapOf("demo:update" to listOf(MirCodec.parse(callee)))))
                .map(MirCodec::render)
        }
        val known = fold("data modify $root.other set value 9")
        assertEquals(3, known.size, known.toString())
        assertEquals("""data modify $root.result set value {"left":3,"right":2}""", known.last())
        for (callee in listOf("data modify $root.record.nested.left set value 4", "function external:unknown"))
            assertEquals(listOf(copy, merge), fold(callee).takeLast(2))
    }

    @Test fun cleansDeadEntityScoreLoadsAtLinkTimeAndKeepsBroadReaders() {
        val dead = "execute store result score temp_1 out run data get entity @s Health 1"
        val live = "execute store result score temp_2 out run data get entity @s Air 1"
        val use = "execute if score temp_2 out matches 1 run say live"
        fun optimize(vararg commands: String): List<String> {
            val program = LinkedMirProgram.fromBodies(mapOf("demo:entry" to commands.map(MirCodec::parse)))
            program.optimize(program.ids, emptySet(), emptyList(), null, OptimizationConfig())
            return program.bodies.getValue("demo:entry").map(MirCodec::render)
        }
        assertEquals(listOf(live, use), optimize(dead, live, use))
        val broad = "scoreboard players reset * out"
        assertEquals(listOf(dead, broad), optimize(dead, broad))
        val storage = dead.replace("entity @s Health", "storage demo:values health")
        assertEquals(listOf("say independent"), optimize(storage, "say independent", storage))
    }

    @Test fun forwardsSingleUseScoreCopiesAcrossIndependentCommands() {
        val save = "scoreboard players operation temp_1 out = acc out"
        val independent = "scoreboard players add unrelated out 1"
        val restore = "scoreboard players operation acc out = temp_1 out"
        val copy = "scoreboard players operation result out = temp_1 out"
        val clobber = "execute if data storage demo:input enabled run scoreboard players set acc out 9"
        val load = "execute store result score temp_2 out run data get storage demo:input value 1"
        val consume = "scoreboard players operation result out = temp_2 out"
        fun optimize(vararg lines: String) = module(mapOf("demo:entry" to lines.map(MirCodec::parse)), emptyList())
            .getValue("demo:entry").let(MirDeadStoreAndLoad::compact).map(MirCodec::render)

        assertEquals(listOf(independent), optimize(save, independent, restore))
        assertEquals(listOf(independent, "scoreboard players operation result out = acc out"), optimize(save, independent, copy))
        assertEquals(listOf(save, clobber, copy), optimize(save, clobber, copy))
        assertEquals(listOf(load.replace("temp_2", "result")), optimize(load, consume))
        assertEquals(listOf(load.replace("temp_2 out", "result other")),
            optimize(load, consume.replace("result out", "result other")))
        val observer = "scoreboard players get temp_2 out"
        assertEquals(listOf(load, consume.replace("result out", "result other"), observer),
            optimize(load, consume.replace("result out", "result other"), observer))
    }

    @Test fun forwardsPrivateCopiesIntoGuardedAndUnguardedProviders() {
        val source = MirLocation.Score("entry", "input")
        val destination = MirLocation.Score("loop.local", "out")
        val load = "execute store result score ${source.render()} run data get storage demo:input values[0] 1"
        val copy = "scoreboard players operation ${destination.render()} = ${source.render()}"
        val independent = "scoreboard players operation remainder out %= #2 constants"
        val clobber = "execute if data storage demo:input enabled run scoreboard players set ${source.render()} 9"
        fun append(score: MirLocation.Score) = "data modify storage demo:output values append compute default integer " +
            FloatProviders.scoreProvider(score.player, score.objective)
        fun forward(lines: List<String>, privateScores: Set<MirLocation.Score> = setOf(destination),
                    observers: List<String> = emptyList()): List<String> {
            val body = lines.map(MirCodec::parse)
            val analysis = MirAnalysis(mapOf("demo:entry" to body, "demo:observer" to observers.map(MirCodec::parse)))
            return MirCopyPropagationScores.forwardTemporaryCopies(body, analysis, privateScores).map(MirCodec::render)
        }
        for (guard in listOf("", "execute if score remainder out matches 0 run ")) {
            val read = guard + append(destination)
            val commands = listOf(load, copy, independent, read)
            assertEquals(listOf(load, independent, guard + append(source)), forward(commands))
            assertEquals(commands, forward(commands, privateScores = emptySet()))
            assertEquals(commands, forward(commands, observers = listOf("scoreboard players reset * out")))
            assertEquals(commands, forward(commands, observers = listOf("scoreboard players get ${destination.render()}")))
            val changed = listOf(load, copy, clobber, read)
            assertEquals(changed, forward(changed))
        }
    }

    @Test fun forwardsScoreReadsIntoStoresArithmeticAndConditions() {
        val seed = "scoreboard players set local in 3"
        val copy = "scoreboard players operation temp_1 out = local in"
        val store = "execute store result storage demo:output return int 1 run scoreboard players get temp_1 out"
        fun forward(vararg lines: String): List<String> {
            val body = lines.map(MirCodec::parse)
            return MirCopyPropagationScores.forwardTemporaryCopies(body, MirAnalysis(mapOf("demo:entry" to body)))
                .map(MirCodec::render)
        }
        val reads = listOf(store,
            "execute if score temp_1 out matches 3 run say yes",
            "execute unless score temp_1 out < limit out run say yes",
            "execute if score limit out >= temp_1 out run say yes") +
            listOf("=", "+=", "-=", "*=", "/=", "%=").map { "scoreboard players operation acc out $it temp_1 out" }
        for (read in reads) assertEquals(listOf(seed, read.replace("temp_1 out", "local in")), forward(seed, copy, read))
        val aliased = "scoreboard players operation local in += temp_1 out"
        assertEquals(listOf(seed, "scoreboard players operation local in += local in"), forward(seed, copy, aliased))
        val guardedWrite = "execute as @a if score temp_1 out matches 3 run scoreboard players add local in 1"
        assertEquals(listOf(seed, copy, guardedWrite), forward(seed, copy, guardedWrite))
        val swap = "scoreboard players operation acc out >< temp_1 out"
        assertEquals(listOf(seed, copy, swap), forward(seed, copy, swap))
        assertEquals(listOf(copy, store), forward(copy, store))
    }

    @Test fun seedsNestedFrameLiteralsAndElidesAnEmptyFrameBetweenCommands() {
        val push = "data modify storage mcfpp:system stack_frame prepend value {}"
        val pop = "data remove storage mcfpp:system stack_frame[0]"
        val root = """storage mcfpp:frames "demo:run"""".trim()
        val ir = "\$ir"
        val original = listOf("say before", push, pop, "say after",
            "data modify $root set value {}", "data modify $root.value set value 7",
            "data modify $root.$ir set value {}", "data modify $root.$ir.items set value [2,4]")
        val packed = MirFramePlanning.seedLiterals(original.map(MirCodec::parse)).map(MirCodec::render)
        assertEquals(listOf("say before", "say after", """data modify $root set value {"$ir":{"items":[2,4]},"value":7}"""), packed)
        val path = """"demo:run".$ir.items"""
        val before = ScoreCommandExecutor(original)
        val after = ScoreCommandExecutor(packed)
        assertEquals(before.readNbt("mcfpp:frames", path), after.readNbt("mcfpp:frames", path))
        assertEquals(before.messages, after.messages)
    }
    private fun optimize(vararg lines: String) = MirCopyPropagation.run(lines.map(MirCodec::parse)).map(MirCodec::render)

    private fun module(
        functions: Map<String, List<MirStatement>>,
        macros: Collection<String>,
        scalarReturns: Map<String, MirLocation.Score> = emptyMap(),
        nativeProviders: Boolean = false,
        staticFloatFrames: Map<String, MirLocation.Nbt> = emptyMap(),
    ) = MirCopyPropagation.module(
        functions,
        macros,
        scalarReturns,
        nativeProviders,
        staticFloatFrames,
    )

    @Test fun forwardsPrivateFloatArgumentsWhenTheProducerCannotReadTheResetFrame() {
        val stack = "storage mcfpp:system stack_frame[0]"
        val frame = "storage mcfpp:frames \"sample:curve\""
        val callback = "sample/function/animate.mcfunction"
        val entry = "sample/function/tick.mcfunction"
        val compute = "data modify $stack.progress set compute default float 0.25"
        val commands = listOf(compute, "data modify $frame set value {}",
            "data modify $frame.time set from $stack.progress", "function sample:curve", "return 1")
        val fixture = mapOf(
            entry to "data modify storage mcfpp:system stack_frame prepend value {}\nfunction sample:animate\ndata remove $stack",
            callback to commands.joinToString("\n"),
            "sample/function/curve.mcfunction" to "return 0",
        )
        fun forward(files: Map<String, String> = fixture): Map<String, ByteArray> {
            val program = LinkedMirProgram.fromBytes(files.mapValues { it.value.encodeToByteArray() })
            MirCopyPropagationFloat.forwardStaticFloatArguments(program, setOf("sample:animate"), mapOf("sample:curve" to setOf("time")))
            return files.mapNotNull { (path, before) ->
                val after = program.resource(path)!!.encode()
                if (before == after.decodeToString()) null else path to after
            }.toMap()
        }
        assertEquals(listOf(commands[1], "data modify $frame.time set compute default float 0.25", commands[3], commands[4]),
            forward().getValue(callback).decodeToString().lines())

        val readsPriorFrame = compute.replace("0.25", FloatProviders.storageProvider("mcfpp:frames", "\"sample:curve\".time"))
        assertTrue(forward(fixture + (callback to fixture.getValue(callback).replace(compute, readsPriorFrame))).isEmpty())
        val observers = listOf("data get $stack.\"progress\"", "data get $stack", "function sample:external")
        for (read in observers) assertTrue(forward(fixture + (entry to fixture.getValue(entry)
            .replace("function sample:animate\n", "function sample:animate\n$read\n"))).isEmpty(), read)
        assertTrue(forward(fixture + (entry to "function sample:animate")).isEmpty())
    }

    @Test fun keepsOptionalCopiesThatReadTheOldReturnSlot() {
        val source = "storage mcfpp:system stack_frame[0]"
        fun commands(field: String) = listOf(
            "data modify $source.temp_1 set value 7",
            "data modify $source.temp_1 set from $source.$field",
            "data modify $source.return set from $source.temp_1",
            "return 1",
        )
        fun lower(body: List<String>) = module(mapOf("test:read" to body.map(MirCodec::parse)), emptyList())
            .getValue("test:read").map { MirCodec.render(it) }
        assertEquals(commands("return"), lower(commands("return")))
        assertEquals(commands("box.number").take(2).map { it.replace(".temp_1", ".return") } + "return 1", lower(commands("box.number")))
    }

    @Test fun foldsTransportChainsAndRebasesCallerArguments() {
        assertEquals(listOf("data modify storage mcfpp:system stack_frame[0].result set from storage source:state input"), optimize(
            "data modify storage mcfpp:system stack_frame[0].temp_1 set from storage source:state input",
            "data modify storage mcfpp:system stack_frame[0].temp_2 set from storage mcfpp:system stack_frame[0].temp_1",
            "data modify storage mcfpp:system stack_frame[0].result set from storage mcfpp:system stack_frame[0].temp_2"))
        assertEquals(listOf("data modify storage mcfpp:system stack_frame prepend value {}",
            "data modify storage mcfpp:system stack_frame[0].argument set from storage mcfpp:system stack_frame[1].input"), optimize(
            "data modify storage mcfpp:system stack_frame[0].temp_1 set from storage mcfpp:system stack_frame[0].input",
            "data modify storage mcfpp:system stack_frame prepend value {}",
            "data modify storage mcfpp:system stack_frame[0].argument set from storage mcfpp:system stack_frame[1].temp_1"))
    }

    @Test fun retainsSnapshotsAcrossMutationAndCalls() {
        for (barrier in listOf("data modify storage source:state input set value 9", "function source:mutate")) {
            val lines = arrayOf("data modify storage mcfpp:system stack_frame[0].temp_1 set from storage source:state input", barrier,
                "data modify storage mcfpp:system stack_frame[0].result set from storage mcfpp:system stack_frame[0].temp_1")
            assertEquals(lines.toList(), optimize(*lines))
        }
    }

    @Test fun forwardsSingleStoredTagsToListInsertions() {
        val temporary = "storage mcfpp:system stack_frame[0].temp_1"
        for (operation in listOf("append", "prepend")) {
            val insert = "data modify storage out:value result $operation from $temporary"
            val single = "storage source:state input[0]"
            val all = "data modify $temporary set from storage source:state input[]"
            assertEquals(listOf("data modify storage out:value result $operation from $single"),
                optimize("data modify $temporary set from $single", insert))
            assertEquals(listOf(all, insert), optimize(all, insert))
        }
    }

    @Test fun forwardsFixedTextSourcesAndRetainsSnapshotsForMultiMatchPaths() {
        val source = "storage source:state value"
        val scratch = "storage mcfpp:system stack_frame[0].temp_1"
        val copy = "data modify $scratch set from"
        val convert = "data modify storage out:state message set string"
        assertEquals(listOf("$convert $source"), optimize("$copy $source", "$convert $scratch"))
        assertEquals(listOf("$copy $source[]", "$convert $scratch"), optimize("$copy $source[]", "$convert $scratch"))

        val append = "data modify storage out:state extra prepend from"
        assertEquals(listOf("$append $source[]"), optimize("$copy $source", "$append $scratch[]"))
        val fork = "execute as @a run data modify $source append from $scratch[]"
        assertEquals(listOf("$copy $source", fork), optimize("$copy $source", fork))

        for (mode in listOf("interpret", "plain")) {
            val show = """tellraw @a {"type":"nbt","storage":"mcfpp:system","nbt":"stack_frame[0].temp_1","$mode":true}"""
            assertEquals(listOf(show.replace("mcfpp:system", "source:state").replace("stack_frame[0].temp_1", "value")),
                optimize("$copy $source", show))
            assertEquals(listOf("$copy $source[]", show), optimize("$copy $source[]", show))
        }
    }

    @Test fun writesConvertedTextIntoTheFinalComponentList() {
        val leaf = "storage mcfpp:system stack_frame[0].temp_1"
        val result = "storage mcfpp:system stack_frame[0].temp_2"
        val source = "storage in:values value"
        fun lowered(lines: List<String>) = module(mapOf("out:main" to lines.map(MirCodec::parse)), emptyList())
            .getValue("out:main").map { MirCodec.render(it) }
        for ((op, index) in listOf("append" to 1, "prepend" to 0)) {
            val commands = listOf(
                """data modify $leaf set value [{"text":"","type":"text"}]""",
                "data modify $leaf[0].text set string $source",
                """data modify $result set value [{"extra":[{"text":"label","type":"text"}],"text":"","type":"text"}]""",
                "data modify $result[0].extra $op from $leaf[]",
            )
            val folded = lowered(commands)
            assertEquals(2, folded.size, folded.toString())
            assertEquals("data modify $result[0].extra[$index].text set string $source", folded[1])
            val observed = commands + "data get $leaf"
            assertEquals(observed, lowered(observed))
        }
    }

    @Test fun sharesAGuardedElementOnlyAcrossCallsThatPreserveItsSource() {
        val source = "storage mcfpp:system stack_frame[0].elements[0]"
        val temporary = "storage mcfpp:system stack_frame[0].temp_1"
        val guard = "execute unless data $source run return 0"
        val copy = "data modify $temporary set from $source"
        val read = "execute store result score value numbers run data get $temporary 1"
        val append = "execute if score accepted numbers matches 1 run data modify storage test:state out append from $temporary"
        val loop = listOf(guard, copy, read, "function test:predicate", append)
        fun optimize(callee: String, body: List<String> = loop): List<String> {
            val functions = mapOf("test:loop" to body, "test:predicate" to listOf("function test:check"), "test:check" to listOf(callee))
                .mapValues { (_, body) -> body.map { MirCodec.parse(it) } }
            val before = functions + mapOf("test:loop" to emptyList(), "test:loop_body" to emptyList())
            val program = LinkedMirProgram.fromBodies(functions)
            OptimizationPipeline.forwardLoopCopies(program, before)
            return program.bodies.getValue("test:loop").map(MirCodec::render)
        }
        val score = "scoreboard players set accepted numbers 1"
        assertEquals(listOf(guard, read.replace(temporary, source), "function test:predicate", append.replace(temporary, source)), optimize(score))
        assertEquals(loop, optimize("data remove $source"))
        assertEquals(loop, optimize("function test:unknown"))
        val inspectFrame = loop.toMutableList().apply {
            add(3, "execute store result score size numbers run data get storage mcfpp:system stack_frame[0]")
        }
        assertEquals(inspectFrame, optimize(score, inspectFrame))
    }

    @Test fun keepsScoreLoadsReadByComparisonsOrOtherFunctions() {
        val load = "execute store result score temp_1 scores run data get storage source:state input"
        val unused = "execute store result score temp_2 scores run data get storage source:state other"
        val functions = mapOf("load" to listOf(load, unused).map(MirCodec::parse),
            "read" to listOf("execute if score x scores < temp_1 scores run say matched").map(MirCodec::parse))
        val result = MirDeadStoreAndLoad.removeDeadLoads(functions, emptyList())
        assertEquals(listOf(load), result.getValue("load").map(MirCodec::render))
    }

    @Test fun collapsesRepeatedStorageReadsIntoTheSameFixedScore() {
        val load = MirCodec.parse("execute store result score value numbers run data get storage source:state input")
        assertEquals(listOf(load), MirDeadStoreAndLoad.compact(listOf(load, load)))

        val selector = MirCodec.parse("execute store result score @e[limit=1,scores={numbers=1}] numbers run data get storage source:state input")
        assertEquals(listOf(selector, selector), MirDeadStoreAndLoad.compact(listOf(selector, selector)))
    }

    @Test fun retainsCallerSlotsReadByHelpersAndScoreNamesInsideProviders() {
        val functions = mapOf("caller" to listOf(
            "data modify storage mcfpp:system stack_frame[0].temp_1 set from storage source:state input",
            "execute store result score temp_2 scores run data get storage mcfpp:system stack_frame[0].temp_1",
            "function helper:read").map(MirCodec::parse),
            "helper:read" to listOf("data modify storage out:value result set from storage mcfpp:system stack_frame[0].temp_1",
                "data modify storage out:value computed set compute default float {type:\"minecraft:score\",target:{name:\"temp_2\"},score:\"scores\"}").map(MirCodec::parse))
        assertEquals(functions, module(functions, emptyList()))
    }

    @Test fun writesSingleUseLiteralsAndLoadsDirectlyIntoTheDestination() {
        val functions = mapOf("caller" to listOf(
            "scoreboard players set temp_1 scores 7",
            "scoreboard players operation argument scores = temp_1 scores",
            "execute store result score temp_2 scores run data get storage source:state input 1",
            "scoreboard players operation value scores = temp_2 scores",
        ).map(MirCodec::parse))
        assertEquals(listOf(
            "scoreboard players set argument scores 7",
            "execute store result score value scores run data get storage source:state input 1",
        ), module(functions, emptyList()).getValue("caller").map { MirCodec.render(it) })

        val macro = "\$execute if score temp_2 scores matches 0 run say \$(message)"
        assertEquals(functions.getValue("caller").drop(2), module(functions, listOf(macro)).getValue("caller").drop(1))
    }

    @Test fun sendsFreshStorageValuesToTheirConsumer() {
        val caller = listOf(
            "data modify storage mcfpp:system stack_frame[0].temp_1 set value 12",
            "execute store result score points values run data get storage mcfpp:system stack_frame[0].temp_1 1",
            "data modify storage mcfpp:system stack_frame[0].temp_2 set compute default float 2.5",
            "data modify storage out:value result set from storage mcfpp:system stack_frame[0].temp_2",
        ).map(MirCodec::parse)
        val functions = mapOf("caller" to caller)
        assertEquals(listOf(
            "scoreboard players set points values 12",
            "data modify storage out:value result set compute default float 2.5",
        ), module(functions, emptyList()).getValue("caller").map { MirCodec.render(it) })

        val macro = "\$data get storage mcfpp:system stack_frame[1].temp_2 \$(scale)"
        assertEquals(caller.takeLast(2), module(functions, listOf(macro)).getValue("caller").takeLast(2))
    }

    @Test fun seedsFrameArgumentsWhilePreservingCopiesFromTheCaller() {
        val stack = "storage mcfpp:system stack_frame"
        val push = "data modify $stack prepend value"
        val parent = "data modify $stack[0].parent set value {amount:7}"
        val copy = "data modify $stack[0].receiver set from $stack[1].parent"
        val original = listOf("$push {}", parent, "$push {}", copy,
            "data modify $stack[0].x set value 3", "data modify $stack[0].name set value \"spawn point\"")
        fun optimize(commands: List<String>) = MirFramePlanning.seedLiterals(commands.map { MirCodec.parse(it) }).map(MirCodec::render)
        val seeded = optimize(original)
        assertEquals(listOf("$push {parent:{amount:7}}", "$push {x:3,name:\"spawn point\"}", copy), seeded)
        for (commands in listOf(original, seeded)) {
            val runtime = ContextCommandExecutor(commands, emptyMap())
            assertEquals(top.mcfpp.nbt.tags.primitive.IntTag(7), runtime.readStorage("mcfpp:system", "stack_frame[0].receiver.amount"))
            assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("spawn point"), runtime.readStorage("mcfpp:system", "stack_frame[0].name"))
        }

        val localRead = "data modify $stack[0].x set from $stack[0].later"
        val later = "data modify $stack[0].later set value 4"
        assertEquals(listOf("$push {}", localRead, later), optimize(listOf("$push {}", localRead, later)))
        val frame = "data modify storage mcfpp:frames \"out:invoke\""
        assertEquals(listOf("$frame set value {value:4b}"), optimize(listOf("$frame set value {}", "$frame.value set value 4b")))
    }

    @Test fun usesLiteralTagsDirectlyForMergesAndInsertions() {
        val temporary = "storage mcfpp:system stack_frame[0].temp_1"
        val tag = "{block_state:\"minecraft:granite\"}"
        for (operation in listOf("merge", "append", "prepend")) {
            val mutation = "data modify storage out:value destination $operation"
            val caller = listOf("data modify $temporary set value $tag", "$mutation from $temporary")
            val result = module(mapOf("caller" to caller.map(MirCodec::parse)), emptyList())
            assertEquals(listOf("$mutation value $tag"), result.getValue("caller").map(MirCodec::render))
        }
    }

    @Test fun writesAContextFreeComputationDirectlyToASingleEntity() {
        val slot = "storage mcfpp:system stack_frame[0].temp_1"
        val target = "entity @s transformation.translation[1]"
        val expression = "{type:\"minecraft:mul\",inputs:[${FloatProviders.storageProvider("source:state", "height")},4.0]}"
        val compute = "data modify $slot set compute default float $expression"
        val call = "execute as 00000000-0000-0000-0000-000000000049 run function out:display_write"
        val copy = "data modify $target set from $slot"
        val program = mapOf("out:update" to listOf(compute, call), "out:display_write" to listOf(copy))
        fun optimize(input: Map<String, List<String>>, macros: List<String> = emptyList()) = module(
            input.mapValues { (_, body) -> body.map(MirCodec::parse) }, macros, nativeProviders = true,
        ).mapValues { (_, body) -> body.map(MirCodec::render) }
        assertEquals(mapOf("out:update" to listOf(call), "out:display_write" to listOf(
            "data modify $target set compute default float $expression")), optimize(program))
        val random = program + ("out:update" to listOf(compute.replace(expression, "{type:\"minecraft:uniform\",min:0.0,max:1.0}"), call))
        assertEquals(random, optimize(random))
        assertEquals(program, optimize(program, listOf("\$function out:display_write with storage out:args values")))
    }

    @Test fun scalesSingleUseFloatComputationsWithoutChangingTheirFallback() {
        val input = FloatProviders.storageProvider("mcfpp:system", "stack_frame[0].temp_1")
        val destination = "data modify storage out:height value set compute default float"
        fun commands(producer: String, result: String) = listOf(
            MirCodec.render(MirInstruction.Frame(true)),
            "data modify storage mcfpp:system stack_frame[0].temp_1 set compute default float $producer",
            "$destination $result",
        )
        fun optimize(commands: List<String>) = module(
            mapOf("out:update" to commands.map(MirCodec::parse)), emptyList(), nativeProviders = true,
        ).getValue("out:update").map(MirCodec::render)

        for ((denominator, expected) in listOf("2.0" to 10.0f, "0.0" to 0.0f)) {
            val divide = FloatProviders.arithmeticProvider("5.0", denominator, "/")
            val scale = FloatProviders.arithmeticProvider(input, "4.0", "*")
            val original = commands(divide, scale)
            val optimized = optimize(original)
            assertEquals(listOf(original.first(), "$destination ${scale.replace(input, divide)}"), optimized)
            for (body in listOf(original, optimized))
                assertEquals(FloatTag(expected), ContextCommandExecutor(body, emptyMap()).readStorage("out:height", "value"))

            for ((expression, result) in listOf(
                FloatProviders.arithmeticProvider(input, "-4.0", "*") to -10.0f,
                FloatProviders.arithmeticProvider("4.0", input, "-") to 1.5f,
                FloatProviders.arithmeticProvider(input, input, "+") to 5.0f,
            )) {
                val originalWrite = commands(divide, expression)
                val fused = optimize(originalWrite)
                if (denominator == "0.0") assertEquals(originalWrite, fused)
                else {
                    assertEquals(listOf(originalWrite.first(), "$destination ${expression.replace(input, divide)}"), fused)
                    assertEquals(FloatTag(result), ContextCommandExecutor(fused).readStorage("out:height", "value"))
                }
            }
        }
    }

    @Test fun consumesStaticFloatReturnsWhenEveryBranchPublishesTheValue() {
        val storage = MirLocation.NbtTarget.Storage("mcfpp:frames")
        val frame = MirLocation.Nbt(storage, NbtPathParser.parse("\"out:source\"")!!)
        val result = "${frame.render()}.return"
        val reset = "data modify ${frame.render()} set value {}"
        val temporary = "storage mcfpp:system stack_frame[0].temp_1"
        val snapshot = "data modify $temporary set from $result"
        val input = FloatProviders.storageProvider("mcfpp:system", "stack_frame[0].temp_1")
        val use = "data modify storage out:result value set compute default float " +
            FloatProviders.arithmeticProvider(input, "4.0", "*")
        val caller = listOf(MirCodec.render(MirInstruction.Frame(true)), reset,
            "data modify ${frame.render()}.input set value 1.0f", "function out:source", snapshot, use)
        val predicate = "{type:\"minecraft:float_value_check\",value:1.0,test:1.0}"
        val program = mapOf(
            "out:use" to caller,
            "out:source" to listOf("execute if predicate $predicate run return run function out:left", "return run function out:right"),
            "out:left" to listOf("data modify $result set value 2.5f", "return 0"),
            "out:right" to listOf("data modify $result set compute default float 1.5", "return 0"),
        )
        fun optimize(program: Map<String, List<String>>) = module(
            program.mapValues { (_, body) -> body.map(MirCodec::parse) }, emptyList(), nativeProviders = true,
            staticFloatFrames = mapOf("out:source" to frame),
        ).mapValues { (_, body) -> body.map(MirCodec::render) }

        val optimized = optimize(program)
        val direct = FloatProviders.storageProvider(storage.storage, "${frame.path.render()}.return")
        assertEquals(caller.dropLast(2) + use.replace(input, direct), optimized.getValue("out:use"))
        for (functions in listOf(program, optimized))
            assertEquals(FloatTag(10.0f), ContextCommandExecutor(functions.getValue("out:use"), functions)
                .readStorage("out:result", "value"))
        assertEquals(caller, optimize(program + ("out:right" to listOf("return 0"))).getValue("out:use"))
        val missingReset = caller - reset
        assertEquals(missingReset, optimize(program + ("out:use" to missingReset)).getValue("out:use"))
    }

    @Test fun passesASingleUseBooleanComparisonDirectlyToItsBranch() {
        val caller = listOf(
            "scoreboard players set temp_8 flags 0",
            "execute unless score present flags matches 1 run scoreboard players set temp_8 flags 1",
            "execute if score temp_8 flags matches 1 run return run function out:missing",
        ).map(MirCodec::parse)
        val functions = mapOf("caller" to caller)
        val result = module(functions, emptyList()).getValue("caller")
        assertEquals(listOf("execute unless score present flags matches 1 run return run function out:missing"),
            result.map { MirCodec.render(it) })
        assertEquals(functions, module(functions, listOf("\$scoreboard players get temp_8 flags")))
    }

    @Test fun storesAComparisonDirectlyInItsBooleanScoreUnlessTheResetChangesAnOperand() {
        val destination = "predicate.return mcfpp_boolean"
        fun optimize(condition: String): List<String> {
            val body = listOf("scoreboard players set $destination 0",
                "execute $condition run scoreboard players set $destination 1").map(MirCodec::parse)
            return module(mapOf("predicate" to body), emptyList()).getValue("predicate").map { MirCodec.render(it) }
        }
        val independent = "if score temp_8 mcfpp_default matches 0"
        assertEquals(listOf("execute store success score $destination $independent"), optimize(independent))
        for (condition in listOf("if score $destination matches 0", "unless score a flags = $destination", "if score @s flags matches 0")) {
            assertEquals(listOf("scoreboard players set $destination 0", "execute $condition run scoreboard players set $destination 1"),
                optimize(condition))
        }
    }

    @Test fun removesDeadLoadsBeforeForwardingAnIntegerScoreToAFloatProvider() {
        fun computation(holder: String) = "data modify storage out:value result set compute default float " +
            "{type:\"minecraft:from_int\",input:" + top.mcfpp.command.FloatProviders.scoreProvider(holder, "values") + "}"
        val caller = listOf(
            "scoreboard players add temp_1 values 1",
            "execute store result storage mcfpp:system stack_frame[0].temp_1 int 1 run scoreboard players get temp_1 values",
            "execute store result score temp_3 values run data get storage mcfpp:system stack_frame[0].temp_1 1",
            "data modify storage mcfpp:system stack_frame[0].temp_2 set from storage mcfpp:system stack_frame[0].temp_1",
            "execute store result score temp_4 values run data get storage mcfpp:system stack_frame[0].temp_2 1",
            computation("temp_4"),
        ).map(MirCodec::parse)
        val functions = mapOf("caller" to caller)
        assertEquals(listOf(MirCodec.render(caller.first()), computation("temp_1")),
            module(functions, emptyList()).getValue("caller").map { MirCodec.render(it) })

        val macro = "\$data get storage mcfpp:system stack_frame[0].temp_1 \$(scale)"
        val observed = module(functions, listOf(macro)).getValue("caller")
        assertTrue(caller[1] in observed)
        assertEquals(computation("temp_4"), MirCodec.render(observed.last()))
    }

    @Test fun storesAnUnobservedBooleanComparisonDirectlyAsNbt() {
        val caller = listOf(
            "scoreboard players set temp_8 flags 0",
            "execute if score frame values matches ..48 run scoreboard players set temp_8 flags 1",
            "execute store result storage mcfpp:system stack_frame[0].temp_8 byte 1 run scoreboard players get temp_8 flags",
            "data modify storage mcfpp:system stack_frame[0].return set from storage mcfpp:system stack_frame[0].temp_8",
        ).map(MirCodec::parse)
        val functions = mapOf("caller" to caller)
        assertEquals(listOf("execute store success storage mcfpp:system stack_frame[0].return byte 1 if score frame values matches ..48"),
            module(functions, emptyList()).getValue("caller").map { MirCodec.render(it) })
        val observed = module(functions, listOf("\$scoreboard players get temp_8 flags")).getValue("caller")
        assertEquals(caller.take(2).map { MirCodec.render(it) } +
            "execute store result storage mcfpp:system stack_frame[0].return byte 1 run scoreboard players get temp_8 flags",
            observed.map { MirCodec.render(it) })
    }

    @Test fun sendsAProvenScalarReturnToItsStorageConsumer() {
        val call = "function source:callback"
        val score = MirLocation.Score("callback.return.1", "mcfpp_default")
        val scratch = "collection_expression_temp_1 mcfpp_default"
        val address = "storage mcfpp:system stack_frame[0].temp_1"
        val copy = "scoreboard players operation $scratch = ${score.render()}"
        val save = "execute store result $address int 1 run scoreboard players get $scratch"
        val append = "data modify storage out:values result append from $address"
        val assign = "data modify storage out:values accumulator set from $address"
        val returns = mapOf("source:callback" to score)
        fun optimize(consumer: String, compute: Boolean, macros: List<String> = emptyList(), proven: Boolean = true): List<String> {
            val functions = mapOf("caller" to listOf(call, copy, save, consumer).map(MirCodec::parse))
            return module(functions, macros, if (proven) returns else emptyMap(), compute)
                .getValue("caller").map { MirCodec.render(it) }
        }

        assertEquals(listOf(call, "data modify storage out:values result append compute default integer " +
            FloatProviders.scoreProvider(score.player, score.objective)), optimize(append, true))
        assertEquals(listOf(call, "execute store result $address int 1 run scoreboard players get ${score.render()}", append),
            optimize(append, false))
        assertEquals(listOf(call, "execute store result storage out:values accumulator int 1 run scoreboard players get ${score.render()}"),
            optimize(assign, false))
        assertEquals(listOf(call, copy, save, append), optimize(append, true, proven = false))
        assertEquals(listOf(call, copy, save, append), optimize(append, true, listOf("\$scoreboard players get $scratch")))
        assertEquals(listOf(call, save.replace(scratch, score.render()), append),
            optimize(append, true, listOf("\$data get $address \$(scale)")))
    }

    @Test fun consumesAProvenFrameReturnBeforePoppingTheCallee() {
        val push = "data modify storage mcfpp:system stack_frame prepend value {}"
        val call = "function source:callback"
        val result = "storage mcfpp:system stack_frame[0].return"
        val temporary = "storage mcfpp:system stack_frame[0].temp_1"
        val copy = "data modify storage mcfpp:system stack_frame[1].temp_1 set from $result"
        val pop = "data remove storage mcfpp:system stack_frame[0]"
        val append = "data modify storage mcfpp:system stack_frame[0].output append from $temporary"
        val write = "execute store result storage mcfpp:system stack_frame[0].temp_2 int 1 run scoreboard players get computed values"
        val assign = "data modify $result set from storage mcfpp:system stack_frame[0].temp_2"
        val callback = listOf("scoreboard players set computed values 7", write, assign, "return 1")
        fun optimize(consumer: List<String>, callee: List<String> = callback, macros: List<String> = emptyList()): List<String> {
            val functions = mapOf("caller" to (listOf(push, call, copy, pop) + consumer), "source:callback" to callee)
                .mapValues { (_, lines) -> lines.map(MirCodec::parse) }
            return module(functions, macros).getValue("caller").map { MirCodec.render(it) }
        }

        assertEquals(listOf(push, call, "data modify storage mcfpp:system stack_frame[1].output append from $result", pop),
            optimize(listOf(append)))
        val load = "execute store result score ready values run data get $temporary 1"
        assertEquals(listOf(push, call, load.replace(temporary, result), pop), optimize(listOf(load, load)))
        assertEquals(listOf(push, call, copy, pop, append),
            optimize(listOf(append), listOf("execute if score stop values matches 1 run return 1") + callback))
        assertEquals(listOf(push, call, copy, pop, append),
            optimize(listOf(append), macros = listOf("\$data get $temporary \$(scale)")))
    }

    @Test fun inlinesAnIntegerConversionIntoTheFollowingFloatComputation() {
        val path = "stack_frame[0].temp_1"
        val conversion = "{type:\"minecraft:from_int\",input:${FloatProviders.scoreProvider("count", "values")}}"
        val stored = FloatProviders.storageProvider("mcfpp:system", path)
        val producer = "data modify storage mcfpp:system $path set compute default float "
        fun consume(input: String) = "data modify storage out:value result set compute default float " +
            FloatProviders.arithmeticProvider(input, "50.0", "/")
        val input = mapOf("caller" to listOf(producer + conversion, consume(stored)).map(MirCodec::parse))
        val optimized = module(input, emptyList()).getValue("caller")
        assertEquals(listOf(consume(conversion)), optimized.map { MirCodec.render(it) })
        assertEquals(input, module(input, listOf("\$data get storage mcfpp:system $path \$(scale)")))

        val division = FloatProviders.arithmeticProvider("1.0", "0.0", "/")
        val guarded = mapOf("caller" to listOf(producer + division, consume(stored)).map(MirCodec::parse))
        assertEquals(guarded, module(guarded, emptyList()))
    }
}
