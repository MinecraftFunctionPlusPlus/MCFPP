package top.mcfpp.test

import top.mcfpp.Project
import top.mcfpp.core.lang.entity.SelectorVar
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.lib.EntitySelector
import top.mcfpp.lib.EntitySource
import top.mcfpp.model.Member
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPDataTemplateType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MniSelectorDeclarationShapeTest {
    @Test fun datMemberEntryProducesTheSelectorOwnedDeclarationShape() {
        Project.init()
        val caller = Function("selector_shape", "fixture.selector", null)
        caller.runInFunction {
            val selector = SelectorVar(EntitySelector('e'))
            val scoreLookup = selector.getMemberVar("score", Member.AccessModifier.PUBLIC)
            assertTrue(scoreLookup.accessible)
            val scores = assertIs<top.mcfpp.core.lang.entity.EntityDataAddress>(scoreLookup.candidate)
            kotlin.test.assertNotSame(selector, scores.target)
            assertEquals(top.mcfpp.analysis.StorageAccess.snapshot(selector), top.mcfpp.analysis.StorageAccess.snapshot(scores.target))
            assertEquals(selector.entityFacts, assertIs<SelectorVar>(scores.target).entityFacts)
            val data = assertIs<top.mcfpp.core.lang.ref.ReferenceVar>(
                top.mcfpp.core.lang.ref.NbtHostAddresses.view(selector, null, null))
            val viewType = assertIs<top.mcfpp.type.MCFPPNBTViewType>(data.type)
            assertTrue(SelectorVar.isOwnedDeclaration((viewType.valueType as MCFPPDataTemplateType).template))
        }
    }

    @Test fun classifierRejectsOrdinaryAndUnknownCompoundTypesWithoutCallbacks() {
        var constructions = 0
        var callbacks = 0
        val unknown = object : DataTemplate("Unknown", "fixture.selector") {
            init {
                constructions++
            }
            override fun getType(): MCFPPDataTemplateType {
                callbacks++
                error("classifier must not resolve unknown declaration types")
            }
            override fun hashCode(): Int {
                callbacks++
                error("classifier must not hash unknown declaration types")
            }
        }
        val ordinary = DataTemplate("Ordinary", "fixture.selector")
        val compound = CompoundData("Compound", "fixture.selector")
        val before = constructions

        repeat(3) {
            assertFalse(SelectorVar.isOwnedDeclaration(unknown))
            assertFalse(SelectorVar.isOwnedDeclaration(ordinary))
            assertFalse(SelectorVar.isOwnedDeclaration(compound))
        }

        assertEquals(before, constructions)
        assertEquals(0, callbacks)
    }
}
