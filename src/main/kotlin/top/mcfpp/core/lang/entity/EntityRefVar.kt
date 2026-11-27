package top.mcfpp.core.lang.entity

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.backend.UUIDOrigin
import top.mcfpp.command.Command
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.nbt.MCString
import top.mcfpp.lib.EntityFacts
import top.mcfpp.lib.EntitySelector
import top.mcfpp.lib.EntitySource
import top.mcfpp.lib.EntityTarget
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.CanSelectMember
import top.mcfpp.model.Member
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.ParameterMatcher
import top.mcfpp.model.function.UnknownFunction
import top.mcfpp.model.property.*
import top.mcfpp.nbt.tags.collection.IntArrayTag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.type.*
import top.mcfpp.util.MCUUID

class EntityRefVar(refType: MCFPPEntityRefType, identifier: String) : SelectorVar(identifier) {
    init { type = refType }
    private val refType get() = type as MCFPPEntityRefType
    internal val isExecutorReceiver: Boolean get() =
        storageBinding?.path?.let { it.source is EntitySource && it.toCommandPart().toString() == "entity @s UUID" } == true

    internal fun isStableCallOperand(): Boolean {
        if (isExecutorReceiver) return true
        val binding = StorageAccess.ensure(this)
        if (isStatic || binding.place != binding.data.root) return false
        val address = binding.path.toCommandPart()
        return !address.isMacro && address.toString().startsWith("storage mcfpp:system stack_frame[0].")
    }

    override val entityFacts: EntityFacts get() = EntityFacts(1,
        EntityTemplates.kind(refType.templateType.template) == "minecraft:player",
        EntityTemplates.kind(refType.templateType.template)?.let(::setOf))

    override fun entityTargetOrNull(): EntityTarget {
        when (val known = StorageAccess.constantEncoding(this)) {
            is StringTag -> return EntityTarget.UUIDText(MCString(known))
            is IntArrayTag -> return EntityTarget.UUIDText(MCString(StringTag(
                if (known.value.isEmpty()) "" else MCUUID(known).uuid.toString(),
            )))
            else -> Unit
        }
        StorageAccess.materialize(this)
        return EntityTarget.UUIDText(UUIDOrigin.text(StorageAccess.ensure(this).path, knownUuidArray = true))
    }

    internal fun access(operation: (Command) -> Command): Command {
        if (isExecutorReceiver) return operation(Command("@s"))
        val known = StorageAccess.constantEncoding(this) as? StringTag
        if (known != null) return operation(Command(known.value))
        StorageAccess.materialize(this)
        return UUIDOrigin.access(StorageAccess.ensure(this).path, knownUuidArray = true, operation = operation)
    }

    override fun getMemberVar(key: String, accessModifier: Member.AccessModifier): Pair<Var<*>?, Boolean> {
        val declaration = refType.templateType.template.scope.getVar(key)
        if (declaration?.isEntityMember != true) return if (declaration != null) null to true
            else EntityMembers.member(this, key, accessModifier)
        val accessor = EntityFieldAccessor(this, EntityTemplates.fieldPath(declaration))
        val field = declaration.type.buildUnConcrete(key)
        Property.copyFieldMetadata(declaration, field)
        field.parent = this
        StorageAccess.bindIncomingParameter(field)
        val property = Property(key, accessor, if (declaration.isConst) null else AnonymousNativeMutator { _, input ->
            if (accessor.write(field.type, input)) field else UnknownVar(key).apply { isError = true }
        }).apply {
            declaredParentTemplate = declaration.declaredParentTemplate
            this.accessModifier = declaration.accessModifier
            isStatic = false
        }
        return PropertyVar(property, field, this).also { Property.copyFieldMetadata(declaration, it) } to
            (accessModifier >= declaration.accessModifier)
    }

    override fun getMemberFunction(key: String, readOnlyArgs: List<Var<*>>, normalArgs: List<Var<*>>,
                                   accessModifier: Member.AccessModifier): Pair<Function, Boolean> {
        val candidates = refType.templateType.template.scope.getFunctionCandidates(key, Function.currFunction).filter { it.isEntityMember }
        val function = ParameterMatcher.select(candidates, key, readOnlyArgs, normalArgs)
            ?: return if (refType.templateType.template.scope.functions.containsKey(key)) UnknownFunction(key) to true
                else super.getMemberFunction(key, readOnlyArgs, normalArgs, accessModifier)
        return function to (accessModifier >= function.accessModifier)
    }

    override fun canImplicitCast(type: MCFPPType) = TypeRelations.resolveImplicitConversion(this.type, type) != null
    override fun implicitCast(type: MCFPPType): Var<*> {
        if (!canImplicitCast(type)) return buildCastErrorVar(type)
        if (type is MCFPPEntityType) return SelectorVar().also { target ->
            target.type = EntityTypes.all.firstOrNull { it.entityKinds == entityFacts.knownKinds } ?: type
            StorageAccess.updateEntityTarget(target, entityTargetOrNull())
        }
        return StorageAccess.view(this, type, diagnose = false)
    }
    override fun canExplicitCast(type: MCFPPType): Boolean = type is MCFPPEntityRefType &&
        (this.type.isSubOf(type) || type.isSubOf(this.type))
    override fun explicitCast(type: MCFPPType): Var<*> = if (canExplicitCast(type))
        StorageAccess.view(this, type, diagnose = false) else buildCastErrorVar(type)
    override fun clone(): EntityRefVar = EntityRefVar(refType, identifier).also { it.setAs(this) }
    override fun getTempVar(): SelectorVar = StorageAccess.capture(this) as EntityRefVar

    companion object {
        internal fun receiver(type: MCFPPEntityRefType, rebindable: Boolean): EntityRefVar = EntityRefVar(type, "this").apply {
            val executor = NBTPath(EntitySource(SelectorVar(EntitySelector('s')))).memberIndex("UUID")
            nbtPath = if (UUIDOrigin.enabled && !rebindable) executor else NBTPath.stack.intIndex(0).memberIndex("this")
            StorageAccess.bindIncomingParameter(this)
            if (UUIDOrigin.enabled && rebindable)
                Function.addCommand(top.mcfpp.command.Commands.dataSetFrom(nbtPath, executor))
        }
    }
}
