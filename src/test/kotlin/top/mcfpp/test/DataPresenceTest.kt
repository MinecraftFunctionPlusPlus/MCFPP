package top.mcfpp.test

import top.mcfpp.Project
import top.mcfpp.analysis.Instruction
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.compilerDiagnostics
import top.mcfpp.test.util.executePublishedFunctions
import top.mcfpp.core.lang.MCInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DataPresenceTest {
    @Test fun copiesOptionalFieldsOverLiteralDefaultsWithoutRuntimeBranches() {
        MCFPPStringTest.readFromString("""
            data Box { var number: int?; var label: string?; var ready: bool? }
            func number(box: Box): int { return box.number ?: -7; }
            func label(box: Box): string { return box.label ?: "fallback"; }
            func ready(box: Box): bool { return box.ready ?: true; }
            func main() {
                external kept: Box = {number: 42, label: "kept", ready: false};
                external missing: Box = {};
                external observed = 0;
                if (number(kept) == 42 && label(kept) == "kept" && !ready(kept)) { observed += 1; }
                if (number(missing) == -7 && label(missing) == "fallback" && ready(missing)) { observed += 2; }
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        for (field in listOf("number", "label", "ready")) {
            val function = functions.getValue(field).single()
            assertTrue(requireNotNull(function.typedIR).blocks.any { block -> block.instructions.any { it is Instruction.Elvis } })
            val commands = function.commands.analyzeAll().filterNot { it.startsWith('#') }
            assertTrue(commands.any { " set from storage " in it && it.endsWith(".box.$field") }, commands.toString())
            assertTrue(commands.none { it.startsWith("execute if ") || it.startsWith("execute unless ") }, commands.toString())
        }
        val main = functions.getValue("main").single()
        assertEquals(3, executePublishedFunctions(main).read(main.scope.getVar("observed") as MCInt))
    }

    @Test fun branchesForLazyDefaultsAndElvisReturns() {
        for (version in listOf("1.20.1", "26.3")) {
            MCFPPStringTest.readFromString("""
                data Box { var number: int? }
                func fallback(): int {
                    /scoreboard players add visits mcfpp_default 1
                    return 19;
                }
                func lazy(box: Box): int { return box.number ?: fallback(); }
                func take(box: Box): int {
                    external result = box.number ?: return 8;
                    return result + 1;
                }
                func main() {
                    /scoreboard players set visits mcfpp_default 0
                    external kept: Box = {number: 0};
                    external missing: Box = {};
                    external result = lazy(kept) + lazy(missing) * 10 + take(kept) * 100 + take(missing) * 1000;
                }
            """.trimIndent(), version = version)
            assertEquals(0, Project.errorCount, version)
            val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
            for (name in listOf("lazy", "take")) {
                val ir = requireNotNull(functions.getValue(name).single().typedIR)
                assertTrue(ir.blocks.any { it.terminator is top.mcfpp.analysis.Terminator.PresenceBranch }, name)
            }
            val main = functions.getValue("main").single()
            val machine = executePublishedFunctions(main)
            assertEquals(8290, machine.read(main.scope.getVar("result") as MCInt), version)
            assertEquals(1, machine.values["visits mcfpp_default"], version)
        }
    }

    @Test fun methodPresenceQueriesBypassMutatingGettersOnConstants() {
        val diagnostics = compilerDiagnostics {
            MCFPPStringTest.readFromString("""
                data Box {
                    var value: int { get { this.value = 9; return field; }; set { field = value; } }
                    func exists(): bool { return this.value != null; }
                }
                func main(){
                    const box: Box = {value: 0}
                    external result = 0
                    if(box.exists()){ result = 1; }
                }
            """.trimIndent(), version = "26.3")
        }
        assertEquals(0, Project.errorCount, diagnostics.joinToString("\n"))
        val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
        assertEquals(1, executePublishedFunctions(main).read(main.scope.getVar("result") as MCInt))
    }
    @Test fun computedPropertiesDoNotAcquireBackingPositions() {
        val diagnostics = compilerDiagnostics {
            MCFPPStringTest.readFromString("""
                data Box { var computed: int { get = 4 } }
                func inspect(box: Box){ if(box.computed != null){} }
                func main(){ var box: Box = {}; inspect(box); }
            """.trimIndent(), version = "26.3")
        }
        assertTrue(diagnostics.any { "no backing position" in it }, diagnostics.joinToString("\n"))
    }
    @Test fun guardsProveReadsAndDeletionRevokesTheProof() {
        val diagnostics = compilerDiagnostics {
            MCFPPStringTest.readFromString("""
                data Box { var number: int? }
                func read(box: Box): int {
                    if(box.number != null){ return box.number; }
                    return 0
                }
                func consume(box: Box): int {
                    var result = 0
                    while(box.number != null){ result += box.number; box.number = null; }
                    return result
                }
                func main(){ var box: Box = {number: 4}; external result = read(box) + consume(box); }
            """.trimIndent(), version = "26.3")
        }
        assertEquals(0, Project.errorCount, diagnostics.joinToString("\n"))
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        val read = requireNotNull(functions.getValue("read").single().typedIR)
        assertTrue(read.blocks.any { it.terminator is top.mcfpp.analysis.Terminator.PresenceBranch })
        val consume = requireNotNull(functions.getValue("consume").single().typedIR)
        assertTrue(consume.blocks.flatMap { it.instructions }.filterIsInstance<Instruction.Write>().any { it.removesField })
        val main = functions.getValue("main").single()
        assertEquals(8, executePublishedFunctions(main).read(main.scope.getVar("result") as MCInt))
        val rejected = compilerDiagnostics {
            MCFPPStringTest.readFromString("""
                data Box { var number: int? }
                func read(box: Box): int { box.number = null; return box.number; }
                func main(){ var box: Box = {number: 4}; read(box); }
            """.trimIndent(), version = "26.3")
        }
        assertTrue(rejected.any { "may be absent" in it }, rejected.joinToString("\n"))
    }

    @Test fun missingAndEmptyValuesHaveDistinctPresenceAndDeletionUpdatesBranches() {
        val diagnostics = compilerDiagnostics {
            MCFPPStringTest.readFromString("""
                data Box { var number: int?; var label: string?; var items: list<int>? }
                func inspect(box: Box): int {
                    var result = 0
                    if(box.number != null){ result += 1; }
                    if(box.label != null){ result += 2; }
                    if(box.items != null){ result += 4; }
                    box.number = null
                    box.number = null
                    if(box.number == null){ result += 8; }
                    box.number = 0
                    if(box.number != null){ result += 16; }
                    return result
                }
                func main(){
                    var full: Box = {number: 0, label: "", items: []}
                    var missing: Box = {}
                    external result = inspect(full) * 100 + inspect(missing)
                }
            """.trimIndent(), version = "26.3")
        }
        assertEquals(0, Project.errorCount, diagnostics.joinToString("\n"))
        val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
        assertEquals(3124, executePublishedFunctions(main).read(main.scope.getVar("result") as MCInt))
    }

    @Test fun existenceAndDeletionUseBackingPositions() {
        MCFPPStringTest.readFromString("""
            data Box {
                var value: int?
            }
            func inspect(box: Box) {
                if (box.value != null) {
                    /say present
                }
                box.value = null
                box.value = null
            }
            func main(){ var box: Box = {}; inspect(box); }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.values.flatMap { it.scope.functions.values.flatten() }
        val commands = functions.flatMap { it.commands.analyzeAll() }
        assertTrue(commands.any { "if data" in it }, commands.joinToString("\n"))
        assertTrue(commands.any { "data remove" in it }, commands.joinToString("\n"))
        assertTrue(commands.none { "say getter" in it || "say setter" in it }, commands.joinToString("\n"))
    }

    @Test fun deletionCannotReachConstantContents() {
        for (target in listOf("box", "(box as Box)", "((box as any) as Box)")) {
            val diagnostics = compilerDiagnostics {
                MCFPPStringTest.readFromString("""
                    data Box { var value: int? }
                    func main(){ const box: Box = {value: 0}; $target.value = null; }
                """.trimIndent(), version = "26.3")
            }
            assertTrue(diagnostics.any { "const" in it.lowercase() }, diagnostics.joinToString("\n"))
        }
    }

    @Test fun branchMergesAndMutatingCallsInvalidatePresenceProofs() {
        for (mutation in listOf("if(flag){ box.value = null; };", "box.clear();")) {
            val diagnostics = compilerDiagnostics {
                MCFPPStringTest.readFromString("""
                    data Box { var value: int?; func clear(){ this.value = null; } }
                    func read(box: Box, flag: bool): int {
                        if(box.value != null){ $mutation return box.value; }
                        return 0
                    }
                    func main(){ var box: Box = {value: 1}; read(box, true); }
                """.trimIndent(), version = "26.3")
            }
            assertTrue(diagnostics.any { "may be absent" in it }, diagnostics.joinToString("\n"))
        }
    }
}
