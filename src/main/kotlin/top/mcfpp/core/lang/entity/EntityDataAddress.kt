package top.mcfpp.core.lang.entity

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.textValue
import top.mcfpp.api.resources.MinecraftNames
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.nbt.MCString
import top.mcfpp.core.lang.ref.ReferenceKind
import top.mcfpp.core.lang.ref.ReferenceValues
import top.mcfpp.model.property.Property
import top.mcfpp.type.MCFPPDictType
import top.mcfpp.type.MCFPPScoreRefType
import top.mcfpp.type.MCFPPType
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool

/** Unindexed entity scoreboard map (`entity.score`), yielding a `ScoreRef` property when indexed. */
internal class EntityDataAddress(val target: Var<*>) : Var<EntityDataAddress>(TempPool.getVarIdentify()), Indexable {
    override var type: MCFPPType = MCFPPDictType(MCFPPScoreRefType)

    override fun doAssignedBy(b: Var<*>): EntityDataAddress {
        LogProcessor.error("Select a score objective to create a reference")
        isError = true
        return this
    }

    override fun clone() = EntityDataAddress(target)
    override fun getTempVar() = clone()

    override fun getByIndex(index: Var<*>): PropertyVar {
        val element = if (index !is MCString) fail("Entity score objective requires a string") else {
            val name = StorageAccess.snapshot(index)?.textValue()
            if (name != null && !MinecraftNames.isSimpleName(name)) fail("Invalid scoreboard objective name")
            else ReferenceValues.create(MCFPPScoreRefType, ReferenceKind.SCORE_ENTITY, mapOf("objective" to index), target)
        }
        return PropertyVar(Property("score", ReferenceLvalueAccessor(element), null), element, this)
    }

    private fun fail(message: String): Var<*> {
        LogProcessor.error(message)
        return UnknownVar(identifier)
    }

    companion object {
        fun scores(target: Var<*>) = EntityDataAddress(StorageAccess.capture(target))
    }
}
