package top.mcfpp.test

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONWriter
import top.mcfpp.Project
import top.mcfpp.io.DatapackCreator
import top.mcfpp.io.LibBinWriter
import top.mcfpp.lib.*
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.executePublishedFunctions
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlin.test.Test

class TextStandardLibraryTest {
    @Test fun styleReadsUseTypedValuesAndKeepDefaultsForMissingFields() {
        MCFPPStringTest.readFromString("""
            import mcfpp.lang:*
            func main() {
                external source: text = Text.of("styled").color("gold").bold()
                external color = source.color
                external font = source.font
                external bold = source.bold
                external italic = source.italic
                /data modify storage fixture:text color set from storage mcfpp:system stack_frame[0].color
                /data modify storage fixture:text font set from storage mcfpp:system stack_frame[0].font
                /data modify storage fixture:text bold set from storage mcfpp:system stack_frame[0].bold
                /data modify storage fixture:text italic set from storage mcfpp:system stack_frame[0].italic
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
        val styles = assertNotNull(main.typedIR).blocks.flatMap { it.instructions }
            .filterIsInstance<top.mcfpp.analysis.Instruction.TextStyleRead>()
        assertEquals(listOf("color", "font", "bold", "italic"), styles.map { it.style.key })
        val machine = executePublishedFunctions(main)
        assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("gold"), machine.readNbt("fixture:text", "color"))
        assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("minecraft:default"), machine.readNbt("fixture:text", "font"))
        assertEquals(top.mcfpp.nbt.tags.primitive.ByteTag(1), machine.readNbt("fixture:text", "bold"))
        assertEquals(top.mcfpp.nbt.tags.primitive.ByteTag(0), machine.readNbt("fixture:text", "italic"))
    }

    @Test fun ordinaryFunctionParametersAndReturnsPreserveStructuredTextPayloads() {
        MCFPPStringTest.readFromString("""
            import mcfpp.lang:*
            func forward(component: text): text { return component; }
            func append(first: text, second: text): text { return first + second; }
            func main() {
                external source: text = Text.of("typed").color("gold");
                external result = forward(source);
                external combined = append(source, Text.of(" tail"));
                /data modify storage fixture:text result set from storage mcfpp:system stack_frame[0].result
                /data modify storage fixture:text combined set from storage mcfpp:system stack_frame[0].combined
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        assertNotNull(functions.getValue("forward").single().typedIR)
        assertNotNull(functions.getValue("append").single().typedIR)
        val main = functions.getValue("main").single()
        val instructions = assertNotNull(main.typedIR).blocks.flatMap { it.instructions }
        assertTrue(instructions.filterIsInstance<top.mcfpp.analysis.Instruction.Call>().any { it.receiver != null })
        val machine = executePublishedFunctions(main)
        assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("typed"), machine.readNbt("fixture:text", "result[0].text"))
        assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("gold"), machine.readNbt("fixture:text", "result[0].color"))
        assertEquals(top.mcfpp.nbt.tags.primitive.StringTag("gold"), machine.readNbt("fixture:text", "combined[0].extra[0].color"))
        assertEquals(top.mcfpp.nbt.tags.primitive.StringTag(" tail"), machine.readNbt("fixture:text", "combined[0].extra[1].text"))
    }

    @Test fun interpolationReturnsTextAndEscapedMarkersRemainStrings() {
        MCFPPStringTest.readFromString("""
            func accept(value: string) { print(value); }
            func main() {
                accept("\${'$'}{literal}");
                accept('${'$'}{literal}');
                var x: text = "${'$'}{1}${'$'}{"${'$'}{2}"}";
                print(x);
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)

        MCFPPStringTest.readFromString("""
            func accept(value: string) {}
            func main() { accept("${'$'}{1}"); }
        """.trimIndent(), version = "26.3")
        assertTrue(Project.errorCount > 0)
    }

    @Test fun interpolationRuntimeAndLibraryImport() {
        val previous = Project.config.includes
        val root = Files.createTempDirectory(Files.createDirectories(Path.of("build/text-interpolation")).toAbsolutePath(), "run-")
        val library = Files.createDirectory(root.resolve("library"))
        val tripleQuote = "\"\"\""
        try {
            MCFPPStringTest.readFromString("""
                namespace fixture.interpolation
                func describe(name: string, points: int): text {
                    return ${tripleQuote}Name=${'$'}{name}, points=${'$'}{points + 1}${tripleQuote};
                }
            """.trimIndent(), version = "26.3")
            assertEquals(0, Project.errorCount)
            LibBinWriter.write(library.toString())
            Project.config.includes = arrayListOf(library.toString())
            MCFPPStringTest.readFromString("""
                import fixture.interpolation:*
                import mcfpp.lang:*
                data Badge {
                    var label: string;
                    func toText(): text { return Text.of(this.label).color("gold"); }
                }
                object data Trace { var order: int = 0; }
                func record(n: int, label: string): string {
                    Trace.order = Trace.order * 10 + n;
                    return label;
                }
                func main() {
                    external label: string = "A\"\\中";
                    external points: int = 6;
                    var badge: Badge = {label: "VIP"};
                    var styled: text = "${'$'}{badge}!";
                    print(describe(label, points));
                    print(styled);
                    print("${'$'}{record(1, "left")}${'$'}{record(2, "right")}");
                    print(Trace.order);
                    /data modify storage text:interpolation styled set from storage mcfpp:system stack_frame[0].styled
                }
            """.trimIndent(), version = "26.3")
            assertEquals(0, Project.errorCount)
            Project.config.name = "pack"
            Project.config.copyImport = true
            DatapackCreator.createDatapack(root.toString())
            val assertions = listOf("Name=A\"\\中, points=7", "VIP!", "leftright", "12").map { output ->
                mapOf("output" to mapOf("command" to "tellraw", "target" to "Steve", "text" to output, "count" to 1))
            } + listOf(
                mapOf("storage" to mapOf("id" to "text:interpolation", "path" to "styled[0].extra[0].color", "equals" to "gold")),
                mapOf("storage" to mapOf("id" to "text:interpolation", "path" to "styled[0].extra[1]", "equals" to mapOf("type" to "text", "text" to "!")))
            )
            Files.writeString(root.resolve("interpolation.dps.json"), JSON.toJSONString(mapOf(
                "version" to "26.3", "packs" to listOf("./pack"), "unsupported" to "error",
                "steps" to listOf(
                    mapOf("load" to true), mapOf("player" to mapOf("name" to "Steve")),
                    mapOf("commands" to listOf(
                        "data modify storage mcfpp:system stack_frame set value []", "function default.test:main"
                    ))
                ), "assertions" to assertions
            ), JSONWriter.Feature.PrettyFormat))
        } finally { Project.config.includes = previous }
    }

    @Test fun componentSerializersProduceValidEscapedObjects() {
        val styled = PlainChatComponent("quote: \" \\ 中").apply {
            styles += ColorStyle(0x00000a)
            styles += UnderlineStyle(true)
            styles += InsertionStyle("\"\\")
            styles += HoverEventShowTextStyle(PlainChatComponent("hint\""))
        }
        val parsed = JSON.parseObject(styled.toCommandPart().toString())
        assertEquals("#00000a", parsed.getString("color"))
        assertTrue(parsed.getBooleanValue("underlined"))
        assertEquals("\"\\", parsed.getString("insertion"))
        for (component in listOf(styled, TranslatableChatComponent("key\"", "fallback\\", listOf(styled)),
            SelectorChatComponent("@a[name=\"A\"]", PlainChatComponent(", ")), KeybindChatComponent("key.jump"))) {
            assertTrue(JSON.isValid(component.toCommandPart().toString()), component.toCommandPart().toString())
        }
        val parts = ListChatComponent().apply { append(styled); append(PlainChatComponent("tail")) }
        assertEquals(2, parts.components.size, "Appending plain text must preserve the preceding style boundary")
        assertTrue(JSON.isValid(ListChatComponent().apply { components += listOf(styled, styled) }.toCommandPart().toString()))
    }

    @Test fun factoriesAndEventsCompileForModernAndLegacyTargets() {
        for (version in listOf("26.3", "1.21.8", "1.21.4")) {
            MCFPPStringTest.readFromString("""
                import mcfpp.lang:*
                func main() {
                    var source = Text.of("button");
                    var styled = source.color("gold").bold().italic(false).underlined().strikethrough(false).obfuscated(false)
                        .insertion("quoted \" \\").hover(Text.of("hint")).suggestCommand("/say \"ok\"");
                    var raw = Text.fromJson("{\"text\":\"Hello\",\"bold\":true}").toJson();
                    var bind = Text.keybind("key.jump");
                    var names = Text.selector("@a", Text.of(", "));
                    var score = Text.score("Steve", "points");
                    var stored = Text.nbtStorage("fixture:ui", "message", false);
                    var translated = Text.translatable("fixture:greeting", [Text.of("player")], "Hi %s");
                    print(styled);
                    print(Text.of("page").changePage(2));
                }
            """.trimIndent(), version = version)
            assertEquals(0, Project.errorCount, version)
            val commands = GlobalScope.localNamespaces.values.flatMap { it.scope.functions.values.flatten() }
                .flatMap { it.commands.analyzeAll() }.joinToString("\n")
            assertTrue(if (version == "1.21.4") "clickEvent" in commands && "contents" in commands else "click_event" in commands && "command" in commands, commands)
        }
    }

    @Test fun numericAndRuntimeNbtPrintUsePlainText() {
        for (version in listOf("26.3", "1.21.8")) {
            MCFPPStringTest.readFromString("""
                func show(value: nbt) {
                    print(value);
                    print("NBT=${'$'}{value}");
                }
                func main() {
                    external value: nbt = {number: 2.5};
                    show(value);
                    print(2.5);
                }
            """.trimIndent(), version = version)
            assertEquals(0, Project.errorCount, version)
            val output = GlobalScope.localNamespaces.values.flatMap { it.scope.functions.values.flatten() }
                .flatMap { it.commands.analyzeAll() }.filter { it.startsWith("tellraw @a ") }
            val dynamic = output.filter { it.startsWith("tellraw @a {\"type\":\"nbt\"") }
            assertTrue(dynamic.isNotEmpty(), output.toString())
            val interpolated = output.filter { "NBT=" in it }
            assertTrue(interpolated.isNotEmpty(), output.toString())
            if (version == "26.3") {
                assertTrue(dynamic.all { "\"plain\":true" in it }, dynamic.toString())
                assertTrue(interpolated.all { "\"plain\":1b" in it }, interpolated.toString())
                assertContains(output, "tellraw @a \"2.5f\"")
                assertTrue(output.none { "\"color\"" in it }, output.toString())
            } else {
                assertTrue(dynamic.all { "\"interpret\":false" in it }, dynamic.toString())
                assertTrue(interpolated.all { "\"interpret\":0b" in it }, interpolated.toString())
            }
        }
    }

    @Test fun textBuilderEliminatesCallsWithKnownArguments() {
        MCFPPStringTest.readFromString("""
            import mcfpp.lang:*
            func label(name: string, points: int): text {
                return (Text.of(name).color("gold") + Text.of(points).bold())
                    .hover(Text.of("hint")).suggestCommand("/help");
            }
            func main() {
                var points = 25;
                print(label("known", points));
                /{
                    scoreboard objectives add showcase dummy
                    scoreboard players set #points showcase ${'$'}{points}
                }
            }
            func dynamic(points: int) {
                print(label("live", points));
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        val main = functions.getValue("main").single().commands.analyzeAll().joinToString("\n")
        assertFalse("function default.test:label" in main, main)
        assertFalse("stack_frame" in main || "mcfpp:dynamic/" in main, main)
        assertContains(main, "scoreboard players set #points showcase 25")
        assertTrue(listOf("known", "25", "gold", "hint", "/help").all { it in main }, main)
        val dynamic = functions.getValue("dynamic").single().commands.analyzeAll().joinToString("\n")
        assertContains(dynamic, "default.test_func_dynamic_points mcfpp_default")
        assertTrue("function default.test:label" in dynamic || "set string storage" in dynamic, dynamic)
    }

    @Test fun foldsConstantTextComponentsAndEventsAcrossAnUnrelatedRawCommand() {
        MCFPPStringTest.readFromString("""
            import mcfpp.lang:*
            func label(): text {
                var styled = Text.keybind("key.jump").font("minecraft:uniform").insertion("inserted");
                styled.bold = true;
                var translation = Text.translatable("demo.greeting", [Text.of(styled.bold)], "fallback");
                return Text.join([styled.openUrl("https://example.com"), translation.copyToClipboard("copied"),
                    Text.score("player", "objective").changePage(2),
                    Text.nbtStorage("demo:storage", "value", false)], Text.of(" | "));
            }
            func main() {
                /scoreboard objectives add showcase dummy
                print(label());
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
        val mir = assertNotNull(main.mirBody)
        val output = mir.map { it.op }.filterIsInstance<top.mcfpp.optimization.mir.MirInstruction.Tellraw>().single()
        assertTrue(listOf("key.jump", "minecraft:uniform", "inserted", "true", "demo.greeting", "fallback",
            "https://example.com", "copied", "objective", "change_page", "demo:storage", " | ").all { it in output.payload },
            buildString {
                appendLine(output.payload)
                val label = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("label").single()
                label.optimizedIR?.let { appendLine(top.mcfpp.io.IrTextDump.render(it)) }
                label.typedCallTargets.values.forEach { appendLine("${it.namespaceID} typed=${it.typedIR != null} ${it.runtimeEffect}") }
            })
        assertTrue(mir.none { (it.op as? top.mcfpp.optimization.mir.MirInstruction.Call)?.target?.startsWith("default.test:label") == true })
    }

    @Test fun invalidJsonColorsAndDynamicParsingHaveSourceDiagnostics() {
        for (body in listOf("Text.fromJson(\"{oops\");", "Text.of(\"x\").color(\"#12\");", "Text.of(\"x\").changePage(0);",
            "Text.fromJson(\"{\\\"text\\\":\\\"x\\\",\\\"bold\\\":1}\");")) {
            MCFPPStringTest.readFromString("import mcfpp.lang:*\nfunc main() { $body }", version = "26.3")
            assertTrue(Project.errorCount > 0, body)
        }
        MCFPPStringTest.readFromString("import mcfpp.lang:*\nfunc parse(value: string): text { return Text.fromJson(value); }\nfunc main(){ parse(\"x\"); }", version = "26.3")
        assertTrue(Project.errorCount > 0)
    }

    @Test fun richTextSurvivesFreshLibraryImportAndExportsForExecution() {
        val previous = Project.config.includes
        try {
            MCFPPStringTest.readFromString("""
                namespace fixture.richtext
                import mcfpp.lang:*
                func message(name: string, points: int, enabled: bool): text {
                    var pointsLabel = Text.of(points).bold(enabled);
                    var active = pointsLabel.bold;
                    return Text.join([Text.of(name).color("gold"), pointsLabel, Text.of(active)], Text.of(" / "))
                        .hover(Text.of(name)).suggestCommand(name);
                }
            """.trimIndent(), version = "26.3")
            assertEquals(0, Project.errorCount)
            val folder = Files.createTempDirectory(Files.createDirectories(Path.of("build/text-stdlib")), "library-")
            LibBinWriter.write(folder.toString())
            Project.config.includes = arrayListOf(folder.toString())
            val name = "A\"\\中"
            MCFPPStringTest.readFromString("""
                import fixture.richtext:*
                import mcfpp.lang:*
                func withSuffix(points: int): text {
                    return Text.of(points).color("green") + Text.of("!");
                }
                func main() {
                    var result = message(${JSON.toJSONString(name)}, 7, true);
                    var source = Text.of("left").color("red");
                    var joined = source + Text.of("right");
                    var changed = source.color("blue").bold(false);
                    var mutable = Text.of("mutable");
                    mutable.bold = true;
                    mutable.color = "aqua";
                    var flag = mutable.bold;
                    var raw = Text.fromJson("[{\"text\":\"a\",\"color\":\"red\"},{\"text\":\"b\"}]");
                    var translated = Text.translatable("fixture.greeting", [Text.of("world")], "Hello, %s!");
                    var controls = Text.keybind("key.jump");
                    var audience = Text.selector("@a", Text.of(", "));
                    var liveScore = Text.score("Steve", "text_points");
                    var stored = Text.nbtStorage("text:fixture", "label", false);
                    /data modify storage text:results result set from storage mcfpp:system stack_frame[0].result
                    /data modify storage text:results source set from storage mcfpp:system stack_frame[0].source
                    /data modify storage text:results joined set from storage mcfpp:system stack_frame[0].joined
                    /data modify storage text:results changed set from storage mcfpp:system stack_frame[0].changed
                    /data modify storage text:results raw set from storage mcfpp:system stack_frame[0].raw
                    /data modify storage text:results mutable set from storage mcfpp:system stack_frame[0].mutable
                    /data modify storage text:results flag set from storage mcfpp:system stack_frame[0].flag
                    /data modify storage text:results translated set from storage mcfpp:system stack_frame[0].translated
                    /data modify storage text:results controls set from storage mcfpp:system stack_frame[0].controls
                    /data modify storage text:results audience set from storage mcfpp:system stack_frame[0].audience
                    /data modify storage text:results liveScore set from storage mcfpp:system stack_frame[0].liveScore
                    /data modify storage text:results stored set from storage mcfpp:system stack_frame[0].stored
                    /scoreboard objectives add text_points dummy
                    /scoreboard players set Steve text_points 11
                    /data modify storage text:fixture label set value "stored"
                    print(result);
                    print(joined);
                    print(translated);
                    print(audience);
                    print(liveScore);
                    print(stored);
                    print(withSuffix(-7));
                }
            """.trimIndent(), version = "26.3")
            assertEquals(0, Project.errorCount)
            val root = Files.createDirectories(Path.of("build/text-stdlib/runtime"))
            Project.config.name = "pack"; Project.config.copyImport = true
            DatapackCreator.createDatapack(root.toAbsolutePath().toString())
            val assertions = listOf(
                mapOf("output" to mapOf("command" to "tellraw", "target" to "Steve", "text" to "$name / 7 / true", "count" to 1)),
                mapOf("output" to mapOf("command" to "tellraw", "target" to "Steve", "text" to "leftright", "count" to 1)),
                // DSB ignores translation fallback. The Mojang codec renders this as "Hello, world!".
                mapOf("storage" to mapOf("id" to "text:results", "path" to "translated[0].translate", "equals" to "fixture.greeting")),
                mapOf("storage" to mapOf("id" to "text:results", "path" to "translated[0].fallback", "equals" to "Hello, %s!")),
                mapOf("storage" to mapOf("id" to "text:results", "path" to "translated[0].with[0][0].text", "equals" to "world")),
                mapOf("output" to mapOf("command" to "tellraw", "target" to "Steve", "text" to "Steve", "count" to 1)),
                mapOf("output" to mapOf("command" to "tellraw", "target" to "Steve", "text" to "11", "count" to 1)),
                mapOf("output" to mapOf("command" to "tellraw", "target" to "Steve", "text" to "stored", "count" to 1)),
                mapOf("output" to mapOf("command" to "tellraw", "target" to "Steve", "text" to "-7!", "count" to 1)),
                mapOf("storage" to mapOf("id" to "text:results", "path" to "source[0].color", "equals" to "red")),
                mapOf("storage" to mapOf("id" to "text:results", "path" to "changed[0].color", "equals" to "blue")),
                mapOf("storage" to mapOf("id" to "text:results", "path" to "changed[0].bold", "equals" to 0)),
                mapOf("storage" to mapOf("id" to "text:results", "path" to "mutable[0].color", "equals" to "aqua")),
                mapOf("storage" to mapOf("id" to "text:results", "path" to "flag", "equals" to 1)),
                mapOf("storage" to mapOf("id" to "text:results", "path" to "result[0].hover_event.value[0].text", "equals" to name)),
                mapOf("storage" to mapOf("id" to "text:results", "path" to "result[0].click_event.command", "equals" to name)),
                mapOf("storage" to mapOf("id" to "text:results", "path" to "raw[0].extra[0].text", "equals" to "b")),
                mapOf("storage" to mapOf("id" to "mcfpp:system", "path" to "stack_frame", "equals" to emptyList<Any>()))
            )
            Files.writeString(root.resolve("text.dps.json"), JSON.toJSONString(mapOf("version" to "26.3", "packs" to listOf("./pack"),
                "unsupported" to "error", "failOnMissingResources" to true,
                "steps" to listOf(mapOf("load" to true), mapOf("player" to mapOf("name" to "Steve")), mapOf("commands" to listOf(
                    "data modify storage mcfpp:system stack_frame set value []", "function default.test:main"))), "assertions" to assertions), JSONWriter.Feature.PrettyFormat))
        } finally { Project.config.includes = previous }
    }
}
