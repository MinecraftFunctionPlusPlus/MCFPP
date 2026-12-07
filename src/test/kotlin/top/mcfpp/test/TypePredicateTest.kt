package top.mcfpp.test

import org.junit.jupiter.api.io.TempDir
import top.mcfpp.Project
import top.mcfpp.core.lang.MCInt
import top.mcfpp.library.api.LibraryExport
import top.mcfpp.library.api.LibraryImportSession
import top.mcfpp.library.compiler.LibraryIdentity
import top.mcfpp.library.compiler.OwnedLibrarySelection
import top.mcfpp.library.model.LibraryTarget
import top.mcfpp.library.syntax.PackageKey
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.executePublishedFunctions
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TypePredicateTest {
    private val options = arrayOf("-ignoreStdLib")

    @Test
    fun guardNarrowsBothBranchesAndSurvivesEarlyReturn() {
        for (forceLegacy in listOf(false, true)) {
            val legacy = if (forceLegacy) MCFPPStringTest.LEGACY_TYPE_EXPRESSION else ""
            MCFPPStringTest.readFromString("""
                data A { var kind: "a"; var first: int }
                data B { var kind: "b"; var second: int }
                func isA(x: (A | B)): x is A { return x.kind == "a" }
                func pick(value: (A | B)): int {
                    $legacy
                    if (isA(value)) { return value.first }
                    return value.second
                }
                func inverse(value: (A | B)): int {
                    $legacy
                    if (!isA(value)) { return value.second }
                    else { return value.first }
                }
                @Run
                func main() {
                    var a: A = { kind: "a", first: 17 }
                    var b: B = { kind: "b", second: 29 }
                    external first = pick(a)
                    external second = inverse(b)
                    external third = pick(b) + inverse(a)
                }
            """.trimIndent(), options, version = "26.3")
            assertEquals(0, Project.errorCount, "forceLegacy = $forceLegacy")
            val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
            val pick = functions.getValue("pick").single()
            if (forceLegacy) assertNull(pick.typedIR) else assertNotNull(pick.typedIR)
            val main = functions.getValue("main").single()
            val machine = executePublishedFunctions(main)
            assertEquals(17, machine.read(main.scope.getVar("first") as MCInt))
            assertEquals(29, machine.read(main.scope.getVar("second") as MCInt))
            assertEquals(46, machine.read(main.scope.getVar("third") as MCInt))
        }
    }

    @Test
    fun guardAllowsAssignmentToASubtypeField() {
        MCFPPStringTest.readFromString("""
            enum AnimType {
                single = "single"
                vector = "vector"
            }
            data SingleAnim: AnimData {
                var type: AnimType.single = AnimType.single
                var start: float
                var end: float
                var delta: float
            }
            data AnimData { var type: AnimType; var start: any?; var end: any }
            func isSingle(anim: AnimData): anim is SingleAnim { return anim.type == AnimType.single }
            func update(anim: AnimData) {
                if (isSingle(anim)) {
                    anim.delta = anim.start - anim.end
                }
            }
            func main() {
                var anim: SingleAnim = { type: AnimType.single, start: 4.0f, end: 1.0f, delta: 0.0f }
                update(anim)
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
    }

    @Test
    fun rejectsInvalidSubjectUnrelatedTargetAndNonBooleanReturn() {
        for (source in listOf(
            "func check(x: int): y is int { return true }",
            "func check(x: int): x is float { return true }",
            "func check(x: int): x is int { return 1 }"
        )) {
            MCFPPStringTest.readFromString(source, options, version = "26.3")
            assertTrue(Project.errorCount > 0, source)
        }
    }

    @Test
    fun reassigningTheArgumentInvalidatesItsGuard() {
        MCFPPStringTest.readFromString("""
            func isOne(x: int): x is 1 { return x == 1 }
            func onlyOne(x: 1): int { return x }
            func narrow(value: int, replacement: int): int {
                var x: int = value
                if (isOne(x)) {
                    x = replacement
                    return onlyOne(x)
                }
                return 0
            }
        """.trimIndent(), options, version = "26.3")
        assertTrue(Project.errorCount > 0)
    }

    @Test
    fun importedGuardRetainsItsSubjectAndTarget(@TempDir directory: Path) {
        val file = directory.resolve("bin.mclib")
        val identity = LibraryIdentity(PackageKey("fixture:type-predicate", "1"), "main")
        MCFPPStringTest.readFromString("""
            namespace fixture.guard
            func isOne(other: bool, x: int): bool { return x == 1 }
        """.trimIndent(), options, version = "26.3")
        assertEquals(0, Project.errorCount)
        val guard = GlobalScope.localNamespaces.getValue("fixture.guard").scope.functions.getValue("isOne").single()
        LibraryExport.write(OwnedLibrarySelection(identity, LibraryTarget("26.3"), listOf(guard),
            listOf(assertNotNull(guard.declarationFile))), file)

        LibraryImportSession().use { session ->
            MCFPPStringTest.readFromString("""
                import fixture.guard:*
                func onlyOne(x: 1): int { return x }
                func narrow(value: int): int {
                    if (isOne(true, value)) { return onlyOne(value) }
                    return 0
                }
                func main() {}
            """.trimIndent(), options, version = "26.3", afterFileCreated = {
                session.stage(file, identity)
                session.bindAll()
                session.commit()
            })
            assertEquals(0, Project.errorCount)
        }
    }

    @Test
    fun infersBothBranchesAndKeepsFilteredElementTypes() {
        MCFPPStringTest.readFromString("""
            import mcfpp.lang:*
            data A { var kind: "a"; var count: int; var first: int }
            data B { var kind: "b"; var count: int; var second: int }
            func isA(x: (A | B)): bool { return x.kind == "a" }
            func isB(x: (A | B)): bool { return x.kind != "a" }
            func someA(x: (A | B)): bool { return x.kind == "a" && x.count > 0 }
            func pick(x: (A | B)): int {
                if (isA(x)) { return x.first }
                return x.second
            }
            func keepOriginalType(input: list<(A | B)>): list<(A | B)> { return input.filter(someA) }
            func keepExpectedType(input: list<(A | B)>): list<(A | B)> { return input.filter(isA) }
            func keepExpectedInline(input: list<(A | B)>): list<(A | B)> { return input.filter { it.kind == "a" } }
            @Run
            func main() {
                var a: A = { kind: "a", count: 0, first: 17 }
                var b: B = { kind: "b", count: 1, second: 29 }
                var input: list<(A | B)> = [b, a]
                var selected: list<A> = input.filter(isA)
                var rejected: list<B> = input.filter(isB)
                var inlineSelected: list<A> = input.filter { it.kind == "a" }
                external ordinaryCount = keepOriginalType(input).size()
                external result = selected[0].first + rejected[0].second + inlineSelected[0].first + pick(b)
            }
        """.trimIndent(), version = "26.3")
        assertEquals(0, Project.errorCount)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        assertNotNull(functions.getValue("isA").single().typePredicate)
        assertNull(functions.getValue("someA").single().typePredicate)
        val main = functions.getValue("main").single()
        val machine = executePublishedFunctions(main)
        assertEquals(0, machine.read(main.scope.getVar("ordinaryCount") as MCInt))
        assertEquals(92, machine.read(main.scope.getVar("result") as MCInt))
    }
}
