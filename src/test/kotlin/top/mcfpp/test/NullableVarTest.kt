package top.mcfpp.test

import top.mcfpp.Project
import top.mcfpp.core.lang.MCInt
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.compilerDiagnostics
import top.mcfpp.test.util.executePublishedFunctions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NullableVarTest {
    private fun result(source: String, expected: Int) {
        val diagnostics = compilerDiagnostics { MCFPPStringTest.readFromString(source.trimIndent(), version = "26.3") }
        assertEquals(0, Project.errorCount, diagnostics.joinToString("\n"))
        val main = GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
        assertEquals(expected, executePublishedFunctions(main).read(main.scope.getVar("result") as MCInt))
    }

    @Test fun factoryWithNullablePrimitivesAndCallbacksCompilesAndForwardsPresence() = result("""
        data Anim {
            var start: float
            var end: float
            var time: float
            var delay: int?
            var onStart: ((EntityExecutionContext) -> void)?
            var onEnd: ((EntityExecutionContext) -> void)?

            new(
                start: float,
                end: float,
                time: float,
                delay: int?= null,
                onStart: ((EntityExecutionContext) -> void)?= null,
                onEnd: ((EntityExecutionContext) -> void)?= null
            ) {
                return { start, end, time, delay, onStart, onEnd }
            }
        }
        @Run
        func main() {
            var a1 = Anim.new(0.0f, 1.0f, 2.0f)
            var a2 = Anim.new(0.0f, 1.0f, 2.0f, 15)
            var a3 = Anim.new(0.0f, 1.0f, 2.0f, null, { ctx -> }, { ctx -> })
            var score = 0
            if (a1.delay == null) { score += 1; }
            if (a1.onStart == null) { score += 2; }
            score += (a2.delay ?: 0)
            if (a2.onEnd == null) { score += 4; }
            if (a3.delay == null) { score += 8; }
            if (a3.onStart != null) { score += 16; }
            if (a3.onEnd != null) { score += 32; }
            external result = score
        }
    """, 1 + 2 + 15 + 4 + 8 + 16 + 32)

    @Test fun nullableLocalsSupportPresenceChecksOperatorsAndReassignment() = result("""
        data Box { var value: int }
        func early(flag: bool): int {
            var opt: int? = null
            if (flag) { opt = 10; }
            var v = opt ?: return 3
            return v + 1
        }
        @Run
        func main() {
            var a: int?
            var b: int? = null
            var c: int? = 4
            var score = 0
            if (a == null) { score += 1; }
            if (b == null) { score += 2; }
            if (c != null) { score += c; }
            a = 5
            score += a!!
            a = null
            score += (a ?: 6)
            var box: Box? = null
            score += (box?.value ?: 7)
            box = { value: 8 }
            score += (box?.value ?: 0)
            external flagTrue = true
            external flagFalse = false
            score += early(flagTrue) + early(flagFalse)
            external result = score
        }
    """, 1 + 2 + 4 + 5 + 6 + 7 + 8 + 11 + 3)

    @Test fun nullableParamsAndForwardingPreserveRuntimePresence() = result("""
        data Holder { var value: int? }
        func leaf(v: int? = null): int {
            if (v != null) { return v + 10; }
            return 1
        }
        func relay(v: int? = null): int {
            var copy: int? = v
            var holder: Holder = { value: copy }
            var back: int? = holder.value
            return leaf(back)
        }
        func runHook(cb: ((int) -> int)? = null): int {
            if (cb != null) { return cb(5); }
            return 2
        }
        @Run
        func main() {
            external present = true
            external absent = false
            var maybe1: int? = null
            if (present) { maybe1 = 7; }
            var maybe2: int? = null
            if (absent) { maybe2 = 9; }
            var cb1: ((int) -> int)? = null
            if (present) { cb1 = { x -> x * 3 }; }
            var cb2: ((int) -> int)? = null
            if (absent) { cb2 = { x -> x * 4 }; }
            external result = relay() + relay(null) + relay(3) + relay(maybe1) + relay(maybe2) +
                runHook() + runHook(null) + runHook({ x -> x + 2 }) + runHook(cb1) + runHook(cb2)
        }
    """, 1 + 1 + 13 + 17 + 1 + 2 + 2 + 7 + 15 + 2)

    @Test fun nullableAssignmentLeavesDestinationIntactWhenSourceIsMissing() = result("""
        data Box { var value: int?; var sibling: int }
        @Run
        func main() {
            external present = true
            external absent = false
            var box: Box = { value: 4, sibling: 8 }
            var target: int? = 9
            var missing: int?
            var dynamicMissing: int?
            if (absent) { dynamicMissing = 2; }
            var dynamicZero: int?
            if (present) { dynamicZero = 0; }
            box.value = missing
            box.value = dynamicMissing
            target = dynamicMissing
            var first = (box.value ?: 30) + (target ?: 30)
            box.value = dynamicZero
            target = dynamicZero
            var second = (box.value ?: 30) + (target ?: 30)
            box.value = null
            target = null
            external result = first + second + (box.value ?: 20) + (target ?: 30) + box.sibling
        }
    """, 71)

    @Test fun freshFactoryCastKeepsOptionalFieldPresence() = result("""
        data Holder {
            var delay: int?
            var hook: ((int) -> int)?
            new(delay: int? = null, hook: ((int) -> int)? = null) {
                return { delay: delay, hook: hook } as Holder
            }
        }
        data Nested { var holder: Holder }
        func score(holder: Holder): int {
            if (holder.delay == null) { return 100; }
            var copy: Nested = { holder: { delay: holder.delay, hook: holder.hook } }
            var points = copy.holder.delay ?: 50
            if (copy.holder.hook != null) { points += 15; }
            return points
        }
        @Run
        func main() {
            external present = true
            external absent = false
            var delay: int?
            var hook: ((int) -> int)?
            var missingDelay: int?
            var missingHook: ((int) -> int)?
            if (present) { delay = 7; hook = { x -> x * 3 }; }
            if (absent) { missingDelay = 9; missingHook = { x -> x * 5 }; }
            external result = score(Holder()) + score(Holder(0)) + score(Holder(delay, hook)) +
                score(Holder(missingDelay, missingHook))
        }
    """, 222)

    @Test fun staticNullableVarWorksAcrossCalls() = result("""
        var shared: int? = null
        func readShared(): int { return shared ?: 100; }
        @Run
        func main() {
            var a = readShared()
            shared = 25
            var b = readShared()
            shared = null
            var c = readShared()
            external result = a + b + c
        }
    """, 225)

    @Test fun nonNullableNullRulesRemainEnforced() {
        for (source in listOf(
            "func main() { var x: int? = null; var y: int = x; }",
            "func main() { var x: int = null; }",
            "func main() { var x: int = 1; x = null; }",
            "func main() { const x: int? = null; }",
            "func take(x: int) {}; func main() { var v: int? = null; take(v); }",
            "func take(x: int) {}; func main() { take(null); }",
            "func bad(x: int = null) {}; func main() {}",
            "func main() { var cb: ((int) -> int)? = null; cb(1); }",
            "data Box { var value: int? }; func main() { var b: Box = { value: null }; }"
        )) {
            val diagnostics = compilerDiagnostics { MCFPPStringTest.readFromString(source, version = "26.3") }
            assertTrue(Project.errorCount > 0, "Expected compile error for: $source\nDiagnostics: $diagnostics")
        }
    }
}
