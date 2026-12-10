package top.mcfpp.core.lang

import top.mcfpp.model.MemberLookup

import top.mcfpp.model.CanSelectMember
import top.mcfpp.model.Member
import top.mcfpp.model.function.Function
import top.mcfpp.model.property.AbstractAccessor
import top.mcfpp.model.property.Property
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPReferenceType
import top.mcfpp.model.property.NativeAccessor
import top.mcfpp.model.property.NativeMutator
import top.mcfpp.analysis.MemberDescriptor
import top.mcfpp.analysis.StorageWriteContracts
import top.mcfpp.model.property.SimpleMutator

internal class ReferenceLvalueAccessor(private val target: Var<*>) : AbstractAccessor() {
    override fun getter(caller: CanSelectMember, field: Var<*>): Var<*> = target
}

class PropertyVar(val property: Property, var field: Var<*>, val caller: Var<*>): Var<PropertyVar>(field.identifier) {

    init {
        property.parent = caller
    }

    override var type: MCFPPType = field.type

    /** A computed reference property keeps its reference on reads and writes through it on assignment. */
    internal fun referenceForAssignment(): Var<*>? =
        if (type is MCFPPReferenceType && (property.accessor is NativeAccessor || property.accessor is ReferenceLvalueAccessor) &&
            property.mutator == null) get() else null

    internal val nativeWriteType: MCFPPType?
        get() = (property.mutator as? NativeMutator)?.function?.normalParams?.singleOrNull()?.type

    private fun canWriteField(): Boolean = !MemberDescriptor.of(field, property).backed ||
        top.mcfpp.analysis.StorageAccess.canWrite(field)

    override fun explicitCast(type: MCFPPType): Var<*> {
        field.parent = caller
        return field.explicitCast(type)
    }

    override fun canExplicitCast(type: MCFPPType): Boolean {
        return field.canExplicitCast(type)
    }

    override fun implicitCast(type: MCFPPType): Var<*> {
        field.parent = caller
        return field.implicitCast(type)
    }

    override fun canImplicitCast(type: MCFPPType): Boolean {
        return field.canImplicitCast(type)
    }

    override fun doAssignedBy(b: Var<*>): PropertyVar {
        val assigned = assignField(b)
        if (assigned.isError) {
            isError = true
            return this
        }
        assigned.identifier = field.identifier
        assigned.parent = caller
        this.field = assigned
        return this
    }

    private fun assignField(source: Var<*>): Var<*> {
        if (property.mutator is SimpleMutator || (field === Void && property.mutator is top.mcfpp.model.property.AnonymousNativeMutator))
            return property.setter(caller, field, source)
        if (source.isError || !canWriteField()) return UnknownVar(identifier, type)
        val assignment = StorageWriteContracts.prepare(field, source, nativeWriteType ?: type)
            ?: return UnknownVar(identifier, type)
        val converted = assignment.convert()
        return if (converted.isError) converted else property.setter(caller, field, converted)
    }

    override fun clone(): PropertyVar = this

    override fun getTempVar(): PropertyVar = this

    override fun storeToStack() {}

    override fun getFromStack() {}

    override fun getMemberVar(key: String, accessModifier: Member.AccessModifier): MemberLookup<Var<*>> {
        return field.getMemberVar(key, accessModifier)
    }

    fun get(): Var<*> {
        if (!top.mcfpp.analysis.StorageAccess.canReadOptional(this))
            return UnknownVar(identifier, this@PropertyVar.type)
        return top.mcfpp.analysis.StorageAccess.read(property.getter(caller, field))
    }

    fun set(b: Var<*>){
        if (assignField(b).isError) isError = true
    }

    override fun getMemberFunction(
        key: String,
        readOnlyArgs: List<Var<*>>,
        normalArgs: List<Var<*>>,
        accessModifier: Member.AccessModifier
    ): MemberLookup<Function> {
        return field.getMemberFunction(key, readOnlyArgs, normalArgs, accessModifier)
    }

    override fun replacedBy(v: Var<*>) {
        if (field === Void) return
        field.replacedBy((v as? PropertyVar)?.field ?: v)
    }


}
