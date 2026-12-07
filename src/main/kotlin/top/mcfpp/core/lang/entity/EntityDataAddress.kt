package top.mcfpp.core.lang.entity

import top.mcfpp.api.resources.MinecraftNames
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.core.lang.context.ContextBorrowing
import top.mcfpp.core.lang.nbt.MCString
import top.mcfpp.core.lang.ref.*
import top.mcfpp.model.Member
import top.mcfpp.model.MemberLookup
import top.mcfpp.model.function.Function
import top.mcfpp.model.property.Property
import top.mcfpp.model.withAccess
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool

/** Assignment position for an address projection, or an unindexed entity score map. */
internal class EntityDataAddress private constructor(
    private val reference: ReferenceVar?,
    private val entityTarget: Var<*>? = null,
) : Var<EntityDataAddress>(reference?.identifier ?: TempPool.getVarIdentify()), Indexable {
    val target: Var<*> get() = requireNotNull(entityTarget)
    val valueType: MCFPPType get() = reference?.referenceType?.valueType ?: MCFPPBaseType.Int
    override var type: MCFPPType = reference?.type ?: MCFPPDictType(MCFPPScoreRefType)

    init {
        reference?.let {
            symbol = it.symbol
            storageBinding = it.storageBinding
            nbtPath = it.nbtPath.clone()
        }
    }

    fun bareRead(): Var<*> = reference ?: fail("Select a score objective to create a reference")

    fun requireUsable(single: Boolean = true) {
        if (single) ReferenceAccess.requireReadable(bareRead())
        else ContextBorrowing.diagnostic(bareRead())?.let { throw ContextAccessException(it) }
    }

    fun readInto(value: Var<*>, success: ScoreBool) = ReferenceAccess.readInto(bareRead(), value, success)

    fun write(source: Var<*>): EntityDataAddress {
        ReferenceAccess.set(bareRead(), source)
        return this
    }

    override fun doAssignedBy(b: Var<*>) = write(b)
    override fun clone() = EntityDataAddress(reference, entityTarget)
    override fun getTempVar() = clone()

    override fun getMemberVar(key: String, accessModifier: Member.AccessModifier): MemberLookup<Var<*>> =
        reference?.getMemberVar(key, accessModifier) ?: (null withAccess true)

    override fun getMemberVar(key: String, function: Function): MemberLookup<Var<*>> =
        reference?.getMemberVar(key, function) ?: (null withAccess true)

    override fun getByIndex(index: Var<*>): PropertyVar {
        if (reference != null) return reference.getByIndex(index)
        val element = if (index !is MCString) fail("Entity score objective requires a string") else {
            val name = ((StorageAccess.snapshot(index) as? CompilerValue.Typed)?.payload as? CompilerValue.Text)?.value
            if (name != null && !MinecraftNames.isSimpleName(name)) fail("Invalid scoreboard objective name")
            else projected(ReferenceValues.create(MCFPPScoreRefType, ReferenceKind.SCORE_ENTITY,
                mapOf("objective" to index), target))
        }
        return PropertyVar(Property.buildSimpleProperty(element), element, this)
    }

    private fun fail(message: String): Var<*> {
        LogProcessor.error(message)
        return UnknownVar(identifier)
    }

    companion object {
        fun scores(target: Var<*>) = EntityDataAddress(null, StorageAccess.capture(target))

        fun projected(value: Var<*>): Var<*> =
            if (value is ReferenceVar) EntityDataAddress(value) else value

        fun selected(value: Var<*>): EntityDataAddress? =
            value as? EntityDataAddress ?: (value as? PropertyVar)?.field as? EntityDataAddress
    }
}
