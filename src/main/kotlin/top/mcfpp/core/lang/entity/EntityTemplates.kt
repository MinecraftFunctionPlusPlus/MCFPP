package top.mcfpp.core.lang.entity

import top.mcfpp.Project
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.antlr.MCFPPExprVisitor
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.backend.UUIDOperations
import top.mcfpp.backend.appendNbtStrings
import top.mcfpp.backend.mergeNbtFields
import top.mcfpp.backend.setNbtField
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.nbt.NBTBasedData
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.model.CanSelectMember
import top.mcfpp.model.Member
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.UnknownFunction
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool
import java.util.LinkedHashMap

/** Entity templates are ordinary stored values; only summon crosses into world state. */
internal object EntityTemplates {
    fun kind(template: DataTemplate): String? {
        val pending = ArrayDeque<DataTemplate>()
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<DataTemplate, Boolean>())
        pending.add(template)
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            if (!visited.add(current)) continue
            if (current.namespace == "mcfpp.minecraft.entity")
                EntityTypes.named(current.identifier)?.entityKinds?.singleOrNull()?.let { return it }
            pending.addAll(current.parent.filterIsInstance<DataTemplate>())
        }
        return null
    }

    fun fieldPath(field: Var<*>): String {
        val owner = requireNotNull(field.declaredParentTemplate)
        return "data.mcfpp.${StorageAccess.quotedKey(owner.namespaceID)}.${StorageAccess.quotedKey(field.identifier)}"
    }

    // Vanilla templates are identified by their entity types. User templates need a nominal tag.
    fun usesNominalTag(template: DataTemplate): Boolean = template.isEntityTemplate && template.namespace != "mcfpp.minecraft.entity"

    /** Keep the full nominal identity in Minecraft's unquoted tag alphabet. */
    fun typeTag(template: DataTemplate): String = buildString {
        append("mcfpp.entity.")
        for (character in template.namespaceID) {
            if (character in 'a'..'z' || character in 'A'..'Z' || character in '0'..'9' || character in "._-")
                append(character)
            else append('+').append(character.code.toString(16)).append('+')
        }
    }

    fun kinds(template: DataTemplate): Set<String>? = kind(template)?.let(::setOf)
        ?: if (template.identifier == "DisplayEntity" && template.namespace == "mcfpp.minecraft.entity")
            EntityTypes.DisplayEntity.entityKinds else null

    /** Installs the default receiver function with this entity template's precise return type. */
    fun installDefaultSummon(template: DataTemplate) {
        installDefaultSummon(template, hashSetOf())
    }

    private fun installDefaultSummon(template: DataTemplate, visited: MutableSet<TypeId>) {
        if (!template.isEntityTemplate || !visited.add(template.inheritanceIdentity)) return
        template.scope.ensureMembers()
        val parents = template.parent.filterIsInstance<DataTemplate>().filter { it.isEntityTemplate }
        parents.forEach { installDefaultSummon(it, visited) }
        fun matches(function: Function) = function.normalParams.size == 1 &&
            function.normalParams.single().type == MCFPPNBTType.NBT
        val local = template.scope.functions["summon"].orEmpty().firstOrNull(::matches)
        if (local != null && local !is SummonFunction) return
        val inherited = parents.flatMap { it.scope.getFunctionCandidates("summon") }.filter(::matches)
        // Keep parent user receiver functions available through ordinary lookup. A local
        // intrinsic would otherwise be preferred over that existing declaration.
        if (inherited.any { it !is SummonFunction }) {
            if (local != null) template.scope.functions["summon"]?.remove(local)
            return
        }
        if (local != null) local.isOverride = false
        else template.scope.addFunction(SummonFunction(template), false)
    }

    /** Kept for source compatibility with the old zero/position-argument helper. */
    fun summonFunction(template: DataTemplate, arguments: List<Var<*>>): Function {
        if (arguments.size > 1 || arguments.singleOrNull()?.type?.let {
                it != MCFPPBaseType.Pos3 && it != top.mcfpp.core.lang.context.ContextTypes.Position
            } == true) return UnknownFunction("summon")
        return LegacySummonFunction(template, arguments)
    }

    class SummonFunction(template: DataTemplate) : Function("summon", template, null) {
        init {
            isDerivedImplementation = true
            returnType = MCFPPEntityRefType(template.getType())
            appendNormalParam(MCFPPNBTType.NBT, "d")
        }
        override fun invoke(normalArgs: LinkedHashMap<String, Var<*>>, caller: CanSelectMember?): Var<*> =
            summon(caller as DataTemplateObject, null, normalArgs.getValue("d"))
    }

    class LegacySummonFunction(template: DataTemplate, arguments: List<Var<*>>) : Function("summon", template, null) {
        init {
            isDerivedImplementation = true
            returnType = MCFPPEntityRefType(template.getType())
            arguments.singleOrNull()?.let { appendNormalParam(it.type, "position") }
        }
        override fun invoke(normalArgs: LinkedHashMap<String, Var<*>>, caller: CanSelectMember?): Var<*> {
            val template = caller as DataTemplateObject
            if (normalArgs["position"] != null) return summon(template, normalArgs["position"], null)
            val empty = NBTBasedData(CompoundTag())
            val member = template.getMemberFunction("summon", emptyList(), listOf(empty), Member.AccessModifier.PUBLIC).first
            return member.invoke(listOf(empty), template)
        }
    }

    private fun summon(template: DataTemplateObject, position: Var<*>?, overrideData: Var<*>?): Var<*> {
        val owner = template.templateType
        if (top.mcfpp.command.TargetCapabilities.forVersion(Project.config.version)?.functionMacros != true) {
            LogProcessor.error("Entity template summon requires function macros (Minecraft 1.20.2 or newer)")
            return UnknownVar("summon").apply { isError = true }
        }
        val kind = kind(owner)
        if (owner.isAbstract || kind == null || kind in setOf("minecraft:player", "minecraft:fishing_bobber")) {
            LogProcessor.error("Cannot summon abstract or non-summonable entity template '${owner.identifier}'")
            return UnknownVar("summon").apply { isError = true }
        }
        val resultType = MCFPPEntityRefType(owner.getType())
        val payloadPath by lazy { StorageAccess.ensure(NBTBasedData()).path }
        val source = (template.getMemberVar("initialNBT", Member.AccessModifier.PRIVATE).first as? PropertyVar)?.get()
        val known = source?.let(StorageAccess::constantEncoding)
        if (known != null && known !is CompoundTag) {
            LogProcessor.error("Entity initialNBT requires compound NBT data")
            return UnknownVar("summon").apply { isError = true }
        }
        var literal = if (source == null) CompoundTag() else known?.copy()
        fun flushLiteral() {
            val value = literal ?: return
            Function.addCommand(Commands.dataSetValue(payloadPath, value))
            literal = null
        }
        if (source != null && literal == null) StorageAccess.encodeTo(payloadPath, source)

        val frame = Function.currFunction
        val previousThis = frame.scope.vars["this"]
        frame.scope.putVar("this", template, true)
        try {
            for (field in owner.scope.allVars.filter { it.isEntityMember }) {
                val declared = requireNotNull(field.declaredParentTemplate)
                val expression = declared.preInit[field.identifier]
                val value = if (expression == null) field.type.defaultValueVar() else frame.withFieldInitializerOwner(declared) {
                    MCFPPExprVisitor().visitExpression(expression, field.type)
                }
                if (value.isError) return value
                val encoded = literal?.let { StorageAccess.constantEncoding(value) }
                val fields = listOf("data", "mcfpp", declared.namespaceID, field.identifier)
                if (encoded != null && literal?.setNbtField(fields, encoded) == true) continue
                flushLiteral()
                StorageAccess.encodeTo(fields.fold(payloadPath) { path, key -> path.memberIndex(StorageAccess.quotedKey(key)) }, value)
            }
        } finally {
            if (previousThis == null) frame.scope.removeVar("this") else frame.scope.putVar("this", previousThis, true)
        }

        // Caller data is merged last so explicit values override template defaults and
        // entity-field initializers. The source can be a runtime nbt value.
        overrideData?.let { data ->
            val knownData = StorageAccess.constantEncoding(data)
            if (knownData != null && knownData !is CompoundTag) {
                LogProcessor.error("Entity summon requires compound NBT data")
                return UnknownVar("summon").apply { isError = true }
            }
            when (knownData) {
                is CompoundTag -> if (literal != null) literal?.mergeNbtFields(knownData)
                    else if (knownData.value.isNotEmpty()) Function.addCommand(
                        Command("data modify").build(payloadPath.toCommandPart()).build("merge value").build(NbtEncoding.snbt(knownData)))
                null -> {
                    flushLiteral()
                    StorageAccess.materialize(data)
                    Function.addCommand(Command("data modify").build(payloadPath.toCommandPart()).build("merge from")
                        .build(StorageAccess.ensure(data).path.toCommandPart()))
                }
            }
        }
        val identity = CompoundTag("data" to CompoundTag("mcfpp" to CompoundTag("type" to StringTag(owner.namespaceID))))
        val tags = nominalTags(owner)
        val initialNbt = literal
        val extraTags = if (initialNbt != null) {
            initialNbt.mergeNbtFields(identity)
            if (initialNbt.appendNbtStrings("Tags", tags)) emptyList() else tags
        } else {
            Function.addCommand(Command("data modify").build(payloadPath.toCommandPart())
                .build("merge value").build(NbtEncoding.snbt(identity)))
            tags
        }

        val result = resultType.buildUnConcrete(TempPool.getVarIdentify())
        val nativeUuid = top.mcfpp.backend.UUIDOrigin.enabled
        val capture = if (nativeUuid) result else MCFPPUUIDType.buildUnConcrete(TempPool.getVarIdentify())
        val uuidPath = StorageAccess.ensure(capture).path
        Function.addCommand(Commands.dataSetValue(uuidPath, top.mcfpp.nbt.tags.collection.IntArrayTag(intArrayOf())))
        val (initialize, _) = Commands.tempFunction("entity_summon", frame) {
            if (initialNbt != null) Function.addCommand("data merge entity @s ${NbtEncoding.snbt(initialNbt)}")
            else Function.addCommand(Command("data modify entity @s {} merge from").build(payloadPath.toCommandPart()))
            extraTags.forEach { Function.addCommand("tag @s add $it") }
            Function.addCommand(Command("data modify").build(uuidPath.toCommandPart()).build("set from entity @s UUID"))
        }
        val command = if (position == null) Command("execute summon $kind run").build(initialize)
            else top.mcfpp.backend.EntityContextCommandOperations.command(listOf(position), changesExecutor = true) { encoded ->
                Command("execute positioned").build(encoded.single()).build("summon $kind run").build(initialize)
            }
        Function.addCommands(command.buildMacroFunction())
        if (!nativeUuid) {
            val target = UUIDOperations.target(StorageAccess.publishNbt(capture)).entityTargetOrNull()
                as top.mcfpp.lib.EntityTarget.UUIDText
            StorageAccess.encodeTo(StorageAccess.ensure(result).path, target.uuid)
        }
        return StorageAccess.publishNbt(result)
    }

    private fun nominalTags(owner: DataTemplate): List<String> = buildList {
        val pending = ArrayDeque(listOf(owner))
        val visited = hashSetOf<TypeId>()
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            if (!visited.add(current.inheritanceIdentity)) continue
            if (usesNominalTag(current)) add(typeTag(current))
            pending.addAll(current.parent.filterIsInstance<DataTemplate>())
        }
    }
}
